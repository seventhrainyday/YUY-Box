# Xray golden（D 线合并后用 YUYBOX_UPDATE_GOLDEN=1 生成）

本目录由 `EngineGoldenTest` 读写，当前为占位，**尚未生成**。生成器（`XrayConfigGenerator`）合并后运行：

```bash
YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
```

然后人工复核 diff（proxySettings/dialerProxy 链式、XHTTP transport、VLESS Encryption 参数、REALITY/Vision flow、routing 引用）并提交。

| 文件 | 场景 | 生成器就绪前状态 |
|---|---|---|
| `chain-two-hop.json` | 两跳链式 `chain-first -> chain-exit`，选中 CHAIN 组，规则引用 `group:chain-main`；末跳出站通过 `proxySettings.tag`/`dialerProxy` 指向首跳 | 待生成（当前桩返回 ENGINE_NOT_CONFIGURED，用例 skipped） |
| `xhttp-vless-encryption.json` | VLESS + XHTTP + VLESS Encryption(mlkem768x25519plus) 与 VLESS Reality + Vision + Encryption 两个节点 | 待生成（同上） |

注意：夹具含假凭据（UUID/test-password/固定 base64 密钥），不得替换为真实节点。
