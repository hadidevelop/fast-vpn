#!/usr/bin/env bash
# Builds Arman VPN's core (arman-core/cmd/hadi-core) for Android and puts it
# where the APK takes it from: app/src/main/jniLibs/<abi>/libarmancore.so.
# Android unpacks native libraries into the app's native library folder,
# where the app may execute them (see ArmanCore.kt).
#
# Needs Go (version from arman-core/go.mod) and the Android NDK:
#   ANDROID_NDK_HOME=/path/to/ndk scripts/build-arman-core.sh [abi ...]
# Default ABIs: arm64-v8a armeabi-v7a x86_64 x86.
#
# No private module is needed: this builds the ordinary Arman VPN core with
# its built-in connection profile (core/internal/evasion "base").
#
# HOST_CLANG=1 uses the machine's own clang with the NDK's sysroot instead of
# the NDK's prebuilt clang (for build machines the NDK has no binaries for,
# e.g. Linux on ARM).
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
core="$here/arman-core"
out="$here/app/src/main/jniLibs"
api=24
version="${ARMAN_CORE_VERSION:-0.0.0-hadi}"
abis=("$@")
[ ${#abis[@]} -eq 0 ] && abis=(arm64-v8a armeabi-v7a x86_64 x86)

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
    # 16 KB page alignment: required on Android 15+ devices with 16 KB pages.
    CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
    CGO_ENABLED=1 GOOS=android GOARCH="$goarch" GOARM="$goarm" CC="$cc" \
      go build -trimpath -buildvcs=false \
        -ldflags "-s -w -X github.com/armanlife/arman-vpn-client/core/internal/version.Current=$version" \
        -o "$out/$abi/libarmancore.so" ./cmd/hadi-core
  )
  ls -la "$out/$abi/libarmancore.so"
done
