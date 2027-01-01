import hashlib
import io
import os

import pytest
from phone_backup.vault import Entry, Vault, VaultError, clean_path, merge, select_expired

ALL = {"Photos", "Contacts", "Messages"}


@pytest.fixture
def vault(tmp_path):
    return Vault(tmp_path, "galaxy")


def put(vault, content: bytes) -> str:
    sha = hashlib.sha256(content).hexdigest()
    if vault.missing([sha]):
        vault.receive(sha, 0, len(content), len(content), io.BytesIO(content))
    return sha


def row(vault, path, content: bytes, archive=False, mtime=1_700_000_000):
    return [path, put(vault, content), len(content), mtime, archive]


def read(vault, image, path):
    return (vault.path / image / "tree" / path).read_bytes()


def test_unchanged_files_are_shared_and_dates_kept(vault):
    files = [row(vault, "Photos/a.jpg", b"photo", True)]
    one = vault.commit(files, ALL, False, "Galaxy")["image"]
    two = vault.commit(files, ALL, False, "Galaxy")
    a, b = (vault.path / i / "tree/Photos/a.jpg" for i in (one, two["image"]))
    assert a.stat().st_ino == b.stat().st_ino
    assert a.stat().st_mtime == 1_700_000_000
    assert two["new_files"] == 0 and one < two["image"]


def test_changed_file_keeps_its_history(vault):
    one = vault.commit([row(vault, "Contacts/c.vcf", b"v1")], ALL, False, "g")["image"]
    two = vault.commit([row(vault, "Contacts/c.vcf", b"v2")], ALL, False, "g")["image"]
    assert read(vault, one, "Contacts/c.vcf") == b"v1"
    assert read(vault, two, "Contacts/c.vcf") == b"v2"


def test_deleted_photo_is_kept_but_not_a_deleted_document(vault):
    vault.commit([row(vault, "Photos/a.jpg", b"a", True), row(vault, "Documents/d", b"d")],
                 {"Photos", "Documents"}, False, "g")
    image = vault.commit([row(vault, "Photos/b.jpg", b"b", True)], {"Photos", "Documents"}, False, "g")["image"]
    assert [e.path for e in vault.manifest(image)] == ["Photos/a.jpg", "Photos/b.jpg"]


def e(path, content, archive=False):
    return Entry(path, hashlib.sha256(content.encode()).hexdigest(), 1, 1, archive)


def test_merge_rules():
    old = [e("Photos/a.jpg", "a", True), e("Messages/sms.xml", "s")]
    # section not readable any more: kept
    assert {x.path for x in merge([], old, {"Photos"}, False)} == {"Photos/a.jpg", "Messages/sms.xml"}
    # moved photo: not duplicated
    assert [x.path for x in merge([e("Photos/x/a.jpg", "a", True)], old, ALL, False)] == ["Photos/x/a.jpg"]
    # replaced photo: both contents kept
    paths = [x.path for x in merge([e("Photos/a.jpg", "new", True)], old, ALL, False)]
    assert len(paths) == 2 and paths[1].startswith("Photos/a~")
    # partial backup: nothing disappears
    assert len(merge([], old, ALL, True)) == 2
    # unreadable file: kept
    assert len(merge([], old, ALL, False, ["Messages/sms.xml"])) == 2
    # a file replaced by a directory of the same name
    assert [x.path for x in merge([e("Photos/a.jpg/z", "z")], old, ALL, False)] == ["Photos/a.jpg/z"]


def test_partial_image_is_replaced(vault):
    files = [row(vault, "Contacts/c.vcf", b"v1")]
    vault.commit(files, ALL, True, "g")
    last = vault.commit(files, ALL, False, "g")["image"]
    assert vault.images() == [last]


def test_resume_and_corruption(vault):
    data = b"0123456789"
    sha = hashlib.sha256(data).hexdigest()
    with pytest.raises(VaultError):  # connection lost after 4 bytes
        vault.receive(sha, 0, 10, 10, io.BytesIO(data[:4]))
    assert vault.missing([sha]) == {sha: 4}
    with pytest.raises(VaultError) as err:
        vault.receive(sha, 0, 10, 10, io.BytesIO(data))
    assert err.value.status == 416
    assert vault.receive(sha, 4, 6, 10, io.BytesIO(data[4:]))
    assert vault.missing([sha]) == {}
    bad = hashlib.sha256(b"other").hexdigest()
    with pytest.raises(VaultError) as err:
        vault.receive(bad, 0, 10, 10, io.BytesIO(data))
    assert err.value.status == 422 and vault.missing([bad]) == {bad: 0}


def test_commit_refuses_files_that_were_not_uploaded(vault):
    with pytest.raises(VaultError) as err:
        vault.commit([["Photos/a", "0" * 64, 1, 1, True]], ALL, False, "g")
    assert err.value.status == 409 and vault.images() == []


def test_free_space(tmp_path):
    vault = Vault(tmp_path, "g", min_free=2**60)
    with pytest.raises(VaultError) as err:
        put(vault, b"x")
    assert err.value.status == 507


@pytest.mark.parametrize("path", ["/etc/passwd", "../x/y", "a/../../b", "a//b", "a", "a/\0b", "a/" + "x" * 256, 3])
def test_unsafe_paths(path):
    with pytest.raises(VaultError):
        clean_path(path)


def test_retention():
    names = [f"2026{m:02}{d:02}-{h:02}0000" for m in (10, 11, 12) for d in (1, 2, 3) for h in (8, 20)]
    expired = select_expired(names, last=1, daily=2, monthly=3)
    kept = [n for n in names if n not in expired]
    assert kept == ["20261003-200000", "20261103-200000", "20261202-200000", "20261203-200000"]


def test_expire_frees_unused_contents(vault, monkeypatch):
    for i in range(3):
        vault.commit([row(vault, "Contacts/c.vcf", f"v{i}".encode())], ALL, False, "g")
    pending = put(vault, b"uploaded, not in an image yet")
    assert len(vault.expire(1, 0, 0)) == 2
    assert len(list(vault.objects.glob("??/*"))) == 4  # recent orphans stay
    monkeypatch.setattr("phone_backup.vault.ORPHAN_TTL", -10)
    vault.expire(1, 0, 0)
    assert len(list(vault.objects.glob("??/*"))) == 1
    assert vault.missing([pending])
    assert read(vault, vault.images()[0], "Contacts/c.vcf") == b"v2"


def test_only_metadata_is_world_readable(vault):
    image = vault.path / vault.commit([row(vault, "Messages/sms.xml", b"x")], ALL, False, "g")["image"]
    assert oct(os.stat(image / "tree").st_mode)[-3:] == "700"
    assert oct(os.stat(image / "manifest.json").st_mode)[-3:] == "600"
    assert oct(os.stat(image / "summary").st_mode)[-3:] == "644"
