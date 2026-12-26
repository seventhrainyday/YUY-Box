# sing-box golden（链式）

既有 4 个 sing-box golden 仍在上一级目录（`golden/*.json`）；`EngineGoldenTest.goldenSingboxReusesLegacyGolden`
直接复用 `golden/vless-reality-rule.json`，验证 `EngineConfigs` 新入口与旧 `ConfigGenerator` 输出逐字节一致。

本目录放链式展开新增场景（已生成并通过容器 `EngineGoldenTest`，2026-12-27）：

| 文件 | 场景 |
|---|---|
| `chain-two-hop.json` | 两跳链式 `chain-first -> chain-exit`，选中 CHAIN 组，规则引用 `group:chain-main`；末跳 `c_chainmain_1` 为 final，`detour` 指向首跳 `c_chainmain_0` |

官方二进制解析（开发容器，非真机）：`sing-box check` 对本文件通过。

仅允许在人工复核 diff 后更新 golden：

```bash
YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
```

同时可加 `YUYBOX_DUMP_KERNEL_CONFIGS=1` 把三内核示例写到
`core-config/build/kernel-config-samples/`，供 `scripts/validate-kernel-configs.sh` 用官方二进制解析校验（该脚本不替代真机验收）。
