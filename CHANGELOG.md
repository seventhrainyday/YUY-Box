# 更新日志

## 1.0.7 (2026-12-27)

- **绕过大陆三核等价（A）**：Mihomo 生成 `GEOSITE,cn,DIRECT`/`GEOIP,cn,DIRECT,no-resolve` 与 `geodata-mode: true`；Xray 生成 `geosite:cn`/`geoip:cn` 直连路由并支持 GEOSITE/GEOIP 路由与 DNS 规则；sing-box 保持 `.srs`。三内核均随 APK 打包离线 `geosite.dat`/`geoip.dat`（Xray v26.9.30 官方，SHA256 校验），新增 `scripts/fetch-geodata.sh`，离线优先；Mihomo/Xray 国内域名 DNS 走直连（Mihomo 同时设置 fake-ip-filter geosite:cn）；规则顺序统一为局域网 → 绕过大陆 → 用户规则 → MATCH。新增三内核 `golden/.../bypass-cn.*` 与 `mihomo/global-mode.yaml`，官方 sing-box/xray/mihomo 解析校验通过。
- **Mihomo 模式/选中节点确定性（B）**：GLOBAL 模式显式生成 GLOBAL 组且首项为选中节点，规则模式不操作 GLOBAL；启动日志打印真实 mode/finalTag，GLOBAL 落地后记录选中出站；reload/冷启动/重启路径配置模式一致。
- **最近任务单卡片（C）**：`:restart` 跳板 `excludeFromRecents + noHistory + 独立 taskAffinity`，等旧进程退出后以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 复用主任务并 `finishAndRemoveTask()`。
- **Xray 可观测性（D）**：开启 `log.access`，XrayEngine 实时 tail `xray-access.log`/`xray-error.log` 进入应用日志（脱敏、分级）；stats 流量计数照常；不支持操作仍明确报错。
- **sing-box 控制通道（E）**：先启动/重载服务再订阅 CommandClient，reload 先 retire 旧 client；旧 epoch/重复/停止中的断连不再告警或重复重连，只重连 client，绝不重载隧道；新增 CommandClientPolicy 测试。
- **进程归属/FakeIP/连接拒绝（F）**：`FindConnectionOwner` 增加 procfs 回退，未知 owner 返回空 owner（不再刷 failed to search process）；sing-box FakeIP 持久化 cache_file 校验，Mihomo `store-fake-ip: true`；连接拒绝/超时日志分类带 outbound/target。
- **IPv6 显式化（G）**：设置/启动日志显式打印 IPv6 模式；关闭时明确为 “disabled by setting”，AAAA 空答是用户知情行为，默认值保持不变。
- **无直连泄漏窗口（H）**：Mihomo reload 保留 TUN fd（stop 不再关闭 VpnService TUN）；切内核先用独立 `:guard` 进程守卫 VPN 建立黑洞 TUN（fail-closed，30s 超时兜底），再结束旧进程/启动新内核；跳板等待旧进程真正退出。
- 版本 `1.0.7` / versionCode `10007`；签名 Release 三 ABI APK 通过 apksigner verify，可覆盖安装 1.0.6。

## 1.0.6 (2026-12-27)

- 持久化日志（files/logs，轮转 3 份、每行 flush、进程边界、UncaughtExceptionHandler、导出历史进程日志）、三内核 native 时序日志。
- 切内核进程重启方案（`:restart` 跳板）、冷启动 `ensureInitialized`、Mihomo TUN fd dup/stop 幂等 + Clash 遥测 stop 前退出、Xray `fakeDns` 格式修复与错误分类透传、Xray 显式 DNS 路由、证书 pin/链式组跳矩阵修正。

## 1.0.5 (2026-12-27)

- 启动闪退修复：启动时不再同时加载三个内核原生库（懒加载/按需初始化）。

## 1.0.4 (2026-12-27)

- 审计闭环：Mihomo GLOBAL 出站、Xray/Mihomo 默认 proxy 规则出站、exclude-self ALLOWLIST/失败中止、Xray remote DNS 显式路由、Mihomo WG 多地址报错、证书 pin/链式组跳矩阵修正。
