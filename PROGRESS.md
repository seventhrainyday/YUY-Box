# YUY-Box 开发进度（断点续作）

> 更新时间：2026-12-25
> 位置：`/root/workspace/YUY-Box`（全新仓库，GPL-3.0）

## 当前状态

阶段：**环境与依赖准备（阶段 0）→ 竖切（阶段 1）**

### 已完成
- 调研 NekoBox / sing-box 官方资料与 SFA 集成方式（参考实现，不复制代码/素材）。
- 构建工具链安装并验证：
  - JDK 17 / 21（apt）
  - Android SDK：platform-tools、platforms;android-37.0/37.1、build-tools;37.0.0、NDK 28.0.13004108
  - Go 1.26.12（/usr/local/go），GOPATH=/root/go
  - gomobile v0.1.13 已打本地补丁（arm64 宿主机使用 `prebuilt/linux-aarch64` 包装器）
    - 补丁源：`/root/research/gomobile-host-fix`
    - 包装器：`/root/android-sdk/ndk/28.0.13004108/toolchains/llvm/prebuilt/linux-aarch64/bin/.wrap`
    - 宿主原生 clang-19 + NDK sysroot + NDK resource-dir + `--rtlib=compiler-rt` + `ld.lld-19`（链接阶段）
    - 原因：环境是 arm64 Ubuntu proot，无法运行 x86_64 NDK 二进制（binfmt_misc 不可写，qemu 对 clang 二次 spawn 失败）。
  - 最小 cgo 样例 arm64 c-shared 构建通过。
- 后台构建脚本：`/root/build_libbox.sh`，日志 `/tmp/libbox-build.log`，产物在
  `/root/research/sing-box/libbox.aar`（随后复制到 `app/libs/`）。
- 新建仓库骨架目录 `/root/workspace/YUY-Box`，已复制 gradle wrapper（Gradle 9.7.0）。

### 进行中
- 等待 `/tmp/libbox-build.log` 出现 `BUILD_EXIT:0` 与 `libbox.aar`（约 4 ABI）。
  - 轮询：`grep BUILD_EXIT /tmp/libbox-build.log; ls -lh /root/research/sing-box/*.aar`
  - 若构建目录冲突：`rm -rf /root/research/sing-box/build` 后重新 `setsid nohup /root/build_libbox.sh ...`。
- 下一步：解析 AAR 的 Java API（javap），冻结 ARCHITECTURE.md 与模块契约，然后并行开发。

## 关键环境变量（每次 bash 调用都要显式设置）
```
export ANDROID_HOME=/root/android-sdk ANDROID_SDK_ROOT=/root/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export PATH=/usr/local/go/bin:/root/go/bin:/usr/lib/jvm/java-17-openjdk-arm64/bin:$PATH
export GOPATH=/root/go
```
其他 JDK：`/usr/lib/jvm/java-21-openjdk-arm64`（Gradle 用 21；libbox 脚本要求 17）。
Gradle 插件版本参考 `/root/research/sfa`（AGP 9.3.1, Kotlin 2.4.21, Compose BOM 2026.12.00, Room 2.8.5, Work 2.12.0）。

## 已知技术要点
- libbox 1.14.11 通过 `CommandServer`/`CommandClient`（gRPC）启动；
  `PlatformInterface` 必须实现的方法见 `experimental/libbox/platform.go`。
- `MyInterfaceAddress()` 必须返回 TUN 客户端地址（172.19.0.1 / fdfe:dcba:9876::1）以满足进程查找；
  Android 侧还需 `findConnectionOwner` 返回 uid/包名。
- 1.14 已移除旧 `dns.servers` 旧格式与 `dns.fakeip`，必须使用新 DNS server 格式
  （type: udp/tcp/tls/https/quic/hosts/fakeip 等）与 `dns.rules`。
- 配置生成必须在后台线程，出站 tag 唯一并在生成阶段校验规则引用的 outbound 是否存在。
- 日志/备份/配置预览默认脱敏：UUID、密码、私钥、链路 token、订阅 URL。
- 仅使用假地址假凭据写测试与文档。

## 禁区
- 不写任何真实节点凭据进代码/测试/日志/提交。
- 不把签名 keystore 提交进仓库；发布前 `apksigner verify` 并做覆盖安装验证。
- 不在未验证时声称功能完成。
