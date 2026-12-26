# sing-box golden（链式）

既有 4 个 sing-box golden 仍在上一级目录（`golden/*.json`）；`EngineGoldenTest.goldenSingboxReusesLegacyGolden`
直接复用 `golden/vless-reality-rule.json`，验证 `EngineConfigs` 新入口与旧 `ConfigGenerator` 输出逐字节一致。

本目录只放 A 线链式展开合并后新增的场景：

| 文件 | 场景 | 生成器就绪前状态 |
|---|---|---|
| `chain-two-hop.json` | 两跳链式 `chain-first -> chain-exit`，选中 CHAIN 组，规则引用 `group:chain-main`；末跳 `c_chainmain_1` 为 final，`detour` 指向首跳 `c_chainmain_0` | 待生成（A 线链式未合并时用例 skipped） |

A 线合并后运行（仅允许在人工复核 diff 后提交）：

```bash
YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
```

同时可加 `YUYBOX_DUMP_KERNEL_CONFIGS=1` 把三内核示例写到
`core-config/build/kernel-config-samples/`，供 `scripts/validate-kernel-configs.sh` 用官方二进制解析校验。
