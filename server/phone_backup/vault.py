"""Storage of one phone, laid out like a dirvish vault.

<vault>/dirvish/                 marks the directory as a vault (host-agent)
<vault>/<YYYYMMDD-HHMMSS>/       one image: summary, log, tree/
<vault>/.objects/ab/<sha256>     file contents, hard-linked into the images
<vault>/.incoming/<sha256>       uploads in progress, resumable

A file present in several images takes its space once. Phones can add
objects and images, never remove any.
"""

from __future__ import annotations

import errno
import hashlib
import json
import os
import re
import shutil
import threading
import time
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path, PurePosixPath
from typing import Any, BinaryIO

SHA = re.compile(r"[0-9a-f]{64}")
IMAGE = re.compile(r"\d{8}-\d{6}")
TIME = "%Y-%m-%d %H:%M:%S"
CHUNK = 1024 * 1024
# Objects not used by any image are kept this long: a first backup may take days
ORPHAN_TTL = 30 * 86400


class VaultError(Exception):
    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status


@dataclass(frozen=True)
class Entry:
    path: str
    sha: str
    size: int
    mtime: int  # seconds
    archive: bool = False  # kept forever, even once deleted from the phone

    @property
    def section(self) -> str:
        return self.path.split("/", 1)[0]


def clean_path(path: Any) -> str:
    """Validate a relative path sent by a phone."""
    if not isinstance(path, str) or "\0" in path or path.startswith("/"):
        raise VaultError(400, "invalid path")
    parts = path.split("/")
    if len(parts) < 2 or any(p in ("", ".", "..") or len(p.encode()) > 255 for p in parts):
        raise VaultError(400, f"invalid path: {path[:200]!r}")
    return path


def parse_entry(raw: Any) -> Entry:
    try:
        path, sha, size, mtime, archive = raw
        entry = Entry(clean_path(path), str(sha), int(size), int(mtime), bool(archive))
    except (TypeError, ValueError) as err:
        raise VaultError(400, "invalid manifest entry") from err
    if not SHA.fullmatch(entry.sha) or entry.size < 0 or not 0 <= entry.mtime < 2**33:
        raise VaultError(400, "invalid manifest entry")
    return entry


def merge(
    new: list[Entry], old: Iterable[Entry], sections: set[str], partial: bool, keep: Iterable[str] = ()
) -> list[Entry]:
    """Files of the next image: what the phone has now, plus what must be kept.

    Kept from the previous image:
    - everything in a section the phone could not read (permission removed);
    - everything when the backup is partial;
    - the files of `keep`, which exist on the phone but could not be read;
    - archived files (photos) deleted from the phone. If one was replaced, the
      former content stays next to it as name~<hash>.ext.
    """
    result = {e.path: e for e in new}
    present = {e.sha for e in new}
    unread = set(keep)
    for entry in old:
        current = result.get(entry.path)
        if current is None:
            covered = entry.section in sections and not partial and entry.path not in unread
            if not covered or (entry.archive and entry.sha not in present):
                result[entry.path] = entry
        elif entry.archive and current.sha != entry.sha and entry.sha not in present:
            path = PurePosixPath(entry.path)
            kept = path.with_name(f"{path.stem[:120]}~{entry.sha[:8]}{path.suffix}")
            result.setdefault(str(kept), Entry(str(kept), entry.sha, entry.size, entry.mtime, True))
    # A path cannot be both a file and a directory: the directory wins
    parents = {str(p) for path in result for p in PurePosixPath(path).parents}
    return sorted((e for e in result.values() if e.path not in parents), key=lambda e: e.path)


def select_expired(names: list[str], last: int, daily: int, monthly: int) -> list[str]:
    """Images to delete, from names sorted oldest first."""
    keep = set(names[-last:])
    for length, count in ((8, daily), (6, monthly)):
        newest: dict[str, str] = {}
        for name in names:
            newest[name[:length]] = name
        keep.update(newest[k] for k in sorted(newest)[-count:] if count > 0)
    return [n for n in names if n not in keep]


class Vault:
    def __init__(self, root: Path, name: str, min_free: int = 0) -> None:
        self.name = name
        self.path = root / name
        self.min_free = min_free
        self.lock = threading.Lock()
        self.path.mkdir(mode=0o755, parents=True, exist_ok=True)
        self.objects = self.path / ".objects"
        self.incoming = self.path / ".incoming"
        (self.path / "dirvish").mkdir(mode=0o755, exist_ok=True)
        for directory in (self.objects, self.incoming):
            directory.mkdir(mode=0o700, exist_ok=True)

    # --- objects ---------------------------------------------------------

    @staticmethod
    def exists(root: Path, name: str) -> bool:
        return (root / name / "dirvish").is_dir()

    def _object(self, sha: str) -> Path:
        if not SHA.fullmatch(sha):
            raise VaultError(400, "invalid hash")
        return self.objects / sha[:2] / sha

    def missing(self, hashes: list[Any]) -> dict[str, int]:
        """Unknown objects, with the number of bytes already received."""
        result = {}
        for sha in hashes:
            if not self._object(str(sha)).exists():
                partial = self.incoming / str(sha)
                result[str(sha)] = partial.stat().st_size if partial.exists() else 0
        return result

    def receive(self, sha: str, offset: int, length: int, total: int, stream: BinaryIO) -> bool:
        """Append a chunk to an upload. Returns True once the object is stored."""
        target = self._object(sha)
        with self.lock:
            if target.exists():
                raise VaultError(409, "already stored")
            if shutil.disk_usage(self.path).free - (total - offset) < self.min_free:
                raise VaultError(507, "not enough free space on the server")
            partial = self.incoming / sha
            have = partial.stat().st_size if partial.exists() else 0
            if offset != have or offset + length > total:
                raise VaultError(416, f"expected offset {have}")
            with open(partial, "ab") as fh:
                left = length
                while left:
                    data = stream.read(min(CHUNK, left))
                    if not data:
                        # The bytes received so far are kept: the phone resumes there
                        raise VaultError(400, "connection interrupted")
                    fh.write(data)
                    left -= len(data)
                fh.flush()
                os.fsync(fh.fileno())
            if offset + length < total:
                return False
            with open(partial, "rb") as fh:
                digest = hashlib.file_digest(fh, "sha256").hexdigest()
            if digest != sha:
                partial.unlink()
                raise VaultError(422, "content does not match its hash")
            os.chmod(partial, 0o440)
            target.parent.mkdir(mode=0o700, exist_ok=True)
            os.replace(partial, target)
            return True

    def open(self, sha: str) -> BinaryIO:
        try:
            return open(self._object(sha), "rb")
        except FileNotFoundError:
            raise VaultError(404, "unknown content") from None

    # --- images ----------------------------------------------------------

    def images(self) -> list[str]:
        return sorted(e.name for e in os.scandir(self.path) if e.is_dir() and IMAGE.fullmatch(e.name))

    def manifest(self, image: str) -> list[Entry]:
        with open(self.path / image / "manifest.json", encoding="utf-8") as fh:
            return [Entry(*raw) for raw in json.load(fh)["files"]]

    def describe(self) -> list[dict[str, Any]]:
        """Images available for a restoration, most recent first."""
        result = []
        for image in reversed(self.images()):
            files = self.manifest(image)
            result.append({"image": image, "partial": self.is_partial(image), "files": len(files),
                           "size": sum(e.size for e in files)})
        return result

    def read_manifest(self, image: str) -> dict[str, Any]:
        if image not in self.images():
            raise VaultError(404, "unknown image")
        return {"image": image, "files": [[e.path, e.sha, e.size, e.mtime] for e in self.manifest(image)]}

    def is_partial(self, image: str) -> bool:
        with open(self.path / image / "manifest.json", encoding="utf-8") as fh:
            return bool(json.load(fh)["partial"])

    def commit(
        self, raw_files: list[Any], sections: set[str], partial: bool, client: str, keep: Iterable[str] = ()
    ) -> dict[str, Any]:
        """Create an image from the state of the phone."""
        new = [parse_entry(raw) for raw in raw_files]
        with self.lock:
            absent = [e.path for e in new if not self._object(e.sha).exists()]
            if absent:
                raise VaultError(409, f"{len(absent)} file(s) not uploaded, first: {absent[0][:200]}")
            begin = datetime.now()
            images = self.images()
            previous = images[-1] if images else None
            old = self.manifest(previous) if previous else []
            files = merge(new, old, sections, partial, keep)
            if not files:
                raise VaultError(400, "nothing to back up")

            work = self.path / ".building"
            shutil.rmtree(work, ignore_errors=True)
            work.mkdir(mode=0o755)
            tree = work / "tree"
            tree.mkdir(mode=0o700)
            made: set[Path] = set()
            for entry in files:
                target = tree / entry.path
                if target.parent not in made:
                    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                    made.add(target.parent)
                self._link(entry, target)

            known = {e.sha for e in old}
            fresh = [e for e in files if e.sha not in known]
            complete = datetime.now()
            name = self._image_name(begin, images)
            status = "warning (partial) -- backup in progress" if partial else "success"
            self._write(work / "manifest.json", json.dumps(
                {"partial": partial, "files": [
                    [e.path, e.sha, e.size, e.mtime, e.archive] for e in files]},
                ensure_ascii=False), 0o600)
            self._write(work / "log", (
                f"Number of files: {len(files)}\n"
                f"Number of regular files transferred: {len(fresh)}\n"
                f"Total file size: {sum(e.size for e in files)} bytes\n"
                f"Total transferred file size: {sum(e.size for e in fresh)} bytes\n"), 0o644)
            self._write(work / "summary", (
                f"client: {client}\ntree: /\nvault: {self.name}\nImage: {name}\n"
                f"Reference: {previous or 'none'}\nImage-now: {begin:{TIME}}\n"
                f"Backup-begin: {begin:{TIME}}\nBackup-complete: {complete:{TIME}}\n"
                f"Status: {status}\n"), 0o644)
            os.replace(work, self.path / name)
            # A partial image is only a safety net until the next one
            if previous and self.is_partial(previous):
                self._delete(previous)
            return {"image": name, "files": len(files), "size": sum(e.size for e in files),
                    "new_files": len(fresh)}

    @staticmethod
    def _image_name(now: datetime, images: list[str]) -> str:
        name = f"{now:%Y%m%d-%H%M%S}"
        # Two images in the same second, or the clock moved backwards
        while images and name <= images[-1]:
            stamp = datetime.strptime(images[-1], "%Y%m%d-%H%M%S").timestamp() + 1
            name = f"{datetime.fromtimestamp(stamp):%Y%m%d-%H%M%S}"
        return name

    def _link(self, entry: Entry, target: Path) -> None:
        source = self._object(entry.sha)
        if source.stat().st_nlink == 1:
            os.utime(source, (entry.mtime, entry.mtime))
        try:
            os.link(source, target)
        except OSError as err:
            if err.errno != errno.EMLINK:
                raise
            shutil.copy2(source, target)  # hard link limit of the filesystem

    @staticmethod
    def _write(path: Path, text: str, mode: int) -> None:
        path.write_text(text, encoding="utf-8")
        os.chmod(path, mode)

    def _delete(self, image: str) -> None:
        # Renamed first: an interrupted deletion never looks like an image
        trash = self.path / f".deleting-{image}"
        os.replace(self.path / image, trash)
        shutil.rmtree(trash)

    def expire(self, last: int, daily: int, monthly: int) -> list[str]:
        """Apply the retention, then free the contents no image uses anymore."""
        with self.lock:
            for leftover in self.path.glob(".deleting-*"):
                shutil.rmtree(leftover, ignore_errors=True)
            expired = select_expired(self.images(), last, daily, monthly)
            for image in expired:
                self._delete(image)
            limit = time.time() - ORPHAN_TTL
            for path in [*self.objects.glob("??/*"), *self.incoming.iterdir()]:
                info = path.stat()
                # ctime: mtime is the date of the photo
                if info.st_nlink == 1 and info.st_ctime < limit:
                    path.unlink()
            return expired
