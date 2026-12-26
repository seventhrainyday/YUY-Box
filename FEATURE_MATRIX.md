# 功能矩阵（FEATURE_MATRIX）

> 状态以 2026-12 全仓审计修复后的 `main` 为准；每次发版请同步更新本文件、`PROGRESS.md` 与 `README.md`。
> 状态含义：**完成** = 代码 + 单测；**部分** = 有实现但有已知限制/缺实测；**未做/未验证** = 尚未实现或未做真机验证。
> 参考对象仅限 NekoBox 公开界面结构与 sing-box 官方文档；不复制其代码/素材/商标。

## A. 协议与出站

| # | 功能 | 状态 | 说明 / 证据 |
|---|---|---|---|
| A1 | Shadowsocks（2022 / 插件 / UDP over TCP） | 完成 | core-link 解析+生成、core-config 出站；`LinkParserTest`/`ConfigGeneratorTest` |
| A2 | VMess（alterId/security/传输/mux） | 完成 | cipher/security 拆分；`ConfigGeneratorTest.auditLocalMixedWarningVmessCipherCertPinAndWgBareIp` |
| A3 | VLESS（flow=xtls-rprx-vision） | 完成 | `LinkParserTest`、`multiProtocolStructure` |
| A4 | VLESS Reality（公钥/shortId/指纹） | 完成 | `vless-reality-rule.json` golden 经真实 sing-box `check` 通过 |
| A5 | VLESS + WS/gRPC/HTTPUpgrade | 完成 | core-config + 单测 |
| A6 | XHTTP 传输 | 部分 | sing-box 1.14.11 不支持；节点保留并标 `unsupportedReason`，生成期报错（`auditUnsupportedReasonProfileIsRejectedAtGeneration`） |
| A7 | Trojan（TLS/WS/gRPC） | 完成 | 单测 + golden |
| A8 | Hysteria 1.x | 完成 | 解析/生成；hop_interval 归一化 |
| A9 | Hysteria2（obfs/端口跳跃/带宽） | 完成 | cert pin（pinSHA256）、`30s`→`30` 归一化单测 |
| A10 | TUIC v5 | 完成 | heartbeat 字段输出 |
| A11 | WireGuard（endpoint 形态） | 完成 | 裸 IP 自动补 `/32` `/128`；`global-wireguard.json` golden check 通过 |
| A12 | AnyTLS | 完成 | idle session 字段输出 |
| A13 | Naive | 完成 | 链接/生成/配置统一 TLS/明文规则 |
| A14 | SSH | 完成 | 私钥数组兼容；`client_version` 输出 |
| A15 | SOCKS / HTTP 代理出站 | 完成 | 单测 |
| A16 | Direct / Block / DNS 出站 | 完成 | hijack-dns 全模式无条件插入 |
| A17 | Selector / URLTest 分组出站 | 完成 | 直连模式不再生成 urltest；同组选节点走 `selectOutbound` |
| A18 | 链式代理 detour | 完成 | 不动点迭代 + 环检测；订阅 dialer-proxy/detour 回填；失效报错不直连 |
| A19 | 多路复用 mux | 完成 | core-config 输出 |
| A20 | uTLS 指纹 | 完成 | 与证书 pin 分离（不再错映射） |
| A21 | ECH | 完成 | 裸 base64 自动包 PEM；订阅数组换行连接 |
| A22 | tsubasa endpoint（私有分支） | 未做 | 预留类型；解析/生成阶段拒绝 |

## B. 节点管理

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| B1 | 手动添加/编辑/删除/克隆 | 完成 | ProfilesScreen / YuyRepository |
| B2 | 分组与标签 | 完成 | FOLDER/SELECTOR/URL_TEST |
| B3 | 搜索过滤 | 完成 | 后台防抖过滤 |
| B4 | 拖拽排序 | 部分 | 上移/下移；无拖拽手势 |
| B5 | 批量删除/去重/重命名 | 完成 | 多选批量 |
| B6 | 二维码生成 | 完成 | QrDialog |
| B7 | 扫码导入 | 完成 | zxing + 相机权限 |
| B8 | 剪贴板导入 | 完成 | Import sheet |
| B9 | 文件导入 | 完成 | SAF |
| B10 | 深链接导入 | 完成 | `yuybox://import?url=…`；有副作用链接必须确认且校验应用锁（v1.0.2） |

## C. 订阅

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| C1 | URL 订阅，自动识别 plain/base64/Clash/sing-box JSON/SIP008 | 完成 | SubscriptionParser 单测 |
| C2 | 手动 + 定时自动更新 | 完成 | WorkManager |
| C3 | 更新失败保留旧节点 | 完成 | replaceSubscriptionProfiles 事务 |
| C4 | subscription-userinfo 流量/到期 | 完成 | SubscriptionsScreen |
| C5 | 订阅节点与手动节点隔离 | 完成 | source + subscriptionId |
| C6 | 订阅去重 ID 纳入全部 fields 与 detour，落库重映射 detour（v1.0.2） | 完成 | `SubscriptionIdsTest`、`ChainSubscriptionConfigTest` |

## D. 测速

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| D1 | TCP 测速（单/批量） | 完成 | TcpTester |
| D2 | URL 测速（经运行内核） | 完成 | BoxCommands.urlTest |
| D3 | 并发/超时可调 | 完成 | Settings |
| D4 | 结果排序 | 完成 | |
| D5 | 测速不影响在用连接 | 部分 | URL 测速经运行内核；TCP 直连测速独立 |

## E. 路由

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| E1 | 全局/规则/直连三种模式 | 完成 | 全局不吞规则（有提示、ip_is_private 仍直连） |
| E2 | 域名/后缀/关键词/正则/IP CIDR/端口/协议/入站 | 完成 | ConfigGenerator 单测 |
| E3 | geosite/geoip 规则集 | 完成 | 本地 .srs；缺失时生成期报错（审计 12） |
| E4 | 按应用（包名/UID）规则 | 完成 | 真机日志确认 `found package name` |
| E5 | 规则排序/启停/任意出站或分组 | 完成 | RoutingScreen |
| E6 | 规则集下载/缓存/失败保留旧缓存 | 完成 | RuleSetUpdater 原子替换 |
| E7 | 无条件 hijack-dns + FakeIP 豁免顺序（v1.0.2 移到用户规则之前） | 完成 | `auditHijackDns*` / `auditFakeIp*` 测试 |

## F. 按应用代理（两套，界面区分）

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| F1 | VPN 分应用（白名单/黑名单） | 完成 | `VpnService.Builder addAllowed/DisallowedApplication` |
| F2 | 路由规则按应用指定出站 | 完成 | PACKAGE/UID 规则 |
| F3 | 界面明确区分 | 完成 | 路由页分两处说明 |

## G. DNS

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| G1 | 远程/直连双 DNS | 完成 | DnsScreen |
| G2 | DoH/DoT/DoQ/UDP/TCP | 完成 | DoT/DoQ 默认 853（审计 12） |
| G3 | FakeIP | 完成 | 198.18.0.0/15、fc00::/18；TUN 排除列表挖掉假 IP 段 |
| G4 | DNS 规则 | 完成 | |
| G5 | 缓存 | 完成 | |
| G6 | IPv4/IPv6 策略 | 完成 | 直连模式 strategy 跟随 ipv6Mode |
| G7 | 域名解析走指定出站 | 完成 | default_domain_resolver |

## H. TUN 与入站

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| H1 | VpnService TUN | 完成 | 真机验证 |
| H2 | system/gvisor/mixed 栈 | 完成 | 设置项 |
| H3 | MTU 可调 | 完成 | |
| H4 | IPv6 开/关/仅代理 | 完成 | route_exclude 补集处理 FakeIP |
| H5 | 嗅探 sniff 开关 | 完成 | 路由首条 action |
| H6 | 本地 SOCKS/HTTP 混合入站 | 完成 | 默认开，生成配置给出警告（审计 6） |
| H7 | 局域网共享与鉴权 | 完成 | 无鉴权直接报错 LAN_NO_AUTH |
| H8 | 绕过局域网 | 完成 | 私有地址直连 |
| H9 | 默认网络监控（审计 14） | 完成 | INTERNET+NOT_VPN、VALIDATED 优先、name:index 去重、setUnderlyingNetworks |

## I. 状态与统计

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| I1 | 连接状态/当前节点 | 完成 | 底栏 + 首页 |
| I2 | 实时上下行速率 | 完成 | 独立 trafficFlow 叶子收集（审计 16） |
| I3 | 会话流量 | 完成 | |
| I4 | 分组/节点流量统计 | 完成 | |
| I5 | 连接列表（目标/规则/出站/进程） | 完成 | 独立 connectionsFlow |
| I6 | 出口 IP 与地区检测 | 部分 | 已实现 `ipwho.is`；本环境无可用节点未做全协议实测 |
| I7 | 延迟历史小图 | 完成 | Sparkline |

## J. 日志

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| J1 | 实时日志 | 完成 | 导出日志真机验证 |
| J2 | 级别可选 | 完成 | 降级不 reload（审计 13） |
| J3 | 暂停/清空/导出 | 完成 | |
| J4 | 自动脱敏 | 完成 | 含 passphrase、Authorization/Cookie 冒号形式、裸密钥（审计 8） |
| J5 | 日志行自增 id + 贴底跟随（审计 16） | 完成 | |

## K. 备份与同步

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| K1 | 本地全量备份/恢复 | 完成 | |
| K2 | WebDAV 同步 | 完成 | http 拒绝 Basic、上传强制加密（审计 7） |
| K3 | 备份加密 | 完成 | PBKDF2 + AES-256-GCM |
| K4 | 恢复前预览差异 | 完成 | 含安全字段旧→新 + 默认不导入 |
| K5 | 安全字段恢复策略（含订阅 URL 隔离，v1.0.2） | 完成 | `RestorePolicyTest` |

## L. 系统集成

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| L1 | 通知栏状态与快捷操作 | 完成 | |
| L2 | 快速设置磁贴 | 完成 | API29+ 才设置 subtitle；兼容旧 API |
| L3 | 桌面小部件 | 完成 | toggle 走独立非导出 receiver（审计 1） |
| L4 | 开机自启 | 完成 | BootReceiver exported=false，仅系统广播可触发 |
| L5 | 应用快捷方式 | 完成 | shortcuts.xml |
| L6 | 深链接开关代理 | 完成 | `yuybox://toggle|on|off` 等；确认弹窗 + 应用锁校验，未确认/未解锁不执行（v1.0.2） |

## M. 设置与更新

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| M1 | 主题浅/深/系统 + 动态取色 | 完成 | |
| M2 | 中文/英文 | 完成 | |
| M3 | 日志级别 | 完成 | 不触发 reload |
| M4 | 测速参数 | 完成 | |
| M5 | 订阅更新间隔 | 完成 | |
| M6 | 检查更新（仅正式版、严格更新） | 完成 | UpdateCheckerTest |

## N. 配置预览与错误定位

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| N1 | 查看生成配置（脱敏） | 完成 | ConfigPreviewScreen |
| N2 | 校验失败可读定位 | 完成 | ConfigMessage(path/message/hint) |

## O. 外观与体验

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| O1 | 顶栏 | 完成 | |
| O2 | 分组标签页 | 完成 | |
| O3 | 节点卡片 | 完成 | |
| O4 | 底部连接按钮与流量 | 完成 | 底栏只留顶边（审计 16） |
| O5 | 现代质感 | 完成 | 单层 YuyCard（1dp 描边、无阴影、Surface(onClick) 裁剪涟漪） |
| O6 | 深色模式 | 完成 | 浅/深截图验收 |
| O7 | 延迟颜色分级 | 完成 | 浅色档位对比度 ≥4.5:1（审计 16） |
| O8 | 无障碍尺寸/大字体 | 部分 | 大字体可用；未做无障碍全面审计 |

## P. 安全与合规

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| P1 | GPL-3.0 许可 | 完成 | LICENSE |
| P2 | 不复制 NekoBox 代码/素材 | 完成 | 全新实现 |
| P3 | 本地数据加密/备份加密 | 完成 | SecretCipher + BackupCrypto |
| P4 | 日志/配置/导出脱敏 | 完成 | ConfigRedactorTest |
| P5 | 应用锁/防截屏 | 完成 | PBKDF2 PIN + FLAG_SECURE |
| P6 | 测试只用假地址/假凭据 | 完成 | example.com / 198.51.100.x |
| P7 | 组件导出收敛（审计 1） | 完成 | `ManifestSecurityTest` |
| P8 | reload/reconnect 稳定性（审计 2/3/13） | 完成 | epoch + 新建 CommandClient + sessionMutex + 防抖 |

## Q. 性能与质量（目标）

| # | 功能 | 目标 | 状态 | 证据 |
|---|---|---|---|---|
| Q1 | 冷启动到可交互 | < 1.5s | 未验证 | 需真机/Redroid 实测 |
| Q2 | 5000 节点滚动 | 不卡顿 | 未验证 | LazyColumn + 稳定 key + 后台防抖过滤 |
| Q3 | 1000 节点配置生成 | < 500ms | 完成 | 单测实测 18ms（历史），现仍通过性能单测 |
| Q4 | 连接速度与状态反馈 | 尽快建立 | 部分 | 真机直连连接正常；无系统化基准 |
| Q5 | 断线自动重连/网络切换 | 自动 | 完成 | client 重连只降级遥测；有单测覆盖配置逻辑 |
| Q6 | 空闲功耗 | 无轮询 | 部分 | 状态间隔推送、日志有界；未实测 |
| Q7 | 吞吐损耗 | 量化 | 未验证 | 需测试节点 |
| Q8 | R8 + ABI 分包 | 三 ABI | 完成 | CI 签名 Release 各 ABI |
| Q9 | Baseline Profile | 启动优化 | 未做 | 当前无 baseline-prof |

## R. 验收硬性项

| # | 功能 | 状态 | 证据 |
|---|---|---|---|
| R1 | 按应用规则真命中 | 完成 | 真机日志 `router: found package name: …`（661 行） |
| R2 | 全局模式不静默吞规则 | 完成 | UI 提示 + 内置 ip_is_private/hijack-dns；单测覆盖 |
| R3 | Reality 连 Xray ≥26.9.8 | 未验证 | 无 Reality 服务端 |
| R4 | 链接解析逐协议单测 | 完成 | core-link 全部单测 |
| R5 | 出站 tag 唯一/缺失引用生成期拦截 | 完成 | ConfigGenerator 单测 |
| R6 | keystore 不入库/加密备份/verify/覆盖安装 | 完成 | 备份在私有目录；v1.0.0 → v1.0.1 签名包覆盖安装验证（数据保留，v1.0.1 版本 1019eda/5077036） |
| R7 | 导入→连接→出口 IP 变化→TCP/UDP/DNS | 完成 | 真机 v1.0.1：规则模式「日本大阪」VLESS，浏览器 ipwho.is 出口 103.204.172.80；日志 TUN TCP 294/DNS 86/outbound/vless 180；直连静置 60s 单次启动 |
| R8 | 负向测试 | 完成 | 单元测试覆盖错误节点/404/规则集缺失/非法配置；应用不崩溃 |
| R9 | 单元测试全过并汇报总数 | 完成 | 见 CI / PROGRESS |
| R10 | 签名 Release APK、仓库、文档 | 完成 | GitHub Actions + Release |
