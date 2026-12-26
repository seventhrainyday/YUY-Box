# Mihomo golden（C 线合并后用 YUYBOX_UPDATE_GOLDEN=1 生成）

本目录由 `EngineGoldenTest` 读写，当前为占位，**尚未生成**。生成器（`MihomoConfigGenerator`）合并后运行：

```bash
YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
```

然后人工复核 diff（节点字段、dialer-proxy 链式、规则集/provider 引用、MATCH 兜底）并提交。

| 文件 | 场景 | 生成器就绪前状态 |
|---|---|---|
| `chain-two-hop.yaml` | 两跳链式 `chain-first -> chain-exit`，选中 CHAIN 组，规则引用 `group:chain-main`；末跳为出口，`dialer-proxy` 指向首跳 | 待生成（当前桩返回 ENGINE_NOT_CONFIGURED，用例 skipped） |
| `clash-import-ruleset.yaml` | Clash 订阅夹具（`fixtures/clash-subscription.example.yaml` 的 3 个 proxies）导入后生成，含 geosite-cn/geoip-cn 规则集分流与 selector 组 | 待生成（同上） |

注意：夹具含假凭据（UUID/test-password/固定 base64 密钥），不得替换为真实节点。
