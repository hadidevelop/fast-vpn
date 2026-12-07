# Fast VPN

Android VPN client by hadidevelop.

Two modes:

- **VLESS** — Xray (libv2ray.aar) with a subscription URL or pasted `vless://` links.
- **Firefox account** — Mozilla VPN servers with a free Firefox account, through the Go core in `core/`.

Android 7.0+ (API 24), arm64-v8a / armeabi-v7a / x86 / x86_64.

## Build

```sh
ANDROID_NDK_HOME=/path/to/ndk scripts/build-core.sh   # -> app/src/main/jniLibs/<abi>/libfastcore.so
curl -L -o app/libs/libv2ray.aar https://github.com/2dust/AndroidLibXrayLite/releases/download/v26.12.2/libv2ray.aar
gradle assembleRelease
```

Release signing reads `FASTVPN_KEYSTORE_FILE`, `FASTVPN_KEYSTORE_PASSWORD`, `FASTVPN_KEY_ALIAS` and
`FASTVPN_KEY_PASSWORD`; without them the debug key is used. CI does the same from repository secrets
(`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`).

The default subscription URL is in `app/src/main/java/com/fastvpn/app/Config.kt`.

## License

GPL-3.0, see `LICENSE` and `NOTICE.md`.
