# mihomo-jni

YUY-Box 自建 Mihomo JNI 薄封装（源码，无预编译二进制）。由 `scripts/build-mihomo.sh`
从钉版 `MetaCubeX/mihomo` `v1.19.36` 源码交叉编译为 `libmihomo.so`，并打包到
`app/libs/libmihomo.aar`。

## 文件

| 文件 | 作用 |
| --- | --- |
| `go.mod` | module `yuybox/mihomo-jni`，`go 1.20`，`require github.com/metacubex/mihomo v1.19.36`，复制了上游的 `replace google.golang.org/protobuf => github.com/metacubex/protobuf-go v0.0.0-20260306035419-7ceee0674686` |
| `main.go` | `package main` + cgo 导出 `GoMihomoStart/GoMihomoStop/GoMihomoVersion`；配置清洗、TUN fd 注入、生命周期管理 |
| `owner.go` / `android-owner.patch` | 注册 CMFA 宿主查询，TUN 归属与会话校验、UDP 复用隔离、内核出站日志 |
| `owner_test.go` | 注入测试 UID，冷构建用独立回环 SOCKS 和直连监听器核对 TCP 响应、UDP 投递和拒绝 |
| `jni.c` | JNI C shim，定义 `Java_com_yuybox_app_engine_mihomo_MihomoNative_{start,stop,version}`；字符串用 `GetStringUTFChars`/`NewStringUTF` 并释放/检查异常 |
| `../scripts/build-mihomo.sh` | 构建三 ABI 并输出 AAR |

`go.sum` 从校验过的上游源码复制后在 `WORK/wrapper` 中执行 `go mod tidy`。构建需要 Go 1.27 或更高版本，以便在单独的模块中用 Xray v26.12.22 依赖的 REALITY 服务端做互通测试。Mihomo 稳定版自身依赖的 uTLS 版本与校验和均按其原始模块清单锁定。

v1.19.36 已原生支持 REALITY 混合密钥交换。生成器给 REALITY 节点写入 `support-x25519mlkem768: true`，避免客户端默认删除该密钥共享。认证失败关闭连接并停止重试。依赖的 sing-tun v0.4.30 已包含 gVisor 的 `Attach(nil)` 修复，构建继续执行断开测试。

## Kotlin 接口（C 线实现，包名 `com.yuybox.app.engine.mihomo`）

```kotlin
package com.yuybox.app.engine.mihomo

object MihomoNative {
    init { System.loadLibrary("mihomo") }

    // 成功返回 null；失败返回非 null 错误信息。
    // tunFd <= 0 表示不注入 TUN fd；controllerAddr 必须是 127.0.0.1:随机端口（或 [::1]:端口），
    // secret 必须非空（由引擎生成随机值）。
    external fun start(
        configYaml: String,
        tunFd: Int,
        homeDir: String,
        controllerAddr: String,
        secret: String,
        epoch: Long,
    ): String?

    external fun stop(): String?
    external fun version(): String
}
```

- JNI 符号：`Java_com_yuybox_app_engine_mihomo_MihomoNative_start` / `_stop` / `_version`。
- `start` 是同步调用，可能阻塞（规则/订阅 provider 初始化），必须在后台线程调用。
- `version()` 返回构建时注入的 `v1.19.36`（`constant.Version`）。
- 重复 `start()` 会先停止旧实例再加载新配置；`stop()` 关闭 controller API、
  HTTP/SOCKS/mixed/redir/tproxy/ShadowSocks/Vmess/TUIC 监听、`listeners:` 入站、
  `tunnels:`、DNS 监听和 TUN，并重置 mihomo 的 TUN 配置缓存，可用相同配置/fd 再次
  `start()`。
- 1.0.12：`stop()` 在关闭后对 controller 和所有已启动的代理端口做 `waitTCPClosed`
  校验并写日志；2 秒内仍能接受 TCP 连接（端口仍被占用/关闭失败）时返回非空错误，
  不静默吞掉失败。下次 `start()` 内的监听校验/应用侧启动前预检会再次拦截仍被占用的端口。
- 1.0.12：`start()` 在 `executor.ParseWithBytes` 之后校验配置里的 `port` / `socks-port` /
  `mixed-port` 确实在监听；mihomo 的 `ReCreateHTTP/Socks/Mixed` 绑定失败只写内核日志
  不返回错误，wrapper 通过 `waitTCPListening` 把端口占用（例如 2080 被旧进程占用）
  转成 `start()` 的非空错误。

## 配置约定（务必与 YAML 生成器保持一致）

1. **TUN fd 占位**：需要 TUN 时，生成的 YAML 顶层必须有 `tun:` 块，并写
   `file-descriptor: 0` 作为占位（也接受字面量 `__YUYBOX_TUN_FD__`）。
   - `tunFd > 0` 且存在 `tun:` 块：wrapper 把 `tun.file-descriptor` 改写为真实 fd
     （键不存在则追加）。
   - 没有 `tun:` 块，或 `tunFd <= 0`：不注入 fd。
   - 配置解析失败直接返回错误，不做兜底。
   - 建议 `tun:` 写 `enable: true`、`stack: mixed`、`auto-route: false`、
     `auto-detect-interface: false`、`dns-hijack: [any:53]`。`with_gvisor,cmfa`
     构建下 sing-tun 只包装传入的 fd，不自行建路由/网卡；Android 的路由与分应用由
     `VpnService`（Kotlin 侧）负责。
2. **外部控制安全**：YAML 里的 `external-controller`、`external-controller-tls`、
   `external-controller-unix`、`external-controller-pipe`、`secret`、`external-ui`
   会被 wrapper 删除；然后通过 `hub.WithExternalController(addr)`、`hub.WithSecret(secret)`、
   清空 unix/pipe/UI 的选项应用 JNI 传入值。wrapper 还会校验 `controllerAddr` 为回环地址
   且端口非零、`secret` 非空，否则 `start()` 返回错误。
3. **homeDir**：`start()` 会 `MkdirAll(homeDir, 0700)` 并 `constant.SetHomeDir(homeDir)`、
   `SetConfig(homeDir/config.yaml)`。GeoIP/GeoSite/ASN 数据、rule-provider 本地文件、cache.db
   都位于 homeDir；wrapper 不负责下载/预置这些数据。
4. **cmfa 编译标签的影响**：
   - `hub/route` 进入 embed 模式：`PUT/PATCH /configs` 与 `/restart` API 被上游禁用，
     重载配置请再调用一次 JNI `start()`。
   - `dns.UpdateSystemDNS` 未被 wrapper 调用：不要依赖 `nameserver: system`，
     建议生成器显式写 DNS 服务器。
   - `tun.include-package` / `exclude-package` 在 `android && cmfa` 下不会由 mihomo
     的 `BuildAndroidRules` 处理；VPN 接管范围由 `VpnService.Builder` 设置。
   - 路由中的 PACKAGE 经校验后编译成 UID。调用方使用 `RealMihomoNativeBridge` 绑定
     `EngineHost` 和新一代 epoch。CMFA 回调在嗅探和 FakeIP 改写前取得连接 UID，未取得即拒绝。
     成功创建连接后根据 `Chains().Last()` 上报出口，拒绝和查询失败各自标记。
     Linux 上可在构建后的 `WORK/wrapper` 内设置 JDK 的 JNI 头文件路径为 `CGO_CFLAGS`，执行
     `go test -v -tags with_gvisor,cmfa -ldflags=-checklinkname=0 -run TestAppRoute .`。
     此测试注入 UID，真机须另验 Android 系统授予的 VPN 查询权限。
5. **回环流量**：Mihomo 自身进程发往本机的流量需要在 VpnService 侧排除本应用包名
   （wrapper 不依赖 Android API，也不处理该问题）。

## 构建

```bash
bash scripts/build-mihomo.sh
# 只构建 arm64-v8a：
TARGETS=arm64-v8a bash scripts/build-mihomo.sh
# 产物：app/libs/libmihomo.aar（可用 OUT_AAR 覆盖）
```

脚本行为：

- 必须有 `MIHOMO_TAG="${MIHOMO_TAG:-v1.19.36}"`；`v1.19.36` 的 commit 钉死为
  `d3dadabf36a8bc9b957f3b023e2b41d47cc17cd0`，补丁只对该提交生效。
- 复制 `mihomo-jni/` 到 `WORK/wrapper`，加
  `replace github.com/metacubex/mihomo=<校验过的源码目录>`（仓库里的 `go.mod` 不改），
  执行 `go mod tidy`。
- NDK 默认探测 `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT` / `ANDROID_HOME/ndk/28.0.13004108`
  / `/root/android-sdk/ndk/28*` 等，prebuilt 主机目录探测 `linux-aarch64`、`linux-x86_64`。
- JDK 只需 `include/jni.h` 和 `include/linux/jni_md.h`，`JAVA17_HOME` 优先，其次
  `JAVA_HOME`，再探测 `/usr/lib/jvm/*`；还需要 JDK 的 `jar` 来打包 AAR。
- `CGO_ENABLED=1 GOOS=android CGO_CFLAGS="-O2 -fPIC -I$JDK/include -I$JDK/include/linux"`，
  `CC=<ndk>/bin/<abi>-clang`，`-buildmode=c-shared -trimpath -buildvcs=false -tags 'with_gvisor,cmfa'`，
  `-ldflags '-X github.com/metacubex/mihomo/constant.Version=v1.19.36 -checklinkname=0 -s -w -buildid='`。
- 默认 `GOGC=40`、`GOMEMLIMIT=1100MiB`、`-p 1`，逐 ABI 串行；`TARGETS` 可覆盖 ABI 列表
  （逗号或空格分隔）。任一步失败非零退出。
- AAR 内容：`AndroidManifest.xml`（`package="com.yuybox.engine.mihomo"`，minSdk 24）、
  `classes.jar`（空，仅 manifest/META-INF）、`jni/<abi>/libmihomo.so`。不包含头文件或预编译来源不明二进制。
- 构建前会检查 `mihomo-jni/` 中是否存在 `*.so/*.a/*.o`，有则失败。
- 脚本结束时打印每个 so 与 AAR 的 SHA256 和字节/人类可读体积。

## 已知风险 / 未验证项

1. **构建验收**：需对当前提交确认 JNI 符号导出、`go mod tidy`、三 ABI 链接与真机加载。
2. **开始阻塞**：`executor.ParseWithBytes`/`ApplyConfig` 初始化 rule/proxy provider 时可能同步网络 I/O，
   Kotlin 必须在后台线程调用 `start()`。
3. **TUN 启动失败检测**：mihomo `ReCreateTun` 只记录日志并把配置 `Enable` 置 false，
   wrapper 通过 `listener.GetTunConf().Enable` 判定并返回错误；若 tun 失败发生在其他内部路径，
   仍以 mihomo 日志为准。
4. **fd 生命周期**：fd 由 Kotlin/VpnService 持有并传入；Android `detachFd` 之后所有权语义
   需由引擎侧保证（mihomo 会用它创建 `os.File`，停止时关闭该文件描述符——不要重复 close）。
5. **JNI 字符串**：`GetStringUTFChars` 返回 modified UTF-8（补充平面字符为 CESU-8、NUL 为 `0xC0 0x80`），
   `main.go` 的 `fromModifiedUTF8` 会转成标准 UTF-8，NUL 被丢弃；返回给 Java 的错误字符串中
   补充平面字符会被替换为 `?`。
6. **未调用 `dns.UpdateSystemDNS`**：`system` DNS 回退到编译内置的公共 DNS（114/8.8.8.8），
   生成器应写显式 DNS。
7. **脚本可执行位**：文件以普通文件写入，如直接 `./scripts/build-mihomo.sh` 需先
   `chmod +x`（或由 git 提交时带执行位）；用 `bash scripts/build-mihomo.sh` 不依赖执行位。
8. **AAR 无 Java/Kotlin 类**：只有原生库；Kotlin `MihomoNative` 由 C 线在 `app` 模块实现。
