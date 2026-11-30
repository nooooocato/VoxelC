# Implementation Plan: Tier 1–3 Compute Rasterization & Hardware Capability Optimization

## Phase 1: Tier 1 微架构与无竞争快路径（Bank Conflict / RED.E.MAX.64 / 冗余屏障与带宽清理） [checkpoint: a068fda]
- [x] Task: 为 Tier 1 微架构改动补充 Slang SPIR-V 编译与契约回归测试（Red Phase）
  - [x] 扩展 `voxelc-core` Slang 编译与契约测试，覆盖 `raster_larrabee`、`raster_translucent`、`quad_setup`、`quad_setup_dynamic` 的新入口与绑定不变性
  - [x] 运行 `./gradlew :voxelc-core:test` 验证基准与新契约用例状态
- [x] Task: 重构共享内存为 Subblock-Major 布局（消除 Bank Conflict）
  - [x] 将 `raster_larrabee.slang` 中 `g_TileVis[1024]` 及 `updateSubblockAndTileMinDepth` / `rasterizeBatch` / 写回路径改写为 `sb * 32u + laneId`（保留非 Wave32 回退分支）
  - [x] 将 `raster_translucent.slang` 中 `g_TileDepth[512]`、`g_KDepth[4][512]`、`g_KPrimId[4][512]` 同步改写为 Subblock-Major 寻址
- [x] Task: 落地无返回值 `InterlockedMax`（`RED.E.MAX.64`）与动态流 Wave 聚合
  - [x] 在 `common/visibility.slang` 新增 `writeVisMaxPrecheckedNoReturn(...)`（两参数 `InterlockedMax`），接入 `raster_larrabee.slang` Split 写回与 `quad_setup_common.slang` 微面元快路径
  - [x] 在 `quad_setup_dynamic.slang` 补齐 `DIAG_MICRO_RASTERIZED_QUADS` 的 Wave 聚合统计，并清理热路径中多余的 `dummy` 返回值参数
- [x] Task: 移除 `QUAD_SETUP` ↔ `QUAD_SETUP_DYNAMIC` 冗余屏障与热循环带宽优化
  - [x] 在 `VulkanFrameExecutor.java` 移除 Pass 1a 与 Pass 1b 间的 `emitComputeBarrier(cmd)`，并补充执行序列单元测试验证
  - [x] 在 `raster_larrabee.slang` 实现每 Warp `dirtySbMask` 脏 Subblock 写回跳过
  - [x] 在 `quad_setup.slang` 复用 `g_Meta` offset，并在 `quad_setup_common.slang` 微面元循环用行基址外提 + 增量加法消除 32-bit 整型乘法
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 2: Tier 1 算法与 Subgroup 加速（Trivial-Accept & Subgroup Scan） [checkpoint: bdd695e]
- [x] Task: 编写 `testSubblockEdges8x4` Trivial-Accept 与 `tile_prefix_sum` Subgroup Scan 测试用例（Red Phase）
  - [x] 在 `voxelc-core` 添加边缘方程 Trivial-Accept 判定与前缀和工作组逻辑的 Slang/Java 验证测试
- [x] Task: 实现 8×4 Subblock 级 Trivial-Accept 全覆盖快路径
  - [x] 在 `quad_setup_common.slang` 扩展 `testSubblockEdges8x4` 支持对角 Accept 检测
  - [x] 在 `raster_larrabee.slang` 新增 `g_BatchTrivialMasks[kRasterBatchSize]`，`classifyBatch` 写入全覆盖掩码，`rasterizeBatch` 命中时跳过 `testFiveEdges`
- [x] Task: 升级 `tile_prefix_sum.slang` 为 Subgroup-Accelerated Scan
  - [x] 用 `WavePrefixSum` + 跨 Warp 共享内存汇总替换 8 轮 Hillis-Steele 扫描（16 屏障 → 2 屏障），兼容任意 `WaveGetLaneCount()`
  - [x] 对 `g_WorkItemCount` 实施 Wave 聚合原子分配
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 3: Tier 2 Hi-Z 多级合并与 `samplerFilterMinmax` 硬件规约 [checkpoint: 9798eec]
- [x] Task: 编写 `samplerFilterMinmax` 能力探测与两阶段 Hi-Z 尺寸/布局测试（Red Phase）
  - [x] 为 `VulkanPhysicalDeviceProber`、`CapabilityEvaluator`、`ViewportSizing` 及 `VulkanFrameExecutor` Hi-Z 调度编写单元测试
- [x] Task: 探测并接入 `samplerFilterMinmax` 硬件 MIN 采样
  - [x] 在 `VulkanPhysicalDeviceProber` / `CapabilityEvaluator` 探测 Vulkan 1.2 `samplerFilterMinmax`
  - [x] 在 `VmaVulkanRuntime` 为 Hi-Z 纹理支持 `VK_SAMPLER_REDUCTION_MODE_MIN` 采样器，并在 `quad_math.slang` 通过编译期宏启用单条硬件 MIN 查询（不支持时回退通用 4-tap）
- [x] Task: 重构 `hiz_build.slang` 与 `VulkanFrameExecutor` 为两阶段多级合并
  - [x] 实现 Pass A（`visBuffer` → Mip 0..4）与 Pass B（Mip 4 → Mip 5..N-1）的共享内存 + Subgroup 下采样，保留奇数维度 3×3 保守规约
  - [x] 更新 `VulkanFrameExecutor.recordHiZBuildInternal` 与 Phase 2 间接调度参数，将 11 次串行屏障压缩至 2 次
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 4: Tier 2 `visBuffer` 抽象收敛、`R64_UINT` Image 后端与异步传输评估 [checkpoint: 24cf771]
- [x] Task: 编写 `R64_UINT` Storage Image 能力探测与 `voxelc_api.slang` 宏切换编译测试（Red Phase）
  - [x] 为 `CapabilityEvaluator` 新增 `shaderImageInt64Atomics`（排除 TBDR 移动端）测试，并验证 Slang SSBO / Image 双后端编译通过
- [x] Task: 收敛 `voxelc_api.slang` 访问契约并实现可选 `R64_UINT` Image 后端
  - [x] 规范 `voxelc_api.slang` 统一通过 `voxelcReadVisBuffer` / `voxelcReadVisDepth` / `voxelcReadVisPrimId` 访问 `visBuffer`
  - [x] 在 `VmaVulkanRuntime`、`VulkanFrameExecutor` 与核心 Slang Pass 中通过编译期宏支持 `R64_UINT` Storage Image 后端（默认保持 SSBO 回退）
- [x] Task: 评估并接线 Renderpearl 异步 Transfer Queue / BAR 堆
  - [x] 检查 `voxelc-adapter` `VulkanBackendPort` 与 Renderpearl 队列族/内存堆暴露能力；若可用，接线静态区块异步 DMA 上传（含 Queue Family Ownership Transfer，UMA 自动退化）或 BAR 直写堆
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 5: Tier 3 `fast_half` Hardware Profile 与 GTX 1070 真机基线对比 [checkpoint: c6e4468]
- [x] Task: 编写 `fast_half` Profile 解析与 Slang 宏注入测试（Red Phase）
  - [x] 在 `AdaptiveParameterSolverTest` 与 Slang 编译测试中覆盖 Pascal(SM 6.x)→`float`、Turing+/RDNA/TBDR(FP16)→`half` 的映射规则
- [x] Task: 落地 `fast_half` 类型别名并应用于安全着色路径
  - [x] 在 `AdaptiveParameterSolver`、`VulkanComputePipelineSet` 与 `config.slang` 定义并注入 `fast_half`
  - [x] 在 `blit_voxel.slang`、`shading_common.slang` 等颜色混合、AO、雾效路径启用 `fast_half`（严禁触碰深度平面、边缘方程与 `visBuffer`）
- [x] Task: 全量门禁与 GTX 1070 真实 GPU 性能回归验证
  - [x] 运行 `./gradlew build` 与 `npx jscpd ... --threshold 3` 确保全量测试与重复率门禁通过
  - [x] 执行 `./gradlew :voxelc-adapter:runClient`，通过 `VulkanTimestampProfiler` / Web Inspector (`127.0.0.1:26300`) 记录优化前后单帧与分 Pass 耗时对比
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase: Review Fixes
- [x] Task: Apply review suggestions a776726
