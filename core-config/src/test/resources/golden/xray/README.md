# Xray golden

本目录由 `EngineGoldenTest` 读写。生成器（`XrayConfigGenerator`）已合并，以下 golden 已生成并通过容器
`EngineGoldenTest`（2026-12-27，来源 `evidence/2026-12-27/build-and-validation.md`）。

| 文件 | 场景 |
|---|---|
| `chain-two-hop.json` | 两跳链式 `chain-first -> chain-exit`，选中 CHAIN 组，规则引用 `group:chain-main`；末跳出站通过 `streamSettings.sockopt.dialerProxy` 指向首跳（v26.9.30 已移除 outbound `proxySettings`） |
| `xhttp-vless-encryption.json` | VLESS + XHTTP + VLESS Encryption（`mlkem768x25519plus.native.0rtt.<base64url key>`）与 VLESS Reality + Vision + Encryption 两个节点 |

官方二进制解析（开发容器，非真机）：`xray run -test` 对上述两个 JSON 均 `Configuration OK.`（Xray 26.9.30 b26a91d）。

仅允许在人工复核 diff 后更新 golden：

```bash
YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
```

注意：夹具含假凭据（UUID/test-password/固定 base64 密钥），不得替换为真实节点。
