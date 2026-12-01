# Specification: Flight-Streaming Terrain Throughput & Vanilla Compiler Short-Circuit (`flight_streaming_perf_20261201`)

## 1. Overview
在不改动任何 GPU `std430` 结构体契约（`shaders/common/v2_types.slang` 100% 冻结）并严守四模块边界的前提下，系统性消除高速飞行时的区块加载瓶颈：在 VoxelC 接管期间按需短路原版 `SectionCompiler` 网格构建以释放 CPU 算力，将 `TerrainCoordinator` 升级为弹性固定线程池与字节水位背压，主线程采用“时间 + `RingStagingBelt` Slab 水位”双预算上传，并引入飞行朝向加权与过时区块淘汰（Stale Culling）。

## 2. Functional Requirements

### FR-1: 原版 `SectionCompiler` 按需短路与切换重建
- **接管期短路**：当 VoxelC 处于启用状态（`viewMode.isEnabled()`）、已完成初始接管（`isTerrainReadyForTakeover()`）且未处于 `F10` Vanilla Diff 对比模式时，`SectionCompilerMixin` / `SectionCompileHooks` 短路原版方块与流体网格/VBO 构建，仅保留轻量的 `VisibilitySet` 与 `BlockEntity` 收集，将原版 Worker 线程算力完全让渡给 VoxelC。
- **按需重建**：当用户按 `F8` 切回 `OFF` 或开启 `F10` Vanilla Diff 时，触发一次 `levelRenderer.allChanged()`（防抖去重，避免重复触发）按需重建原版 VBO；切回 VoxelC 模式时，已驻留的 `VmaRegionArena` 区块直接恢复渲染。
- **回退安全**：若 VoxelC 因异常或编译失败回退至原版渲染，自动解除短路并触发重建，确保不出现永久空洞区块。

### FR-2: 后台 Mesher 弹性固定池与字节水位背压（`TerrainCoordinator`）
- **弹性固定线程池**：启动时按 `Math.clamp(availableProcessors - 2, 2, 8)` 创建固定大小的 `voxelc-mesher-*` 线程池（无运行期线程分配开销，稳定复用 `BackgroundSectionPacker` 的 `ThreadLocal` 缓冲），线程优先级设为 `Thread.NORM_PRIORITY - 1` 以避免抢占主渲染线程。
- **并发与队列背压**：
  - `MAX_IN_FLIGHT` 跟随后台线程数动态设定为 `mesherThreads * 2`（4..16）。
  - 待上传队列由固定 `24` 个改为**字节水位（默认 `48 MiB`）+ 高个数上限（`128`）**双约束，既防止简单/空旷区块过早堵死后台流水线，也防止复杂区块无限堆积导致堆内存膨胀。
- **独立高优通道保留**：`voxelc-priority-mesher-*` 通道继续保持无背压直通，确保玩家交互修改方块与爆炸等近身更新 0 延迟。

### FR-3: 主线程“时间 + Staging Slab 水位”双预算上传
- **双门控预算**：`VoxelCGpuBridge.drainAndUploadSections` 与 `VoxelCLiveRenderer` 改用**帧时间预算（默认 `0.8 ms`，即 `800_000 ns`）+ `RingStagingBelt` 单帧 Slab 水位上限（`75%`，即 `8 MiB` Slab 下限流 `6 MiB`）**控制每帧后台区块 drain 数量，并保留安全上限（如 `64`~`128`，受 `TerrainConfig` 配置约束）。
- **保底进度**：即使首个待上传 Section 本身超过单次预算，每帧至少完成 1 个优先 Section 的上传，防止极端复杂区块饿死。
- **非阻塞可见性恢复**：`VanillaVisibilityBridge` 的缺失可见区块恢复同步放宽至与新上传预算匹配，避免高速飞行时恢复队列成为次生瓶颈。

### FR-4: 飞行感知调度与过时区块淘汰（Stale Culling）
- **双节点 Stale Culling**：
  1. **出队前**：后台 Worker 从 `backgroundHeap` 取出 Section 准备执行提取/Meshing 前，检查其与当前相机距离是否超过 `maxFrustumDistance + outOfFrustumRetentionDistance`（或世界 `epoch` 已变更）；超出则直接丢弃并释放追踪计数。
  2. **上传前**：主线程 drain 准备分配 Arena 槽位并拷入 `RingStagingBelt` 前，再次校验是否已飞出保留视距；超出则直接跳过上传。
- **视向/飞行方向加权排序**：`TerrainCoordinator` 接收相机位置与前向（或速度）向量，队列优先级在 `dist²` 基础上乘以方向权重（相机前方/飞行方向权重低、优先调度；正后方权重高、延后调度），将后台算力集中投向正在冲入视野的区块。

## 3. Non-Functional Requirements
- **模块边界**：严守 `voxelc-api` / `voxelc-core` / `voxelc-adapter` / `voxelc-agent` 四模块隔离。
- **GPU 契约冻结**：`shaders/common/v2_types.slang` 全部 `std430` 结构体尺寸与 `ArrayStride` 保持 100% 不变。
- **质量门禁**：`./gradlew build` 100% 通过，`npx jscpd` 重复率 `< 3%`。

## 4. Acceptance Criteria
1. `./gradlew build`（全部 GPU-free 单元测试与 SPIR-V 契约测试）100% 通过。
2. `npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` 通过。
3. 单元测试覆盖：
   - 原版 `SectionCompiler` 短路条件（接管态启用、OFF/F10/未接管态放行）与 `allChanged()` 按需重建触发；
   - `TerrainCoordinator` 字节水位背压、弹性并发与 Stale Culling 丢弃逻辑；
   - 视向加权排序（前方 Section 严格优先于等距后方 Section）；
   - 主线程时间预算 + Slab 水位双门控 drain（空/小区块高吞吐、大区块提前刹车且至少传 1 个）。
4. GTX 1070 真机高速飞行实测：高速飞行期间区块补全速率明显快于基线，无主线程明显掉帧或 Staging Slab 频繁 `overflow`，切 `F8`/`F10` 后原版区块可完整恢复渲染。

## 5. Out of Scope
- 彻底移除 `SectionCompilerMixin` 改为直接监听区块数据包与自行管理跨区块光照就绪。
- 修改 `RasterQuad` 等任何 GPU `std430` 结构体布局。
