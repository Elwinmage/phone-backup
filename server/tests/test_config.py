from pathlib import Path

import pytest
from phone_backup.config import Config, load


def test_environment_overrides_the_file(tmp_path):
    file = tmp_path / "config.toml"
    file.write_text('port = 1\nkeep_last = 3\nhome_ssid = "A"\n')
    cfg = load(file, {"PHONE_BACKUP_PORT": "9000", "PHONE_BACKUP_DATA_DIR": "/x", "PHONE_BACKUP_MIN_FREE_GB": "0.5",
                      "PHONE_BACKUP_HOME_SSID": ""})
    assert (cfg.port, cfg.keep_last, cfg.home_ssid) == (9000, 3, "A")
    assert cfg.data_dir == Path("/x") and cfg.min_free_gb == 0.5


def test_defaults_and_errors(tmp_path):
    assert load(tmp_path / "none", {}) == Config()
    with pytest.raises(ValueError, match="PHONE_BACKUP_PORT"):
        load(tmp_path / "none", {"PHONE_BACKUP_PORT": "x"})
    with pytest.raises(ValueError, match="keep_last"):
        load(tmp_path / "none", {"PHONE_BACKUP_KEEP_LAST": "0"})
