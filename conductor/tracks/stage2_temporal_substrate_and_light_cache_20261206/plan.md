# Implementation Plan: Stage 2 — Universal Temporal Reprojection Substrate, Declarative Ping-Pong History SDK, Cross-Frame Smooth Light Cache, and Motion-Aware Hi-Z Gating

## Phase 1: `TemporalUniforms`（`Set 0 binding 20` `ConstantBuffer`）落地并对接既有 `worldFrame16` / `SectionMeta.+28`
*Goal: 在不改动 `336B FrameUniforms` 与既有 `64B SectionMeta.+28 packedModifyStamps` 的前提下，于 `EngineGlobalDescriptorSet` `Set 0 binding 20`（`COUNT = 21`）绑定三缓冲 `ConstantBuffer<TemporalUniforms>`（含 `VK_ACCESS_2_UNIFORM_READ_BIT`）。*

- [ ] Task: 建立 `176B TemporalUniformsLayout`、高精度 `currToPrevCamDelta` 求解器与 `Set 0 binding 20`（`uTemporal` `UNIFORM_BUFFER`）全局绑定（直接读取 `VmaVulkanRuntime.worldFrame16`）
  - [ ] 编写失败测试（`TemporalUniformsLayoutTest`、`ShaderStructLayoutParityTest`、`ShaderDescriptorBindingParityTest`、`TemporalStateTrackerTest`）：校验 `176B` 偏移对齐、边境之地 `±30,000,000` 亚毫米级相对位移精度、切世界/改分辨率/瞬移 `> 64m`/`F9` 首帧清零 `TEMPORAL_HISTORY_VALID`，以及 `F10` 强制 `worldSeedSalt = 0`
  - [ ] 实现 `TemporalUniformsLayout.java` 与 `v2_types.slang` `TemporalUniforms`，在 `ViewportResourceSet.FrameRings`、`EngineGraphResource`（`U_TEMPORAL`, **`Set 0 binding 20`**）、`EngineGlobalDescriptorSet` 与 `common/frame_bindings.slang` 以 `ConstantBuffer<TemporalUniforms>` 完成绑定
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、`ShaderStaticMetricsReportTest` 与 `ThreadMXBean` `0 B` 稳态分配检查，确认新增 `Set 0` 绑定零泄漏、零溢出

## Phase 2: `RenderGraph` 声明式 `prev_` Ping-Pong 历史资源底座与公开 Slang 重投影 SDK
*Goal: 实现机制与策略完全解耦的按需双缓冲历史分配器与 `VulkanSync2` 跨帧屏障转换，并在 `api/voxelc_api.slang` 公开三流通吃的无状态重投影校验 SDK。*

- [ ] Task: 实现 `RenderGraph` 基于存活分析的 `"prev_<name>"` 自动双缓冲升级与 `VulkanSync2` 跨帧布局流转
  - [ ] 编写失败测试（`RenderGraphPingPongHistoryTest`、`RuntimeResourceStateTrackerTest`、`ViewportResourceSetTest`）：验证不改 `ShaderPackHookDescriptor` 签名下，声明读取 `"prev_custom_colortex0..7"` 或 `"prev_light_history"` 自动分配 `(Curr, Prev)` 双槽并生成 `GENERAL -> SHADER_READ_ONLY_OPTIMAL` 屏障，未声明 `"prev_"` 时仅分配单槽（`0` 额外显存），且手部子图在主世界帧末安全复用退役 `Prev` `visBuffer` 不污染下一帧历史读取
  - [ ] 升级 `CanonicalResource`、`EngineGraphResource`、`RenderGraph`、`ViewportResourceSet`、`RuntimeResourceStateTracker` 与 `VulkanFrameDescriptorBinder` 支持双槽句柄零拷贝翻转与采样器绑定
- [ ] Task: 实现无状态重投影校验核 `common/temporal_reproject.slang` 并公开至 `api/voxelc_api.slang`
  - [ ] 编写失败契约测试（`TemporalReprojectShaderContractTest`、`ShaderPackSdkCompileContractTest`）：验证统一 `LOD 0..7`（`LOD 0..4` Stream 0/1 兼容 `getSectionLod(meta)` + `nodeShift[10:8]` `16 << nodeShift` 尺度匹配，以及 `U3.5` `Stream 3` `PRIM_STREAM_HORIZON_HF = 3u` 静态远景深度/法线命中且零 `uSectionMetas` 越界）下同图元命中与同截面共面命中、深度突变边缘拒绝、Stream 2 零侵入返回 `isDynamic = true`、外部测试钩子基于不透明 `VisPayload` 调用 `voxelcGetTemporal` / `voxelcReprojectPixel(..., VisPayload)` 及独立按需裁剪的标量 `prev_custom_colortex0..7`（经 `PushDescriptorWriter[16]`）编译通过，且严禁残留旧 `14b/16b` 或 `17b/13b` 位掩码
  - [ ] 实现 `common/temporal_reproject.slang`（保持职责内聚，全部 `VisBuffer64` 载荷解包严格调用 `v2_types.slang` / `visibility.slang` 辅助函数并覆盖 Streams `0..3` 与 `nodeShift[10:8]`）并导出至 `api/voxelc_api.slang`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、`./gradlew gpuSmoke` 与 Lane-3 `runClientSyncVal`（验证跨帧 Ping-Pong `GENERAL <-> SHADER_READ_ONLY_OPTIMAL` 图像布局转换 `0` VVL / `0` `SYNC-*` 错误）

## Phase 3: 默认 `SHADED` 管线 `4B/px` 平滑光照历史（`uLightHistory` 1-Tap 2D TMU 缓存）接入与零鬼影复用
*Goal: 在保留零薄墙漏光的 `10: uLightGridWords` 基础上，为内置 Pack-0 `SHADED` 接入 `R16G16_UNORM` `4B/px` 2D TMU 历史复用（覆盖 90–95% 近景像素，且光影包替换时自动裁剪为 `0 B` 显存）。*

- [ ] Task: 在 `passes/blit_voxel.slang` 接入 `uLightHistory` / `uPrevLightHistory` 双边复用与光影包替换自动裁剪
  - [ ] 编写失败测试（`BlitVoxelLightCacheContractTest`、`RenderGraphProductionPlanTest`、`HeadlessVulkanGpuSmokeTest`）：验证近中景 `voxelFootprint < 0.55` 且 `lightTapMask4 != 0` 时跳过 9 点 `uLightGridWords` 加载直接双边重构 `smoothLightCoord`、方块破坏或光照帧戳更新首帧（`lightAge == 0`）立即重算无鬼影、远景 `>= 0.55` 保持 1-tap 直写，且当光影包 `REPLACE` 默认 Blit Pass 时 `light_history` 自动从 `liveResources` 裁剪归零
  - [ ] 改造 `ProductionRenderGraphBuilder` 与 `passes/blit_voxel.slang` 挂载 `light_history` / `prev_light_history`（严控 `BLIT_VOXEL` 排除 Stream 2 逻辑，死守 `[DEC-20261217-01]` **`BLIT_VOXEL <= 64` 活 VGPR / `0 B LocalMem` / `0/0` spill / `<= 162` 静态分支 / `ptxas <= 76`** 硬上限）
- [ ] Task: 在 `passes/blit_general.slang` 为启用平滑 `LightGrid` 的静态 Stream 1 面片接入 `uPrevLightHistory` 复用（保持 `BLIT_GENERAL <= 64` 活 VGPR / `0 B LocalMem`）
  - [ ] 编写失败契约与 GPU 冒烟测试：验证楼梯/台阶等 `useGeneralSmoothLightGrid == true` 静态面片跨帧正确复用平滑光照，Stream 2 动态实体与烘焙顶点光面片保持零侵入本帧直算
  - [ ] 更新 `passes/blit_general.slang` 接入 `temporal_reproject` 与 `uPrevLightHistory` / `uLightHistory`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `ShaderStaticMetricsReportTest`、`./gradlew gpuSmoke` 并对比开启跨帧光照复用前后 `BLIT_VOXEL` / `BLIT_GENERAL` 带宽与 GPU ms 降幅

## Phase 4: Two-Phase Hi-Z 上一帧相机坐标修正与纯转头/变焦零破洞 Phase-2 跳过
*Goal: 消除转视角时新旧相机空间错位导致的 Phase-1 Hi-Z 误杀，实现纯转头/望远镜变焦下 100% 零破洞直接跳过整套 9 个 Phase-2 Pass。*

- [ ] Task: 修正 `quad_setup.slang` 与 `quad_setup_general.slang` 在 Phase 1 使用 `prevCamRelViewProj` 查询上一帧 Hi-Z
  - [ ] 编写失败契约与裁剪精度测试（`TemporalHiZPhase1ContractTest`）：验证 `hiZMode == 1` 且 `TEMPORAL_HISTORY_VALID == 1` 时静态区块 AABB 与静态面片经 `prevCamRelViewProj` + `currToPrevCamDelta` 变换后再查 `uHiZSampler`；投影落在上一帧视口 `[0, 1]^2` 之外或 `prevNear` 后方的边缘新入画几何直接判定为未遮挡交由 Phase 1 绘制；`TEMPORAL_HISTORY_VALID == 0` 时安全旁路 Phase-1 Hi-Z
  - [ ] 更新 `common/quad_setup_common.slang`、`passes/quad_setup.slang` 与 `passes/quad_setup_general.slang`（死守 Pascal 热路径统一 `<= 64` live VGPR [`<= 48` 观测遥测]、`QUAD_SETUP <= 76` ptxas、`QUAD_SETUP_GENERAL <= 72 sm_61/sm_75 / <= 75 sm_70` ptxas、`0 B LocalMem` 及 `0/0` spill）
- [ ] Task: 升级 `Phase2SkipPolicy` 支持纯转头/变焦零破洞跳过 Phase 2 及可选 `aggressiveSinglePhaseHiZ` 模式
  - [ ] 编写失败单测与集成测试（`Phase2SkipPolicyTest`、`RenderGraphExecutorTest`）：覆盖纯旋转与 FOV 缩放（`eyeTranslationMeters <= 1e-4f`、无待上传区块、上一帧动态遮挡数为 `0`）首帧起直接跳过全部 9 个 Phase-2 Pass、平移运动默认执行 Phase 2、开启 `aggressiveSinglePhaseHiZ` 时平滑移动（`<= 2.0m` 且无上传）跳过 Phase 2，以及 `RuntimeResourceStateTracker` 在跳过时发出精确 `VulkanSync2` 屏障
  - [ ] 重构 `Phase2SkipPolicy.java`，并在 `TerrainConfig`、`ControlHostBridge` 与 Web Inspector `/api/config` 暴露 `aggressiveSinglePhaseHiZ`（默认 `false`）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、`./gradlew gpuSmoke`，验证快速原地甩鼠标与开望远镜时 Phase 2 `0` 派发且画面 `0` 破洞

## Phase 5: `TILE_CLASSIFY` 遮挡裂口队列、`F8 TEMPORAL_REUSE` 调试视图与全量门禁实机签收
*Goal: 点亮 `TileMeta` 时域裂口位与 Stage-4 预备间接队列，配齐 `F8` 可视化调试视图与 Web Inspector 命中率遥测，完成全 10 模块与实机 VVL 终审签收。*

- [ ] Task: 扩展 `passes/tile_classify.slang` 写入 `TileMeta.word0` bit `6` (`HAS_DISOCCLUSION`) / bit `7` (`TEMPORAL_VALID`) 并输出紧凑 `disoccludedTiles` 队列
  - [ ] 编写失败测试（`TileClassifyTemporalContractTest`、`ViewportSizingTest`）：验证含几何失配（`geoTapMask4 == 0`）或 Stream 2 动态图元的 `8x8` 块置位 bit `6` (`HAS_DISOCCLUSION`，与 `U3.5` bit `5` `TILE_META_FLAG_HAS_HORIZON` 零冲突) 并以 `(tx8 | (ty8 << 16))` 原子写入 `disoccludedTiles` + `(10L + hiZMips)` 扩展 `uIndirectArgs` 专属槽位，全有效非天空/非远景块置位 bit `7` (`TEMPORAL_VALID`)
  - [ ] 更新 `ViewportSizing`（对齐 `U3.5` `3× uTileMeta` 与 `(10L + hiZMips) * 16 B` `uIndirectArgs`）、`ViewportResourceSet`、`EngineGraphResource` 与 `passes/tile_classify.slang`
- [ ] Task: 新增 `DebugViewMode.TEMPORAL_REUSE`（`ID = 4`）与 `kEnableDiagCounters` 门控时域遥测指标
  - [ ] 编写失败测试（`DebugViewModeTest`、`DebugBlitShaderContractTest`、`MetricsJsonSerializerTest`）：验证 `F8` 循环新增 `TEMPORAL_REUSE`（绿=同图元/`Stream 3` 命中、青=共面命中、红=遮挡裂口/本帧刚修改区块、黄=Stream 2 动态、暗色=天空，`stream == 3u` 零 `uSectionMetas` 越界），`kEnableDiagCounters == 1` 时上报命中率与裂口块占比，`kEnableDiagCounters == 0` 或历史无效时诚实序列化为 `null` / `n/a`
  - [ ] 更新 `DebugViewMode.java`、`passes/debug_blit.slang`、`FrameTelemetryRecord`、`DetailedF7HudFormatter` 与 `voxelc-agent` Web Inspector 面板
- [ ] Task: 全 10 模块构建、4-Lane 真机验证（含 `BLIT_VOXEL <= 1.0 ms @ 1440p` 硬门禁）与用户视觉签收
  - [ ] 运行 `./gradlew build`、10 模块 `npx jscpd < 3%`、`./gradlew repoAtlas` 与 `./gradlew coverageReport`（`> 80%` Tier-1 覆盖率雷达），核查 `build/reports/atlas/large-files.md` 与 `arch-cycles.md`
  - [ ] 运行 Lane-1 `./gradlew gpuSmoke`（Pascal 热路径统一 `<= 64` live VGPR、`0 B LocalMem`、`0/0` spill）、Lane-2 `./gradlew :voxelc-adapter:runClientVvl` + `./gradlew liveGpuCheck`（覆盖 `LOD 0..4` 原地甩视角、高速飞行、挖放方块/火把瞬态收敛、`F8 TEMPORAL_REUSE` 检视及 `F10` 原版差分像素对齐）、Lane-3 `runClientSyncVal`（`0` `SYNC-*`）以及 Lane-4 无 VVL `e2a-live`（验证 **`[DEC-20261207-01]` 1440p `BLIT_VOXEL <= 1.0 ms`** 及 `rtVoxelCP99Ms <= 1.5 ms`）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present Track E2E Verification Checklist to user, await explicit visual sign-off, attach verification git note, and prepare archival ahead of `Stage 3`)
