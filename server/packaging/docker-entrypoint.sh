#!/bin/sh
# Runs any phone-backup command as PUID:PGID, including through "docker exec":
# the state files must never end up owned by root.
set -eu
umask 022
uid=${PUID:-1000}
gid=${PGID:-1000}

if [ "$(id -u)" = 0 ]; then
  if [ "${1:-}" = serve ]; then
    for dir in "$PHONE_BACKUP_DATA_DIR" "$PHONE_BACKUP_STATE_DIR"; do
      setpriv --reuid="$uid" --regid="$gid" --clear-groups test -w "$dir" && continue
      # Docker creates missing directories as root. Take over an empty one only:
      # never change the owner of existing files.
      if ! files=$(ls -A "$dir") || [ -n "$files" ]; then
        echo "$dir cannot be used: not empty, and not writable by $uid:$gid. If it belongs to phone-backup, run on the host:" >&2
        echo "  sudo chown -R $uid:$gid $dir" >&2
        exit 1
      fi
      chown "$uid:$gid" "$dir"
    done
  fi
  exec setpriv --reuid="$uid" --regid="$gid" --clear-groups python3 -m phone_backup "$@"
fi
exec python3 -m phone_backup "$@"
