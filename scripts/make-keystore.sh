#!/bin/bash
# Create the key that signs the application, once and for all. Keep the file and
# its password: without them, phones cannot be updated without uninstalling.
set -euo pipefail
file=${1:-phone-backup.jks}
[ ! -e "$file" ] || { echo "$file already exists" >&2; exit 1; }
read -rsp "Password (6 characters or more): " KEYSTORE_PASSWORD; echo
export KEYSTORE_PASSWORD
keytool -genkeypair -keystore "$file" -alias phone-backup -keyalg RSA -keysize 4096 \
  -validity 18250 -dname "CN=phone-backup" -storepass:env KEYSTORE_PASSWORD
echo "GitHub, Settings > Secrets and variables > Actions:"
echo "  KEYSTORE_PASSWORD: the password you just chose"
echo "  KEYSTORE_B64: the output of: base64 -w0 $file"
