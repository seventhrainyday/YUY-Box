# 单项验收证据记录模板

> 复制本文件为 `evidence/<run-id>/<device-slug>/<item-id>/record.md` 并填写。没有原始证据的项保持 `未实测`，不得凭代码路径/单测/golden 改为 `通过`。

## 基本信息

- item-id：
- 验收项（ACCEPTANCE.md 章节）：
- run-id：
- 日期/时间（含时区）：
- 操作人：
- 设备型号 / Android API / 构建指纹：
- 应用 versionName（versionCode）：
- APK 路径 / ABI / SHA-256：
- commit / tag：
- 当前内核与版本（sing-box 1.14.12 / Mihomo v1.19.36 / Xray v26.12.22）：
- 路由模式（全局 / 规则 / 直连）：
- 节点/链式组（脱敏标识；不含凭据与真实地址）：
- 服务端/测试目标（脱敏，如节点 A=前端、节点 B=落地）：

## 已有补充证据（只作参考，不替代本项真机实测）

- 相关单测/golden：
- 官方二进制配置解析（`sing-box check` / `xray run -test` / `mihomo -t`，开发容器结果）：
- AAR/APK 构建/签名信息（体积、SHA-256、ABI）：
- 手机操控/设备/服务端阻塞（如适用）：

## 执行步骤（实际执行的命令/操作，逐条）

1.
2.
3.

## 期望（摘自 ACCEPTANCE.md）

-

## 实际结果

-

## 证据文件清单

| 类型 | 相对路径 | 说明 / 是否脱敏 |
|---|---|---|
| 截图 | `screenshot-*.png` | |
| 导出日志 | `log-export-*.txt` | |
| 配置预览 | `config-preview-*.txt` | |
| 命令输出 | `command-output.txt` | |
| 其它 | | |

## 判定

- 状态：`未实测` / `通过` / `失败` / `部分` / `环境限制`
- 判定理由（对照期望逐条说明）：
- 未覆盖项 / 环境限制：
- 复测条件：
- 复核人 / 日期：
