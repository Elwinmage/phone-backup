"""Command line: serve, pair, restore, list, revoke, health."""

from __future__ import annotations

import argparse
import json
import logging
import shutil
import socket
import ssl
import subprocess
import sys
from datetime import datetime
from pathlib import Path
from urllib.parse import urlencode

from phone_backup import __version__
from phone_backup.config import DEFAULT_PATH, Config, load
from phone_backup.registry import CODE_TTL, RESTORE_TTL, Registry, slugify
from phone_backup.vault import Vault


def _pair(cfg: Config, name: str, replace: bool = False, restore: bool = False) -> int:
    registry = Registry(cfg.state_dir)
    try:
        code = registry.new_code(name, replace, restore)
    except ValueError as err:
        print(err, file=sys.stderr)
        return 1
    grouped = "-".join(code[i : i + 4] for i in range(0, len(code), 4))
    print(f"\n  Server: {cfg.address or '<address of this server>'}:{cfg.port}")
    print(f"  Code:   {grouped}   (valid {CODE_TTL // 60} minutes, single use)\n")
    if cfg.address and shutil.which("qrencode"):
        link = "phonebackup://pair?" + urlencode({"host": cfg.address, "port": cfg.port, "code": code})
        subprocess.run(["qrencode", "-t", "ANSIUTF8", link], check=False)  # noqa: S603, S607
    return 0


def _restore(cfg: Config, name: str) -> int:
    slug = slugify(name)
    if not Vault.exists(cfg.data_dir, slug):
        print(f"no backup for '{slug}'", file=sys.stderr)
        return 1
    print(f"\n  Restoration of '{slug}' on another phone: read-only access for {RESTORE_TTL // 86400} days")
    return _pair(cfg, slug, restore=True)


def _list(cfg: Config) -> int:
    devices = Registry(cfg.state_dir).read()["devices"]
    for slug, device in sorted(devices.items()):
        try:
            text = (cfg.state_dir / "status" / f"{slug}.json").read_text(encoding="utf-8")
            status = json.loads(text)
        except (OSError, ValueError):
            status = {}
        last = status.get("last_success")
        when = f"{datetime.fromtimestamp(last):%Y-%m-%d %H:%M}" if last else "never"
        size = (status.get("size_bytes") or 0) / 1e9
        print(f"{slug:24} {device['name']:24} last backup: {when:17} "
              f"{status.get('files', 0):>7} files {size:8.1f} GB")
    return 0


def _health(cfg: Config) -> int:
    """Used by Docker: the service answers with its own certificate."""
    host = "127.0.0.1" if cfg.listen == "0.0.0.0" else cfg.listen  # noqa: S104
    context = ssl.create_default_context(cafile=str(Registry(cfg.state_dir).cert))
    context.check_hostname = False
    try:
        with socket.create_connection((host, cfg.port), 5) as raw, context.wrap_socket(raw):
            return 0
    except OSError as err:
        print(err, file=sys.stderr)
        return 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="phone-backup")
    parser.add_argument("--version", action="version", version=__version__)
    parser.add_argument("-c", "--config", type=Path, default=DEFAULT_PATH)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("serve", help="run the receiver")
    pair = sub.add_parser("pair", help="create a pairing code for a phone")
    pair.add_argument("name", help='e.g. "Galaxy Elwin"')
    pair.add_argument("--replace", action="store_true", help="re-pair a known phone, keeping its history")
    restore = sub.add_parser("restore", help="create a code to restore the backups of a phone on another one")
    restore.add_argument("name", help="name or identifier of the phone that was backed up")
    sub.add_parser("list", help="list the phones and their last backup")
    sub.add_parser("health", help="check that the receiver answers")
    revoke = sub.add_parser("revoke", help="refuse a phone from now on (its backups are kept)")
    revoke.add_argument("device")
    args = parser.parse_args(argv)
    cfg = load(args.config)
    if args.command == "serve":
        from phone_backup.service import serve

        logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
        serve(cfg)
        return 0
    if args.command == "health":
        return _health(cfg)
    if args.command == "pair":
        return _pair(cfg, args.name, args.replace)
    if args.command == "restore":
        return _restore(cfg, args.name)
    if args.command == "list":
        return _list(cfg)
    if not Registry(cfg.state_dir).revoke(args.device):
        print("unknown phone", file=sys.stderr)
        return 1
    # host-agent stops watching it
    (cfg.state_dir / "status" / f"{args.device}.json").unlink(missing_ok=True)
    return 0
