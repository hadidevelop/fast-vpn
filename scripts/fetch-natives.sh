#!/usr/bin/env bash
# Puts the helper programs the core starts into app/src/main/jniLibs/<abi>/:
#   libtor.so      Tor from Guardian Project's tor-android (Maven Central), BSD-3-Clause
#   libxray.so     Xray-core official release binary, MPL-2.0
#   libpsiphon.so  psiphon-tunnel-core ConsoleClient built from source, GPL-3.0
#   scripts/fetch-natives.sh [tor|xray|psiphon ...] -- [abi ...]
# Psiphon needs ANDROID_NDK_HOME (cgo, GOOS=android); downloads are checked
# against the SHA-256 sums below.
# FASTVPN_NATIVES_CACHE: folder kept between runs (downloads and Psiphon builds);
# a cached file is used only when its checksum still matches.
# GITHUB_TOKEN: sent to GitHub hosts when set (higher rate limit).
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
out="$here/app/src/main/jniLibs"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cache="${FASTVPN_NATIVES_CACHE:-$work/cache}"
mkdir -p "$cache"

TOR_VERSION=0.4.9.18.1
TOR_SHA256=85083f2e4dcffdda46849b10cda81cbfaf7e484fb0fad3c23b91ee5f7c9ab061
XRAY_VERSION=v26.11.9
declare -A XRAY_ZIP=([arm64-v8a]=Xray-android-arm64-v8a [x86_64]=Xray-android-amd64 [armeabi-v7a]=Xray-linux-arm32-v7a)
declare -A XRAY_SHA256=(
  [arm64-v8a]=edcefc25b9b3195b11e18624c8269a969d6aabc39c6298a9a5ab29de15d46f3b
  [x86_64]=48c266cdb9660dade968814e2f91d84e6aff534b7c3762ca3e385fb8aa475bd8
  [armeabi-v7a]=19c51e08a6562705fb1cb032a84fd87df21d7e27b194f035be7e754dbe3a97b3
)
PSIPHON_VERSION=v2.0.44
# SHA-256 of GitHub's source tarball of that tag (codeload); a changed
# archive stops the build instead of compiling unchecked code into the APK.
PSIPHON_SHA256=304a7ed096484d7f2c00df3d424e077604ccc65c6f991c5f22f56b44b03c94cd
PSIPHON_GO=go1.26.10

what=() abis=()
seen_sep=0
for a in "$@"; do
  if [ "$a" = "--" ]; then seen_sep=1; continue; fi
  if [ $seen_sep = 1 ]; then abis+=("$a"); else what+=("$a"); fi
done
[ ${#what[@]} -eq 0 ] && what=(tor xray psiphon)
[ ${#abis[@]} -eq 0 ] && abis=(armeabi-v7a arm64-v8a x86_64)

check() { echo "$2  $1" | sha256sum -c --quiet - || { echo "checksum mismatch for $1" >&2; exit 1; }; }

# download <file> <sha256> <url> [mirror ...]: reuses a cached copy with the
# right sum, otherwise tries each address in turn, retrying with backoff
# (Maven Central and GitHub answer 429 to busy runners). Every copy is
# checked against the sum, so a mirror cannot change what is built.
download() {
  local dst="$1" sum="$2" try url auth
  shift 2
  if [ -f "$dst" ] && echo "$sum  $dst" | sha256sum -c --quiet - 2>/dev/null; then
    echo "cached: $(basename "$dst")"
    return 0
  fi
  rm -f "$dst"
  for try in 1 2 3 4; do
    for url in "$@"; do
      auth=()
      case "$url" in
        https://github.com/*|https://codeload.github.com/*|https://api.github.com/*)
          # A rejected token should not block a public download.
          [ -n "${GITHUB_TOKEN:-}" ] && [ "$try" -le 2 ] && auth=(-H "Authorization: Bearer $GITHUB_TOKEN") ;;
      esac
      if curl -fsSL --connect-timeout 30 --max-time 600 --retry 3 --retry-all-errors --retry-delay $((try * 10)) \
          "${auth[@]}" -o "$dst.part" "$url"; then
        if echo "$sum  $dst.part" | sha256sum -c --quiet - 2>/dev/null; then
          mv "$dst.part" "$dst"
          return 0
        fi
        echo "checksum mismatch for $url" >&2
      fi
      rm -f "$dst.part"
      echo "download failed ($try): $url" >&2
    done
    echo "waiting $((try * 30)) s" >&2
    sleep $((try * 30))
  done
  echo "could not download $(basename "$dst")" >&2
  exit 1
}

# Maven Central and its mirrors (Google's copy, the Apache host name).
MAVEN=(https://repo1.maven.org/maven2 https://maven-central.storage-download.googleapis.com/maven2 https://repo.maven.apache.org/maven2)

fetch_tor() {
  local aar="$cache/tor-android-$TOR_VERSION.aar"
  local path="info/guardianproject/tor-android/$TOR_VERSION/tor-android-$TOR_VERSION.aar"
  download "$aar" "$TOR_SHA256" "${MAVEN[@]/%//$path}"
  for abi in "${abis[@]}"; do
    mkdir -p "$out/$abi"
    unzip -p "$aar" "jni/$abi/libtor.so" > "$out/$abi/libtor.so"
    ls -la "$out/$abi/libtor.so"
  done
}

fetch_xray() {
  for abi in "${abis[@]}"; do
    local name="${XRAY_ZIP[$abi]}" zip="$cache/xray-$XRAY_VERSION-${XRAY_ZIP[$abi]}.zip"
    download "$zip" "${XRAY_SHA256[$abi]}" "https://github.com/XTLS/Xray-core/releases/download/$XRAY_VERSION/$name.zip"
    mkdir -p "$out/$abi"
    unzip -p "$zip" xray > "$out/$abi/libxray.so"
    chmod 755 "$out/$abi/libxray.so"
    ls -la "$out/$abi/libxray.so"
  done
}

build_psiphon() {
  local src="$work/psiphon"
  mkdir -p "$src"
  local tgz="$cache/psiphon-$PSIPHON_VERSION.tar.gz"
  download "$tgz" "$PSIPHON_SHA256" "https://codeload.github.com/Psiphon-Labs/psiphon-tunnel-core/tar.gz/refs/tags/$PSIPHON_VERSION"
  tar xzf "$tgz" -C "$src" --strip-components=1
  local ndk="${ANDROID_NDK_HOME:-}" tc mod=-mod=mod
  [ -d "$src/vendor" ] && mod=-mod=vendor
  [ -n "$ndk" ] && tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
  for abi in "${abis[@]}"; do
    local goarch triple goarm=
    case "$abi" in
      arm64-v8a)   goarch=arm64; triple=aarch64-linux-android ;;
      armeabi-v7a) goarch=arm;   triple=armv7a-linux-androideabi; goarm=7 ;;
      x86_64)      goarch=amd64; triple=x86_64-linux-android ;;
    esac
    mkdir -p "$out/$abi"
    local built="$cache/libpsiphon-$PSIPHON_VERSION-$PSIPHON_GO-${ndk##*/}-$abi.so"
    if [ -s "$built" ]; then
      cp "$built" "$out/$abi/libpsiphon.so"
      echo "psiphon $abi: cached build"
      ls -la "$out/$abi/libpsiphon.so"
      continue
    fi
    (
      cd "$src"
      export GOTOOLCHAIN="$PSIPHON_GO" GOFLAGS="$mod"
      if [ -n "$ndk" ] && CGO_ENABLED=1 GOOS=android GOARCH="$goarch" GOARM="$goarm" CC="$tc/bin/${triple}24-clang" \
          CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
          go build -trimpath -buildvcs=false -ldflags "-s -w -checklinkname=0" -o "$out/$abi/libpsiphon.so" ./ConsoleClient; then
        echo "psiphon $abi: android build"
        touch "$work/android-$abi"
      else
        # A static Linux build runs on Android too; the config names resolvers.
        CGO_ENABLED=0 GOOS=linux GOARCH="$goarch" GOARM="$goarm" \
          go build -trimpath -buildvcs=false -ldflags "-s -w" -o "$out/$abi/libpsiphon.so" ./ConsoleClient
        echo "psiphon $abi: static linux build"
      fi
    )
    # Only an Android build is kept; a fallback build is redone next time.
    if [ -f "$work/android-$abi" ]; then cp "$out/$abi/libpsiphon.so" "$built"; fi
    ls -la "$out/$abi/libpsiphon.so"
  done
  # For a host smoke test.
  if [ -n "${PSIPHON_HOST_OUT:-}" ]; then
    (cd "$src" && GOTOOLCHAIN="$PSIPHON_GO" GOFLAGS="$mod" CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o "$PSIPHON_HOST_OUT" ./ConsoleClient)
  fi
}

for w in "${what[@]}"; do
  case "$w" in
    tor) fetch_tor ;;
    xray) fetch_xray ;;
    psiphon) build_psiphon ;;
    *) echo "unknown: $w" >&2; exit 1 ;;
  esac
done
