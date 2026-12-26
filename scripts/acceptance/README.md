# 验收执行辅助（scripts/acceptance）

本目录只放**验收执行与取证辅助**，判定标准、逐项步骤和状态表在仓库根 `ACCEPTANCE.md`。

原则：

- 只有真机实测 + 可复核证据才允许把 `ACCEPTANCE.md` 的状态从 `未实测` 改为 `通过`；
- 单测、golden、`scripts/validate-kernel-configs.sh` 的官方二进制解析校验都只是**补充证据**，不替代连通性验收；
- 任何脚本缺少工具/文件时输出 `SKIP` 并说明原因，不伪造字段、不把 SKIP 写成 PASS；
- 日志、配置预览、截图入库或外发前必须脱敏（凭据、真实节点地址、订阅 URL、设备标识）。

## 脚本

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
`scripts/validate-kernel-configs.sh` 的用法和退出码见脚本头部注释与 `ACCEPTANCE.md` 第 7 节。
