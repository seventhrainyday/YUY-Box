# 进度（PROGRESS）

> 每次发版请同步更新本文件、`FEATURE_MATRIX.md` 与 `README.md`。

## 当前状态（v1.0.1，含 2026-12 全仓审计修复）

- 内核：sing-box **1.14.11**（`scripts/build-libbox.sh` 唯一构建入口，GitHub Actions 从源码构建并缓存）。
- 协议：Shadowsocks（含 2022/插件）、VMess、VLESS（Reality/Vision/WS/gRPC/HTTPUpgrade/HTTP）、Trojan、Hysteria、Hysteria2、TUIC、WireGuard endpoint、AnyTLS、Naive、SSH、SOCKS、HTTP；XHTTP/kcp 保留节点并标 `unsupportedReason`，配置生成阶段拦截。
- 核心能力：订阅（plain/base64/Clash/sing-box JSON/SIP008）、测速（TCP/URL）、路由（全局/规则/直连 + 无条件 hijack-dns）、两套按应用代理、DNS（远程/直连/FakeIP/规则）、TUN、日志（脱敏、自增 id、贴底跟随）、备份（加密/WebDAV/安全字段默认不导入）、系统集成（通知/磁贴/小部件/开机自启/深链接）、检查更新、配置预览。
- 安全：receiver 全部非导出；toggle 走独立非导出 receiver + Mutex；WebDAV 拒绝 http Basic、上传强制加密；日志/预览脱敏补充 passphrase、Authorization/Cookie 冒号形式与裸密钥；恢复备份安全字段默认不导入。
- 稳定性：reload 自激循环已修（disconnected 只重连 CommandClient、epoch 标志、sessionMutex、遥测降级不停隧道）；reload 300ms 防抖、同 hash 跳过、logLevel 不 reload、同组选节点走 selectOutbound。
- 网络：底层网络监控改为 `registerNetworkCallback(INTERNET + NOT_VPN)`，优选 VALIDATED，`name:index` 去重，`setUnderlyingNetworks`，`addDnsServer` 失败日志。

## 测试与验证（v1.0.1）

- 单元测试（开发容器内 `./gradlew :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest` 通过）：core-link 96、core-config 51、core-backup 47、app 15，共 **209** 全部通过；Android lint 通过。
- GitHub Actions（v1.0.1 标签）：`build`（libbox 源码构建/缓存 → 单测 → lint → 签名 Release → 版本断言 → apksigner verify）与 `release`（挂载三个 ABI APK 到 Release）均成功。
- 真机（Xiaomi 24031PN0DC / Android SDK 37，v1.0.1 签名包覆盖安装、数据保留）：
  - 直连模式静置 60 秒（最终版日志 `/sdcard/yuybox-logs-1798292212253.txt`，21:34:13–21:36:52）：
    - `sing-box started: source=ACTION_START` 仅 1 次；`tun interface registered: tun0`、`tunnel started: tun=tun0`；
    - `sing-box reload` / `reload requested` 0 次；tun1 0 次；
    - 508 条 `inbound/tun[tun-in]: inbound connection`、799 条 `router: found package name`、473 条 `outbound/direct`；
    - Quetta 加载 example.com 正常。
  - 切到规则模式（`/sdcard/yuybox-logs-1798293123400.txt`）：
    - `reload requested: source=ACTION_RELOAD` 1 次；`sing-box reload: source=ACTION_RELOAD`；
    - `tun interface registered: tun1`、`sing-box reload finished: source=ACTION_RELOAD, tunnel=(tun1)`；
    - 会话计时与流量连续（reload 后继续增长），无失败恢复；
    - 430 条 TUN inbound、691 条进程命中、68 条 `outbound/vless`、362 条 `outbound/direct`。
  - 规则模式走「日本大阪」VLESS：浏览器 `ipwho.is` 返回出口 `103.204.172.80`（此前一版日志：TUN TCP 294、DNS 86、outbound/vless 180、进程命中 555）。
  - FakeIP 开启：日志 `route(dns-fakeip)`、`198.18.0.2`、`found fakeip domain: stun.hitv.com`。
  - 启动时内核 `clearLogs` 回调不再清掉 pinned 生命周期行（本次修复），用户手动清空仍清全部。
- 未能在真机完成（如实记录，不用单测冒充实测）：
  - 第三方 App 广播开关 VPN：`android_shell` 工具在本会话被禁用，proot 环境无法执行 `/system/bin/am`（linker 限制），无本地终端 App；仅由 `ManifestSecurityTest`（receiver exported=false）与清单检查覆盖。
  - 链式代理 detour 失效报错：仅由 `ConfigGeneratorTest.auditTransitiveDetourFailurePropagatesNotFallbackToDirect`、`auditUnsupportedReasonProfileIsRejectedAtGeneration` 与订阅回填单测覆盖，未在真机 UI 构造 detour 失效节点。

## 已知未完成 / 降级

- 规则模式出口 IP 与 FakeIP 域名分流需要真实测试节点，本环境无法提供；应用内已提供出口 IP 检测。
- WebDAV 仅实现基本 GET/PUT/PROPFIND/MKCOL；无断点续传与冲突合并。
- 应用锁为 PIN（PBKDF2），非生物识别。
- 规则集仅支持 `.srs` 二进制，不解析 Clash `.yaml` 规则集。
- Redroid 模拟器未在本环境运行；真机验收为主。
