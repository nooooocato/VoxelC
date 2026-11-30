# Specification: Tier 1–3 Compute Rasterization & Hardware Capability Optimization

## 1. Overview
本 Track 旨在保持 VoxelC 纯计算光栅化全链路可控（不回流硬件光栅化/ROP）且严守四模块边界与 `std430` 二进制契约的前提下，对核心 Vulkan + Slang Compute 管线实施分层优化（Tier 1 通用微架构 → Tier 2 管线气泡消除与硬件电路 Capability 开关 → Tier 3 跨代硬件精度 Profile），在 GTX 1070（Pascal SM 6.1）上显著抬高 1% Low 下限与均值吞吐，同时确保 Turing+/RDNA/Arc 与移动端 TBDR 的可移植性与 Shader Pack 开发自由度。

## 2. Functional Requirements

### Tier 1: 全平台通用微架构与调度优化
1. **Subblock-Major 共享内存布局（消除 Bank Conflict）**
   - 将 `raster_larrabee.slang` 中的 `g_TileVis[1024]` 及 `raster_translucent.slang` 中的 `g_TileDepth[512]`、`g_KDepth[4][512]`、`g_KPrimId[4][512]` 由行主序 `ly * 32u + lx` 重排为 Subblock-Major 索引 `sb * 32u + laneId`（总容量保持 8 KiB / 19 KiB 不变，零额外 VGPR）。
   - 保持非 Wave32 设备（Mali/Adreno）回退分支兼容，同步更新 `updateSubblockAndTileMinDepth` 与 Tile Flush 读写寻址。
2. **无返回值 64-bit 原子规约（`RED.E.MAX.64`）与动态流 Wave 聚合**
   - 在 `common/visibility.slang` 新增无返回值的 `writeVisMaxPrecheckedNoReturn(...)`（两参数 `InterlockedMax`），用于 Split Heavy-Tile 写回及可走 Fire-and-Forget 规约的微面元快路径。
   - 在 `quad_setup_dynamic.slang` 补齐 `DIAG_MICRO_RASTERIZED_QUADS` 的 Wave 聚合统计，并清理热路径中多余的 `InterlockedAdd/Or(..., dummy)` 返回值绑定。
3. **移除 Pass 1a 与 Pass 1b 之间的冗余 Compute Barrier**
   - 在 `VulkanFrameExecutor.java` 中移除 `QUAD_SETUP` 与 `QUAD_SETUP_DYNAMIC` 之间的全管线 `emitComputeBarrier(cmd)`（两者仅通过原子操作与互斥 `setupIdx` 共享缓冲，无读写顺序依赖），允许同队列 Compute-Compute 重叠执行。
4. **8×4 Subblock 级 Trivial-Accept 全覆盖快路径**
   - 在 `quad_setup_common.slang` 扩展 `testSubblockEdges8x4`，在通过 Reject 角点测试的 Opaque Subblock 上顺带检测对角（Accept）角点；于 `raster_larrabee.slang` 引入 `g_BatchTrivialMasks[kRasterBatchSize]`，命中的 Subblock 在 `rasterizeBatch` 中直接跳过 `testFiveEdges` 逐像素边测试。
5. **Subgroup-Accelerated `TILE_PREFIX_SUM`**
   - 将 `tile_prefix_sum.slang` 的 8 轮 Hillis-Steele 共享内存扫描替换为 `WavePrefixSum` + 跨 Warp 汇总（将 16 次 Workgroup 屏障压缩至 2 次），并对 `g_WorkItemCount` 实施 Wave 聚合分配，保持 `WaveGetLaneCount()` 宽度无关性。
6. **带宽与冗余指令清理**
   - `raster_larrabee.slang` 非拆分 Tile 写回时追踪每 Warp `dirtySbMask`，跳过未改写像素的 Subblock 写回。
   - `quad_setup.slang` 复用已缓存的 `g_Meta` offset，消除 `processStream0Quad` / `processStream1Quad` 内每 Quad 重复读取 `uSectionMetas[slot]`。
   - `quad_setup_common.slang` 微面元像素循环改用行基址外提 + 增量加法，消除热循环内的 32-bit 整型乘法（避免 Pascal `XMAD` 模拟）。

### Tier 2: 管线气泡消除与 Vulkan Capability 开关
7. **两阶段多级合并 `HIZ_BUILD` + `samplerFilterMinmax`**
   - 将 `hiz_build.slang` 与 `VulkanFrameExecutor.recordHiZBuildInternal` 从逐 Mip 循环（1080p 下 11 Dispatch + 11 屏障）重构为两阶段多级合并（Pass A 从 `visBuffer` 产出 Mip 0..4，Pass B 从 Mip 4 产出 Mip 5..N-1），在共享内存内保留非 2 的幂次奇数维度 3×3 保守规约。
   - 在 `VulkanPhysicalDeviceProber` / `CapabilityEvaluator` 探测 `samplerFilterMinmax`（Vulkan 1.2 核心特性）；支持时于 Hi-Z 查询侧（`quad_math.slang`）启用 `VK_SAMPLER_REDUCTION_MODE_MIN` 硬件规约采样，不支持时回退通用 4-tap 采样。
8. **`visBuffer` 抽象收敛与可选 `R64_UINT` Storage Image 后端**
   - 收敛 `api/voxelc_api.slang` 访问契约至 `voxelcReadVisBuffer` / `voxelcReadVisDepth` / `voxelcReadVisPrimId` 系列封装函数。
   - 通过 `CapabilityEvaluator` 探测 `VK_EXT_shader_image_atomic_int64` 且排除 TBDR 移动端后，允许通过 Slang 编译期宏在默认 SSBO 与 `R64_UINT` Storage Image 后端间切换（支持 `SURED` 与硬件 2D Block-Linear Swizzle）。
9. **异步传输队列 / BAR 堆评估与接线**
   - 评估 Renderpearl `VulkanBackendPort` 是否可暴露独立 Transfer Queue 族或 `HOST_VISIBLE | DEVICE_LOCAL`（BAR）堆；在可安全隔离所有权转移的前提下为静态区块上传或 Uniforms/Stream 2 动态环启用加速路径，UMA/单队列设备自动退化。

### Tier 3: 跨代硬件精度 Profile
10. **`fast_half` Hardware Profile**
    - 在 `AdaptiveParameterSolver` 与 `config.slang` 引入 `fast_half` 类型别名及设备能力开关：Pascal（SM 6.x）或不支持 `shaderFloat16` 的设备映射为 `float`；Turing+ / RDNA / TBDR 且支持 `shaderFloat16` 时映射为 `half`。
    - 仅应用于颜色混合、AO、雾效等低精度着色路径；深度平面、边缘方程与 `visBuffer` 编码严禁降精度。

## 3. Non-Functional Requirements
- **模块边界**：严守 `voxelc-api` / `voxelc-core` / `voxelc-adapter` / `voxelc-agent` 依赖隔离；`std430` 结构体布局保持冻结或同步更新 SPIR-V 契约测试。
- **不退化原则**：不引入硬件光栅化/ROP 回流；不对 4 层 K-Buffer 实施寄存器化；不写死 Wave32（必须兼容 `WaveGetLaneCount()`）；仅在 `raster_larrabee` 控制寄存器压力不触发 `STL/LDL` 溢出。
- **代码重复率**：Java + Slang 整体 `jscpd` 重复率 `< 3%`。

## 4. Acceptance Criteria
1. `./gradlew build`（含全部 GPU-free JUnit 5 单元测试与 Slang SPIR-V 编译/契约测试）100% 通过。
2. `npx jscpd ... --threshold 3` 重复率门禁通过。
3. 提供并执行 GTX 1070 真实 GPU 对比验证流程（`./gradlew :voxelc-adapter:runClient` + `VulkanTimestampProfiler` / Web Inspector `127.0.0.1:26300` 记录优化前后单帧与分 Pass 耗时对比，可选 Nsight Graphics 验证无异常 `XMAD`/`STL`）。

## 5. Out of Scope
- ReSTIR DI 多光源追踪、Virtual Shadow Maps (VSM) 或 3D RGB 染色光（Cascaded LPV）等新渲染特性开发。
- 破坏现有 `LightGrid` 3×3 Quadratic B-Spline 算法的硬件三线性替换。
