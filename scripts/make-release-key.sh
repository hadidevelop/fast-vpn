#!/usr/bin/env bash
# Makes Hadi VPN's release signing key ONCE. Keep the .jks file and its password safe forever:
# every future update must be signed with the same key, or Android refuses to install it over
# the old app (and Play Protect sees a "new", unknown developer each time).
#
#   scripts/make-release-key.sh [output.jks]
#
# Needs keytool (comes with any JDK). Prints the values to put into the repository secrets
# KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS (and KEY_PASSWORD = the same password).
set -euo pipefail
out="${1:-hadi-release.jks}"
[ -e "$out" ] && { echo "$out already exists; refusing to overwrite a signing key" >&2; exit 1; }
alias=hadi
read -r -s -p "New keystore password (at least 8 characters): " pw; echo
[ ${#pw} -ge 8 ] || { echo "too short" >&2; exit 1; }
keytool -genkeypair -v -storetype PKCS12 -keystore "$out" -alias "$alias" \
  -keyalg RSA -keysize 4096 -validity 10950 -storepass "$pw" -keypass "$pw" \
  -dname "CN=HaDi VPN, O=HaDi VPN, C=IR"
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
