# Host Pacing, LOD Pyramid & Adapter Lifecycle FSM
<!-- Verified: 2026-12-27 | anchors: voxelc-adapter/src/client/, voxelc-lod/src/main/ -->

## 1. Adapter 3 层 ACL 与零可变全局状态
- 分层：`ClientFrameLifecycleBridge`（单行转发 Mixin + 唯一允许的 volatile 运行时指针）→ `VoxelCClientRuntime` + `ClientLifecycleBus` + `ResourcePackAssetContext` → `ClientFramePipeline` + `FrameContext` + `GpuRenderSession`。
- 严禁散落可变 `static` 字段或 `.shared()` 单例；每帧瞬态矩阵/视锥/视口经零分配 `FrameContext` + 无状态提取器传递。
- **权威视口**：唯一取自 `mainRenderTarget.width/height`；最小化窗口（`0×0`）干净短路，严禁重建 `1×1` GPU 目标。
- **冷路径生命周期总线**：`onResourceReload` / 幂等 `onWorldUnload` / `onChunkUnload` / `onConfigChanged` 同步运行于 `LevelRenderer.render` 外（Participant #1 先推进 `TerrainCoordinator.worldEpoch`；`ResourcePackAssetContext` 仅在 `onResourceReload` 重载，永不在 `onWorldUnload` 重载；图集句柄变更只在 Stage 0 帧边界检测）。

## 2. `DynamicFrameCaptureSession` 完整状态机
- 正常全周期：`IDLE -> WORLD_3D -> WORLD_FLUSHED -> FIRST_PERSON_HAND -> IDLE`。
- 合法无异常短路：`IDLE -> IDLE`（未启用/非 bindless）、`WORLD_FLUSHED -> IDLE`（`F8`/`F1`/`F5`/旁观者/取消 HUD 跳过手部）、`IDLE --beginFirstPersonHand()--> IDLE`（同帧未跑 `WORLD_3D` 时优雅拒接防半帧劫持）、以及任意态 `{*} --endFrameOrAbort()--> IDLE`（`renderLevel` 返回/异常/卸载）。

## 3. 主线程配速、内存布局与存储 I/O 红线
- **Render-Thread 预算令牌**：热路径可见性/流式派发/Staging 排空/卸载回退必须受显式时间令牌约束；主线程严禁同步磁盘 syscall、与后台 Worker 共享 `synchronized` 锁、无预算卸载风暴或阻塞式 `vkWaitSemaphores`。
- **缓存友好 DOD**：超 L2 扫描一律遍历连续原语 SoA / 稠密活跃槽，禁追逐 `HashMap$Node` 或装箱键指针；每个状态域只保留一份权威表（禁不同步影子 Map）。
- **线程总量预算与事件扇出**：CPU 线程池按全进程并发（`VoxelC + Vanilla MC + 可选性能 Mod`）统筹定额；纯光照更新走 `updateSectionLighting`（`0` 几何重网格），邻居仅在共享面变更时标脏。
- **存储与压缩卫生**：网格 Worker 纯 RAM 运行；地平线读盘优先于写盘；`.vclod5` 仅在静默期写盘、`LZ4` 压缩锁在 `voxelc-adapter` 边（`voxelc-core`/`voxelc-lod` 零 `lz4-java`）；退出/重载按硬时限丢弃可再生脏尾（`<= 100 ms`）。

## 4. `.vclod5` / `fine1m` 与全量 `512c` Fuzz 边界
- 保持 1-Slice 嵌套单调金字塔（`NestedMonotoneResidencyController` + `HorizonArenaPort`）与 `VclodFine1mDowngrader` 原地折叠降级 `2m`（保住 63 块 `2m` 地形不被株连），维持 `nonEmptyNyMaskByLod` O(1) 空层短路。
- 任何 LOD/流式/驻留改动必须通过 `horizonRadiusChunks = 512` + 完整主世界 `minSecY = -4..maxSecY = 19` 边界验证（锚定 `Full512cSkySliceQuiescenceTest` 与 `Fine1mLruDowngradePreserves2mTerrainTest`）。
