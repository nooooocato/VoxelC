# Implementation Plan: Priority 3.4 — Singleplayer Local `.mca` Offline Pre-Encoding into `.vclod` v4

*Baseline: `P3.3` (`lod_visual_rescue_and_zero_moat_handoff_20261210`) completed & archived. Governing rules: strictly isolate all `.mca` discovery, NBT scanning, stamp persistence, and `LANE_CODEC` orchestration inside `voxelc-adapter` (`0` `net.minecraft.*` / disk I/O in `voxelc-core`; strictly 1 pure-JDK `ConfigKey` in `voxelc-api`), `0` `.slang` or GPU/Vclod v4 ABI edits, `0` new CPU-hot threads (`<= clamp(P_phys - 3, 1, 4)`), never trigger world generation, follow strict TDD (`Red -> Green -> Refactor`), and preserve `P3.2`/`P3.3` Lane-4 `1% low` / GC / `<= 250 ms` shutdown baselines.*

---

## Phase 1: `ConfigKey.CLIPMAP_SP_PREBAKE`、`.mca` 8 KB 头部预过滤与 `mca_prebake_stamps.bin` 增量侧表（`FR-1`, `FR-4`, `FR-6` 基础）

*Goal: 建立零浪费的前置过滤器与运行时配置开关，确保不存在、未变化或联机状态下的候选区域产生 `0` 次 `IOWorker` 调用，且不改动 `.vclod` v4 磁盘格式。*

- [ ] Task: 在 `voxelc-api` 添加 `ConfigKey.CLIPMAP_SP_PREBAKE`（`clipmapLod.spPrebake`）并打通全链配置解析与持久化
  - [ ] 编写失败的 L0/L1 单测（`ConfigTableTest`、`RuntimeConfigSchemaTest`、`GsonConfigStoreTest`、`ArchitectureBoundaryGuardTest`）：断言 `ConfigKey.COUNT <= 64`、`CLIPMAP_SP_PREBAKE` 默认值 `1`、`Layers.RUNTIME` 运行时可改且不触发 `ARENA`/`REMESH`/`SAMPLER` 重载、以及 JSON 持久化往返一致
  - [ ] 在 `ConfigKey` 注册 `CLIPMAP_SP_PREBAKE` 并补齐 `GsonConfigStore` / `RuntimeConfigSchema` 关联验证，确认 L0/L1 全绿
- [ ] Task: 实现多维度 `.mca` 区域发现器、`.mca` 8 KB 头部解析器（存在偏移 + 逐列 `uint32` 时间戳）与 `McaPrebakeStampStore`（`16 B/region` `mca_prebake_stamps.bin`）及由近及远 Chebyshev 环扫描器
  - [ ] 编写失败的 L0 单测（`McaHeaderAndStampStoreTest`）：覆盖合成 `.mca` 8 KB 头解析（空槽/有数据槽/逐列时间戳）、`16 B/region` 侧表持久化往返、`resourcePackHash` / `VclodCodec.FORMAT_VERSION` 不匹配自动作废、不存在或未变动区域 `0` 命中、以及由近及远 Chebyshev 环排序与 `/tp` 原点重锚定
  - [ ] 在 `voxelc-adapter` 实现 `McaRegionHeaderReader`、`McaPrebakeStampStore` 与 `OutwardMcaRingScanner`（支持 Overworld / `DIM-1` / `DIM1` 及自定义维度 `DimensionType.getStorageFolder`），验证 L0 单测全绿
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, verify pure-Java L0/L1 gates and `ArchitectureBoundaryGuardTest` zero `voxelc-core` I/O leakage, and attach E2A verification git note)

---

## Phase 2: Win11 并发安全 `SelectiveScanner`、零 `LevelChunk` 解码与 `18³` Halo 宏烘焙（`FR-2`, `FR-3`）

*Goal: 打通 Windows 11 下与 `IntegratedServer` 完全无撕裂的只读选择性 NBT 扫描，零 `LevelChunk` 解码并复用 `P3.3` `MacroVoxelDownsampler` 产出与实况一致的 `VclodCodec` v4 区域。*

- [ ] Task: 实现基于 `StreamTagVisitor` 的 `SelectiveChunkNbtScanner` 与 `IOWorker` 并发限流桥接（`ChunkMap.chunkScanner().scanChunk`）
  - [ ] 编写失败的 L0 单测（`SelectiveChunkNbtScannerTest`）：构造含 `entities` / `block_entities` / `structures` / `block_ticks` 的合成 Chunk NBT，断言 (a) 仅解码 `DataVersion` / `Status` / `isLightOn` / `sections` 并跳过其余重字段；(b) 严格拒绝 `Status != "minecraft:full"` 或 `isLightOn == false` 的 `ProtoChunk`；(c) 仅当 `DataVersion < current` 时触发 DFU 回调；(d) 并发扫描严格封顶 `<= 2` 且 `serverPendingTasks > 0` 时暂停派发
  - [ ] 实现 `SelectiveChunkNbtScanner` 与受限 `McaChunkScanBridge`（严禁裸 `FileChannel` 读数据扇区、严禁触发 `create = true` 世界生成），验证 L0 单测全绿
- [ ] Task: 实现零 `LevelChunk` 的 `McaColumnDecoder` 与 `96`-列（`8×8` + `32` 四邻边界 + `32×32` 区域边界 LRU）`18³` Halo 宏烘焙流水线
  - [ ] 编写失败的 L0/L2 单测（`McaColumnDecoderAndPrebakeTest`）：验证 (a) 复用 `PalettedContainerFactory` + `Block.BLOCK_STATE_REGISTRY` 解码到轻量原始 `ColumnSnapshot`（`0` `LevelChunk`/`ProtoChunk` 对象）；(b) 缺失/非 `full` 边界正确设置 `residentCardinalMask` 且复用 `CowSectionSnapshot.resolveSkyLayer` 向上外推空天光；(c) 经 `P3.3` `MacroVoxelDownsampler` 生成的 `VclodCodec` v4 与等价实况快照结果字节/光学一致并写入 `VclodRegionDiskCache`；(d) 单批 `96` 列瞬时工作内存 `<= 8 MiB`
  - [ ] 实现 `McaColumnDecoder` 与 `McaRegionPrebaker`（严格复用 `P3.3` `MacroVoxelDownsampler` 与 `VclodRegionDiskCache.putDownsampledSection`），验证 L0/L2 单测全绿
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, verify `P3.3` parity and `<= 8 MiB` transient RAM tests, and attach E2A verification git note)

---

## Phase 3: `LANE_CODEC` 单飞调度、在线编辑保护、受限退场与可观测性（`FR-4`, `FR-5`, `FR-6`）

*Goal: 将离线预编码以最低优先级单飞方式并入现有 `<= 3`-核线程池，保证绝不覆盖玩家在线编辑、绝不干扰飞行帧率、退服 `<= 250 ms`，并提供轻量 F3 / Web Inspector 进度指标。*

- [ ] Task: 实现 `SingleplayerMcaPrebakeCoordinator` 并接入 `SectionExtractionWorkers.LANE_CODEC`、`VoxelCClientRuntime` 与 `ClientFramePipeline`
  - [ ] 编写失败的 L0/L2 集成测试（`SingleplayerMcaPrebakeCoordinatorTest`）：断言 (a) 仅单人生效（联机下 `0` 任务）；(b) 以单飞任务跑在 `SectionExtractionWorkers.LANE_CODEC`（零新增 CPU-hot 线程）；(c) 当 `TerrainCoordinator.queuedCount() > 0`、`pendingUploadCount() > 0`、`serverPendingTasks > 0`、飞行速度 `>= 12.0 m/s` 或 `.vclod` 脏区 `>= 75%` 时立即硬让步；(d) 在线加载列与 `liveEditedColumns` 永不被磁盘 `.mca` 覆盖；(e) 运行时将 `CLIPMAP_SP_PREBAKE` 置 `0`、切维度或 `close()` 在 `<= 250 ms` 内安全中止且无残留状态
  - [ ] 落地 `SingleplayerMcaPrebakeCoordinator`、`SectionExtractionWorkers` `LANE_CODEC` 单飞入口、`CowSectionStreamDriver` `liveEditedColumns` 联动以及 `ClientFramePipeline` / `VoxelCClientRuntime` 生命周期接线，验证 L0/L2 全绿
- [ ] Task: 接入零分配原子可观测指标至 F3 详细 HUD 与 Web Inspector `/api/telemetry`
  - [ ] 编写失败的 L0/L2 单测（`FrameTelemetry` / `WebInspectorApiTest` / `HotPathZeroAllocIntegrationTest`）：断言 `spPrebakeActive`、`spPrebakeBakedRegions`、`spPrebakeQueuedRegions`、`spPrebakeSkippedProtoChunks` 准确上报且热路径维持 `0 B` 每帧堆分配
  - [ ] 完成 F3 HUD（详细模式）与 `/api/telemetry` 接线并验证 L0/L2 全绿
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, verify `<= 3`-core thread census, `0 B` hot-path alloc, and `<= 250 ms` `close()` teardown tests, and attach E2A verification git note)

---

## Phase 4: 实机冷缓存/热重进验证（Lane 2 & Lane 4）、代码健康审计与终审交付

*Goal: 在真实 GTX 1070 单人存档上验证“零飞行秒铺地平线”、热重进 `0` 冗余扫描与 `1% low` 零退化，交付 Track E2E 清单迎接 `conductor-review` 与归档（随后解冻 `P3.5`）。*

- [ ] Task: 执行 Lane-2 `runClientVvl` 单人冷/热缓存实机验证与 Lane-4 无 VVL `e2a-live` 性能回归验证
  - [ ] Lane-2（`runClientVvl`）：在持久化 `voxelc_autotest_terrain` 上先清空 `r.*.vclod` 与 `mca_prebake_stamps.bin`，进档不飞行验证周边已有 `.mca` 自动铺开 `RD = 13..64+` 地平线、`0` VVL 错误、`0` `ProtoChunk` 黑洞、`0` 触发未探索区域世界生成、`0` 覆盖在线方块编辑；验证二次热进档 `0` 次 `.mca` 扫描与运行时关闭 `clipmapLod.spPrebake = false` 干净停机
  - [ ] Lane-4（`java tools/VoxelCDebugCli.java e2a-live --mode warm` + `verify-verdict`）：验证单人预编码开启下 `1% low`、主机 RT p99、GC 分配（`<= 150 MB/s`）、`<= 3`-核线程普查、`.vclod` write-amp（`<= 3×`）与 `<= 250 ms` 退服耗时均不逊于 `P3.3` 基线
- [ ] Task: 刷新代码健康雷达与分支覆盖审计
  - [ ] 运行 `./gradlew build`、`./gradlew repoAtlas`、`./gradlew coverageReport` 与 8 模块 `npx jscpd < 3%`，审阅变更文件分支覆盖率（Tier-1 目标 `> 80%`）、确认 `0` `voxelc-core` 泄漏、零新建 `>= 800L` 大类及 `0` 包循环
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present Track E2E Verification Checklist to user, await explicit confirmation, attach E2A verification git note, and prepare for `conductor-review` & archival to unfreeze `P3.5`)
