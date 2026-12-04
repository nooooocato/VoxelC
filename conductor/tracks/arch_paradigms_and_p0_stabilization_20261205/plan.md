# Implementation Plan: Architecture Paradigms Constitution, CI Guardrails, P0 Bug Stabilization & API Contract Freeze (Track A)

## Phase 1: 架构范式宪法与自动化 CI 架构守卫
*Goal: 正式固化 6 模块软件范式宪法与 VGPR 门禁，将核心模块隔离、Renderpearl 封装与 `VulkanSync2` 安全红线升级为 `./gradlew test` 强制门禁。*

- [ ] Task: 固化 `conductor/architecture-paradigms.md` 与文档导航更新
  - [ ] 确认并完善 `conductor/architecture-paradigms.md`（含 6 模块范式矩阵、包分层红线、CI 门禁清单与 DAG 拓扑）
  - [ ] 核对 `conductor/index.md` 与 `AGENTS.md` 中的范式宪法链接与 VGPR 门禁说明（实机尽量 `<= 64`、`ptxas <= 76`、`0/0` spill）
- [ ] Task: 扩展 `ArchitectureBoundaryGuardTest`（TDD）
  - [ ] 编写失败架构守卫测试，覆盖 6 模块 import 隔离（`api` 纯 JDK、`texture` 零 Vulkan/MC/Core、`shader-compiler` 零 Vulkan/LWJGL/MC/Core、`core` 零 MC/Fabric/Renderpearl/Agent、`adapter` 零 Agent/`refux.slang`、`agent` 仅 API+JDK 且无 JFR）与全仓禁止绕过 `VulkanSync2`/`Sync2BarrierEmitter` 直调 `VK13.vkCmdPipelineBarrier2`
  - [ ] 建立 `com.mojang.renderpearl.backend.vulkan.*` 边界守卫测试框架（Track A 阶段记录待 Track C 收敛的临时白名单，Track C 完成后清零闭合）
  - [ ] 修复测试暴露出的即时违规点（如 `VulkanTierAArrayBackend` 直调 `VK13`），确认全部守卫测试转绿
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew test` 验证新架构守卫全绿

## Phase 2: P0 正确性 Bug 与资源泄漏全量止血
*Goal: 修复审计发现的 7 项 P0 真实 Bug（错绘、NaN、FTZ 归零、Sampler 泄漏、静默丢层、UV 错传、slot 0 启发式猜测），逐项 TDD 覆盖。*

- [ ] Task: 修复 Adapter 与 Core 运行时 P0 缺陷
  - [ ] 编写失败单测复现：`Stream2FeatureCapture.finishHandCaptureAndUpload()` 在非 `FIRST_PERSON_HAND` 阶段错误重绘世界动态图元；`GeneralQuadCodec.resolveCutoutMaskId` 缺失 `isCameraRelative` 判断；`BindlessTextureRegistry.registerOrUpdate` 满槽/失败与 `BLOCK_ATLAS_SLOT(0)` 冲突
  - [ ] 实现修复：`finishHandCaptureAndUpload` 增加阶段守卫；`GeneralQuadCodec` 与 `v2_types.slang` 对齐；`BindlessTextureRegistry` 引入显式 `INVALID_SLOT = -1` 并删除 `Stream2FeatureCapture`/`SkyAndCloudExtractor` 中的 `contains("blocks")` 启发式特判
- [ ] Task: 修复 `VulkanTierAArrayBackend` 4 处缺陷与 `TierATextureArrayPoolManager` 线程可见性
  - [ ] 编写失败单测复现：扩容 `VkSampler` 所有权丢失泄漏、`pendingCmd == null` 静默丢层、单 mip barrier/staging 膨胀、`setCurrentFrame` 竞态
  - [ ] 实现修复：切换 `VulkanSync2.cmdPipelineBarrier2`、修正扩容 `ownsSampler` 交接、为 `pendingCmd == null` 提供延迟拷贝队列或显式报错、改用批量 staging + 合并 barrier、修复 `setCurrentFrame` 同步
- [ ] Task: 修复 Shader P0 缺陷（`DynamicAnimFrame` `uint2`、`sky_and_clouds` NaN/带宽、`localUv` 错传、`sampleTieredAlpha*`）
  - [ ] 编写失败契约与 SPIR-V 测试覆盖：`DynamicAnimFrame` 整数层偏移不经 `float` bit-pun、`sky_and_clouds` 平行向量零 NaN 与非天空像素懒读写、Tier B 动画 `localUv` vs `atlasUv` 分离、`sampleTieredAlpha*` Tier B 动画与 Tier A 回退
  - [ ] 修改 `DynamicAnimFrameLayout.java`、`v2_types.slang`、`sky_and_clouds.slang`、`material_eval.slang`、`blit_general.slang`、`raster_translucent.slang` 使测试全部转绿
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew test` 与 `ShaderStaticMetricsReportTest`（确认 `0/0` spill 且满足 `ptxas` 预算）

## Phase 3: 冻结 `voxelc-api` 公共契约底座与 `DiagnosticsSpiBridge` 拆分
*Goal: 在 `voxelc-api` 冻结 `PackedTextureHandle` 与 4-Port 纯 JDK 25 接口，为后续 B/C/D 三个并行 Track 锁死稳定边界。*

- [ ] Task: 落地 `dev.voxelc.api.contract.PackedTextureHandle` 真·类型安全值对象
  - [ ] 编写 `PackedTextureHandleTest`（覆盖 Tier A/B 编解码、6-bit poolId 范围校验、拒绝非法原始值、消除 `0` 误变 Tier A(0,0) 陷阱）
  - [ ] 在 `voxelc-api` 实现 `PackedTextureHandle` 并迁移 `MaterialEntryLayout`、`MaterialTable`、`BlockMaterialRegistry` 及相关测试全面采用强类型句柄（同步修正 `MaterialEntryLayout` `[30:24]` 注释与 `0x3F` 掩码一致）
- [ ] Task: 冻结 `dev.voxelc.api.host` 4-Port 纯 JDK 25 接口骨架
  - [ ] 编写纯 JDK 25 契约与默认/无依赖单测覆盖 `HostWorldPort`、`HostModelPort`、`HostGraphicsPort`、`HostClientPort`
  - [ ] 在 `voxelc-api` 落地 4-Port 接口定义与配套不可变值对象（确保零 LWJGL/Vulkan/JOML/MC 依赖）
- [ ] Task: 拆分 `DiagnosticsSpiBridge.java`（644 行 → `< 600` 行）
  - [ ] 将 5 个 `Foreign*` 跨 ClassLoader 代理类拆为包内私有类，跑通既有跨 ClassLoader 测试集
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行全 6 模块 `./gradlew build`、`ShaderStaticMetricsReportTest` 与 `npx jscpd`（`< 3%`）
  - [ ] 运行 `:voxelc-adapter:runClientWithAgent` 实机验证基础渲染、天空/手部、Diff View 并拉取 `/api/shader-isa` + `/api/metrics`
