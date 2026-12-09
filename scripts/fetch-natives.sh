#!/usr/bin/env bash
# Puts the helper programs the core starts into app/src/main/jniLibs/<abi>/:
#   libtor.so      Tor from Guardian Project's tor-android (Maven Central), BSD-3-Clause
#   libxray.so     Xray-core official release binary, MPL-2.0
#   scripts/fetch-natives.sh [tor|xray ...] -- [abi ...]
# Psiphon is not a separate program any more: since 3.9.2 psiphon-tunnel-core
# is a Go library inside libfastcore.so (core/internal/psiphon), with no local
# proxy port. Downloads are checked against the SHA-256 sums below.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
out="$here/app/src/main/jniLibs"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

TOR_VERSION=0.4.9.18.1
TOR_SHA256=85083f2e4dcffdda46849b10cda81cbfaf7e484fb0fad3c23b91ee5f7c9ab061
XRAY_VERSION=v26.11.9
declare -A XRAY_ZIP=([arm64-v8a]=Xray-android-arm64-v8a [x86_64]=Xray-android-amd64 [armeabi-v7a]=Xray-linux-arm32-v7a)
declare -A XRAY_SHA256=(
  [arm64-v8a]=edcefc25b9b3195b11e18624c8269a969d6aabc39c6298a9a5ab29de15d46f3b
  [x86_64]=48c266cdb9660dade968814e2f91d84e6aff534b7c3762ca3e385fb8aa475bd8
  [armeabi-v7a]=19c51e08a6562705fb1cb032a84fd87df21d7e27b194f035be7e754dbe3a97b3
)

what=() abis=()
seen_sep=0
for a in "$@"; do
  if [ "$a" = "--" ]; then seen_sep=1; continue; fi
  if [ $seen_sep = 1 ]; then abis+=("$a"); else what+=("$a"); fi
done
[ ${#what[@]} -eq 0 ] && what=(tor xray)
[ ${#abis[@]} -eq 0 ] && abis=(armeabi-v7a arm64-v8a x86_64)

check() { echo "$2  $1" | sha256sum -c --quiet - || { echo "checksum mismatch for $1" >&2; exit 1; }; }

fetch_tor() {
  local aar="$work/tor-android-$TOR_VERSION.aar"
  curl -fsSL -o "$aar" "https://repo1.maven.org/maven2/info/guardianproject/tor-android/$TOR_VERSION/tor-android-$TOR_VERSION.aar"
  check "$aar" "$TOR_SHA256"
  for abi in "${abis[@]}"; do
    mkdir -p "$out/$abi"
    unzip -p "$aar" "jni/$abi/libtor.so" > "$out/$abi/libtor.so"
    ls -la "$out/$abi/libtor.so"
  done
}

fetch_xray() {
  for abi in "${abis[@]}"; do
    local name="${XRAY_ZIP[$abi]}" zip="$work/${XRAY_ZIP[$abi]}.zip"
    curl -fsSL -o "$zip" "https://github.com/XTLS/Xray-core/releases/download/$XRAY_VERSION/$name.zip"
    check "$zip" "${XRAY_SHA256[$abi]}"
    mkdir -p "$out/$abi"
    unzip -p "$zip" xray > "$out/$abi/libxray.so"
    chmod 755 "$out/$abi/libxray.so"
    ls -la "$out/$abi/libxray.so"
  done
}

for w in "${what[@]}"; do
  case "$w" in
    tor) fetch_tor ;;
    xray) fetch_xray ;;
    psiphon) echo "psiphon: built into the core (core/internal/psiphon); nothing to fetch" ;;
    *) echo "unknown: $w" >&2; exit 1 ;;
  esac
done
