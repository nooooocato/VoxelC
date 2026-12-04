# Implementation Plan: Architecture Paradigms Constitution, CI Guardrails, 7 P0 Bug Stabilizations & API/Core Contract Freeze (Track A)

## Phase 1: 架构范式宪法与无误报自动化 CI 架构守卫 [checkpoint: 15aa15f]
*Goal: 固化 6 模块软件范式宪法与 5 轨重构边界，构建剥离注释/字符串/文本块字面量的精准 `ArchitectureBoundaryGuardTest`，零白名单锁死 `VulkanSync2` 屏障入口。*

- [x] Task: 核对 `conductor/architecture-paradigms.md`、`conductor/index.md` 与 `AGENTS.md` (02684de)
  - [x] 确认 `AGENTS.md` 6 模块规则、6 模块 `npx jscpd` 命令（含 `voxelc-texture`）及 VGPR 门禁说明全部一致
  - [x] 确认 `conductor/architecture-paradigms.md` 收录完整 FSM 合法转移表、SpongePowered Mixin 包规则、B/C/D 并行文件写隔离矩阵及未接线/暂停类台账
- [x] Task: 扩展 `ArchitectureBoundaryGuardTest` 并消除即时屏障违规（TDD） (15aa15f)
  - [x] 编写注释 + 字符串 + `"""..."""` 文本块剥离器单测（防止 `ShaderCompilerBackend` Javadoc、`VoxelCTextureIsolationTest` 类名字面量、`RefuxSlangBackendTest` 内联 Slang `import` 产生误报）
  - [x] 编写失败守卫测试覆盖全 6 模块 import + FQN 隔离（含禁 `voxelc-api` 引 JOML/SLF4J、禁 `voxelc-core` 引 `adapter`/`texture`）、Renderpearl 包隔离（允许 `dev.voxelc.adapter.backend.vulkan` + `dev.voxelc.adapter.mixin` 4 个 Mixin/Accessor，登记 7 个待 Track C 清零的临时白名单文件）以及全仓禁止绕过 `VulkanSync2` 调用 `vkCmdPipelineBarrier2*` / `VK10.vkCmdPipelineBarrier`
  - [x] 将 `VulkanTierAArrayBackend.java:338` 与 `VoxelCGpuTelemetry.java:236` 迁移至 `VulkanSync2.cmdPipelineBarrier2`，使全部架构守卫测试转绿
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) (15aa15f)
  - [x] 运行 `./gradlew test` 确认架构守卫全绿

## Phase 2: 7 项 P0 正确性、GPU 崩溃与资源泄漏全量止血 [checkpoint: 4ad923a]
*Goal: 逐项 TDD 复现并修复全部 7 类 P0 缺陷及其衍生陷阱（悬空 `pendingCmd` 原生崩溃、`-1 & 0xFFFF` `DEVICE_LOST`、Tier A 子精灵 UV 裁剪丢失、两轴正交退化 NaN 等）。*

- [x] Task: 修复 `Stream2FeatureCapture` 阶段错位、`GeneralQuadCodec` 掩码与 Bindless `-1` 越界炸弹 (5fe9b79)
  - [x] 编写失败单测覆盖：① 非 `FIRST_PERSON_HAND` 阶段调用 `finishHandCaptureAndUpload()` 不重绘世界图元、本帧未执行 `beginFrame` 时 `beginHandFrame()` 安全拒绝、`captureParticles` 严限 `WORLD_3D`；② `GeneralQuadCodec.resolveCutoutMaskId` 对 `isCameraRelative` 返回 `0`；③ `BindlessTextureRegistry.registerOrUpdate` 与 `DynamicTextureResolver.resolveSampler0Slot` 在 `0L`/满槽时返回 `INVALID_SLOT = -1`，且 `DynamicVertexConsumer.configureBatch` 拦截 `< 0 || >= 4096`（消除 `-1 & 0xFFFF == 65535` `DEVICE_LOST`）
  - [x] 实现修复并清理 `Stream2FeatureCapture` / `SkyAndCloudExtractor` 中的 `contains("blocks")` / `== BLOCK_ATLAS_SLOT` 启发式特判，同步更新 `MaterialRegistriesTest` 与 `DynamicPipelineTest`
- [x] Task: 根治 `VulkanTierAArrayBackend`（悬空 `pendingCmd` / 提前销毁 `oldPool` / Sampler 泄漏）与 `TierATextureArrayPoolManager` 竞态 (7188c2c)
  - [x] 编写失败单测复现：扩容 `VkSampler` 所有权丢失泄漏、帧外调用 `growAndCopyPool` 复用已提交悬空 `pendingCmd` 崩溃、无命令缓冲时静默丢层或提前 3 帧销毁尚未拷贝的 `oldPool`、逐层逐 mip 碎 staging/barrier 风暴、`setCurrentFrame` 未同步竞态
  - [x] 实现修复：移除跨帧悬空 `pendingCmd` 改为显式延迟拷贝/上传队列并在实际录制到 `cmd` 时再将 `oldPool` 送入 3 帧延迟回收，活跃池固定 `ownsSampler = true`，合并批量 staging + barrier，并为 `setCurrentFrame` 加 `synchronized`
- [x] Task: 修复 Shader P0 缺陷（`DynamicAnimFrame` `uint2`、`sky_and_clouds` NaN/UB/带宽、Tier A/B UV 分离与 `sampleTieredAlpha*`） (4ad923a)
  - [x] 编写失败契约与 SPIR-V 测试覆盖：① `DynamicAnimFrameLayout` `int` 原始位读写（拒绝 `Float.intBitsToFloat` 次正规数）与 Slang `uint2 uvOffsetA/B`；② `sky_and_clouds.slang` 中 `sampleCelestialBillboard` 两轴正交退化兜底、`evaluateOverworldSky` `rd.xz` 零向量与 `Pow(0, y)` 保护、`!isSky` 像素仅在 `cloud.a > 0.001` 时读写 `uOutColor`；③ `IGeneralAlbedoSampler` 区分 `isTierBHandle ? quadLocalUv : texUv`（保护 Tier A 楼梯/半砖/水流子区域 UV 裁剪与旋转）及 `sampleTieredAlpha*` 委托 `sampleTieredColor*.a`
  - [x] 修改 `DynamicAnimFrameLayout.java`、`v2_types.slang`、`sky_and_clouds.slang`、`material_eval.slang`、`shading_common.slang`、`quad_setup_common.slang`、`blit_general.slang`、`raster_translucent.slang`（同步更新 `DualTierSamplingAndAnimContractTest`）使测试全部转绿
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) (4ad923a)
  - [x] 运行 `./gradlew test` 与 `ShaderStaticMetricsReportTest`（确认全 Pass `0/0` spill 且热路径 `ptxas <= 76`）

## Phase 3: 冻结跨模块公共契约底座（`voxelc-api` + `voxelc-core` 共享值类型 + 19-Pass 遥测） [checkpoint: 18d4ed7]
*Goal: 在串行前置阶段一次性锁死 `voxelc-api`、`voxelc-agent` 与跨模块共享值类型，确保后续 B/C/D 三轨并行时拥有 100% 互不重叠的文件写集合。*

- [x] Task: 落地私有构造 `dev.voxelc.api.contract.PackedTextureHandle` 并拦截 `colorTexHandle = alphaNone()` (0a40d95)
  - [x] 编写 `PackedTextureHandleTest`（覆盖私有构造器封装、Tier A 6-bit `poolId` / 24-bit `baseLayer`、Tier B `< 4096` 校验、`fromWireBits` 校验第 30 位保留位为 `0`、`requireColorHandle()` 拒绝 `0xFFFFFFFF` 防止 GPU 越界访问 `16,777,215` 槽）
  - [x] 实现 `PackedTextureHandle` 并迁移 `MaterialEntryLayout`（修正 `[30:24]` 注释为 `[29:24]`）、`MaterialVariantLayout`、`MaterialTable`、`TierATextureArrayPoolManager.LayerAllocation`、`BlockMaterialRegistry` 及相关测试
- [x] Task: 冻结 `dev.voxelc.api.host` 4-Port 纯 JDK 25 契约与 `VulkanHostGraphicsPort` (60e8e12)
  - [x] 编写纯 JDK 25 单测验证 `HostWorldPort`、`HostModelPort`、`HostGraphicsPort`（含 `CUSTOM_STORAGE_IMAGE_USAGE_BIT`、`SamplerImageHandles`、`HostResolveTargetDesc`）与 `HostClientPort`（前向兼容 `world_streaming_lod_v4`）
  - [x] 在 `voxelc-api` 落地 4-Port 接口，并在 `voxelc-core` 定义 `VulkanHostGraphicsPort extends HostGraphicsPort`（保留完整 LWJGL `VkDevice` 扩展函数表能力）
- [x] Task: 扩展 19-Pass 遥测契约并拆分 `DiagnosticsSpiBridge`（含真实跨 ClassLoader 测试） (045de30)
  - [x] 将 `FrameTelemetryRecord.PASS_COUNT` 从 `17` 扩至 `19`（新增 `ENV_SKY_CLOUDS` 计入总耗时、`HAND_SUBFRAME` 设 `includedInGpuTotal = false`），同步更新 `VulkanTimestampProfiler`（`36` queries/frame）、`DetailedF7HudFormatter` 与 `charts.js`
  - [x] 将 5 个 `Foreign*` 代理类拆出 `DiagnosticsSpiBridge.java`（`< 300` 行），修复第 242 行 `getConstructors()[0]` 为 `findRecordConstructor`，并在 `DiagnosticsSpiTest` 新增真实 child-first `URLClassLoader` 隔离测试覆盖全部 5 个 `Foreign*` 代理
- [x] Task: 下沉 `Oct16NormalCodec` 与 `Stream1QuadList` 至 `voxelc-core` (18d4ed7)
  - [x] 编写单测并在 `voxelc-core` 落地 `Oct16NormalCodec`（复用给 `GeneralQuadLodEncoder`）与 `Stream1QuadList`（接入 `QuadLodBaker`、`HorizontalChainLodBaker` 与 3 参 `SectionMetaLayout.computeSortedBounds`），为 Track C 锁定纯 `voxelc-adapter` 写边界
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) (18d4ed7)
  - [x] 运行全 6 模块 `./gradlew build`、`ShaderStaticMetricsReportTest` 与 6 模块 `npx jscpd`（`< 3%`）
  - [x] 运行 `:voxelc-adapter:runClientWithAgent` 实机验证基础渲染、天空/手部、F8/F10 调试对比视图、楼梯/水流/实体采样，并拉取 `/api/shader-isa` + `/api/metrics`

## Phase: Review Fixes
- [x] Task: Apply review suggestions 0ca1e2f
