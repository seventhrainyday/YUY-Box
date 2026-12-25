# libbox 内核 AAR 说明

本目录不把内核 AAR 提交进 Git（二进制较大）。请运行仓库根目录的
`scripts/build-libbox.sh` 从 sing-box v1.14.11 官方源码构建：

- `libbox.aar`：全部目标 ABI（arm64-v8a / armeabi-v7a / x86_64 / x86）
- `libbox-legacy.aar`：minSdk 21 变体（本项目不使用）

构建脚本会校验源码 tag 为 `v1.14.11`，并把产物复制到 `app/libs/`。
`app/build.gradle.kts` 通过 `libbox-*.aar` 本地依赖接入；内核版本同时写入
`BuildConfig.LIBBOX_VERSION`、关于页和启动日志。
