"""Paired phones, pairing codes and TLS identity."""

from __future__ import annotations

import fcntl
import hashlib
import hmac
import json
import os
import re
import secrets
import ssl
import subprocess
import time
import unicodedata
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from typing import Any

# No I, L, O, U, 0 or 1: easy to type on a phone. 12 characters = 58 bits.
ALPHABET = "ABCDEFGHJKMNPQRSTVWXYZ23456789"
CODE_LENGTH = 12
CODE_TTL = 15 * 60
# A restoration may take several evenings
RESTORE_TTL = 7 * 86400
MAX_FAILURES = 10


def slugify(name: str) -> str:
    text = unicodedata.normalize("NFKD", name).encode("ascii", "ignore").decode().lower()
    return re.sub(r"[^a-z0-9]+", "-", text).strip("-")[:40] or "phone"


def normalize_code(code: str) -> str:
    return re.sub(r"[^A-Z0-9]", "", code.upper())


def proof(code: str, *parts: str) -> str:
    return hmac.new(code.encode(), "|".join(parts).encode(), hashlib.sha256).hexdigest()


def write_private(path: Path, text: str) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        fh.write(text)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


class Registry:
    """State shared by the service and the command line, hence the file lock."""

    def __init__(self, state_dir: Path) -> None:
        self.dir = state_dir
        self.dir.mkdir(parents=True, exist_ok=True)
        self.path = self.dir / "registry.json"

    @contextmanager
    def _edit(self) -> Iterator[dict[str, Any]]:
        with open(self.dir / "registry.lock", "w", encoding="utf-8") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            data = self.read()
            yield data
            write_private(self.path, json.dumps(data, indent=2, ensure_ascii=False))

    def read(self) -> dict[str, Any]:
        try:
            return json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return {"devices": {}, "pairings": []}

    # --- TLS -------------------------------------------------------------

    @property
    def cert(self) -> Path:
        return self.dir / "cert.pem"

    @property
    def key(self) -> Path:
        return self.dir / "key.pem"

    def ensure_certificate(self) -> str:
        """Create the self-signed certificate once; phones pin its fingerprint."""
        if not (self.cert.exists() and self.key.exists()):
            old = os.umask(0o077)
            try:
                subprocess.run(  # noqa: S603
                    ["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt",  # noqa: S607
                     "ec_paramgen_curve:prime256v1", "-nodes", "-days", "7300",
                     "-subj", "/CN=phone-backup", "-keyout", str(self.key), "-out", str(self.cert)],
                    check=True, capture_output=True,
                )
            finally:
                os.umask(old)
        return self.fingerprint()

    def fingerprint(self) -> str:
        der = ssl.PEM_cert_to_DER_cert(self.cert.read_text(encoding="ascii"))
        return hashlib.sha256(der).hexdigest()

    # --- pairing ---------------------------------------------------------

    def new_code(self, name: str, replace: bool = False, restore: bool = False) -> str:
        """Code to save a phone or, with `restore`, to read its backups only."""
        slug = slugify(name)
        code = "".join(secrets.choice(ALPHABET) for _ in range(CODE_LENGTH))
        with self._edit() as data:
            if slug in data["devices"] and not (replace or restore):
                raise ValueError(f"'{slug}' is already paired (use --replace for a new or reset phone)")
            data["pairings"] = [
                p for p in data["pairings"] if p["expires"] > time.time() and p["slug"] != slug
            ]
            data["pairings"].append(
                {"code": code, "slug": slug, "name": name, "expires": time.time() + CODE_TTL, "failures": 0,
                 "restore": restore}
            )
        return code

    def pair(self, client_proof: str, model: str) -> dict[str, str] | None:
        """Exchange a pairing code for a token.

        The code is never sent: both sides prove that they know it, over the
        fingerprint of the certificate they see. A machine in the middle shows
        another certificate, so its proof does not match.
        """
        fingerprint = self.fingerprint()
        with self._edit() as data:
            pairings = [p for p in data["pairings"] if p["expires"] > time.time()]
            data["pairings"] = pairings
            for item in pairings:
                if hmac.compare_digest(proof(item["code"], "client", fingerprint), client_proof):
                    token = secrets.token_urlsafe(32)
                    digest = hashlib.sha256(token.encode()).hexdigest()
                    restores = data.setdefault("restores", {})
                    if item.get("restore"):
                        # The phone it comes from, if any, is left as it is
                        restores[item["slug"]] = {"token_sha256": digest, "expires": time.time() + RESTORE_TTL}
                    else:
                        restores.pop(item["slug"], None)
                        data["devices"][item["slug"]] = {
                            "name": item["name"],
                            "model": model[:80],
                            "token_sha256": digest,
                            "paired": int(time.time()),
                        }
                    pairings.remove(item)
                    return {
                        "device": item["slug"],
                        "name": item["name"],
                        "token": token,
                        "mode": "restore" if item.get("restore") else "backup",
                        "proof": proof(item["code"], "server", fingerprint, token),
                    }
            for item in pairings:
                item["failures"] += 1
            data["pairings"] = [p for p in pairings if p["failures"] < MAX_FAILURES]
        return None

    def authenticate(self, token: str) -> str | None:
        digest = hashlib.sha256(token.encode()).hexdigest()
        found = None
        for slug, device in self.read()["devices"].items():
            if hmac.compare_digest(device["token_sha256"], digest):
                found = slug
        return found

    def _restores(self) -> dict[str, str]:
        """Hash of the token of each restoration in progress."""
        now = time.time()
        return {slug: r["token_sha256"] for slug, r in self.read().get("restores", {}).items() if r["expires"] > now}

    def restoring(self, slug: str) -> bool:
        return slug in self._restores()

    def authenticate_restore(self, token: str) -> str | None:
        digest = hashlib.sha256(token.encode()).hexdigest()
        found = None
        for slug, known in self._restores().items():
            if hmac.compare_digest(known, digest):
                found = slug
        return found

    def revoke(self, slug: str) -> bool:
        with self._edit() as data:
            restore = data.get("restores", {}).pop(slug, None)
            return data["devices"].pop(slug, None) is not None or restore is not None
