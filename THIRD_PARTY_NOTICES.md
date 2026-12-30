# Third-party notices / 第三方声明

YUY-Box is licensed under GPL-3.0-or-later (see LICENSE). It links or bundles:

| Component | License | Notes |
|---|---|---|
| sing-box (v1.14.12) / libbox AAR | GPL-3.0-or-later | https://github.com/SagerNet/sing-box — built from official source; `/app/libs/libbox.aar` is not committed |
| Mihomo (v1.19.36) / libmihomo AAR | GPL-3.0 | https://github.com/MetaCubeX/mihomo — built from pinned source via `scripts/build-mihomo.sh` + `mihomo-jni/` (self-built JNI c-shared); AAR is not committed |
| Xray-core (v26.12.22) / libxray AAR | MPL-2.0 | https://github.com/XTLS/Xray-core — built from pinned source via `scripts/build-xray.sh` + `xray-jni/` (self-built JNI c-shared); AAR is not committed |
| NekoBox | GPL-3.0 | Referenced only for public feature/UX information structure. No code, icons, art or trademarks copied. |
| AndroidX / Jetpack Compose / Material 3 / Room / WorkManager / DataStore | Apache-2.0 | Google |
| OkHttp 4.12.0 | Apache-2.0 | Square |
| kotlinx.serialization / kotlinx.coroutines | Apache-2.0 | JetBrains |
| SnakeYAML 2.3 | Apache-2.0 | Used by core-link for Clash YAML |
| ZXing core 3.5.4 / zxing-android-embedded 4.3.0 | Apache-2.0 | QR generation and scanning |
| AndroidX ProfileInstaller | Apache-2.0 | baseline profile installer |

Copyright (C) 2026 YUY-Box contributors.

A full source distribution of YUY-Box (including the build scripts for libbox, mihomo-jni and
xray-jni) is the corresponding source for the bundled kernel binaries. If you redistribute an
APK, publish the matching source (including any local modifications to sing-box/gomobile or the
Mihomo/Xray wrappers) as required by GPL-3.0 / MPL-2.0.
