# 真机验收执行清单（与 ACCEPTANCE.md 对应）

> 使用前先填写设备、APK SHA-256、commit、内核版本。每项完成后把证据放到 `evidence/<run-id>/<device>/<item-id>/`，
> 并在 `ACCEPTANCE.md` 对应行填写状态与证据路径。**没有证据的项保持未实测；环境限制项写原因，不能写成通过。**
>
> 当前（2026-12-27）：代码/单测/golden、三 ABI AAR 与 Debug/Release APK 以及开发容器官方二进制解析已通过（详见 `ACCEPTANCE.md` 1.1/第 4 节）；
> 但手机操控未开启、无 Redroid、无真实代理服务端，**所有真机数据面条目仍未实测**。arm64 Release APK 已复制到手机 `/sdcard/Download/DSH-Go/`，尚未安装/执行。

## 0. 基线

- [ ] 记录 `run-meta.md`：设备/Android/APK versionName+versionCode/SHA-256/ABI/commit/tag
- [ ] `scripts/acceptance/apk-inventory.sh <apk>` 输出保存
- [ ] 单元测试全量通过并记录总数（`./gradlew :core-model:test :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest`）
- [ ] 三内核配置解析校验记录（`scripts/validate-kernel-configs.sh --report …`；开发容器已跑通但报告待归档；仅补充证据，不替代真机）
- [ ] 准备真实测试节点：每个内核至少一个可连通节点；两个落地 IP 不同的节点（链式用）；真实 XHTTP/VLESS Encryption/Reality 服务端；真实 Clash 订阅；可控局域网主机

## 1. 三内核 × 三模式 × 四探测（36 项）

- [ ] SB-GL-IP / SB-GL-TCP / SB-GL-UDP / SB-GL-DNS
- [ ] SB-RU-IP / SB-RU-TCP / SB-RU-UDP / SB-RU-DNS
- [ ] SB-DI-IP / SB-DI-TCP / SB-DI-UDP / SB-DI-DNS
- [ ] MH-GL-IP / MH-GL-TCP / MH-GL-UDP / MH-GL-DNS
- [ ] MH-RU-IP / MH-RU-TCP / MH-RU-UDP / MH-RU-DNS
- [ ] MH-DI-IP / MH-DI-TCP / MH-DI-UDP / MH-DI-DNS
- [ ] XR-GL-IP / XR-GL-TCP / XR-GL-UDP / XR-GL-DNS
- [ ] XR-RU-IP / XR-RU-TCP / XR-RU-UDP / XR-RU-DNS
- [ ] XR-DI-IP / XR-DI-TCP / XR-DI-UDP / XR-DI-DNS

## 2. 两跳链式（每内核 5 项）

- [ ] CH-SB-IP / CH-SB-TCP / CH-SB-UDP / CH-SB-DNS / CH-SB-STRUCT
- [ ] CH-MH-IP / CH-MH-TCP / CH-MH-UDP / CH-MH-DNS / CH-MH-STRUCT
- [ ] CH-XR-IP / CH-XR-TCP / CH-XR-UDP / CH-XR-DNS / CH-XR-STRUCT

## 3. Xray 专有

- [ ] XR-XHTTP：XHTTP 传输真实连通（IP/TCP/UDP/DNS）
- [ ] XR-VLESSENC：VLESS Encryption（如 `mlkem768x25519plus.native.0rtt.<base64url key>`）真实连通（IP/TCP/UDP/DNS）
- [ ] XR-REALITY：VLESS REALITY（+Vision，适用时含 MLKEM 参数）真实连通（IP/TCP/UDP/DNS）

## 4. Mihomo 专有

- [ ] MH-CLASH-IMPORT：Clash 订阅 proxies 原样导入（字段保留、无解析错误）
- [ ] MH-RULESET：规则分流（Mihomo 用内置 `GEOSITE/GEOIP`，非 `.srs`；直接/代理命中与日志；`.srs` 应明确报错）

## 5. 运行中切换内核（全部有序切换）

- [ ] SW-SB-MH
- [ ] SW-MH-XR
- [ ] SW-XR-SB
- [ ] SW-SB-XR
- [ ] SW-XR-MH
- [ ] SW-MH-SB

每项检查：会话重建、流量继续增长、日志不重复/无 reload 自激。

## 6. 分应用 / FakeIP / 绕过局域网（每内核各 4 项）

- [ ] PA-SB（按应用路由规则命中）；PA-MH（当前 Android 宿主无 owner 查询，PACKAGE/UID 规则须明确报错、不启动）
- [ ] PA-XR（Xray 不支持 PACKAGE/UID 路由规则：验证生成期明确报错不启动，不期待分流成功）
- [ ] PV-SB / PV-MH / PV-XR（VPN 分应用白名单/黑名单）
- [ ] FK-SB / FK-MH / FK-XR（FakeIP 域名规则）
- [ ] BL-SB / BL-MH / BL-XR（绕过局域网）

## 7. 不支持组合明确报错不启动

- [ ] UN-SB-XHTTP
- [ ] UN-SB-VLESSENC
- [ ] UN-SB-TSUBASA
- [ ] UN-MH-MATRIX（按已合并的 `EngineCapabilities` 矩阵逐项勾选：AnyTLS/Naive/XHTTP/ECH/PROTOCOL 规则/.srs 规则集/链式组跳等）
- [ ] UN-XR-MATRIX（同上：Hysteria1/TUIC/AnyTLS/Naive/SSH/PACKAGE/UID/invert/.srs/链式组跳等）
- [ ] UN-ANY-CHAIN（缺失跳/重复跳/环/自引用/少于两跳）
- [ ] UN-ANY-RULESET（规则集缺失/非法规则值）
- [ ] UN-ANY-OUTBOUND（规则引用不存在/禁用的节点或分组）

## 8. 覆盖安装与数据保留

- [ ] UP-1：旧版本签名包 → 三内核签名包覆盖安装（同签名），旧数据完整保留、无崩溃
- [ ] UP-2：旧版备份文件在新版本恢复（安全字段默认不导入、旧数据可用）

## 9. 三内核版本展示与日志头

- [ ] VER-UI：关于/设置页展示三内核钉版版本与当前选择
- [ ] VER-LOG：各内核启动日志头包含内核名+钉版版本，切换后不串版本
- [ ] VER-CI：构建/CI 版本断言输出记录（`scripts/assert-kernel-versions.sh`、`assert-kernel-aars.sh`、`verify-apk-abis.sh` 与 CI workflow；本次未提供完整 CI 断言输出，待补证据）

## 10. 环境限制项登记

- [ ] 所有无法实测项已填入 `ACCEPTANCE.md` 第 5 节模板：原因、替代验证（单测/golden/官方二进制解析）、仍缺证据、复测条件
- [ ] 未把“仅代码路径/仅单测/仅 golden/仅配置解析”的项写成通过
