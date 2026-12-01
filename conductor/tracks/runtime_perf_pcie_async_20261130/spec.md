# Specification: Runtime Fluency, Zero-Alloc Java, Ring Staging/PCIe Telemetry & Zero-Contract GPU Perf (`runtime_perf_pcie_async_20261130`)

## 1. Overview
在严守四模块边界（`voxelc-api` / `voxelc-core` / `voxelc-adapter` / `voxelc-agent`）并保持 `shaders/common/v2_types.slang` 全部 `std430` GPU 结构体尺寸与 `ArrayStride` 零变更的前提下，系统性解决启动/进世界/窗口缩放/F9 热重载卡顿，消除 Java 主渲染线程每帧分配与 PCIe `vmaCreateBuffer` 小包风暴，补齐完整的 PCIe 传输次数、带宽与延迟监控，并修复 `Phase2SkipPolicy` 误触发与天空全屏冗余写回带宽浪费。

## 2. Functional Requirements

### FR-1: 零重编缩放、真异步无缝热重载与磁盘双缓存
- **微图元阈值运行时化**：
  - 移除 `MICRO_MAX_PIXELS` 与 `MICRO_CUTOUT_MAX_PIXELS` 编译期宏，改为 `FrameUniforms` 新增的 `uint4 tuningParams` 运行时 uniform（`.x = microMaxPixels`、`.y = microCutoutMaxPixels`、`.zw` 预留），`quad_setup.slang` 与 `quad_setup_dynamic.slang` 经 `quad_setup_common.slang` 的 `decodeMicroMaxPixels()` / `decodeMicroCutoutMaxPixels()` 读取，彻底移除分辨率变化导致的 Shader 全量重编，保证主界面预编译 100% 命中。
  - `flags`（`binAndDebug.z`）只承载既有 `heavyTileChunkQuads`（`[31:16]`），低 16 位留作应急预留，不再打包微图元阈值。此改动需要一次性扩容 `FrameUniforms` 至 272B（见 §3 契约冻结的 DEVIATION 条目），以保留未来的设备自适应参数空间。
- **真异步编译与无闪屏热切换**：
  - 当已有可用编译产物时，F9 热重载或异步重编期间保持 `PipelineState.READY` 继续渲染旧管线，禁止回退原版或清空渲染状态。
  - ~~`SlangShaderCompiler` 对同宏集合的 Compute Pass 共享同一个 Slang `Session`，并在多线程池下并行编译不同宏集合/变体。~~
  - `SlangShaderCompiler` 对同宏集合的 Compute Pass **共享同一个 Slang `Session`**（模块解析结果复用）。
    - **UPSTREAM BLOCKER (2026-11-30, user-approved deferral)**：**跨配置并行编译暂不实现**。实测 `io.github.refux:slang-java 0.0.12` 经 `slang-compiler.dll` 时，多个线程对共享同一 `GlobalSession` 的多个 `Session` 并发调用 `ISession.loadModule` 会触发 `EXCEPTION_ACCESS_VIOLATION`，**整个 JVM 崩溃**（崩溃现场：4 个 `VoxelC-Slang-Parallel` 线程同时位于 `slang-compiler.dll` 内）。这是上游绑定/编译器的线程安全限制，非本项目可绕过。
    - 当前实现：编译在**单线程执行器**上串行执行（`SlangShaderCompiler.COMPILER_THREAD_NAME`），`SlangSessionPool.MAX_SESSIONS_PER_CONFIG = 1`，仍保留 session 复用带来的模块解析收益。
    - 解锁条件：出现**明确声明线程安全并发 session** 的 Slang 绑定或编译器版本。届时只需把 `SlangShaderCompiler.compileExecutor` 的单线程工厂换成固定线程池、并把 `MAX_SESSIONS_PER_CONFIG` 提高到 >1，`compileBatch` 的签名与顺序保证已为异步实现预留，调用点无需改动。
  - 将 `vkCreateComputePipelines` 移至后台工作线程执行，主渲染线程仅做原子引用切换，旧 `VulkanComputePipelineSet` 放入 3 帧延迟销毁队列。
- **磁盘双缓存（SPIR-V + `VkPipelineCache`）**：
  - 在 `<gameDir>/.voxelc-cache/` 持久化缓存编译后的 SPIR-V/GLSL 字节码以及 Vulkan `VkPipelineCache` 二进制数据。
  - 缓存键包含 `SlangBuildTag + 全部着色器源码 SHA-256 + 排序后编译宏 + GPU Vendor/Device/Driver/PipelineCacheUUID + ModuleName + EntryPoint`，源码变更或驱动升级自动失效；F9 热重载自动刷新缓存。
  - **STAGE-COLLISION FIX (2026-12-01, 真机回归)**：首版磁盘缓存键遗漏 `ModuleName + EntryPoint`，导致 `resolve` 模块的 `vertexMain`（vertex GLSL）与 `fragmentMain`（fragment GLSL）哈希到同一 artifact id；二次启动命中热缓存时把 vertex GLSL 回放进 fragment pipeline，驱动报 `Couldn't parse GLSL: 'gl_VertexIndex'` 并 `VK_ERROR_DEVICE_LOST`。修复：`ShaderCacheKey` 增加 `moduleName`/`entryPoint` 字段（经 `forArtifact` 工厂强制，无入口点参数的构造方式不存在），`SCHEMA_VERSION` 1 → 2 使旧条目全部失效。Session 池**保持按编译配置分桶**（module/entry 不入 key）：Slang 在链接期区分入口点，同一解析模块的两个 stage 变体共享 session 是正确的，且保住模块解析复用收益；stage 隔离由磁盘缓存键负责。回归测试：`SlangCompilerDiskCacheTest.entryPointsOfOneModuleGetSeparateCacheEntries`（两次「启动」，vertex/fragment 各自冷 miss → 热 hit，且 fragment 产物断言不含 `gl_VertexIndex`）。

### FR-2: 窗口缩放零卡顿与闲置全屏显存懒加载
- **SSBO 高水位防抖与 3 帧延迟回收**：
  - `VmaVulkanRuntime` 的 17 个按索引寻址的 Viewport SSBO 采用 64px 对齐的高水位扩容策略（拖拽缩小期间不反复销毁重建，尺寸稳定后防抖缩容）。
  - 旧 `ViewportResources` 与 `RenderpearlResolveBridge` 旧全屏 Target 统一进入 **3 帧延迟销毁队列**，消除缩放期间的驱动同步卡顿与 in-flight 销毁风险。
- **闲置全屏镜像按需懒加载**：
  - `VmaVulkanRuntime` 内部 `vr.overlayColor` / `vr.overlayDepth` 仅在非直写回退（如未来 HDR `RGBA16F`）时按需创建；`RenderpearlResolveBridge.vanillaColorTex` 仅在开启 `F10` Diff Compare 时按需创建（常规模式立省 16–64 MB 显存）。

### FR-3: PCIe 3 帧 Ring Staging Belt、ReBAR 直写与冗余池裁切
- **3 帧持久化 Ring Staging Belt**：
  - 在 `VmaVulkanRuntime` 中用 3 帧环形持久化 Mapped Staging Slab（单帧线性追加、按目标 Pool 合并 `VkBufferCopy` Region、超大单次拷贝弹性回退、满 3 帧安全回收）替换 `writePool` 的逐次 `vmaCreateBuffer`/`vmaDestroyBuffer` 小包风暴。
- **Stream 2 零堆中转与 ReBAR 直写**：
  - 消除 `DynamicQuadRingBuffer` 的 30 MiB Java 堆内中转缓冲，直接向原生映射内存写入。
  - 在支持 `DEVICE_LOCAL | HOST_VISIBLE`（ReBAR/SAM/UMA）的设备上，对 `FrameUniforms`、`ShadingUniforms`、`SectionOrder` 与 Stream 2 动态 Ring 启用 `VmaVulkanRuntime.createBarPreferredBuffer` 零拷贝直写；非 ReBAR 设备回退至持久 Mapped Staging + 合并 Copy。
- **冗余池上传裁切与门控**：
  - `BIOME_PALETTE` 仅上传实际填充的 `biomePaletteCount * 4` 字节（替代固定 `1,024B`）。
  - `OCCUPANCY_BITMAP` 增加按需门控开关（无 Shader Pack 声明体素追踪/RTGI 需求时跳过上传，需要时自动开启并补传）。

### FR-4: Java 主线程零分配与后台 Mesher 彻底解耦
- **后台 Mesher 全流程解耦**：
  - 将 `GreedyMesher.mesh(snap)` 及 Stream 0 / Stream 1 二进制打包从 `VoxelCGpuBridge.drainAndUploadSections`（主渲染线程）彻底迁移至后台 `voxelc-mesher` 线程，在后台线程使用 `ThreadLocal` 复用临时分类/网格/打包缓冲，避免主线程卡顿并让 `RenderSectionRegion` 提前释放。
  - 移除进世界时 `residentSections == 0` 触发的多余 `mc.levelExtractor.allChanged()` 全量二次重刷；保留 Vanilla 原版 `SectionCompiler` 以维持 `F8`/`F10` 零空洞瞬切体验。
- **Render Thread 每帧零分配热路径**：
  - `VmaRegionArena.touchSectionSlots` 改为原生 `long[] slotLastUsedFrame` 原地写入，消除每帧数百次 `new ResidentSection` 与 `HashMap.put`。
  - `VanillaVisibilityBridge` 改用原生 `long` 坐标键查找并缓存可见槽位脏状态，相机与可见集未变时跳过重排与 `sectionOrder` 的 `vkCmdUpdateBuffer`。
  - `Stream2FeatureCapture` 按 `RenderType` 缓存 `BatchConfig`（资源重载时失效），消除每批次 `prepareTextures` 与字符串拼接；`DynamicVertexConsumer` 直接写入映射缓冲游标，消除每 Quad 的 `GeneralQuad` Record 分配。
  - `VulkanFrameExecutor.pushDescriptors` 改为复用缓冲数组并一次性连续 `VkDescriptorBufferInfo.calloc(n, stack)` 填充。

### FR-5: 完整 PCIe 可观测性与缺失 Timestamp 补齐
- 修复 `VoxelCLiveRenderer.publishTelemetry` 硬编码 `stagingUploadBytes = 0L` 与将 `activeSections` 误传为 `residentSections`（应为实际 `dispatchedSections`）的 Bug。
- 在 `voxelc-api` 的 `FrameTelemetryRecord` 中扩展 `pcieCopyCount`（每帧 `vkCmdCopyBuffer` / `vkCmdUpdateBuffer` 提交次数）与 `pcieReadbackBytes`（每帧回读字节数），并保持向后兼容构造器。
- 在 `VulkanTimestampProfiler` 中为 `TRANSFER`（PCIe Staging/Update + Barrier 窗口）与 `QUAD_SETUP_DYNAMIC` 分配硬件 Timestamp Query 槽位，消除未归因耗时盲区。
- 同步更新 `BandwidthEstimator`、`MetricsJsonSerializer`、Web Inspector 前端面板与 `DetailedF7HudFormatter`，实时呈现 PCIe 上传带宽（MB/s）、拷贝次数、Transfer 耗时与 Stream 2 Setup 耗时。

### FR-6: GPU 零契约低垂果实（`Phase2SkipPolicy` 修复 + 天空带宽减半）
- 修复 `Phase2SkipPolicy` 因 `dynamicQuadCount > 0` 在真实世界常驻实体/粒子时永远无法跳过静止 Phase 2 的 Bug；并在 `tile_prefix_sum.slang` Phase-1 末尾当 `uOccludedList[0] == 0 && uOccludedQuads[0] == 0` 时直接清零 Phase-2 Indirect Dispatch 参数，兼顾静止与运动零空转。
- 在 `resolve.slang` 中对天空像素（`color.a == 0.0`）执行 `discard`，避免全屏 ROP 对天空做无效 Premultiplied Blend 与深度 `0.0` 覆盖；同步优化 `blit_voxel.slang` 对空 Tile 的冗余写回，保持 `F10` Vanilla Diff View 零视觉偏差。

## 3. Non-Functional Requirements
- **模块边界**：严守 `voxelc-api`（纯 JDK 25 stdlib）、`voxelc-core`（无 Minecraft/Fabric/agent）、`voxelc-adapter`（无 agent）、`voxelc-agent`（独立 `-javaagent`）。
- **契约冻结**：`shaders/common/v2_types.slang` 中所有 `std430` 结构体字节大小与 `ArrayStride` 保持 100% 不变。
  - **DEVIATION (2026-11-30, user-approved)**：`FrameUniforms` 由 256B 扩容至 **272B**，新增末尾 `uint4 tuningParams`（offset 256..271，其 `std430 ArrayStride` 256 → 272）。原因：`binAndDebug.z`（`flags`）的 32 位在塞入 `microMaxPixels`/`microCutoutMaxPixels` 后全部耗尽，后续任何设备自适应参数都将无处安放。影响面仅限 `FrameUniforms` 自身：其 `ArrayStride` 与 Java `BYTE_SIZE` 同步改为 272，**其余结构体**（`QuadData` 8 / `EdgeEq` 16 / `MaterialVariant` 24 / `MaterialEntry` 32 / `SectionMeta` 48 / `CutoutAlphaMask` 64 / `GeneralQuad` 80 / `ShadingUniforms` 80 / `RasterQuad` 144）的字节大小与 `ArrayStride` **保持 100% 不变**，并由 SPIR-V 契约测试逐一断言。此扩容为一次性例外，用户明确要求「下不为例」；后续新增调优参数必须复用 `tuningParams` 的预留槽位（`.zw` 及未来新增 vec4），不得再次扩容。
- **跨平台通用**：所有优化在 Wave16/32/64、ReBAR 与非 ReBAR 显卡、桌面 GPU 与移动 TBDR GPU 上均安全兼容且正向收益。
- **质量门禁**：`./gradlew build` 100% 通过，`npx jscpd` 重复率 `< 3%`。

## 4. Acceptance Criteria
1. `./gradlew build`（全量 GPU-free JUnit 5 与 SPIR-V 契约测试）100% 通过。
2. `npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` 通过。
3. GTX 1070 真机实测（`1920×1009`，`SHADED`，`http://127.0.0.1:26300/api/metrics`）：
   - 二次启动磁盘缓存命中 `< 100 ms`，进世界与窗口拖拽缩放 **0 次 Shader 重编**，拖拽过程无明显驱动停顿；
   - F9 热重载全程画面不回退原版、不闪烁、无主线程明显掉帧；
   - Web Inspector 与 F7 HUD 实时展示非零且准确的 PCIe 上传字节/带宽、拷贝次数、`TRANSFER` 与 `QUAD_SETUP_DYNAMIC` GPU 耗时；
   - 静止含实体视角下 `PHASE2` 趋近 `0 ms`，主线程 `cpuTotalMs` 与 GPU `FRAME_SPAN` 均较基线明显下降，`F10` Vanilla Diff View 零视觉回归。

## 5. Out of Scope
- `RasterQuad` 144B → 64B 热冷拆分与 `std430` 布局演进（留作下一独立 Track）。
- 跳过 Vanilla 原版 `SectionCompiler` VBO 构建（保留 F8/F10 瞬切体验）。
