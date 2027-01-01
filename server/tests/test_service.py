import hashlib
import http.client
import json
import ssl
import threading

import pytest
from phone_backup.cli import main
from phone_backup.config import Config
from phone_backup.registry import proof
from phone_backup.service import Server


@pytest.fixture
def server(tmp_path):
    cfg = Config(data_dir=tmp_path / "data", state_dir=tmp_path / "state", listen="127.0.0.1", port=0,
                 min_free_gb=0, home_ssid="HOME")
    srv = Server(cfg)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    yield srv
    srv.shutdown()
    srv.server_close()


def call(server, method, path, body=None, token=None, raw=False):
    context = ssl._create_unverified_context()  # noqa: S323 - pinning is tested with the app engine
    conn = http.client.HTTPSConnection("127.0.0.1", server.server_port, context=context, timeout=5)
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    data = body if isinstance(body, bytes | None) else json.dumps(body)
    conn.request(method, path, data, headers)
    response = conn.getresponse()
    data = response.read()
    result = data if raw else json.loads(data)
    conn.close()
    return response.status, result


def pair(server, name="Galaxy Elwin"):
    registry = server.backend.registry
    code = registry.new_code(name)
    _, result = call(server, "POST", "/v1/pair",
                     {"proof": proof(code, "client", registry.fingerprint()), "model": "SM"})
    return code, result


def test_pairing(server):
    code, result = pair(server)
    fingerprint = server.backend.registry.fingerprint()
    assert result["device"] == "galaxy-elwin" and result["home_ssid"] == "HOME"
    assert result["proof"] == proof(code, "server", fingerprint, result["token"])
    # single use
    status, _ = call(server, "POST", "/v1/pair", {"proof": proof(code, "client", fingerprint), "model": ""})
    assert status == 403
    with pytest.raises(ValueError, match="already paired"):
        server.backend.registry.new_code("Galaxy Elwin")


def test_wrong_certificate_or_too_many_attempts(server):
    registry = server.backend.registry
    code = registry.new_code("g")
    for _ in range(10):
        body = {"proof": proof(code, "client", "f" * 64), "model": ""}
        assert call(server, "POST", "/v1/pair", body)[0] == 403
    good = {"proof": proof(code, "client", registry.fingerprint()), "model": ""}
    assert call(server, "POST", "/v1/pair", good)[0] == 403


def test_authentication_and_revocation(server):
    token = pair(server)[1]["token"]
    assert call(server, "GET", "/v1/hello")[0] == 403
    assert call(server, "GET", "/v1/hello", token="wrong")[0] == 403
    assert call(server, "GET", "/v1/hello", token=token)[0] == 200
    server.backend.registry.revoke("galaxy-elwin")
    assert call(server, "GET", "/v1/hello", token=token)[0] == 403


def test_backup(server, tmp_path):
    token = pair(server)[1]["token"]
    other = pair(server, "Galaxy B")[1]["token"]
    content = b"BEGIN:VCARD"
    sha = hashlib.sha256(content).hexdigest()
    assert call(server, "POST", "/v1/missing", {"hashes": [sha]}, token)[1] == {"missing": {sha: 0}}
    url = f"/v1/objects/{sha}?offset=0&total={len(content)}"
    assert call(server, "PUT", url, content, token)[1] == {"done": True}
    # phones are isolated from each other
    assert call(server, "POST", "/v1/missing", {"hashes": [sha]}, other)[1] == {"missing": {sha: 0}}
    body = {"files": [["Contacts/c.vcf", sha, len(content), 1, False]], "sections": ["Contacts"]}
    status, result = call(server, "POST", "/v1/commit", body, token)
    assert status == 200 and result["files"] == 1
    call(server, "POST", "/v1/report", {"battery": 80, "pending_files": 0, "ignored": 1}, token)
    data = json.loads((tmp_path / "state/status/galaxy-elwin.json").read_text())
    assert data["last_success"] and data["battery"] == 80 and "ignored" not in data


def test_bad_requests(server):
    token = pair(server)[1]["token"]
    assert call(server, "POST", "/v1/commit", b"{", token)[0] == 400
    assert call(server, "POST", "/v1/commit", {}, token)[0] == 400
    assert call(server, "GET", "/v1/nothing", token=token)[0] == 404
    assert call(server, "PUT", f"/v1/objects/{'0' * 64}", b"x", token)[0] == 400


def test_status_for_host_agent(server, tmp_path):
    token = pair(server)[1]["token"]
    path = tmp_path / "state/status/galaxy-elwin.json"
    data = json.loads(path.read_text())
    assert data["name"] == "Galaxy Elwin" and data["paired"] and "last_success" not in data
    assert data["vault"] == str(tmp_path / "data/galaxy-elwin")
    content = b"x"
    sha = hashlib.sha256(content).hexdigest()
    call(server, "PUT", f"/v1/objects/{sha}?offset=0&total=1", content, token)
    files = [["Contacts/c.vcf", sha, 1, 1, False]]
    call(server, "POST", "/v1/commit", {"files": files, "sections": ["Contacts", "Messages"]}, token)
    call(server, "POST", "/v1/commit", {"files": files, "sections": ["Contacts"]}, token)
    data = json.loads(path.read_text())
    assert data["sections"] == ["Contacts"] and data["known_sections"] == ["Contacts", "Messages"]


def test_revoke_command(server, tmp_path):
    pair(server)
    config = tmp_path / "config.toml"
    config.write_text(f'state_dir = "{tmp_path}/state"\n')
    assert main(["-c", str(config), "revoke", "galaxy-elwin"]) == 0
    assert not (tmp_path / "state/status/galaxy-elwin.json").exists()
    assert main(["-c", str(config), "revoke", "galaxy-elwin"]) == 1


def test_health(server, tmp_path):
    config = tmp_path / "config.toml"
    config.write_text(f'state_dir = "{tmp_path}/state"\nport = {server.server_port}\n')
    assert main(["-c", str(config), "health"]) == 0
    config.write_text(f'state_dir = "{tmp_path}/state"\nport = 1\n')
    assert main(["-c", str(config), "health"]) == 1


def snapshot(path):
    """Everything stored for a phone: names, contents, dates, rights, links."""
    result = {}
    for file in sorted(path.rglob("*")):
        info = file.stat()
        content = file.read_bytes() if file.is_file() else None
        result[str(file)] = (content, info.st_mtime_ns, info.st_ctime_ns, info.st_mode, info.st_nlink, info.st_ino)
    return result


def test_restoration_is_read_only(server, tmp_path, capsys):
    token = pair(server)[1]["token"]
    content = b"0123456789"
    sha = hashlib.sha256(content).hexdigest()
    call(server, "PUT", f"/v1/objects/{sha}?offset=0&total=10", content, token)
    commit = {"files": [["Photos/DCIM/a.jpg", sha, 10, 5, True]], "sections": ["Photos"]}
    image = call(server, "POST", "/v1/commit", commit, token)[1]["image"]
    # a phone that only backs up cannot read the history
    assert call(server, "GET", "/v1/images", token=token)[0] == 404
    before = snapshot(tmp_path / "data"), snapshot(tmp_path / "state/status")

    config = tmp_path / "config.toml"
    config.write_text(f'state_dir = "{tmp_path}/state"\ndata_dir = "{tmp_path}/data"\n')
    assert main(["-c", str(config), "restore", "unknown"]) == 1
    assert main(["-c", str(config), "restore", "Galaxy Elwin"]) == 0
    code = capsys.readouterr().out.split("Code:")[1].split()[0].replace("-", "")
    body = {"proof": proof(code, "client", server.backend.registry.fingerprint()), "model": "New"}
    result = call(server, "POST", "/v1/pair", body)[1]
    restore = result["token"]
    assert result["mode"] == "restore"

    images = call(server, "GET", "/v1/images", token=restore)[1]["images"]
    assert images == [{"image": image, "partial": False, "files": 1, "size": 10}]
    assert call(server, "GET", f"/v1/images/{image}", token=restore)[1]["files"] == [["Photos/DCIM/a.jpg", sha, 10, 5]]
    assert call(server, "GET", f"/v1/objects/{sha}", token=restore, raw=True) == (200, content)
    assert call(server, "GET", f"/v1/objects/{sha}?offset=4", token=restore, raw=True) == (200, content[4:])
    assert call(server, "GET", f"/v1/objects/{sha}?offset=11", token=restore)[0] == 416
    assert call(server, "GET", f"/v1/objects/{'0' * 64}", token=restore)[0] == 404
    assert call(server, "GET", "/v1/images/20000101-000000", token=restore)[0] == 404

    # every request that writes is refused
    assert call(server, "PUT", f"/v1/objects/{'1' * 64}?offset=0&total=1", b"x", restore)[0] == 403
    for path in ("/v1/commit", "/v1/report", "/v1/missing"):
        assert call(server, "POST", path, commit, restore)[0] == 403
    assert (snapshot(tmp_path / "data"), snapshot(tmp_path / "state/status")) == before
    # the former phone still works, and a new pairing ends the restoration
    assert call(server, "GET", "/v1/hello", token=token)[0] == 200
    registry = server.backend.registry
    code = registry.new_code("Galaxy Elwin", replace=True)
    call(server, "POST", "/v1/pair", {"proof": proof(code, "client", registry.fingerprint()), "model": "New"})
    assert call(server, "GET", "/v1/images", token=restore)[0] == 403


def test_no_image_expires_during_a_restoration(server, monkeypatch):
    server.backend.cfg.keep_last = 1
    server.backend.cfg.keep_daily = server.backend.cfg.keep_monthly = 0
    token = pair(server)[1]["token"]
    registry = server.backend.registry
    sha = hashlib.sha256(b"x").hexdigest()
    call(server, "PUT", f"/v1/objects/{sha}?offset=0&total=1", b"x", token)
    commit = {"files": [["Contacts/c", sha, 1, 5, False]], "sections": ["Contacts"]}
    code = registry.new_code("Galaxy Elwin", restore=True)
    restore = registry.pair(proof(code, "client", registry.fingerprint()), "")["token"]
    for _ in range(3):
        call(server, "POST", "/v1/commit", commit, token)
    vault = server.backend.vault("galaxy-elwin")
    assert len(vault.images()) == 3
    monkeypatch.setattr("phone_backup.registry.time.time", lambda: 2**33)
    assert registry.authenticate_restore(restore) is None and not registry.restoring("galaxy-elwin")
