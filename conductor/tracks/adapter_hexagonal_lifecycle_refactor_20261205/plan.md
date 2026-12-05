# Implementation Plan: Adapter Hexagonal 4-Port Boundary, Root Runtime & Complete Lifecycle FSM (Track C)

## Phase 1: 4-Port 收敛、`VoxelCClientRuntime` 根容器、薄 Mixin 防腐层与最小化视口防护
*Goal: 收口 `dev.voxelc.adapter.backend.vulkan` 清空 7 文件临时白名单，消灭业务类可变 `static` 字段与死代码，统一 `mainRenderTarget` 视口源并根治窗口最小化 `0x0 -> 1x1` 显存越界。*

- [x] Task: 落地 4-Port 实现、收口 `dev.voxelc.adapter.backend.vulkan` 并清理死端口/死注册表 (cc8a841)
  - [x] 编写单测验证 `HostWorldPort` / `HostModelPort` / `VulkanHostGraphicsPort` / `HostClientPort` 实现与唯一权威 `mainRenderTarget` 视口尺寸及 `0x0` 最小化短路保护
  - [x] 将 7 个非 Mixin Renderpearl 引用文件全部收敛至 `dev.voxelc.adapter.backend.vulkan`（同步将 `RenderpearlResolveBridge` 600 行拆至 `< 600` 行），退役旧 5-Port（`VulkanConstMixin` 改引 `HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT`）并删除 0 调用的 `DynamicExtractor` / `DynamicExtractorRegistry`
- [x] Task: 引入 `VoxelCClientRuntime` 与 `ClientFrameLifecycleBridge`，修正全部 11 个 `@Mixin` (6f36825)
  - [x] 将 `VoxelCClientMod`、`RenderpearlCameraExtractor`、`SkyAndCloudExtractor`、`SectionCompileHooks`（修复 `minTrackedSecY`/`maxTrackedSecY` 竞态）的可变静态态迁入 `VoxelCClientRuntime`，清理死字段与死方法（`inWorldRender`、`initialCatchUpFrames`、`consecutiveDrainedFrames`、`measureVisibleCoverage`、`prewarmShadersAsync`、`reloadShadersImmediate`、`resolveSuppressedRenderShape` 及 `GameRendererMixin:57` 每帧 `new Matrix4f()`）
  - [x] 重构全部生命周期/渲染 Mixin 单行转发至 `ClientFrameLifecycleBridge`，并按 MC 26.3 字节码修正 `LevelRendererMixin` 全部 4 处错名布尔参数（`useImprovedTransparency`、`hasAlwaysOnTopGizmos`、`consistentDepthRequired`、`hasPostEffects`）
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) [checkpoint: 6f36825]
  - [x] 运行 `./gradlew test` 确认 Renderpearl 临时白名单清零且 4-Port 单测全绿

## Phase 2: 完整 `DynamicFrameCaptureSession` 状态机、ReBAR 激活与 Fabric `v1` 生命周期总线
*Goal: 落地覆盖 F8/F1/F5/切世界首帧全部真实分支的 FSM 与零分配分类缓存，打通 `mapSlot` ReBAR 直写，消除 `F3+T` / 切维度 / 单人退主菜单的时序踩踏与显存残留。*

- [x] Task: 落地 `DynamicFrameCaptureSession` 完整状态机、组件拆分与 `mapSlot` 绑定 (70fd01a)
  - [x] 编写失败单测覆盖完整状态转移表：常规 `IDLE -> WORLD_3D -> WORLD_FLUSHED -> FIRST_PERSON_HAND -> IDLE`、非 F10 的 F8 调试模式 `WORLD_FLUSHED -> IDLE` 无异常短路、切世界首帧中途就绪 `IDLE --beginFirstPersonHand()--> IDLE` 安全拒绝、任意阶段 `endFrameOrAbort() -> IDLE`、真非法重入抛 `IllegalStateException`、`(RenderType, BatchConfig)` 池隔离及 `(RenderType, RendererOverrideKind)` 阴影/火焰零分配缓存命中
  - [x] 拆分 `Stream2FeatureCapture`（617 行）为 `DynamicFrameCaptureSession` + `Stream2PipelineClassifier` + `Stream2ConsumerPool`，并在 `VoxelCRegistrySync` 转发 `mapSlot(int, int)` 配合后端绑定激活 ReBAR 直写
- [x] Task: 落地 Fabric `v1` `ClientResourceReloadCoordinator`、同步维度切换与单人退服回收 (81575cd)
  - [x] 编写失败单测覆盖：非 Bindless 模式下 `F3+T` 触发、权威 `frameIndex` 保证 3 帧延迟描述符回收、`MicroLodGsonLoader` 变更触发 `ShaderPipelineManager` 重编 Slang overlay、同步 `AFTER_CLIENT_LEVEL_CHANGE` 不踩踏新维度首帧天空/实体/区块、以及单人 *"Save & Quit to Title"* 完整释放 `VmaRegionArena`
  - [x] 基于 `ResourceLoader.get(PackType.CLIENT_RESOURCES)`（排序在 `ATLAS`/`MODELS` 之后）与 `ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE` + `clearClientLevel` 钩子实现有序 `ClientLifecycleParticipant` 总线，将 `syncBlockAtlasPin(long frameIndex)` 退化为纯描述符同步
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) [checkpoint: 81575cd]
  - [x] 运行 `./gradlew :voxelc-adapter:test` 验证状态机与生命周期总线全绿

## Phase 3: 双点区块序列号、`onChunkUnload` 防复活、打包去重与上帝类拆分
*Goal: 根治 `compileSync` 乱序覆盖、活塞跨帧撕裂、卸载区块复活与水体火把光照接缝，将 `voxelc-adapter` 全部 Java 类压回 `< 600` 行。*

- [x] Task: `TerrainCoordinator` 双点序列号校验、独立 `sync` 队列与 `onChunkUnload` 清理 (308bf80)
  - [x] 编写失败单测复现：① 后台任务比 `compileSync` 早 0.1ms 入 `pendingUploads` 但在同帧排空时后执行导致旧几何反盖新编辑；② 双区块活塞 `compileSync` 被 2ms 预算拆成两帧；③ 已卸载区块的在途任务下一帧重新上传复活并导致序列号表无限膨胀
  - [x] 在任务完成入队与 `SectionUploadController` 出队上传**两处**均校验递增序列号，拆出不受 2ms 截断的 `syncPendingUploads`，接入 `TerrainCoordinator.onChunkUnload(chunkX, chunkZ)` 清理队列与序列号表，并将 `installSectionCompileHook` 移出 `VoxelCRegistrySync`
- [x] Task: 接入 `Stream1QuadList` / `Oct16NormalCodec`、修复天空/水体缺陷并拆分全部超标大类 (b51629a)
  - [x] 在 8 个世界提取/上传类全面接入 Track A 的 `Stream1QuadList` 与 `Oct16NormalCodec`，让 `SectionUploadController` 在 `packed == null` 时复用 `BackgroundSectionPacker.pack`（同步更新 `SectionUploadControllerTest` 与 `BiomePaletteTrimTest`）
  - [x] 修复 `SkyAndCloudExtractor` 4 处问题（`cloudAlphaByte / 255f`、`CLOUD_WRAP_TICKS`、天体槽跨帧缓存、分阶段日志开关）与 `VanillaFluidQuadBridge` 火把旁水体误判自发光 Bug（改用 `blockState.getLightEmission() > 0`）
  - [x] 拆分 `VoxelCGpuBridge`（730 行）、`TerrainCoordinator`（665 行）、`VoxelCLiveRenderer`（653 行）、`RenderpearlCameraExtractor`（612 行）确保 `voxelc-adapter` 全员 `< 600` 行（且 `SubchunkExtractor` `< 600` 行）
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) [checkpoint: b51629a]
  - [x] 运行全 6 模块 `./gradlew build`、6 模块 `npx jscpd < 3%`
  - [x] 运行 `git status` 确认未越界修改 `voxelc-core` 业务/Layout 文件或 `*.slang`
- [x] Task: Review Fixes (`@review-c`) (f2ff56e)
  - [x] 补全 `ClientFrameLifecycleBridge`、`VoxelCClientRuntime`、`MinecraftHostWorldPort`、`MinecraftHostModelPort`、`RenderpearlVulkanBackendPort`（含 `ProbeResult` `@param`）、`Stream2PipelineClassifier.BatchConfig` 与 `Stream2ConsumerPool.HandCaptureRange` 的 Javadoc，并清理冗余标签与测试 `+ 0` 表达式
