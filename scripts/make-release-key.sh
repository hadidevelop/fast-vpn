#!/usr/bin/env bash
# Creates the release signing key. Keep the .jks and its password; updates must use the same key.
#   scripts/make-release-key.sh [output.jks]
set -euo pipefail
out="${1:-fastvpn-release.jks}"
[ -e "$out" ] && { echo "$out already exists; refusing to overwrite a signing key" >&2; exit 1; }
alias=fastvpn
read -r -s -p "New keystore password (at least 8 characters): " pw; echo
[ ${#pw} -ge 8 ] || { echo "too short" >&2; exit 1; }
keytool -genkeypair -v -storetype PKCS12 -keystore "$out" -alias "$alias" \
  -keyalg RSA -keysize 4096 -validity 10950 -storepass "$pw" -keypass "$pw" \
  -dname "CN=Fast VPN, O=hadidevelop"
echo
echo "Certificate SHA-256 (public, fine to share):"
keytool -list -v -keystore "$out" -storepass "$pw" -alias "$alias" | grep -E "SHA256:"
base64 -w0 "$out" > "$out.base64.txt" 2>/dev/null || base64 "$out" | tr -d '\n' > "$out.base64.txt"
echo
echo "Repository secrets (Settings > Secrets and variables > Actions > New repository secret):"
echo "  KEYSTORE_BASE64   = the whole content of $out.base64.txt"
echo "  KEYSTORE_PASSWORD = the password you typed"
echo "  KEY_ALIAS         = $alias"
echo "  KEY_PASSWORD      = the password you typed"
echo "Then delete $out.base64.txt, and back up $out + the password somewhere safe (not in Git)."
