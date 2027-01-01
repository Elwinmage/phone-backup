#!/bin/bash
# Install or update the receiver on Ubuntu. Usage:
#   sudo server/packaging/install.sh --data /srv/phone-backup --address 192.168.0.4 --ssid "MY-WIFI"
# The options are only needed the first time: an existing configuration is kept.
set -euo pipefail

data=/srv/phone-backup address= ssid=
while [ $# -gt 0 ]; do
  case "$1" in
    --data) data=$2; shift 2 ;;
    --address) address=$2; shift 2 ;;
    --ssid) ssid=$2; shift 2 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[ "$(id -u)" = 0 ] || { echo "run with sudo" >&2; exit 1; }
python3 -c 'import sys; sys.exit(sys.version_info < (3, 11))' || { echo "Python 3.11+ required" >&2; exit 1; }
command -v openssl >/dev/null || { echo "openssl required" >&2; exit 1; }
command -v qrencode >/dev/null || echo "tip: 'apt install qrencode' shows a QR code when pairing"

here=$(cd "$(dirname "$0")/.." && pwd)
conf=/etc/phone-backup/config.toml
id phone-backup >/dev/null 2>&1 || useradd --system --home-dir /nonexistent --shell /usr/sbin/nologin phone-backup

if [ ! -e "$conf" ]; then
  [ -n "$address" ] || { echo "--address is required the first time" >&2; exit 2; }
  install -d -m 755 /etc/phone-backup
  python3 - "$here/packaging/config.example.toml" "$conf" "$data" "$address" "$ssid" <<'PY'
import json, re, sys
source, target, data, address, ssid = sys.argv[1:]
text = open(source, encoding="utf-8").read()
for key, value in (("data_dir", data), ("address", address), ("home_ssid", ssid)):
    # JSON strings are valid TOML basic strings
    line = f"{key} = {json.dumps(value, ensure_ascii=False)}"
    text = re.sub(rf"(?m)^{key} = .*$", lambda _: line, text)
open(target, "w", encoding="utf-8").write(text)
PY
  chmod 644 "$conf"
fi
data=$(python3 -c 'import sys, tomllib; print(tomllib.load(open(sys.argv[1], "rb"))["data_dir"])' "$conf")

install -d -m 755 -o phone-backup -g phone-backup "$data" /var/lib/phone-backup
rm -rf /opt/phone-backup/phone_backup
install -d -m 755 /opt/phone-backup/phone_backup
install -m 644 "$here"/phone_backup/*.py /opt/phone-backup/phone_backup/
sed "s|@DATA_DIR@|$data|g" "$here/packaging/phone-backup.service" > /etc/systemd/system/phone-backup.service
cat > /usr/local/bin/phone-backup <<'SH'
#!/bin/bash
# Always run as the service user, so that the state files keep the right owner
exec sudo -u phone-backup env PYTHONPATH=/opt/phone-backup PYTHONDONTWRITEBYTECODE=1 python3 -m phone_backup "$@"
SH
chmod 755 /usr/local/bin/phone-backup
systemctl daemon-reload
systemctl enable phone-backup
systemctl restart phone-backup
echo "Installed. Pair a phone with: phone-backup pair \"Galaxy Elwin\""
