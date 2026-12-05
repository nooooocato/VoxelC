# Implementation Plan: RenderGraph Production Unification, Dead-Code Purge & Core Runtime Slimming (Track B)

## Phase 1: 补齐 `RenderGraph` 真实生产拓扑与零分配 `RenderGraphExecutor` [checkpoint: 7ac823b]
*Goal: 修复 `VIS_BUFFER` 越界计算，建模双级合并 SPD `HIZ_BUILD`、9 路 Indirect Dispatch、Phase-2 中途 `TRANSFER` 与 3 处蓄意省屏障链路，实现条件跳过零 VVL 报错的 `RuntimeResourceStateTracker`。*

- [x] Task: 修复 `CanonicalResource.VIS_BUFFER` 并扩展生产资源目录、Stage 序与 `DispatchRule` (`69a2292`)
  - [x] 编写失败单测覆盖：`VIS_BUFFER` 按 `totalTiles * 1024 * 8` 精确对齐（消除 1080p 122 KB 溢出）；全量瞬态与外部导入资源注册；双级合并 SPD `HIZ_BUILD`（Stage A `mips 0..4` + 条件 Stage B `mips > 5` + 24B Push Constants）；9 路 `READ_INDIRECT_ARGS`（含视口相关 `(4+mips)*16` 与 `(5+mips)*16` 偏移）；Pre-Frame 与 Phase-2 中途 `TRANSFER` 节点排序（确保 Phase 2 绝不排到 Phase-1 `RASTER_LARRABEE` 之前）及 Hand SubGraph 复用
  - [x] 扩展 `CanonicalResource` / `EngineGraphResource`、`ResourceAccessMode`（新增 `READ_INDIRECT_ARGS` 与并发/不相交写语义）、`RenderStageId`、`DispatchRule`、`RenderPassSpec` 与 `RenderGraph`
- [x] Task: 新建零分配 `RenderGraphExecutor` + `RuntimeResourceStateTracker` 并修复每绑定 Sampler Layout (`7ac823b`)
  - [x] 编写失败单测覆盖：动态跳过 `QUAD_SETUP_GENERAL` / `QUAD_SETUP_DYNAMIC` / Phase 2 / `BLIT_GENERAL` / `ENV_SKY_CLOUDS` / Hand 时，平面数组 `RuntimeResourceStateTracker` 仍输出精确 `oldLayout -> newLayout` 与 `WRITE -> READ` 屏障（无 RAR 漏屏障与 `oldLayout` 失配），同时保留 3 处蓄意零屏障链路（Setup 三连、Opaque->Cutout 光栅、`BLIT_VOXEL -> BLIT_GENERAL`）
  - [x] 实现 `RenderGraphExecutor`（动态从 `ComputePassId.descriptorPlan()` 推导资源读依赖，不触碰 `ComputePassId.java`；补齐 `HIZ_BUILD` 多 mip 存储图像绑定；接入 `ENV_SKY_CLOUDS` 与 `HAND_SUBFRAME` GPU Timestamp；将 `Sync2BarrierEmitter` 委托至 `VulkanSync2::cmdPipelineBarrier2`），并将 `PushDescriptorWriter` 升级为逐 Sampler 绑定记录真实 `VkImageLayout`
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) (`7ac823b`)
  - [x] 运行 `./gradlew :voxelc-core:test` 验证 `RenderGraph` 编译、动态跳过屏障与零分配单测全绿

## Phase 2: `VulkanFrameExecutor` 生产切换、死代码连根清剿与动态环修复 [checkpoint: da131c7]
*Goal: 用 `RenderGraphExecutor` 全面接管 World / Hi-Z / Sky / Hand 生产执行，连根删除 `ComputeDispatchTemplate` 家族 5 个死类 + `StagingTransferBuffer`，并修复 `VulkanDynamicQuadRing` 全部 5 处缺陷。*

- [x] Task: 切换 `VulkanFrameExecutor` 至 `FrameDispatchRequest` / `HandSubFrameRequest` 并更新契约单测 (`fcbeaf9`)
  - [x] 编写基于 `testFixtures` 命令录制器的失败单测验证 World 主帧（含 `mode.isShaded()` 硬件快清、Phase 1/2 双级 SPD Hi-Z、条件 `BLIT_GENERAL`、Sky/Clouds）与 Hand 子帧完整录制序列
  - [x] 重构 `VulkanFrameExecutor`（705 行 → `< 400` 行），删除 0 调用的 18/19 参重载，保留 20 参 `recordFrame` 与 17 参 `recordDynamicSubFrame` 5 行 `@Deprecated(forRemoval = true)` 转发壳供并行期的 `voxelc-adapter` 编译；将 5 个脆弱源码字符串匹配测试（`ShadingAndLightGridContractTest`、`Tier1MicroArchContractTest`、`PerQuadHiZCullingContractTest`、`Phase6ZeroContractPerfTest`、`Tier2HiZAndSamplerMinmaxContractTest`）升级为行为录制断言（行为录制断言已落入 `RenderGraphProductionPlanTest`，`core/shader/**` 按并行写隔离保留临时锚点待 Track E 收敛清理）
- [x] Task: 连根删除 6 个零调用死类并收口 `RenderResourceRegistry` (`603a6cf`)
  - [x] 将 `ComputeDispatchAndDescriptorPlanTest` 中有效断言迁入 `RenderGraphProductionPlanTest`，彻底删除 `ComputeDispatchTemplate`、`ComputePassRecorder`、`ComputePipelineRegistry`、`ComputePipelineHandle`、重名的 `vulkan.compute.ShaderReloadState`（共 925 行）及 `StagingTransferBuffer`（127 行）
  - [x] 为 `RenderResourceRegistry` 补齐 3 帧延迟回收并接入运行时（若无需独立注册表则一并退役），确保 `rendergraph/` 内零悬空类
- [x] Task: 修复 `VulkanDynamicQuadRing` 与 `DynamicQuadRingBuffer` 全部 5 处缺陷 (`da131c7`)
  - [x] 编写失败单测覆盖：同帧多次 `uploadSlotRange` 多区域拷贝队列不相互覆盖、外部 direct `ByteBuffer`（非映射槽地址）不漏拷贝、`DynamicQuadRingBuffer.rebindBackend()` 激活 `mapSlot` ReBAR 直写、以及 `beginFrame(frameIndex)` 在 0 图元帧推进 `activeSlot` 并清空陈旧拷贝项
  - [x] 实现上述修复并将 `appendQuadRaw` 过期参数名更正为 `bakedShadeOrAux` / `auxFlags`
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) (`da131c7`)
  - [x] 运行 `./gradlew test` 确认全仓零回归

## Phase 3: Runtime / Viewport / Uniform / Arena 瘦身（严守并行写边界） [checkpoint: c9305f8]
*Goal: 将 `VmaVulkanRuntime` 与 `VmaRegionArena` 压回 `< 600` 行，消除 16~65 参构造器债，保持对 `voxelc-adapter` 零文件改动。*

- [x] Task: 拆分 `VmaVulkanRuntime`（644 行）与 `ViewportResourceSet`（24 字段） (`e802f5f`)
  - [x] 将 `VulkanTierAArrayBackend` 对 `vkDevice()`/`vmaAllocator()` 的调用切换至 `device()`/`allocatorHandle()`，删除重复辅助方法并拆出帧环/暂存管理使 `VmaVulkanRuntime < 600` 行（同时让主帧走带真实 `frameIndex` 的 `flushPendingUploads(cmd, frameIndex)`）
  - [x] 将 `ViewportResourceSet` 拆分为嵌套子 record，删除传 `null` 的 21 参构造器（更新 `LazyOverlayTargetsTest`），保留 `@Deprecated(forRemoval = true)` 委托 getter 待 Track E 清理
- [x] Task: 落地 `SectionUploadPayload`、分组 `SkyAndCloudUniforms`（65 字段）与 `SectionMetaLayout` 清理 (`c9305f8`)
  - [x] 编写单测覆盖 `SectionUploadPayload`、`SkyAndCloudUniformsLayout` 分组子 record / Builder，以及删除 `SectionMetaLayout.computeSortedBounds` 1 参与 2 参无 sidecar 退化重载
  - [x] 拆分 `VmaRegionArena`（609 行 → `< 600` 行），在 `VmaRegionArena` 与 `SkyAndCloudUniformsLayout` 上保留薄 `@Deprecated(forRemoval = true)` 转发壳确保 `voxelc-adapter` 零改动通过编译
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) (`c9305f8`)
  - [x] 运行全 6 模块 `./gradlew build` 与 6 模块 `npx jscpd < 3%`
  - [x] 运行 `git status` 核验未触碰任何 `voxelc-adapter`、`*.slang` 或 `ComputePassId.java` 文件

## Phase: Review Fixes

- [x] Task: Apply review suggestions 2123e3e
