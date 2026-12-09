#!/usr/bin/env bash
# Builds the Go core (with the gVisor TUN stack) for Android into
# app/src/main/jniLibs/<abi>/libfastcore.so.
#   ANDROID_NDK_HOME=/path/to/ndk scripts/build-core.sh [abi ...]
# HOST_CLANG=1 uses the system clang with the NDK sysroot (for hosts without NDK binaries).
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
core="$here/core"
out="$here/app/src/main/jniLibs"
api=24
version="${CORE_VERSION:-0.0.0-fastvpn}"
abis=("$@")

# The update key's public half (internal/signing.Key). The app uses it to
# check the signed list of public subscriptions (public-subs.json and its
# .sig, made by core/tools/sign with the same key as the desktop updates).
# From FASTVPN_UPDATE_PUBKEY (base64, public), or derived from the private
# key when ARMAN_VPN_SIGNING_KEY or ARMAN_VPN_SIGNING_KEY_FILE is set.
# Without it the build accepts no signed list and the app keeps its
# built-in one.
pubkey="${FASTVPN_UPDATE_PUBKEY:-}"
if [ -z "$pubkey" ] && { [ -n "${ARMAN_VPN_SIGNING_KEY:-}" ] || [ -n "${ARMAN_VPN_SIGNING_KEY_FILE:-}" ]; }; then
  pubkey="$(cd "$core" && go run ./tools/sign -public)"
fi
keyflag=""
[ -n "$pubkey" ] && keyflag="-X github.com/armanlife/arman-vpn-client/core/internal/signing.Key=$pubkey"

[ ${#abis[@]} -eq 0 ] && abis=(armeabi-v7a arm64-v8a x86_64)

ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_ROOT:-}}}"
[ -n "$ndk" ] || { echo "set ANDROID_NDK_HOME" >&2; exit 1; }
tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
[ -d "$tc/sysroot" ] || { echo "no NDK toolchain at $tc" >&2; exit 1; }

for abi in "${abis[@]}"; do
  case "$abi" in
    arm64-v8a)   goarch=arm64; triple=aarch64-linux-android; goarm= ;;
    armeabi-v7a) goarch=arm;   triple=armv7a-linux-androideabi; goarm=7 ;;
    x86_64)      goarch=amd64; triple=x86_64-linux-android; goarm= ;;
    x86)         goarch=386;   triple=i686-linux-android; goarm= ;;
    *) echo "unknown ABI $abi" >&2; exit 1 ;;
  esac
  if [ -n "${HOST_CLANG:-}" ]; then
    res="$(ls -d "$tc"/lib/clang/* | head -1)"
    cc="clang --target=$triple$api --sysroot=$tc/sysroot -resource-dir=$res -fuse-ld=lld -rtlib=compiler-rt -unwindlib=none -Wno-unused-command-line-argument"
  else
    cc="$tc/bin/$triple$api-clang"
  fi
  mkdir -p "$out/$abi"
  echo "== $abi"
  (
    cd "$core"
    # 16 KB pages (Android 15+). -checklinkname=0: pion's wlynxg/anet (Snowflake)
    # reaches into net's interface code on Android by linkname.
    CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
    CGO_ENABLED=1 GOOS=android GOARCH="$goarch" GOARM="$goarm" CC="$cc" \
      go build -trimpath -buildvcs=false -tags with_gvisor \
        -ldflags "-s -w -checklinkname=0 -X github.com/armanlife/arman-vpn-client/core/internal/version.Current=$version $keyflag" \
        -o "$out/$abi/libfastcore.so" ./cmd/fastvpn-core
  )
  ls -la "$out/$abi/libfastcore.so"
done
