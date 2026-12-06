# Implementation Plan: Stage 3 — Composable Slang Shader Operators, Deterministic Binary-Cut Pass Fusion, and `GpuProfileRegistry` ISA Gating

## Phase 1: 跨模块算子契约（`voxelc-api`）、标准载荷编解码（`IPayloadCodec<T>`）与 ~25 行胶水编译底座
*Goal: 在保留原 `ShaderPackHookDescriptor` 与严格模块隔离的前提下，建立强类型 Slang 算子接口、标准载荷与可扩展 `IPayloadCodec<T>`，以及零死绑定、支持传递性缓存摘要的极薄胶水入口生成器。*

- [ ] Task: 在 `voxelc-api` 定义 `ShaderOperatorDescriptor`、`ShadingFusionTopology`、`OperatorFusionPolicy` 与 `FusionScheduleReport` 纯 JDK 25 契约
  - [ ] 编写失败单测与架构守卫测试（`ShaderOperatorDescriptorTest`、`ArchitectureBoundaryGuardTest`）：校验 `OperatorDomain`（`TILE_VOXEL_SHADE`、`TILE_GENERAL_SHADE`、`TILE_SKY_CLOUD`、`FULLSCREEN_POST`）、全局严格收敛的二元着色拓扑枚举 `ShadingFusionTopology`（`DIRECT_FUSED` / `SPLIT_GBUFFER`）、`OperatorFusionPolicy`（`AUTO` / `FORCE_SPLIT` / `FORCE_FUSE_SAFE`）与 `FusionScheduleReport` 零第三方依赖，且保留原 `ShaderPackHookDescriptor` 100% 兼容
  - [ ] 在 `dev.voxelc.api` 实现上述契约类型，并在 `DiagnosticsSpi` / `ControlHostBridge` 增补融合策略与拓扑报告挂载点
- [ ] Task: 建立 Slang 强类型算子接口、标准载荷与可扩展 `IPayloadCodec<T>`（`shaders/operators/` & `api/voxelc_api.slang`）
  - [ ] 编写失败契约测试（`SlangOperatorPayloadContractTest`、`ShaderPackOperatorSdkCompileTest`）：验证标准载荷（`VoxelSurfacePayload`、`GeneralSurfacePayload`、`LitSurfacePayload`、`PostColorPayload`）在融合态下以原生寄存器精度直传且未用字段被 Slang SSA DCE 自动裁剪、在 `SPLIT_GBUFFER` 拆分态下经 `StandardGBufferCodec` / `StandardColortexCodec` 正确往返编码，以及第三方光影包自定义载荷实现 `IPayloadCodec<CustomT>` 编译通过
  - [ ] 创建 `shaders/operators/operator_interfaces.slang` 与 `shaders/operators/standard_payloads.slang`（单文件 `< 600` 行），并在 `api/voxelc_api.slang` 公开算子与载荷 SDK
- [ ] Task: 实现零死绑定极薄胶水生成器 `SlangOperatorGlueGenerator` 与多模块传递性 `ShaderCacheKey` 摘要
  - [ ] 编写失败测试（`SlangOperatorGlueGeneratorTest`、`OperatorTransitiveCacheDigestTest`、`ShaderDescriptorBindingParityTest`）：校验生成的 ~25 行 Slang 胶水壳精确裁剪未引用的 Set 1 / Set 2 绑定（`0` 死绑定）、支持 Stage-1 间接 `8x8` Tile 队列与 `FullScreen8x8` 前奏，以及任一算子或 `IPayloadCodec` 源码变更时 `RefuxSlangBackend` 缓存精确失效重编
  - [ ] 在 `voxelc-core` 实现 `SlangOperatorGlueGenerator`（经 `VirtualShaderOverlay` 注入可读胶水源码），并确保 `voxelc-shader-compiler` 对虚拟胶水模块 `import` 链完成传递性 SHA-256 哈希
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew fastTest contractTest` 验证 L0/L1 门禁全绿，确认新增算子模块 `0/0` 寄存器溢出且零跨模块边界违规

## Phase 2: 内置默认 `SHADED`（Pack 0）算子化重构与受限二档 `RenderGraph` 融合规划及显存裁剪
*Goal: 严格遵循架构宪法第 5 条（Zero Architectural Bonsai），将内置着色重构为官方第 0 套算子组接入生产路径；实现“后处理无条件合一 + Tile 着色唯一 G-Buffer 二元切点”的 `OperatorFusionPlanner`，并通过 `VmaGraphResourceAllocator` 省去被消去 G-Buffer 的显存与 `VulkanSync2` 屏障。*

- [ ] Task: 将内置 `blit_voxel`、`blit_general` 着色逻辑拆解重构为 Pack-0 标准 Slang 算子组并保持零退化衔接
  - [ ] 编写失败契约与对等测试（`Pack0VoxelOperatorParityTest`、`Pack0GeneralOperatorParityTest`、`ShaderStaticMetricsReportTest`）：验证拆解后的 `VoxelSurfaceResolveOp`、`GeneralSurfaceResolveOp`、`TemporalSmoothLightOp`、`VanillaDirectionalFogOp` 完整保留 Stage-1 直接射线-轴对齐平面求交、`UNIFORM_VOXEL_PRIM` 免读 `visBuffer`、`getSectionLod(meta)` `1u << lod` 缩放以及 Stage-2 `uPrevLightHistory` 双边复用与 `v2_types.slang` `PrimId` 辅助函数纪律（零硬编码 `0x3FFFu` / `>> 16u`），且 `DIRECT_FUSED` 保持 `0/0` spill、`ptxas <= 76` 与 `/api/shader-isa <= 64` VGPR 目标
  - [ ] 在 `shaders/operators/pack0_*.slang` 实现官方第 0 套算子模块，退役单块硬编码着色体，统一经胶水生成器合成生产入口
- [ ] Task: 实现受限二档 `OperatorFusionPlanner`、瞬态 G-Buffer/`colortex` 存活裁剪与 `VmaGraphResourceAllocator` 接线
  - [ ] 编写失败单测与集成测试（`OperatorFusionPlannerTest`、`RenderGraphFusionElisionTest`、`VmaTransientElisionLifecycleTest`）：验证 `FULLSCREEN_POST` 连续点对点链无条件合并为 `1` 个 Pass；验证 Tile 着色仅生成 `DIRECT_FUSED` 或 `SPLIT_GBUFFER` 两种标准拓扑（杜绝 $2^{K-1}$ 切分组合爆炸），遇邻域/LDS/降采样 `ShaderPackHookDescriptor` 或 `"prev_*"` 历史读取边强制落盘切分；验证 `DIRECT_FUSED` 下中间 G-Buffer 从 `CompiledRenderGraph.liveResources()` 剔除、`VulkanSync2` 屏障消去，且 `VmaGraphResourceAllocator` 经 3 帧 `DeferredCloseQueue` 保证 `0 B` 冗余瞬态显存
  - [ ] 在 `dev.voxelc.core.rendergraph` 实现 `OperatorFusionPlanner`，接入 `ProductionRenderGraphBuilder`、`RenderGraphExecutor`、`RenderResourceRegistry` 与 `VmaGraphResourceAllocator`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、`ShaderStaticMetricsReportTest` 与 `./gradlew gpuSmoke`，在 `DIRECT_FUSED` 与 `SPLIT_GBUFFER` 两档拓扑下均验证无头真 GPU + VVL `0` 错误、`0` 泄漏、`0 B` 稳态分配

## Phase 3: 并入 `GpuProfileRegistry` 的编译期确定性 ISA 守卫与四级单向自动调参正交集成
*Goal: 遵循 `AdaptiveParameterSolver` “零帧时间反馈噪声”原则，将融合寄存器水位线并入现有 `GpuProfileRegistry` 级联 JSON，在加载期仅基于确定性 `DriverIsaMetrics` 一次性二选一锁死拓扑，并保持与现有调参系统和阶段遥测 100% 正交。*

- [ ] Task: 扩展 `GpuProfileRegistry` 架构级联融合阈值并实现编译期一次性裁判 `DeterministicIsaFusionGate`
  - [ ] 编写失败单测（`GpuProfileFusionThresholdTest`、`DeterministicIsaFusionGateTest`）：校验 `/gpu_profiles/*.json` 级联解析 `maxFusedShadingVgprs` 与 `minFusedOccupancyPercent`（如 Pascal `64`、Ampere/Ada/RDNA2–4 `96`、Intel Xe/TBDR `80`）；注入 NVIDIA/AMD/Intel 与 `UNMODELED` 样本，断言 `explicitSpillBytes > 0`、`spillInstructionCount > 0`、Scratch/SGPR 越界或超过当前架构 `maxFusedShadingVgprs` / 低于 `minFusedOccupancyPercent` 时在第 0 帧前确定性回退 `SPLIT_GBUFFER` 并立即销毁废弃的 `DIRECT_FUSED` PSO（零运行期 A/B 切图，零帧间噪声）；校验 `UNMODELED` 驱动平滑走 `SpirvInspector` 静态启发式兜底
  - [ ] 扩展 `GpuProfileRegistry` 与 `/gpu_profiles/*.json`，在 `dev.voxelc.core.rendergraph.fusion` 实现 `DeterministicIsaFusionGate`，并在 `ShaderPipelineManager` / `GpuRenderSession` 的加载与 `F9` 重载入口接入（严格位于 `BackendProfile` 锁死之后）
- [ ] Task: 验证四级单向自动调参正交性与固定阶段级 GPU Timestamp 遥测归因
  - [ ] 编写失败单测与集成测试（`AutoTuningFusionOrthogonalityTest`、`StageTimestampAttributionParityTest`、`HotPathZeroAllocIntegrationTest`）：断言视口缩放触发 `AdaptiveParameterSolver` 刷新 `microMaxPixels` / `heavyTileChunkQuads` 或切换 `SpecializationConstants.enableDiagCounters` 时绝不触发融合拓扑重编或翻转；断言 `DIRECT_FUSED` 与 `SPLIT_GBUFFER` 均向稳定的逻辑阶段时间戳（`SHADING_RESOLVE`、`POST_PROCESS`）准确归因，且稳态热路径严格 `0 B` 堆分配
  - [ ] 补齐 `GpuRenderSession` / `VulkanTimestampProfiler` 阶段归因对齐与正交守卫
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build` 与 `./gradlew gpuSmoke`，验证两档加载期判定、被淘汰 PSO 即时释放及四级调参零耦合全部通过 VVL `0` 错误校验

## Phase 4: 光影包算子流水线验证、冷路径按需自动解耦（P0 探针 & `F8` 联动）与 Web Inspector 面板
*Goal: 用 6 阶段参考光影包端到端验证“无条件后处理合一 + 唯一 G-Buffer 二元切点”，打通 `F8` 与 P0 调试工具的冷路径按需自动解耦，并在 Web Inspector 完整展示确定的融合拓扑与 ISA 判定依据。*

- [ ] Task: 构建多算子参考测试光影包并实现 `F8` / P0 抓帧探针冷路径按需自动解耦（On-Demand Unfusing）
  - [ ] 编写失败契约、无头 GPU 与 `.voxelc-repro` 回归测试（`MultiOperatorShaderPackGpuTest`、`OnDemandDebugUnfuseTest`）：构造 `Surface -> CustomPbrLighting -> SpatialBloomBoundary -> Exposure -> Tonemap -> Vignette` 6 阶段测试包，验证 Bloom 后 `Exposure + Tonemap + Vignette` 无条件合一、Bloom 处强制落盘、Bloom 前按 ISA 阈值确定选择 `DIRECT_FUSED`（省 `88 B/px` G-Buffer）或 `SPLIT_GBUFFER`；验证切入需读取中间 G-Buffer 的 `F8` 视图或 P0 `PassBoundaryCaptureHook` / `VoxelCDebugCli` 算子边界抓帧时自动临时切至 `FORCE_SPLIT` 按需分配中间纹理，在 `.voxelc-repro` 靶场下 `DIRECT_FUSED` 与 `SPLIT_GBUFFER` 最终成片 `PSNR >= 45 dB`，退出探针后无损恢复 `AUTO` 并经 3 帧 `DeferredCloseQueue` 回收调试纹理
  - [ ] 在 `GpuRenderSession`、`TerrainConfig`、`/api/config` 与 `PassBoundaryCaptureHook` 接入 `OperatorFusionPolicy`（`AUTO` / `FORCE_SPLIT` / `FORCE_FUSE_SAFE`）与冷路径按需自动解耦逻辑
- [ ] Task: 在 `voxelc-agent` `/api/gpu-profile` 与 Web Inspector 前端新增确定性融合拓扑与 ISA 阈值透明化卡片
  - [ ] 编写失败序列化与端点测试（`FusionScheduleJsonSerializerTest`、`WebInspectorGpuProfileFusionTest`）：校验 JSON 准确输出生效拓扑（`DIRECT_FUSED` / `SPLIT_GBUFFER`）、各阶段算子链、判定原因枚举（`ISA_APPROVED_FUSED` / `ISA_SPILL_REJECT` / `ISA_VGPR_CAP_REJECT` / `SPATIAL_BOUNDARY_SPLIT` / `FORCED_POLICY` / `DEBUG_UNFUSED`）、`GpuProfileRegistry` 生效阈值、实测 VGPR/Occupancy 与省下的 `B/px` 及显存字节数
  - [ ] 更新 `voxelc-agent` `/api/gpu-profile` 序列化器与 Web Inspector 静态前端资源（遵循 `conductor/code_styleguides/javascript.md`）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、全模块 `npx jscpd < 3%` 与 `./gradlew gpuSmoke` 验证 6 阶段光影包、按需自动解耦与遥测面板全绿

## Phase 5: 全模块 `repoAtlas` 审计、P0 靶场离线阈值标定与真机两档 VVL 终审签收
*Goal: 完成全仓库静态架构门禁，在 P0 自动化靶场下离线对比 `DIRECT_FUSED` 与 `SPLIT_GBUFFER` 实机帧时间以校准 `/gpu_profiles/*.json` 阈值，完成全量 VVL 签收。*

- [ ] Task: 执行全仓库架构守卫、`repoAtlas` 复杂度雷达与冷编译静态指标终审
  - [ ] 运行 `./gradlew repoAtlas`、`./gradlew build`、`-Dvoxelc.test.shaderCache=false` 冷编译 `ShaderStaticMetricsReportTest` 与全模块 `npx jscpd < 3%`，核查 `build/reports/atlas/large-files.md` 与 `arch-cycles.md` 无新增退化
- [ ] Task: 在 P0 自动化靶场（`runClientVvl` + `VoxelCDebugCli` + `liveGpuCheck`）执行两档实机对比标定与 VVL 签收
  - [ ] 在真机 `runClientVvl` 5 展台靶场与 6 阶段参考光影下，用 `VoxelCDebugCli` 固定视角对比 `DIRECT_FUSED`（`AUTO` / `FORCE_FUSE_SAFE`）与 `SPLIT_GBUFFER`（`FORCE_SPLIT`）的 `/api/shader-isa`、`/api/gpu-profile`、阶段 GPU ms 与 `F10` / Golden `PSNR`，据此核准 `/gpu_profiles/*.json` 的 `maxFusedShadingVgprs` 默认阈值，确认 VVL `0` 错误、VMA `0` 泄漏并归档实测报告
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
