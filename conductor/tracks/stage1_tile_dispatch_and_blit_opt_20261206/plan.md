# Implementation Plan: Stage 1 — VisBuffer Ping-Pong & Hand ROI, 8x8 Tile Classification & Indirect Shading, BLIT_VOXEL De-Hotspotting, and FP16 Profile Unlock

## Phase 1: `IMR_SSBO_MODERN_FP16` 解耦激活、`VisBuffer` 双缓冲与手部 `HandTileRoi` 局部止血
*Goal: 解封现代桌面显卡 FP16 半精度着色，铺设 `Curr`/`Prev` 双缓冲 `visBuffer` 防止帧末手部清零污染主世界历史缓冲，并将手部清零与着色收敛至屏幕局部 Tile ROI。*

- [ ] Task: 解耦 `BackendProfile.IMR_SSBO_MODERN_FP16` 并修复现代桌面卡 `FP16` / `sharedInt64Atomics` 降级
  - [ ] 编写失败单测（扩展 `BackendProfileAndConfigTest`、`ComputePipelineCompilePlanTest`、`ShaderPipelineManagerTest`、`VoxelCFeatureSetsTest`）：断言支持 `shaderFloat16` + `samplerFilterMinmax` 的现代 IMR 显卡在 SSBO 模式下解析为 `IMR_SSBO_MODERN_FP16`（激活 `PrecisionFastHalf` + `SubgroupWave32` + `USE_SHARED_INT64_ATOMICS=1`），而 Pascal `sm_61` 保持 `IMR_SSBO_MINMAX`（FP32）
  - [ ] 在 `BackendProfile` 新增 `IMR_SSBO_MODERN_FP16`，更新 `CapabilityEvaluator`、`ComputePipelineCompilePlan.clampProfile` 与 `ShaderPipelineManager`
- [ ] Task: 升级 `ViewportResourceSet` `visBuffer` 双缓冲槽（`Curr`/`Prev`）并隔离手部子图借槽
  - [ ] 编写失败单测与集成测试（`ViewportResourceSet`、`RenderGraphProductionPlanTest`、`HeadlessVulkanGpuSmokeTest`）：断言第 `N` 帧主世界写入 `Curr (N & 1)`，手部子图借用已退役的 `Prev ((N ^ 1) & 1)`，执行 `recordHandSubFrame` 后主世界 `Curr` `visBuffer` 数据 100% 完好无损
  - [ ] 在 `ViewportResourceSet.WorldComputeBuffers` 分配 2 槽 `visBufferRing`，更新 `VulkanFrameExecutor` 与 `VulkanRenderGraphCommandSink` 按帧奇偶切换主世界 `Curr` 与手部 `Prev`
- [ ] Task: 实现第一人称手部屏幕空间 `HandTileRoi` 局部清零/局部着色与 Timestamp 归因补齐
  - [ ] 编写失败单测与 Shader 契约测试：覆盖 Stream 2 手部捕获期零分配 3D AABB 累计、经 `handFrameUniforms.camRelViewProj` 投影求解保守 `HandTileRoi`、纯屏外 `0` Tile 短路跳过整套手部子图、`hand_clear` / `hand_blit_general` ROI 局部派发及回退 Overlay 局部拷贝
  - [ ] 在 `voxelc-adapter` 手部捕获与 `HandSubFrameRequest` 传入 `HandTileRoi`，扩展 `clear.slang` 与 `blit_general.slang` 支持 ROI Tile 偏移/跨度局部派发（同时干净复位全局标量计数与活跃分桶计数），补齐手部子通道 GPU Timestamp 探针
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、`ShaderStaticMetricsReportTest`、`gpuSmoke` 并记录 Slice 1 前后 `HAND_SUBFRAME` 与全帧带宽/耗时对比

## Phase 2: `8x8` `TILE_CLASSIFY` Pass、`16B TileMeta`（含 `UNIFORM_PRIM` 免读短路）与多路 Indirect 着色切换
*Goal: 在 `GBUFFER_RESOLVE` 起点一次性分类 `8x8` 着色块，消灭全屏空转派发与 `uCloudLayer` 盲写，并在同质体素块上直接跳过 `vis_buffer` 读取。*

- [ ] Task: 建立引擎内部 `16B TileMeta`（`common/tile_meta.slang`）与 `ViewportSizing` / `DispatchRule` 间接队列契约
  - [ ] 编写失败测试（`ShaderStructLayoutParityTest`、`ViewportSizingTest`、`DispatchRuleTest`）：校验 `TileMeta`（`16B`, `std430 ArrayStride = 16`：`flags`, `minRevZ`, `maxRevZ`, `uniformPrimId`）、3 路 `8x8` 着色队列字节容量与 `uIndirectArgs` 新增槽位偏移，且 `api/voxelc_api.slang` 保持零改动
  - [ ] 新增 `TileMetaLayout.java` 与 `common/tile_meta.slang`（保持 `v2_types.slang` 职责正交纯粹），扩展 `ViewportSizing`、`ViewportResourceSet`、`EngineGraphResource` 与 `DispatchRule`
- [ ] Task: 实现 `passes/tile_classify.slang` 并编排至 `GBUFFER_RESOLVE` 入口
  - [ ] 编写失败测试（`TileClassifyShaderContractTest`、`RenderGraphProductionPlanTest`）：验证无论 Phase 2 执行或被 `Phase2SkipPolicy` 跳过，`tile_classify` 每帧在 `blit_voxel` 前精确执行一次，正确归约 `HAS_SKY`、`HAS_VOXEL`、`HAS_GENERAL`、`HAS_CLOUD_CANDIDATE`、`UNIFORM_VOXEL_PRIM` + `uniformPrimId` 并写出 3 路紧凑队列与 `uIndirectArgs`
  - [ ] 实现 `passes/tile_classify.slang`（`[numthreads(8,8,1)]` Wave 归约 + 单线程原子入队），注册 `ComputePassId.TILE_CLASSIFY` 与 `RenderGraphExecutor` 派发逻辑
- [ ] Task: 切换 `BLIT_VOXEL` / `BLIT_GENERAL` / `ENV_SKY_CLOUDS` 为 Indirect 派发，启用 `UNIFORM_VOXEL_PRIM` 短路并消除非云块 `uCloudLayer` 清零
  - [ ] 编写失败 Shader 契约测试与 Headless GPU Smoke 场景测试：验证封闭洞穴 `skyCloudTiles == 0`、纯 Stream 0 场景 `generalShadeTiles == 0`、同质近景块免读 `uVisBuffer` 与逐像素路径结果一致、半透明 Pass 按 `HAS_CLOUD_CANDIDATE` 安全门控 `uCloudLayer`
  - [ ] 改造 `blit_voxel.slang`（解包队列块坐标 + `UNIFORM_VOXEL_PRIM` 广播 `uniformPrimId` 免读 `uVisBuffer`）、`blit_general.slang`、`sky_and_clouds.slang`（移除非云块 `uCloudLayer = uint2(0,0)` 盲写）与 `raster_translucent.slang`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行全量契约门禁、`gpuSmoke` 并采集洞穴/地表/森林场景 Slice 2 间接派发块数与耗时对比

## Phase 3: `BLIT_VOXEL` 轴对齐射线-平面直接求交与足迹自适应光滑光照 LOD
*Goal: 拆除 `BLIT_VOXEL` 逐像素 `3x3` 逆单应矩阵重算（释放 ~9 个 VGPR）与中远景无效的 9 点离散 SSBO 光照读取，直接击穿 51.3% 头号 GPU 热点。*

- [ ] Task: 用相机射线-轴对齐平面直接解析求交替换 `BLIT_VOXEL` 的 `computeInvScreenHomography`
  - [ ] 编写失败单测与 Shader 契约测试：在 `±X/±Y/±Z` 六个朝向、不同 FOV / 望远镜倍率及掠射角下，校验轴对齐直接求交输出的 `(quadUv, duvDx, duvDy, camRelPos, revZ)` 与 `solveScreenToPlaneUv` 亚 ULP 等价，覆盖 `float(1u << getSectionLod(meta))` LOD 缩放因子（`lod = 0` 恒等 `1.0` 与 `lod = 1..5` 宏体素尺度），且 `UNIFORM_VOXEL_PRIM` 块解析 `revZ` 与光栅深度一致
  - [ ] 在 `common/quad_math.slang` 实现带 `float(1u << getSectionLod(meta))` 缩放参数的轴对齐平面快速射线求交（不改动 `272B FrameUniforms` 步长，面向 `world_streaming_lod_v4` 零返工衔接），重构 `passes/blit_voxel.slang`（正常路径与 `UNIFORM_VOXEL_PRIM` 快路径同步生效）移除 `loadVoxelQuadAndInvH` 与 `invH0..2`
- [ ] Task: 实现 `BLIT_VOXEL` 像素足迹自适应光滑光照 LOD（完整保留近景防渗黑 B-Spline 与远近 4 角 AO）
  - [ ] 编写失败契约测试：验证 `voxelFootprint < 0.30` 完整走 9 点二次 B-Spline、`[0.30, 0.55]` `smoothstep` 无缝过渡、`>= 0.55` Wave 一致快路径跳过 8 个邻格 `uLightGridWords` 读取但保留寄存器内 4 角 `smoothAo` 与 `centerOccluded` 偏移兜底
  - [ ] 在 `passes/blit_voxel.slang` 基于 `max(length(dstDx), length(dstDy))` 落地足迹自适应光照 LOD
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `ShaderStaticMetricsReportTest` 确认 `BLIT_VOXEL` 寄存器/指令下降且全 Pass `0/0` spill，记录 Slice 3 `BLIT_VOXEL` ms 降幅

## Phase 4: 全量门禁审计、`repoAtlas` 刷新与实机多场景 A/B 签收
*Goal: 完成 6 模块架构/重复率/零分配终审，并通过真实 GPU 多场景与 `F10` 差分视图完成第 1 阶段闭环签收。*

- [ ] Task: 刷新动态架构图谱并通过全 6 模块构建与代码质量门禁
  - [ ] 运行 `./gradlew repoAtlas`、`./gradlew build`（覆盖 `fastTest` + `contractTest` + `integrationTest` `ThreadMXBean` `0 B` 分配审计）与 6 模块 `npx jscpd < 3%`，审阅 `build/reports/atlas/large-files.md`（`>= 800` 行软审查警告）
- [ ] Task: 执行 Headless VVL 与实机多场景 `liveGpuCheck` + `F10` 视觉等价签收
  - [ ] 运行 `./gradlew gpuSmoke`（`VK_LAYER_KHRONOS_validation` 0 错误）与 `./gradlew :voxelc-adapter:runClientWithAgent` + `./gradlew liveGpuCheck`（覆盖地表远眺、地下洞穴、密集树冠、持物挥手及 `F8`/`F9`/`F10` 模式切换），归档前后对比遥测至 `build/reports/live-gpu-check.md`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
