"""HTTPS API used by the phones."""

from __future__ import annotations

import json
import logging
import os
import re
import ssl
import shutil
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, BinaryIO
from urllib.parse import parse_qs, urlsplit

from phone_backup import __version__
from phone_backup.config import Config
from phone_backup.registry import Registry
from phone_backup.vault import Vault, VaultError

LOG = logging.getLogger("phone_backup")
MAX_JSON = 128 * 1024 * 1024
MAX_PAIR_JSON = 4096
MAX_DRAIN = 16 * 1024 * 1024
REPORT_KEYS = ("pending_files", "pending_bytes", "battery", "app_version", "android", "error", "skipped")


class Backend:
    def __init__(self, cfg: Config) -> None:
        self.cfg = cfg
        self.registry = Registry(cfg.state_dir)
        self.status_dir = cfg.state_dir / "status"
        self.status_dir.mkdir(mode=0o755, exist_ok=True)
        self._vaults: dict[str, Vault] = {}
        self._lock = threading.Lock()

    def vault(self, slug: str) -> Vault:
        with self._lock:
            if slug not in self._vaults:
                self._vaults[slug] = Vault(self.cfg.data_dir, slug, int(self.cfg.min_free_gb * 1e9))
            return self._vaults[slug]

    def status(self, slug: str) -> dict[str, Any]:
        try:
            return json.loads((self.status_dir / f"{slug}.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}

    def report(self, slug: str, **values: Any) -> None:
        """Update the status file of a phone (read by host-agent)."""
        with self._lock:
            path = self.status_dir / f"{slug}.json"
            data = self.status(slug)
            data.update(values, device=slug, last_seen=int(time.time()))
            tmp = path.with_suffix(".tmp")
            tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
            os.chmod(tmp, 0o644)
            os.replace(tmp, path)


class Download:
    """Answer made of the end of a stored file."""

    def __init__(self, stream: BinaryIO, offset: int) -> None:
        self.stream = stream
        size = stream.seek(0, 2)
        if not 0 <= offset <= size:
            stream.close()
            raise VaultError(416, "invalid offset")
        stream.seek(offset)
        self.length = size - offset


class Body:
    """Request body, which knows how much of it is still to be read."""

    def __init__(self, stream: Any) -> None:
        self.stream = stream
        self.left = 0

    def read(self, size: int) -> bytes:
        data = self.stream.read(min(size, self.left))
        self.left = self.left - len(data) if data else 0
        return data


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = f"phone-backup/{__version__}"
    sys_version = ""
    timeout = 60
    server: Server

    def setup(self) -> None:
        # The handshake runs in the thread of the client, not in the accept loop
        self.request.settimeout(self.timeout)
        self.request = self.server.tls.wrap_socket(self.request, server_side=True)
        super().setup()

    def finish(self) -> None:
        try:
            super().finish()
        finally:
            # wrap_socket() detached the socket that the server closes itself
            self.connection.close()

    def log_message(self, format: str, *args: Any) -> None:
        LOG.debug("%s %s", self.address_string(), format % args)

    def _reply(self, status: int, data: dict[str, Any]) -> None:
        body = json.dumps(data, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        if status >= 400:
            # Read what is left of the request, else the reset of the connection
            # could reach the phone before the error does
            drained = 0
            while self.body.left and drained < MAX_DRAIN and (data := self.body.read(65536)):
                drained += len(data)
            self.close_connection = True
            self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def _send(self, download: Download) -> None:
        with download.stream as stream:
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(download.length))
            self.end_headers()
            shutil.copyfileobj(stream, self.wfile, 256 * 1024)

    def _length(self, limit: int) -> int:
        try:
            length = int(self.headers["Content-Length"])
        except (TypeError, ValueError):
            raise VaultError(411, "Content-Length required") from None
        if not 0 <= length <= limit:
            raise VaultError(413, "request too large")
        return length

    def _json(self, limit: int = MAX_JSON) -> dict[str, Any]:
        try:
            data = json.loads(self.body.read(self._length(limit)))
        except ValueError:
            raise VaultError(400, "invalid JSON") from None
        if not isinstance(data, dict):
            raise VaultError(400, "invalid JSON")
        return data

    def _token(self) -> str:
        scheme, _, token = self.headers.get("Authorization", "").partition(" ")
        return token if scheme == "Bearer" else ""

    def _device(self) -> str:
        slug = self.server.backend.registry.authenticate(self._token())
        if slug is None:
            raise VaultError(403, "unknown phone")
        return slug

    def _handle(self) -> None:
        self.body = Body(self.rfile)
        try:
            self.body.left = max(0, int(self.headers.get("Content-Length") or 0))
            url = urlsplit(self.path)
            result = self._route(self.command, url.path, parse_qs(url.query))
            if isinstance(result, Download):
                self._send(result)
            else:
                self._reply(200, result)
        except VaultError as err:
            LOG.info("%s %s: %s %s", self.address_string(), self.path, err.status, err)
            self._reply(err.status, {"error": str(err)})
        except ValueError:
            self._reply(400, {"error": "invalid request"})
        except (TimeoutError, ConnectionError, ssl.SSLError):
            self.close_connection = True
        except Exception:
            LOG.exception("request failed")
            self._reply(500, {"error": "internal error"})

    do_GET = do_POST = do_PUT = _handle

    def _route(self, method: str, path: str, query: dict[str, list[str]]) -> dict[str, Any] | Download:
        backend = self.server.backend
        if (method, path) == ("POST", "/v1/pair"):
            body = self._json(MAX_PAIR_JSON)
            result = backend.registry.pair(str(body.get("proof")), str(body.get("model")))
            if result is None:
                raise VaultError(403, "invalid or expired code")
            slug = result["device"]
            LOG.info("paired: %s (%s)", slug, result["mode"])
            if result["mode"] == "restore":
                return dict(result)
            # Known to host-agent from now on, even if no backup ever comes
            backend.report(slug, name=result["name"], model=str(body.get("model"))[:80], paired=int(time.time()),
                           vault=str(backend.vault(slug).path), known_sections=[], error=None)
            return {**result, "home_ssid": backend.cfg.home_ssid}

        if source := backend.registry.authenticate_restore(self._token()):
            return self._restore(backend, source, method, path, query)
        slug = self._device()
        vault = backend.vault(slug)
        if (method, path) == ("GET", "/v1/hello"):
            backend.report(slug)
            return {"version": __version__, "home_ssid": backend.cfg.home_ssid}
        if (method, path) == ("POST", "/v1/missing"):
            hashes = self._json().get("hashes")
            if not isinstance(hashes, list):
                raise VaultError(400, "hashes expected")
            return {"missing": vault.missing(hashes)}
        if method == "PUT" and (match := re.fullmatch(r"/v1/objects/([0-9a-f]{64})", path)):
            try:
                offset, total = int(query["offset"][0]), int(query["total"][0])
            except (KeyError, ValueError):
                raise VaultError(400, "offset and total required") from None
            if offset < 0:
                raise VaultError(400, "invalid offset")
            done = vault.receive(match[1], offset, self._length(2**40), total, self.body)
            return {"done": done}
        if (method, path) == ("POST", "/v1/report"):
            body = self._json(65536)
            backend.report(slug, **{k: body[k] for k in REPORT_KEYS if k in body})
            return {}
        if (method, path) == ("POST", "/v1/commit"):
            return self._commit(backend, slug, vault, self._json())
        raise VaultError(404, "not found")

    @staticmethod
    def _restore(
        backend: Backend, slug: str, method: str, path: str, query: dict[str, list[str]]
    ) -> dict[str, Any] | Download:
        """Everything a phone being restored can do: read. Nothing here writes."""
        if method != "GET":
            raise VaultError(403, "read-only access: this phone is being restored")
        vault = backend.vault(slug)
        if path == "/v1/hello":
            return {"version": __version__}
        if path == "/v1/images":
            return {"images": vault.describe()}
        if match := re.fullmatch(r"/v1/images/(\d{8}-\d{6})", path):
            return vault.read_manifest(match[1])
        if match := re.fullmatch(r"/v1/objects/([0-9a-f]{64})", path):
            offset = int(query.get("offset", ["0"])[0])
            return Download(vault.open(match[1]), offset)
        raise VaultError(404, "not found")

    @staticmethod
    def _commit(backend: Backend, slug: str, vault: Vault, body: dict[str, Any]) -> dict[str, Any]:
        files, sections = body.get("files"), body.get("sections")
        if not isinstance(files, list) or not isinstance(sections, list):
            raise VaultError(400, "files and sections expected")
        keep = {str(p) for p in body.get("keep") or []}
        partial = bool(body.get("partial"))
        device = backend.registry.read()["devices"].get(slug, {})
        result = vault.commit(files, {str(s) for s in sections}, partial, device.get("name", slug), keep)
        LOG.info("%s: image %s, %s files, %s new%s", slug, result["image"], result["files"],
                 result["new_files"], " (partial)" if partial else "")
        current = {str(s) for s in sections}
        status = {"name": device.get("name", slug), "vault": str(vault.path),
                  # What was received at least once: tells when a permission is lost
                  "known_sections": sorted(current | set(backend.status(slug).get("known_sections") or [])),
                  "model": device.get("model"),
                  "files": result["files"], "size_bytes": result["size"], "last_image": result["image"],
                  "sections": sorted(current)}
        if not partial:
            status["last_success"] = int(time.time())
            status["error"] = None
            cfg = backend.cfg
            try:
                # No image disappears while it may be being restored
                if not backend.registry.restoring(slug):
                    vault.expire(cfg.keep_last, cfg.keep_daily, cfg.keep_monthly)
            except OSError:
                # The backup itself is safe: do not report a failure to the phone
                LOG.exception("%s: expiration failed", slug)
        backend.report(slug, **status)
        return result


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, cfg: Config) -> None:
        self.backend = Backend(cfg)
        self.backend.registry.ensure_certificate()
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.tls.load_cert_chain(self.backend.registry.cert, self.backend.registry.key)
        super().__init__((cfg.listen, cfg.port), Handler)

    def handle_error(self, request: Any, client_address: Any) -> None:
        LOG.debug("connection error from %s", client_address, exc_info=True)


def serve(cfg: Config) -> None:
    Path(cfg.data_dir).mkdir(parents=True, exist_ok=True)
    server = Server(cfg)
    LOG.info("listening on %s:%s, data in %s", cfg.listen, cfg.port, cfg.data_dir)
    server.serve_forever()
