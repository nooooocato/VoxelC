# Implementation Plan: Adapter Hexagonal 4-Port Boundary, Root Runtime & Explicit Lifecycle FSM (Track C)

## Phase 1: 实例化根容器、`ClientFrameLifecycleBridge` 与 4-Port 实现收敛
*Goal: 消灭 `voxelc-adapter` 业务类可变 `static` 状态，把 Mixin 收敛到薄防腐层，把 Renderpearl 句柄解包严限 `HostGraphicsPort` 实现包。*

- [ ] Task: 落地 4-Port 实现与 `RenderpearlVulkanHandles` 收口
  - [ ] 编写单元测试验证 `HostWorldPort` / `HostModelPort` / `HostGraphicsPort` / `HostClientPort` 适配器实现与统一视口尺寸来源
  - [ ] 合并 4 处重复的 Renderpearl Vulkan 句柄解包到 `HostGraphicsPort` 实现包，淘汰旧 5-Port；闭合 `ArchitectureBoundaryGuardTest` 中的 Renderpearl 临时白名单
- [ ] Task: 引入 `VoxelCClientRuntime` 根容器与 `ClientFrameLifecycleBridge`
  - [ ] 将 `VoxelCClientMod`、`RenderpearlCameraExtractor`、`SkyAndCloudExtractor` 的可变静态帧状态迁入 `VoxelCClientRuntime` 实例，删除死字段（`inWorldRender`、`initialCatchUpFrames`、`consecutiveDrainedFrames`）
  - [ ] 重构 `LevelRendererMixin`、`GameRendererMixin`、`CloudRendererMixin` 仅一行转发给 `ClientFrameLifecycleBridge`（修正 `LevelRendererMixin` 残留参数名 `renderClouds` → `hasPostEffects`）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew test` 确认 4-Port 与 Renderpearl 架构守卫全绿

## Phase 2: 显式 Stream 2 / Hand FSM 与独立资源重载总线
*Goal: 用显式 FSM 取代静态分裂状态，用有序 `ClientLifecycleParticipant` 总线取代寄生在 Bindless Slot 0 上的重载检测。*

- [ ] Task: 落地 `DynamicFrameCaptureSession` 显式状态机与组件拆分
  - [ ] 编写失败单测覆盖完整状态迁移表 `IDLE -> WORLD_3D -> WORLD_FLUSHED -> FIRST_PERSON_HAND -> IDLE`、非法迁移拦截、以及共享 `RenderType` 不同 `BatchConfig` 不相互覆盖
  - [ ] 拆分 `Stream2FeatureCapture`（617 行）为 `DynamicFrameCaptureSession` + `Stream2PipelineClassifier` + `Stream2ConsumerPool`，删除 11 个静态字段与 7 处到处散布的防御性 `finishCaptureForFrame()`
- [ ] Task: 落地 `ClientResourceReloadCoordinator` 与 `ClientLifecycleParticipant`
  - [ ] 编写失败单测覆盖：非 Bindless 模式下 F3+T 重载触发、真实 `frameIndex` 保护 3 帧延迟回收窗、同帧天空捕获不被 reload 踩踏、`BindlessTextureRegistry` 与 `TierATextureArrayPoolManager` 联动重置
  - [ ] 实现独立重载协调器并将 `VoxelCRegistrySync.syncBlockAtlasPin(long frameIndex)` 退化为纯描述符同步
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew :voxelc-adapter:test` 验证状态机与重载时序单测全绿

## Phase 3: 区块版本防乱序、打包去重与上帝类拆分
*Goal: 消除 `compileSync` 并发乱序覆盖与跨区块预算截断，收口平行列表与重复代码，将所有核心 Adapter 类压回 `< 600` 行。*

- [ ] Task: `TerrainCoordinator` per-section 版本号与同步队列保证
  - [ ] 编写失败单测复现：在飞旧异步任务晚于 `compileSync` 完成导致旧几何覆盖新编辑；双区块活塞 `compileSync` 被 2ms 预算拆到两帧
  - [ ] 引入 per-section `AtomicLong` 递增版本号丢弃落后异步结果，分离 `sync` 与普通 `priority` 预算消费，并将 `installSectionCompileHook` 移出 `VoxelCRegistrySync`
- [ ] Task: 打包/编码去重、`SkyAndCloudExtractor` 清理与上帝类拆分
  - [ ] 引入 `Stream1QuadList` 替代 8 处平行列表；`SectionUploadController` 在 `packed == null` 时复用 `BackgroundSectionPacker.pack`；将 `encodeOct16Normal` 上收至 `voxelc-core`
  - [ ] 修复 `SkyAndCloudExtractor` 云透明度硬编码、魔术周期 `400L`、每帧重复查询天空图集与单日志开关；修复 `VanillaFluidQuadBridge` 自发光判断改用 `blockState.getLightEmission()`
  - [ ] 拆分 `VoxelCGpuBridge`（730 行）、`TerrainCoordinator`（665 行）、`VoxelCLiveRenderer`（653 行）、`RenderpearlCameraExtractor`（612 行）均 `< 600` 行
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行全 6 模块 `./gradlew build`、`npx jscpd < 3%`
  - [ ] 实机 `:voxelc-adapter:runClientWithAgent` 验证 F3+T 重载、切世界、F8/F10 Diff View、活塞/粒子/手部与天空零回归，拉取 `/api/shader-isa` + `/api/metrics`
