# Implementation Plan: Runtime Fluency, Zero-Alloc Java, Ring Staging/PCIe Telemetry & Zero-Contract GPU Perf (`runtime_perf_pcie_async_20261130`)

## Phase 1: 完整 PCIe 可观测性与缺失 Timestamp 补齐（FR-5）[checkpoint: a280509]
- [x] Task: 编写 PCIe 遥测扩展与缺失 Timestamp 单元测试（Red Phase） 909b5c0
  - [x] 在 `voxelc-api` 与 `voxelc-agent` 为 `FrameTelemetryRecord` 的 `pcieCopyCount`、`pcieReadbackBytes`、`BandwidthEstimator`、`MetricsJsonSerializer` 与 `DetailedF7HudFormatter` 编写单元测试
  - [x] 在 `voxelc-core` 为 `VulkanTimestampProfiler` 新增的 `TRANSFER` 与 `QUAD_SETUP_DYNAMIC` 硬件 Query 槽位与非阻塞回读编写单元测试
- [x] Task: 实现全链路 PCIe 统计、Timestamp 补齐与前端/HUD 接入 909b5c0
  - [x] 扩展 `FrameTelemetryRecord` 并修复 `VoxelCLiveRenderer.publishTelemetry` 硬编码 `stagingUploadBytes = 0L` 与 `activeSections` 错传问题
  - [x] 在 `VmaVulkanRuntime`、`VulkanDynamicQuadRing`、`SectionSortOrder` 与 `VoxelCGpuTelemetry` 统计每帧上传字节、拷贝提交次数与回读字节，并记录 `TRANSFER` 与 `QUAD_SETUP_DYNAMIC` 硬件时间戳
  - [x] 在 `MetricsJsonSerializer`、Web Inspector 前端资产与 `DetailedF7HudFormatter` 展示 PCIe 上传带宽（MB/s）、拷贝次数、`TRANSFER` 与 `QUAD_SETUP_DYNAMIC` 耗时
  - [x] 附带修复：`gpuTotalMs` 优先返回 span 导致 `unattributedGpuMs` 恒为 0；上传/回读拷贝计数拆分
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) a280509

## Phase 2: 零重编缩放、真异步热重载与磁盘双缓存（FR-1）[checkpoint: 7d52421]
- [x] Task: 编写运行时微图元阈值、共享 Session 磁盘缓存与无缝热重载单元测试（Red Phase） 7d52421
  - [x] 在 `voxelc-core` 编写 `FrameUniforms.tuningParams` 微图元阈值往返测试及 `quad_setup` / `quad_setup_dynamic` SPIR-V 编译契约测试
  - [x] 为 `SlangShaderCompiler` 同宏共享 `Session`、~~多线程并行编译~~（因 `slang-compiler.dll` 上游线程安全阻塞延期）及磁盘双缓存（命中、源码 SHA-256 变更失效、驱动 UUID 变更失效、`VkPipelineCache` 持久化与损坏回退）编写单元测试
  - [x] 为 `VoxelCLiveRenderer` 已有管线重载期间保持 `PipelineState.READY` 及旧 PSO 3 帧延迟销毁编写单元测试
- [x] Task: 实现零重编缩放、后台 PSO 创建与磁盘双缓存 7d52421
  - [x] 将 `MICRO_MAX_PIXELS` 与 `MICRO_CUTOUT_MAX_PIXELS` 从编译宏改为 `FrameUniforms.tuningParams` 运行时 uniform（一次性扩容 272B），移除 `VoxelCLiveRenderer` 分辨率变更触发的 Shader 重编逻辑
  - [x] 升级 `SlangShaderCompiler` 支持同宏共享 `Session`，在 `<gameDir>/.voxelc-cache/` 落地 SPIR-V/GLSL 与 `VkPipelineCache` 磁盘持久化缓存
    - **上游阻塞**：跨配置并行编译因 `slang-compiler.dll` 线程不安全（并发 `loadModule` 导致 JVM `EXCEPTION_ACCESS_VIOLATION`）而**延期**，改为单线程串行 + session 复用。详见 `spec.md` FR-1 的 UPSTREAM BLOCKER 条目与 `SlangShaderCompiler` 类注释。
    - **STAGE-COLLISION 修复 (2026-12-01 真机回归)**：首版缓存键遗漏 module/entry，`resolve` 的 vertex/fragment GLSL 碰撞，二次启动把 vertex GLSL 回放进 fragment pipeline → `VK_ERROR_DEVICE_LOST`。修复：`ShaderCacheKey` 增加 `moduleName`/`entryPoint`（`forArtifact` 工厂 + `SCHEMA_VERSION` 1→2 全量失效），session 池保持按配置分桶（stage 隔离由缓存键负责）。回归测试 `SlangCompilerDiskCacheTest.entryPointsOfOneModuleGetSeparateCacheEntries`。详见 `spec.md` FR-1 STAGE-COLLISION FIX 条目。
    - **接手补坑 (2026-12-01)**：补齐 `VulkanComputePipelineSet` 的 `VkPipelineCache` 真实加载/回写/损坏回退与 `VulkanPhysicalDeviceProber.probePipelineCacheIdentity` 硬件标识，修复 `VoxelCLiveRenderer` 重载期间状态掉回 `COMPILING_SHADERS` 及失败后卡死的问题，并将 PSO 创建移至后台线程、旧 PSO 接入 `DeferredCloseQueue(3)`。
  - [x] 将 `VulkanComputePipelineSet` 创建移至后台工作线程，主线程原子切换且重载期间维持旧管线 `READY` 渲染，旧 PSO 走 3 帧延迟销毁
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) 7d52421

## Phase 3: 窗口缩放零卡顿与闲置全屏显存懒加载（FR-2）[checkpoint: c30e9b1]
- [x] Task: 编写 Viewport 高水位防抖、延迟销毁与懒加载镜像单元测试（Red Phase） 01ff0dd
  - [x] 为 Viewport SSBO 64px 对齐高水位扩容/防抖缩容策略及 3 帧延迟销毁队列编写单元测试
  - [x] 为 `VmaVulkanRuntime` 内部 `overlayColor/Depth` 与 `RenderpearlResolveBridge.vanillaColorTex` 按需懒加载编写单元测试
- [x] Task: 实现缩放零卡顿与闲置显存回收 01ff0dd
  - [x] 在 `VmaVulkanRuntime` 落地 Viewport SSBO 高水位防抖与 3 帧延迟销毁队列，替代同步硬拆
  - [x] 在 `VmaVulkanRuntime` 与 `RenderpearlResolveBridge` 将内部 `overlayColor/Depth` 与 `vanillaColorTex` 改为按需懒加载（仅 HDR 回退或 F10 Diff 模式分配）
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) c30e9b1

## Phase 4: PCIe 3 帧 Ring Staging Belt、ReBAR 直写与冗余池裁切（FR-3）[checkpoint: ecdf03e]
- [x] Task: 编写 Ring Staging Belt、ReBAR 直写与冗余池裁切单元测试（Red Phase） 89c437b
  - [x] 为 3 帧持久化 Ring Staging Belt 的线性分配、按目标 Pool 合并 `VkBufferCopy`、溢出弹性回退及 3 帧安全回收编写单元测试
  - [x] 为 `DynamicQuadRingBuffer` 直接映射写入、`BIOME_PALETTE` 按 `biomePaletteCount` 裁切上传与 `OCCUPANCY_BITMAP` 按需门控编写单元测试
- [x] Task: 实现 Ring Staging Belt、ReBAR 直写与冗余池裁切 89c437b
  - [x] 在 `VmaVulkanRuntime` 用 3 帧持久 Mapped Ring Staging Belt 替换 `writePool` 的逐次 `vmaCreateBuffer`/`vmaDestroyBuffer`
  - [x] 消除 `DynamicQuadRingBuffer` 的 30 MiB Java 堆中转并接入 `createBarPreferredBuffer`（ReBAR 硬件直写 `FrameUniforms`、`ShadingUniforms`、`SectionOrder` 与 Stream 2 Ring）
  - [x] 落地 `BIOME_PALETTE` 实际长度裁切上传与 `OCCUPANCY_BITMAP` 按需门控
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) ecdf03e

## Phase 5: Java 主线程零分配与后台 Mesher 彻底解耦（FR-4）[checkpoint: 1b84413]
- [x] Task: 编写后台 Mesher 解耦与主线程零分配热路径单元测试（Red Phase） 1b84413
  - [x] 为后台 `TerrainCoordinator` 直接产出打包后的 Stream 0/1 字节块与 `ThreadLocal` 复用缓冲编写单元测试
  - [x] 为 `VmaRegionArena` `long[] slotLastUsedFrame`、`VanillaVisibilityBridge` 原生 `long` 键与脏检测跳过、及 `Stream2FeatureCapture` `RenderType` 缓存编写单元测试
- [x] Task: 实现后台 Mesher 解耦与主线程零分配改造 1b84413
  - [x] 将 `GreedyMesher.mesh` 与二进制打包移入后台 `voxelc-mesher` 线程（`ThreadLocal` 复用数组），移除进世界多余 `allChanged()` 全量二次重刷
  - [x] 在 `VmaRegionArena`、`VanillaVisibilityBridge`、`Stream2FeatureCapture`、`DynamicVertexConsumer` 与 `VulkanFrameExecutor` 落地零分配热路径与连续栈上描述符批处理
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) 1b84413

## Phase 6: GPU 零契约低垂果实与全量真机回归验证（FR-6）[checkpoint: c352ae0]
- [x] Task: 编写 Phase2 门控修复与天空 `discard` 回归测试（Red Phase） ea65670
  - [x] 为 `Phase2SkipPolicy` 在 `dynamicQuadCount > 0` 时保持静态相机收敛编写单元测试
  - [x] 为 `tile_prefix_sum.slang` 0 遮挡清零 Phase-2 Indirect 与 `resolve.slang` 天空 `discard` 编写 SPIR-V/GLSL 编译契约测试
- [x] Task: 实现 GPU 低垂果实优化并完成全量门禁与 GTX 1070 真机对比 c352ae0
  - [x] 修复 `Phase2SkipPolicy` 与 `tile_prefix_sum.slang` 0 遮挡短路，落地 `resolve.slang` 天空 `discard` 与 `BLIT_VOXEL` 空 Tile 减负
  - [x] 运行 `.\gradlew build` 与 `npx jscpd ... --threshold 3` 确保全量测试与重复率门禁通过
  - [x] 运行 `.\gradlew :voxelc-adapter:runClient` 在 GTX 1070 验证二次启动 `< 100 ms`、缩放 0 重编、F9 无缝热重载、PCIe 实时监控指标、`PHASE2 ≈ 0 ms` 及 `F10` Diff View 零视觉回归
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) c352ae0

## Phase: Review Fixes
- [x] Task: Apply review suggestions 5cb023a
