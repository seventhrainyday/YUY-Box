# 内核 AAR 说明（sing-box / Mihomo / Xray）

本目录不把内核 AAR 提交进 Git（二进制较大）。`.gitignore` 已忽略
`app/libs/libbox*.aar`、`app/libs/libmihomo*.aar`、`app/libs/libxray*.aar`，只保留本 README。
三个内核都从钉版源码自建，产物路径/名称固定（sing-box 用 gomobile 生成 `libbox.aar`；Mihomo/Xray 用自建 JNI c-shared AAR，避免与 `libbox.aar` 的 `go/Seq` 等 Go Java 绑定类重复）：

| 内核 | 版本 | 唯一构建入口 | 产物 | 目标 ABI |
| --- | --- | --- | --- | --- |
| sing-box | 1.14.12 | `scripts/build-libbox.sh` | `app/libs/libbox.aar` | arm64-v8a / armeabi-v7a / x86 / x86_64 |
| Mihomo | v1.19.36 | `scripts/build-mihomo.sh`（JNI c-shared） | `app/libs/libmihomo.aar` | 同上 |
| Xray | v26.12.22 | `scripts/build-xray.sh`（JNI c-shared） | `app/libs/libxray.aar` | 同上 |

- 每个脚本是唯一入口，CI 与本地都通过 `bash scripts/build-*.sh` 调用（自动探测 Go/NDK/JDK17，也可用环境变量指定）。
- 脚本必须提供行首钉版变量供 `scripts/assert-kernel-versions.sh` 断言：`SING_BOX_TAG=v1.14.12`、`MIHOMO_TAG=v1.19.36`、`XRAY_TAG=v26.12.22`。
- 每个 AAR 的 `jni/<abi>/` 必须含上述四个 ABI 的 `.so`；`app/build.gradle.kts` 通过 `files("libs/libbox.aar")` / `files("libs/libmihomo.aar")` / `files("libs/libxray.aar")` 本地依赖接入。
- 版本同时写入 `BuildConfig.LIBBOX_VERSION` / `MIHOMO_VERSION` / `XRAY_VERSION`、`core-model` 的 `KERNEL_VERSION` / `MIHOMO_VERSION` / `XRAY_VERSION`，并由 CI 断言一致；设置页/关于页/日志导出头/服务启动行展示当前内核与三内核版本。
- CI（`.github/workflows/android.yml`）分别为三个 AAR 缓存（key 含脚本 hash 与固定版本）并无条件构建：先 `bash scripts/assert-kernel-versions.sh` 断言脚本存在与钉版一致，构建后 `bash scripts/assert-kernel-aars.sh` 断言三个 AAR 都含四个 ABI 的 `.so`；任一失败 job 直接失败，绝不 continue-on-error。
- APK 固定按 ABI 分包（arm64-v8a / armeabi-v7a / x86 / x86_64 各 1 个 APK，不做 universal，也不按需下载内核）。`bash scripts/verify-apk-abis.sh` 用 apksigner 验签并断言每个 APK 只含一个 ABI 目录、三个内核在该 ABI 下的 `.so` 齐全且无跨 ABI 内核 so（其它依赖自带的非内核 so 允许），输出每个 ABI APK 的体积并写 `app/build/outputs/apk-sizes.txt`。
- 本地未构建 AAR 时 `:app` 无法编译/打包；请先运行对应脚本，不要放占位或来源不明的二进制。
