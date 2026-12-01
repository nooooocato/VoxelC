# Implementation Plan: Flight-Streaming Terrain Throughput & Vanilla Compiler Short-Circuit (`flight_streaming_perf_20261201`)

## Phase 1: 原版 `SectionCompiler` 按需短路与切换重建（FR-1） [checkpoint: faf3ced]
- [x] Task: 编写原版编译短路与按需重建单元测试（Red Phase） (64ed797)
  - [x] 在 `voxelc-adapter` 为 `SectionCompileHooks` 短路判定（`shouldShortCircuitVanillaCompile`：仅在启用、已完成初始接管且非 `F10` Diff 时短路）编写单元测试
  - [x] 为 `VoxelCLiveRenderer` 从短路态切回 `OFF` / 开启 `F10` / 异常回退时触发一次防抖 `allChanged()` 重建编写单元测试
- [x] Task: 实现 `SectionCompilerMixin` 短路与按需 `allChanged()` 重建（Green Phase） (64ed797)
  - [x] 在 `SectionCompileHooks` 与 `SectionCompilerMixin` 落地接管期短路，跳过原版方块/流体网格生成与 VBO 构建，仅保留 `VisibilitySet` 与 `BlockEntity` 收集
  - [x] 在 `VoxelCLiveRenderer` 跟踪短路状态并在退出短路（`F8=OFF`、`F10` Diff、回退）时按需触发一次 `allChanged()` 重建
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) (64ed797)

## Phase 2: 后台 Mesher 弹性固定池与字节水位背压（FR-2） [checkpoint: 39722a6]
- [x] Task: 编写弹性线程池与字节水位背压单元测试（Red Phase） (39722a6)
  - [x] 在 `voxelc-adapter` 为 `TerrainCoordinator` 弹性线程数计算（`clamp(cores - 2, 2, 8)`）、`maxInFlight = threads * 2` 及 `48 MiB` 字节水位 + `128` 数量上限双约束编写单元测试
  - [x] 验证低优先级线程工厂配置及 `voxelc-priority-mesher` 无背压直通不受影响
- [x] Task: 实现弹性固定池与字节水位背压（Green Phase） (39722a6)
  - [x] 升级 `TerrainCoordinator` 后台线程池初始化、线程优先级与 `pendingUploadBytes` 原子追踪
  - [x] 调整 `pumpQueuedSections` 准入条件为字节水位 + 数量双约束，并同步更新 `VoxelCLiveRenderer` 默认/回退预算逻辑
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) (39722a6)

## Phase 3: 主线程“时间 + Staging Slab 水位”双预算上传（FR-3） [checkpoint: b045306]
- [x] Task: 编写双门控上传预算与 Slab 水位单元测试（Red Phase） (b045306)
  - [x] 在 `voxelc-core` 为 `RingStagingBelt` 暴露当前帧已用/剩余 Slab 字节查询接口并编写单元测试
  - [x] 在 `voxelc-adapter` 为 `VoxelCGpuBridge.drainAndUploadSections` 的时间预算（`0.8 ms`）、Slab `75%` 水位门控及“每帧至少保底 1 个 Section”编写单元测试
- [x] Task: 实现双门控上传预算与恢复队列联动（Green Phase） (b045306)
  - [x] 在 `RingStagingBelt` 与 `VmaVulkanRuntime` 暴露当前槽位已用/容量字节指标
  - [x] 重构 `TerrainCoordinator.drainPendingUploads` / `VoxelCGpuBridge.drainAndUploadSections` 接入时间 + Slab 双门控预算，并同步放宽 `VanillaVisibilityBridge` 恢复配额
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) (b045306)

## Phase 4: 飞行感知调度、Stale Culling 与全量真机回归（FR-4） [checkpoint: 2196cc6]
- [x] Task: 编写 Stale Culling 与视向加权排序单元测试（Red Phase） (81abe01)
  - [x] 在 `voxelc-adapter` 为 `TerrainCoordinator` 出队前及上传前超视距淘汰（Stale Culling）与计数回收编写单元测试
  - [x] 为相机前向/飞行方向加权排序（前方 Section 严格优先于等距后方 Section）编写单元测试
- [x] Task: 实现飞行感知调度、Stale Culling 并完成全量验证（Green Phase） (2196cc6)
  - [x] 在 `TerrainCoordinator`、`RenderpearlCameraExtractor` 与 `VoxelCLiveRenderer` 接入相机前向/速度向量与双节点 Stale Culling
  - [x] 运行 `.\gradlew build` 与 `npx jscpd ... --threshold 3` 验证全量测试与重复率门禁通过
  - [x] 运行 `.\gradlew :voxelc-adapter:runClient` 在 GTX 1070 真机验证高速飞行区块加载速率、帧时间稳定性及 `F8`/`F10` 切换恢复无空洞（含 JFR 定位并修复的 Stream 1 容量配比、锁竞争与群系着色缓存）
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) (2196cc6)

## Phase: Review Fixes
- [x] Task: Apply review suggestions 01e1ce2
