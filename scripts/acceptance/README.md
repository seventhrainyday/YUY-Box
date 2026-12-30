# 验收执行辅助（scripts/acceptance）

本目录只放**验收执行与取证辅助**，判定标准、逐项步骤和状态表在仓库根 `ACCEPTANCE.md`。

原则：

- 只有真机实测 + 可复核证据才允许把 `ACCEPTANCE.md` 的状态从 `未实测` 改为 `通过`；
- 单测、golden、`scripts/validate-kernel-configs.sh` 的官方二进制解析校验都只是**补充证据**，不替代连通性验收；
- 任何脚本缺少工具/文件时输出 `SKIP` 并说明原因，不伪造字段、不把 SKIP 写成 PASS；
- 日志、配置预览、截图入库或外发前必须脱敏（凭据、真实节点地址、订阅 URL、设备标识）。

## 当前状态（2026-12-27，供执行者核对）

- 代码/单测/golden、三 ABI AAR 与 Debug/Release APK 构建已在 yuybox-dev 容器完成；
  开发容器已执行官方二进制解析：`sing-box check` 通过、`xray run -test` 对链式与 XHTTP golden 均 `Configuration OK`、
  `mihomo -t` 对链式与 Clash 导入 golden 均 `test successful`（含 GeoSite/MMDB）。**这些都不是真机验收证据。**
- **真机数据面尚未执行**：`ACCEPTANCE.md` 3.1–3.9 全部真机条目保持 `未实测`。阻塞原因见 `ACCEPTANCE.md` 第 5 节：
  手机无障碍“DSH 手机操控”未开启、`mcp__phone__android_shell` disabled、`mcp__phone__open` 被停止，无法自动安装/操作 APK；
  无 Redroid；开发容器无真实代理服务端（含 XHTTP/VLESS Encryption/REALITY 与两跳链式服务端）。
- `evidence/` 目前没有真机证据；官方二进制解析报告也尚未归档。不要把构建/单测/解析结果写进 `ACCEPTANCE.md` 的“通过”。

## 脚本

### A1 失败轮系统快照

在失败后尽快从应用导出该轮日志，然后执行（需要 Python 3.9+ 与 ADB）：

```bash
python3 scripts/acceptance/collect-startup-evidence.py \
  /controlled/new-failure-round /controlled/app-export.txt --serial DEVICE_SERIAL
```

默认包名为 `com.yuybox.app`；调试包用 `--package com.yuybox.app.debug`。全程显式绑定同一 ADB serial；logcat 仅取 main/system/crash 中明确列出的 App 和系统生命周期标签、末尾 3000 行，其他标签静默，不采全量缓冲。另读应用服务 dumpsys、包信息和设备 API/ABI；不会清空日志、启动/停止服务或重现故障。请在采集前保留现场，记录实际操作时间、已安装 APK 的 SHA-256/候选提交，以及日志导出与采集之间的时间差。目录必须新建且在仓库外，权限 0700、文件 0600。

`collection.json` 保存每条命令的起止时间、退出码和文件摘要；命令失败、缺工具、空输出、设备未授权或超时均为不完整并退出非零，超时已有输出仍保留。API 必须为正整数，ABI 必须为已知 Android ABI，包快照须包含与目标包名精确匹配的 `Package [包名] (...)` 记录；退出码为零的报错文本或其他包的记录不能算收齐。收齐文件只表示采集完成，验收状态始终 `UNVERIFIED`。checkout commit 不能证明已安装 APK 或导出日志属于该提交；必须人工关联同机同失败轮。logcat 可能已轮转，缺少 onStartCommand 不足以判断 Intent 丢失。原始文件包含隐私，必须在受控位置审阅、脱敏后再分享，不直接入库。

包记录还必须包含正整数 versionCode 和用户 installed=true；只有记录头或卸载残留不能算收齐。采集清单固定标记 `sharing=BLOCKED_UNSCANNED`。在仓库外制作人工脱敏副本，分享或入库前执行：

```bash
python3 scripts/acceptance/collect-startup-evidence.py --check-share /controlled/redacted-staging
```

扫描命中凭据、非示例地址端口、SSH 地址或无法完整读取的内容即退出非零；空目录、符号链接（含祖先目录）、特殊文件及非 UTF8 同样拒绝。所有文件都扫描，build 目录和伪装后缀不豁免；失败不打印匹配原文。扫描通过只适用于当时的副本，后续修改须重扫；仍需人工检查设备标识、真实域名等隐私，不能据此宣称 A1 验收通过。

### 1. `apk-inventory.sh` — APK 事实清单

```bash
scripts/acceptance/apk-inventory.sh app/build/outputs/apk/release/*.apk \
  | tee evidence/<run-id>/apk-inventory.txt
```

输出每个 APK 的路径、字节数、MiB、SHA-256、`aapt2`/`aapt` 的 package 行、ABI 列表、`apksigner` 校验摘要。
`aapt2`/`aapt`/`apksigner`/`unzip` 缺失时对应字段输出 `SKIP`。

### 2. `log-evidence-summary.sh` — 导出日志计数

```bash
scripts/acceptance/log-evidence-summary.sh evidence/<run-id>/*.txt \
  | tee evidence/<run-id>/log-summary.txt
```

统计内核名、start/reload/stop、TUN、outbound/inbound、按应用、FakeIP、DNS 等标记行数，并打印前几条内核相关行。
**它只是人工核对辅助**：计数行数不等于事件次数，且不同内核日志措辞不同；必须结合日志原文逐项判读。

### 3. `evidence-template.md` — 单项证据记录模板

每个验收项复制一份，填 `run-id/设备/APK/commit/步骤/实际结果/证据文件/状态/限制`。没有原始证据的项保持 `未实测`。

### 4. 配置外部解析与构建证据（补充，不判定真机通过）

- 官方二进制解析：`SINGBOX_BIN=… MIHOMO_BIN=… XRAY_BIN=… scripts/validate-kernel-configs.sh --golden \
  --report evidence/<run-id>/kernel-config-validate.txt`
  （缺失二进制会 SKIP 且退出码非 0；当前开发容器结果见上，报告待归档）；
- APK 事实清单用 `apk-inventory.sh`；AAR/APK 体积、SHA-256、签名/ABI 证据见 `ACCEPTANCE.md` 1.1 与构建日志。

## 证据目录约定

建议放在仓库外或受控存储；如需随仓库保存，放 `evidence/`（见 `evidence/README.md`）：

```
evidence/<run-id>/
  run-meta.md                 # 设备、Android、APK sha256、ABI、版本、commit/tag、操作人、时间
  apk-inventory.txt
  <device-slug>/
    <item-id>/                # 例：SB-RU-IP、CH-XR-IP、SW-SB-2-MH
      steps.txt               # 实际执行的步骤/命令
      screenshot-*.png
      log-export-*.txt        # 应用内导出的脱敏日志
      config-preview-*.txt    # 应用内配置预览（已脱敏）
      command-output.txt      # 如 adb install -r / ipwho.is 输出
```

`ACCEPTANCE.md` 的“证据路径”列使用 `evidence/TBD/<item-id>/` 占位；验收完成后替换为实际路径并补齐 `run-meta.md`。

## 哪些证据必须包含

- **设备与版本**：机型、Android API、APK versionName/versionCode、APK SHA-256、ABI、commit/tag；
- **内核**：每个内核启动日志头（名称+钉版版本），当前选择的内核与切换动作；
- **网络**：出口 IP 页面截图/命令输出、访问成功截图、内核日志中的入站/出站/规则命中行；
- **负向**：错误弹窗/错误码/错误路径 + “没有启动/没有直连兜底”的证据（无 started 行、无流量）；
- **覆盖安装**：安装前后版本、`adb install -r`/安装结果、数据页面截图（节点/分组/规则/订阅/设置/应用锁/备份文件）；
- **隐私**：不出现真实密码、UUID、订阅 URL、真实服务器地址；若必须出现，先脱敏并注明脱敏方式。

## 与主线协作

本线（G）只提供文档、测试与脚本；真机取证、APK 安装、官方二进制下载与运行由主线执行。
`scripts/validate-kernel-configs.sh` 的用法和退出码见脚本头部注释与 `ACCEPTANCE.md` 第 6 节。
