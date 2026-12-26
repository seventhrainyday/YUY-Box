# libbox 内核 AAR 说明

本目录不把内核 AAR 提交进 Git（二进制较大）。请运行仓库根目录的
`scripts/build-libbox.sh` 从 sing-box v1.14.11 官方源码构建：

- `libbox.aar`：三个目标 ABI（arm64-v8a / armeabi-v7a / x86_64），minSdk 24
- 构建脚本是唯一入口，CI 与本地都调用它（支持自动探测 Go/NDK/JDK17，也可用环境变量指定）

构建脚本默认 `SING_BOX_TAG=v1.14.11`，并把产物写到 `app/libs/libbox.aar`。
`app/build.gradle.kts` 通过 `libbox-*.aar` 本地依赖接入；内核版本同时写入
`BuildConfig.LIBBOX_VERSION`、关于页和启动日志。
