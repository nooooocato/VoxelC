# Implementation Plan: Priority 3.3 — LOD Visual Rescue, Vanilla-RD Cylindrical Boundary, Zero-Moat Atomic Handoff & Zero-ABI Per-Face Macro Lighting

*Baseline: `1b7d7ce4` (`world_streaming_lod_v4_20261203` & `host_perf_and_streaming_stabilization_20261209` archived). Governing rules: preserve 100% of `P3.2` host/GPU performance chassis, keep `QuadData` at `8 B` and `SectionMeta` at `64 B` (`0 B` ABI growth, `Local Memory == 0 B`, hot VGPR `<= 64`), keep `ClientCaptureService` frozen `< 800L`, follow strict TDD (`Red -> Green -> Refactor`), and enforce 4-lane verification isolation (Lanes 1–3 for correctness/VVL/SyncVal; Lane 4 VVL-free `e2a-live` for performance).*

---

## Phase 1: 严格 2D 圆柱视距边界（`FR-1`）与 GPU-Commit 零护城河原子交接（`FR-2`） [checkpoint: 41e8ee5]

*Goal: 立刻救活整个中景并消除“原版↔地平线空白护城河”——把 `LOD >= 1` 严格推到游戏设置视距（Vanilla RD）之外（高空 `Y=200..400` 脚下稳住 `LOD 0`），并让 `.vclod` 代理仅在实况 `LOD 0` 真正提交到 GPU 槽位后才原子退场。*

- [x] Task: 实现 2D XZ 圆柱 `R0_xz >= vanillaRdBlocks` 边界与视距外真实 `1m` 特征像素误差环半径（`LodParameterSolver`、`ClipmapLodManager`、`WorldStreamingScheduler`、`ClientFramePipeline`） bd16030
  - [x] 编写失败的 L0 单测（`LodParameterSolverTest`、`ClipmapLodAndDownsamplerTest`、`WorldStreamingAndSnapshotTest`）：覆盖 `1080p/90°` 与 `1440p/70°` × `RD = 12/16/32` × `Y = 64/200/400`，断言 Vanilla RD 内 `0` 个 `LOD >= 1` 区块、高空脚下 `R0_xz` 不归零、视距外按 `1m` 特征误差 + `>= 32m` 滞回单调展开 `LOD 1/2/3`
  - [x] 改造 `LodParameterSolver` / `ClipmapLodManager` / `WorldStreamingScheduler` 接入有效 Vanilla RD 圆柱下限与视距外 3D 环选级，并验证 L0/L2 单测全绿
- [x] Task: 改造 `VclodHorizonStreamer` 与 `CowSectionStreamDriver` 实现 GPU-Commit 原子交接、删除 `:342` `skyLight == 0` 整列跳过，并消除 `0.3 ms/f` 卸载预算饱和导致的静默空洞 41e8ee5
  - [x] 编写失败的 L0/L2 单测（`VclodHorizonStreamerCallbackTest`、`CowSnapshotAndStreamingBridgeTest`）：断言 (a) `onLiveChunkLoaded` 绝不早于 `LOD 0` GPU 槽位提交撤下 `.vclod`（重访与 `/tp` 均 `0` 帧护城河）；(b) 顶部含洞穴/零天光条目的列不被整列跳过；(c) 卸载预算耗尽时保活既有宏槽位或有界重试而不遗留永久空洞；(d) 热路径保持 `0 B` 稳态分配
  - [x] 落地 GPU-Commit 原子切换状态机、移除 `:342` 整列过滤并加固卸载交接，验证 L0/L2 全绿
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, Lane-2 `runClientVvl` verifying `0` `LOD >= 1` inside Vanilla RD across ground/`Y=200`/`Y=400` and `0` revisit/TP moat frames, and attach E2A verification git note)

---

## Phase 2: 单调表层投票、`blendW` 修复、竹子/树冠保真（`FR-3`）与水密跨 LOD 边界/裙边（`FR-4`） [checkpoint: 01d542a]

*Goal: 物理删除双烘焙器 `foldLod1ToLod2IntoScratch`，改为暴露表层投票 + 单调 `LOD 1..3` 聚合 + `100%` 实心边界剔除 + 1 格悬崖/岸线裙边，彻底消灭草地变土、竹子“有->无->有”跳变、秃冠歪树与山坡/山洞/海岸镂空。*

- [x] Task: 删除 `foldLod1ToLod2IntoScratch`、落地暴露表层投票与 `blit_voxel.slang:347` `blendW` 修复，并修补 `BambooStalkBlock` 分类与单调树冠/树干保活规则 b0a6698
  - [x] 编写失败的 L0/L1 单测（`ClipmapLodAndDownsamplerTest`、`MacroLodZeroAllocFoldTest`、descriptor baker & shader contract tests）：断言 (a) 地下 48 块泥土/石头对草地顶面投票权重为 `0`（`LOD 1..3` 草地保持绿色）；(b) `blit_voxel.slang` 对 `BIOME_TINTED` 植被按真实覆盖度 `w` 渐进混合而非 `blendW = 1.0` 抹平贴图；(c) 竹子、树冠、树干满足严格单调性（`LOD k` 存活则 `LOD k-1` 必存活，`0` `ON -> OFF -> ON` 翻转）且孤立细干不膨胀为 `4m/8m` 粗柱；(d) 线程局部 SoA 保持 `0 B` 稳态分配且 `MacroCellAggregator` 删除冗余折叠后显著瘦身（`< 700L`）
  - [x] 物理删除 `foldLod1ToLod2IntoScratch`，在 `MacroCellAggregator` 落地暴露表层投票与单调聚合、在 `BlockStateDescriptorBaker` 修复 `BambooStalkBlock` 分类、在 `blit_voxel.slang:347` 修复 `blendW`，并验证 L0/L1/L2 全绿
- [x] Task: 改造 `MacroSectionMesher` 水密跨 LOD 边界——删除 `50%` `isHaloOccluded`、删除 `maxSkyLight == 0` 杀山洞与 `isCoveredAboveForUnloadedBorder`，落地 `100%` 实心边界剔除、悬崖/岸线 `1`-cell 向下裙边与水陆岸线统一 01d542a
  - [x] 编写失败的 L0 单测（`ClipmapLodAndDownsamplerTest`）：构造 45° 斜坡、地下山洞/峡谷（`maxSkyLight == 0`）、未加载邻块悬崖边界及 `LOD 0/1/2/3` 海岸线快照，断言 `0` 边界透空面同时深层全埋藏岩体依然保持 `0`-quad 剔除
  - [x] 在 `MacroSectionMesher` 实施 `100%` `FULL_OPAQUE_CUBE`（或同类流体/玻璃）细邻域剔除条件、移除 3 处镂空短路并添加暴露悬崖/岸线 `1`-cell 向下裙边，验证 L0/L2 全绿
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, `./gradlew gpuSmoke`, Lane-2 `runClientVvl` checking grass/forest/beach `ΔE`, `0` slope/cave/shoreline holes & bamboo/tree monotonicity, and attach E2A verification git note)

---

## Phase 3: 零 ABI 逐面中远景光照（`FR-5`）与旧 `.vclod` 缓存自动失效 [checkpoint: 1a0689c]

*Goal: 严守 `8 B QuadData` 零膨胀，`LOD >= 1` 复用原本重复塞 4 遍 2-bit `ao` 的 `word0[30:23]` 存逐面 `(sky4 << 4) | blk4`、空闲位 `word1[23:22]` 存 `porosityAo2`，同步升级 `VclodCodec` 格式版本自动失效旧盘缓存，彻底找回中远景树荫、洞口、悬崖与夜晚火把明暗层次。*

- [x] Task: 落地 `QuadData` / `MacroSectionMesher` / `v2_types.slang` / `blit_voxel.slang` / `debug_blit.slang` 零 ABI 逐面光照编解码，并升级 `VclodCodec.FORMAT_VERSION = 4` 自动作废旧盘 v3 缓存 1a0689c
  - [x] 编写失败的 L0/L1 契约单测（`QuadDataTest`、`ClipmapLodAndDownsamplerTest`、`ClipmapAndVclodT0InvariantTest`、`ShaderStructLayoutParityTest`、`ShaderStaticMetricsReportTest`）：断言 (a) 全部 `4,096` 组合下 `(sky4, blk4, porosityAo2, topDrop4)` 在 `word0[30:23]` + `word1[23:18]` 无损编解码；(b) `LOD == 0` 4-corner AO 与 `uLightGridWords` 零改动；(c) `packS0Key` 纳入逐面光照后均匀海面/平原仍最大贪心合并，树荫/洞口/火把保留光照边界；(d) `VclodCodec` 拒绝并清理旧 v3 盘文件；(e) `QuadData == 8 B`、`0/0` spill、`Local Memory == 0 B`、热 Pass `<= 64` VGPR
  - [x] 实现 `QuadData` / `MacroSectionMesher` / `VclodCodec` 及 `v2_types.slang` / `blit_voxel.slang` / `debug_blit.slang` 逐面光照编解码，验证 L0/L1/L2 与 `./gradlew gpuSmoke` 全绿
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, `./gradlew gpuSmoke`, Lane-2 `runClientVvl` + Lane-3 `runClientSyncVal` verifying non-flat canopy/cliff/cave/night-village light contrast & `0` VVL/SyncVal/spill errors, and attach E2A verification git note)

---

## Phase 4: 玩家场景视觉预言机（`FR-6`）、4 轨全量签收与终审交付

*Goal: 将 6 大视觉与连续性不变量固化为 dev-only 自动化防回归预言机（保持 `ClientCaptureService < 800L` 与 `0 B` 发布泄漏），完成全套 4 轨实机验证（含 Lane-4 `e2a-live` 证明 `P3.2` 性能零回退），并交付用户 Track E2E 清单迎接 `conductor-review`。*

- [x] Task: 在 `voxelc-debug-core` 与 `tools/ProbeCommand.java` 中落地 `P3.3` 玩家场景视觉/连续性预言机（保持 `ClientCaptureService` 冻结 `< 800L`） 91cdf8c
  - [x] 编写失败的 L0 单测（`voxelc-debug-core`）：覆盖视距内 `LOD >= 1` 检出、重访/TP 护城河检出、跨 LOD 单调性违规检出、斜坡/山洞/海岸镂空检出、草地/森林/海滩色差 `ΔE` 检出与 `LOD 1..3` 逐面光照方差检出
  - [x] 实现评估器与 `ProbeCommand` 编排入口，验证 L0/L2 单测全绿且发布 JAR `0 B` debug 泄漏
- [~] Task: 执行 4 轨全量实机签收与代码健康审计
  - [ ] 跑通 Lane-1 `./gradlew gpuSmoke`、Lane-2 `runClientVvl`（`e2a-run` + `T0/B1–B3` + `P3.3` 玩家预言机覆盖 `1080p/90°` & `1440p/70°` × `RD=12/16/32` × ground/`Y=200`/`Y=400`）、Lane-3 `runClientSyncVal`（`0` `SYNC-*`）以及 Lane-4 VVL-free `java tools/VoxelCDebugCli.java e2a-live --mode warm` + `verify-verdict`（核实主机 RT / `1% low` / GC / write-amp / exit 不逊于 `P3.2` 基线）
  - [ ] 刷新 `./gradlew repoAtlas` 与 `./gradlew coverageReport` 并运行 8 模块 `npx jscpd < 3%`，审阅变更文件分支覆盖率（Tier-1 目标 `> 80%`）及 `large-files.md`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present Track E2E Verification Checklist to user, await explicit confirmation, attach E2A verification git note, and prepare for `conductor-review` & archival before `P3.4` / `P3.5`)
