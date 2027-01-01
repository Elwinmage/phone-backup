"""Configuration: TOML file, then environment variables (Docker)."""

from __future__ import annotations

import os
import tomllib
from collections.abc import Mapping
from dataclasses import dataclass, fields
from pathlib import Path

DEFAULT_PATH = Path("/etc/phone-backup/config.toml")
# e.g. PHONE_BACKUP_HOME_SSID; an empty variable counts as absent
ENV_PREFIX = "PHONE_BACKUP_"


@dataclass
class Config:
    data_dir: Path = Path("/srv/phone-backup")
    state_dir: Path = Path("/var/lib/phone-backup")
    listen: str = "0.0.0.0"  # noqa: S104 - LAN service, authenticated
    port: int = 8787
    # Address the phones connect to, printed when pairing
    address: str = ""
    # Name of the home Wi-Fi, handed to the phones when pairing
    home_ssid: str = ""
    # Images kept: the last N, plus the last one of each recent day and month
    keep_last: int = 10
    keep_daily: int = 30
    keep_monthly: int = 12
    # Uploads are refused below this free space
    min_free_gb: float = 20.0


def load(path: Path, environ: Mapping[str, str] = os.environ) -> Config:
    data = tomllib.loads(path.read_text(encoding="utf-8")) if path.exists() else {}
    known = {f.name for f in fields(Config)}
    if unknown := set(data) - known:
        raise ValueError(f"{path}: unknown option(s): {', '.join(sorted(unknown))}")
    for key in ("data_dir", "state_dir"):
        if key in data:
            data[key] = Path(data[key])
    for f in fields(Config):
        name = ENV_PREFIX + f.name.upper()
        if value := environ.get(name):
            try:
                data[f.name] = type(f.default)(value)
            except ValueError as err:
                raise ValueError(f"{name}: invalid value {value!r}") from err
    cfg = Config(**data)
    if cfg.keep_last < 1:
        raise ValueError("keep_last must be at least 1")
    return cfg
