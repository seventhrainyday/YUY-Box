# Mihomo golden

本目录由 `EngineGoldenTest` 读写。生成器（`MihomoConfigGenerator`）已合并，以下 golden 已生成并通过容器
`EngineGoldenTest`（2026-12-27，来源 `evidence/2026-12-27/build-and-validation.md`）。

| 文件 | 场景 |
|---|---|
| `chain-two-hop.yaml` | 两跳链式 `chain-first -> chain-exit`，选中 CHAIN 组，规则引用 `group:chain-main`；末跳为出口，`dialer-proxy` 指向首跳 |
| `clash-import-ruleset.yaml` | Clash 订阅夹具（`fixtures/clash-subscription.example.yaml` 的 3 个 proxies）经 `SubscriptionParser` 导入/SID 重映射后生成，含 `GEOSITE,cn`/`GEOIP,cn` 规则分流与 `select` 组 |

官方二进制解析（开发容器，非真机）：`mihomo -t` 对上述两个 YAML 均 `test is successful`（v1.19.0，含 GeoSite/MMDB）。

仅允许在人工复核 diff 后更新 golden：

```bash
YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
```

注意：夹具含假凭据（UUID/test-password/固定 base64 密钥），不得替换为真实节点。
