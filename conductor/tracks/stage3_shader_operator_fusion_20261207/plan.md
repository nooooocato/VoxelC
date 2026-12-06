# Implementation Plan: Stage 3 — Composable Slang Shader Operators, RenderGraph Pass Fusion Planner, and Two-Stage Hardware-Adaptive Schedule Calibration

## Phase 1: 跨模块算子契约（`voxelc-api`）、标准载荷编解码（`IPayloadCodec<T>`）与 ~25 行胶水编译底座
*Goal: 在保持 `ShaderPackHookDescriptor` 兼容与模块严格隔离的前提下，建立纯静态类型的 Slang 算子接口、开箱即用的标准载荷与 `IPayloadCodec<T>` 扩展机制，以及零死绑定、支持传递性缓存摘要的极薄 Slang 胶水入口生成器。*

- [ ] Task: 在 `voxelc-api` 定义 `ShaderOperatorDescriptor`、`OperatorFusionPolicy` 与 `FusionScheduleReport` 纯 JDK 25 契约
  - [ ] 编写失败单测与架构守卫测试（`ShaderOperatorDescriptorTest`、`ArchitectureBoundaryGuardTest`）：校验 `OperatorDomain`（`TILE_VOXEL_SHADE`、`TILE_GENERAL_SHADE`、`TILE_SKY_CLOUD`、`FULLSCREEN_POST`）、参数不可变与非空校验、`OperatorFusionPolicy`（`AUTO` / `FORCE_SPLIT` / `FORCE_FUSE_SAFE`）及 `FusionScheduleReport` 零第三方依赖，且保留原 `ShaderPackHookDescriptor` 100% 兼容
  - [ ] 在 `dev.voxelc.api` 实现 `ShaderOperatorDescriptor`、`OperatorFusionPolicy` 与 `FusionScheduleReport`，并在 `DiagnosticsSpi` / `ControlHostBridge` 增补融合策略与报告挂载点
- [ ] Task: 建立 Slang 强类型算子接口、标准载荷与可扩展 `IPayloadCodec<T>`（`shaders/operators/` & `api/voxelc_api.slang`）
  - [ ] 编写失败契约测试（`SlangOperatorPayloadContractTest`、`ShaderPackOperatorSdkCompileTest`）：验证标准载荷（`VoxelSurfacePayload`、`GeneralSurfacePayload`、`LitSurfacePayload`、`PostColorPayload`）在融合态下以原生寄存器精度直传且未被使用的字段被 Slang SSA DCE 消除、在拆分态下经 `StandardGBufferCodec` / `StandardColortexCodec` 正确往返编码，以及第三方光影包自定义结构体实现 `IPayloadCodec<CustomT>` 编译通过
  - [ ] 创建 `shaders/operators/operator_interfaces.slang` 与 `shaders/operators/standard_payloads.slang`（单文件 `< 600` 行），并在 `api/voxelc_api.slang` 公开算子与载荷 SDK
- [ ] Task: 实现零死绑定极薄胶水生成器 `SlangOperatorGlueGenerator` 与多模块传递性 `ShaderCacheKey` 摘要
  - [ ] 编写失败测试（`SlangOperatorGlueGeneratorTest`、`OperatorTransitiveCacheDigestTest`、`ShaderDescriptorBindingParityTest`）：校验生成的 ~25 行 Slang 胶水壳精确裁剪未引用的 Set 1 / Set 2 绑定（`0` 死绑定）、支持 Stage-1 间接 `8x8` Tile 工作队列与 `FullScreen8x8` 两种前奏，以及任一被引用的算子或 `IPayloadCodec` 模块修改后自动使 `RefuxSlangBackend` 磁盘缓存失效重编
  - [ ] 在 `voxelc-core` 实现 `SlangOperatorGlueGenerator`（通过 `VirtualShaderOverlay` 提供可读胶水模块），并核查/增强 `voxelc-shader-compiler` 对虚拟胶水模块 `import` 链的传递性哈希覆盖
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew fastTest contractTest` 验证 L0/L1 门禁全绿，确认新增算子模块 `0/0` 寄存器溢出且无跨模块依赖违规

## Phase 2: 内置默认 `SHADED`（Pack 0）算子化重构与 `RenderGraph` 双域融合规划及瞬态显存回收
*Goal: 严格遵循架构宪法第 5 条（Zero Architectural Bonsai），将内置着色重构为官方第 0 套算子组接入生产路径，实现 Tile 间接着色域与全屏后处理域的图级融合规划，并在融合锁定时通过 `VmaGraphResourceAllocator` 自动省去中间缓冲显存与 `VulkanSync2` 屏障。*

- [ ] Task: 将内置 `blit_voxel`、`blit_general` 着色逻辑拆解重构为 Pack-0 标准 Slang 算子组并保持零退化衔接
  - [ ] 编写失败契约与对等测试（`Pack0VoxelOperatorParityTest`、`Pack0GeneralOperatorParityTest`、`ShaderStaticMetricsReportTest`）：验证拆解后的 `VoxelSurfaceResolveOp`、`GeneralSurfaceResolveOp`、`TemporalSmoothLightOp`、`VanillaDirectionalFogOp` 完整保留 Stage-1 直接射线-轴对齐平面求交、`UNIFORM_VOXEL_PRIM` 免读 `visBuffer`、`getSectionLod(meta)` `1u << lod` 缩放以及 Stage-2 `uPrevLightHistory` 双边复用与 `v2_types.slang` `PrimId` 辅助函数纪律（零硬编码 `0x3FFFu` / `>> 16u`），且融合编译后保持 `0/0` spill、`ptxas <= 76` 与 `/api/shader-isa <= 64` VGPR 目标
  - [ ] 在 `shaders/operators/pack0_*.slang` 实现官方第 0 套算子模块，退役单块硬编码着色实现，统一由胶水生成器合成生产入口
- [ ] Task: 实现 `OperatorFusionPlanner` 双域融合边界判定、瞬态 G-Buffer/`colortex` 存活裁剪与 `VmaGraphResourceAllocator` 接线
  - [ ] 编写失败单测与集成测试（`OperatorFusionPlannerTest`、`RenderGraphFusionElisionTest`、`VmaTransientElisionLifecycleTest`）：验证同工作队列 Tile 算子链与同分辨率 `FullScreen8x8` 后处理链自动归并，遇到原始 `ShaderPackHookDescriptor` 邻域/降采样/LDS Pass、跨像素 `SAMPLER` 读取或 `"prev_<name>"` 跨帧历史边界时强制切分落盘；验证融合省去的中间目标从 `CompiledRenderGraph.liveResources()` 剔除、`VulkanSync2` 中间屏障消去，且 `VmaGraphResourceAllocator` 经 3 帧 `DeferredCloseQueue` 安全回收未被引用的瞬态图像（`0` 额外显存）
  - [ ] 在 `dev.voxelc.core.rendergraph` 实现 `OperatorFusionPlanner` 并接入 `ProductionRenderGraphBuilder`、`RenderGraphExecutor`、`RenderResourceRegistry` 与 `VmaGraphResourceAllocator`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、`ShaderStaticMetricsReportTest` 与 `./gradlew gpuSmoke`，确认 Pack-0 经算子融合管线在无头真 GPU + VVL 下 `0` 错误、`0` 内存泄漏、`0 B` 稳态堆分配

## Phase 3: 两级漏斗硬件自适应裁判（`DriverIsaMetrics` 硬门槛 + 稳态灰区无感 Timestamp A/B 自校准缓存）
*Goal: 建立“编译期真实驱动 ISA 守卫秒级过滤 + 灰区候选进世界稳态无感交替测速 + 按硬件与分辨率档位持久化缓存”的两级决策闭环。*

- [ ] Task: 实现第一级编译期 `DriverIsaMetrics` + `GpuOccupancyModel` 硬门槛过滤与 `UNMODELED` 静态 SPIR-V 兜底代价模型
  - [ ] 编写失败单测（`IsaFusionGateEvaluatorTest`）：注入 NVIDIA/AMD/Intel 多架构 `DriverIsaMetrics` 样本与 `UNMODELED` 样本，验证 `explicitSpillBytes > 0`、`spillInstructionCount > 0`、Scratch 超限、`SGPR > sgprArchCap` 或跌穿架构 Occupancy 底线时立即在最重算子边界切分（`ISA_SPILL_REJECT`）；`<= 64` VGPR 且 `0` 溢出的轻量组直接锁定融合（`ISA_FAST_LOCK`）；介于 `64` VGPR 与底线之间且节省 `>= 16 B/px` 带宽的组合准确标记为 `GRAY_ZONE_CANDIDATE`
  - [ ] 在 `dev.voxelc.core.rendergraph.fusion` 实现 `IsaFusionGateEvaluator`（含 `SpirvInspector` 静态启发式兜底）
- [ ] Task: 实现第二级稳态灰区无感 GPU Timestamp A/B 交替评测状态机与磁盘 `FusionScheduleCache`
  - [ ] 编写失败单测与集成测试（`GrayZoneCalibrationStateMachineTest`、`FusionScheduleCacheTest`、`HotPathZeroAllocIntegrationTest`）：验证缓存未命中时等待稳态帧后按固定窗口（默认各 `8` 帧去极值中位数）交替记录 `Fused` 与 `Split` 子图（含拆分屏障）GPU 毫秒耗时，不阻塞加载界面且热路径 `0 B` 分配；锁定胜者后立即写入以 `(gpuIdentity, driverVersion, compilerVersionTag, graphDigest, resolutionTier)` 为键的磁盘缓存，并将败选管线与省去的中间纹理送入 3 帧 `DeferredCloseQueue` 销毁；二次启动直接命中缓存零探测
  - [ ] 实现 `GrayZoneCalibrationController` 与 `FusionScheduleCache`，接入 `GpuRenderSession` / `ShaderPipelineManager` 生命周期
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build` 与 `./gradlew gpuSmoke`，验证灰区状态机流转、PSO/瞬态纹理延迟回收 VVL `0` 错误且 VMA `0` 泄漏

## Phase 4: 光影包算子流水线验证、冷路径按需自动解耦（P0 探针 & `F8` 联动）与 Web Inspector 融合面板
*Goal: 跑通包含自定义载荷与邻域切分边界的多算子参考光影包，打通 `F8` 调试视图与 P0 抓帧工具的按需自动解耦（`FORCE_SPLIT`），并在 Web Inspector 完整呈现硬件融合拓扑与实测收益。*

- [ ] Task: 构建多算子参考测试光影包并实现 `F8` / P0 抓帧探针冷路径自动解耦（On-Demand Unfusing）
  - [ ] 编写失败契约、无头 GPU 与 `.voxelc-repro` 回归测试（`MultiOperatorShaderPackGpuTest`、`OnDemandDebugUnfuseTest`）：构造 `Surface -> CustomPbrLighting -> SpatialBloomBoundary -> Exposure -> Tonemap -> Vignette` 6 阶段测试包，验证 Bloom 前自动省去 G-Buffer、Bloom 处精确落盘切分、Bloom 后 3 算子合一；验证切入需读取中间 G-Buffer 的 `F8` 模式或调用 P0 算子边界抓帧 / 一致性校验时，自动临时切至 `FORCE_SPLIT` 按需分配中间纹理，在 `.voxelc-repro` 靶场下 `Fused` 与 `FORCE_SPLIT` 最终成片 `PSNR >= 45 dB`，退出探针后无损恢复 `AUTO`
  - [ ] 在 `GpuRenderSession`、`TerrainConfig`、`/api/config` 与 `PassBoundaryCaptureHook` 接入 `OperatorFusionPolicy`（`AUTO` / `FORCE_SPLIT` / `FORCE_FUSE_SAFE`）与按需自动解耦恢复逻辑
- [ ] Task: 在 `voxelc-agent` `/api/gpu-profile` 与 Web Inspector 前端新增算子融合决策与带宽收益可视化卡片
  - [ ] 编写失败序列化与端点测试（`FusionScheduleJsonSerializerTest`、`WebInspectorGpuProfileFusionTest`）：校验 JSON 准确输出各融合组的算子链、决策原因枚举、省下的 `B/px` 与显存字节数、拆分/融合两侧 VGPR & Occupancy 以及灰区 A/B 实测毫秒差值
  - [ ] 更新 `voxelc-agent` `/api/gpu-profile` 序列化器与 Web Inspector 静态前端资源（遵循 `conductor/code_styleguides/javascript.md`）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、全模块 `npx jscpd < 3%` 与 `./gradlew gpuSmoke` 验证多算子包、自动解耦与遥测面板全绿

## Phase 5: 全模块 `repoAtlas` 审计、P0 闭环靶场基准对账与真机 VVL 终审签收
*Goal: 完成全仓库静态架构门禁、P0 自动化靶场下拆分 vs 融合实机耗时与画质对账，归档最终验收报告。*

- [ ] Task: 执行全仓库架构守卫、`repoAtlas` 复杂度雷达与冷编译静态指标终审
  - [ ] 运行 `./gradlew repoAtlas`、`./gradlew build`、`-Dvoxelc.test.shaderCache=false` 冷编译 `ShaderStaticMetricsReportTest` 与全模块 `npx jscpd < 3%`，核查 `build/reports/atlas/large-files.md` 与 `arch-cycles.md` 无新增退化
- [ ] Task: 执行 P0 自动化靶场（`runClientVvl` + `VoxelCDebugCli` + `liveGpuCheck`）实机拆分/融合对比与 VVL 签收
  - [ ] 在真机 `runClientVvl` 5 展台靶场与多算子测试光影下，使用 `VoxelCDebugCli` 对比 `AUTO`、`FORCE_SPLIT`、`FORCE_FUSE_SAFE` 三档的 `/api/shader-isa`、`/api/gpu-profile`、GPU Pass ms 与 `F10` / Golden `PSNR`，确认 VVL `0` 错误、VMA `0` 泄漏并归档实测报告
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
