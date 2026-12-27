# 验收证据目录（evidence）

主线做真机验收时按本目录约定存放证据；本目录默认只保留说明文件，不预置任何伪造/示例证据。

> **当前状态（2026-12-27）**：本目录尚无真机验收证据。代码/单测/golden、三 ABI AAR 与 Debug/Release APK 构建、
> 开发容器官方二进制解析（sing-box check / xray run -test / mihomo -t）已完成，但这些**不是真机证据**；
> 真机数据面因手机操控未开启/android_shell disabled/无 Redroid/无真实代理服务端而全部未执行（阻塞见 `ACCEPTANCE.md` 第 5 节）。
> 报告类文件（如 `kernel-config-validate.txt`、`apk-inventory.txt`）可作为补充证据归档，但不得用于把 `ACCEPTANCE.md` 条目改成 `通过`。
> 现有构建/校验记录：`evidence/2026-12-27/build-and-validation.md`（单测 410 历史记录、AAR/APK、官方二进制解析、真机阻塞；1.0.8 干净 clone 结果见该文件最终节）。

## 目录结构

```
evidence/<run-id>/
  run-meta.md                 # 设备、Android API、APK versionName/versionCode、SHA-256、ABI、commit/tag、操作人、时间
  apk-inventory.txt           # scripts/acceptance/apk-inventory.sh 输出
  <device-slug>/
    <item-id>/                # 例：SB-RU-IP、CH-XR-IP、SW-SB-MH、UP-1
      record.md               # 由 scripts/acceptance/evidence-template.md 复制填写
      steps.txt               # 实际步骤/命令
      screenshot-*.png
      log-export-*.txt        # 应用内导出的脱敏日志
      config-preview-*.txt    # 应用内配置预览（已脱敏）
      command-output.txt
```

`run-id` 建议 `YYYYMMDD-HHMMSS`（本地时间+时区）。`<item-id>` 与 `ACCEPTANCE.md` 表格首列一致。

## 隐私与安全

- 证据中不得出现真实密码、UUID、私钥、订阅 URL、真实节点 IP/域名、WebDAV 凭据、设备唯一标识；
- 需要展示节点时用脱敏别名（如“节点 A”“节点 B”）并注明；
- 应用内导出的日志/配置预览默认已脱敏，但仍需人工检查后再入库或外发；
- 大文件（原始 APK、完整 logcat）不入库；记录 SHA-256 与受控存储位置即可。

## 状态规则

- `未实测`：默认状态；只有本目录中有对应的实机证据且人工复核通过，才能在 `ACCEPTANCE.md` 改为 `通过`；
- `通过`：真机 + 证据 + 步骤/期望逐条满足（不能以单测/golden/配置解析替代）；
- `环境限制`：缺真实节点/服务端/设备/权限，必须写原因、已做替代验证、仍缺证据与复测条件；
- `失败` / `部分`：如实记录，不得回退成“通过”。

模板与操作说明见 `scripts/acceptance/README.md`、`scripts/acceptance/evidence-template.md`、`scripts/acceptance/checklist.md`。
