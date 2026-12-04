# Implementation Plan: RenderGraph Production Unification & Core Runtime Slimming (Track B)

## Phase 1: 扩展 `RenderGraph` 生产建模能力
*Goal: 补齐 `RenderGraph` 缺失的 4 块生产拼图（底层瞬态 Buffer、动态/条件 DispatchRule、`ComputePassId`/Timestamp 绑定、SubGraph 复用）。*

- [ ] Task: 扩展 RenderGraph 资源目录与动态/条件 `DispatchRule`
  - [ ] 编写失败单测覆盖：底层计算瞬态缓冲（`RasterQuadBuffer`、`TileCounts`、`TileIndices`、`HeavyTileWorkItems`、`IndirectDispatchArgs`、`DynamicQuads` 等）注册与 Barrier 规划；动态组数 / 条件跳过 / Hi-Z 逐级 mip 的 `DispatchRule` 解析；SubGraph（Hand 子帧）编译与裁剪
  - [ ] 扩展 `CanonicalResource`（或细分 `EngineGraphResource`）、`DispatchRule`、`RenderPassSpec`、`BarrierPlanner` 与 `RenderGraph`
- [ ] Task: 关联 `ComputePassId`、`DescriptorPlan` 与 `VulkanTimestampProfiler`
  - [ ] 编写失败单测覆盖：Graph Pass 到 `ComputePassId`/`DescriptorPlan` 绑定校验，以及 `ENV_SKY_CLOUDS` / `HAND_SUBFRAME` GPU Timestamp 埋点记录
  - [ ] 扩展 `VulkanTimestampProfiler.Pass` 与 `RenderGraphExecutor` 执行绑定层（保持编译后 `CompiledRenderGraph` 与 `BarrierPlan` 帧间零分配复用）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew :voxelc-core:test` 验证 `RenderGraph` 规划与同步单测全绿

## Phase 2: `RenderGraph` 全面接管生产帧与淘汰 `ComputeDispatchTemplate`
*Goal: 用 `RenderGraph` + `Sync2BarrierEmitter` 替换手写 `VulkanFrameExecutor` 过程式逻辑，删除 `ComputeDispatchTemplate` 消除双轨。*

- [ ] Task: 定义不可变 `FrameDispatchRequest` / `HandSubFrameRequest` 并接管 World / Sky / Hand 执行
  - [ ] 编写失败单测（基于 `testFixtures` 录制命令）验证 World 主帧（含 Phase 1/2 Hi-Z、条件 `blit_general`、Sky/Clouds）与 Hand 子帧通过同一 `RenderGraph` 驱动输出正确 Pass 顺序与 Sync2 Barrier
  - [ ] 重构 `VulkanFrameExecutor`（705 行 → `< 400` 行）为薄 `RenderGraph` 驱动入口，彻底删除 18/19/20 参伸缩重载与复制粘贴的 `recordDynamicSubFrame`
- [ ] Task: 删除 `ComputeDispatchTemplate` 并修复 `VulkanDynamicQuadRing`
  - [ ] 将 `ComputeDispatchAndDescriptorPlanTest` 中有效断言迁移至真实 `RenderGraph` + `DescriptorPlan`，删除生产 0 调用的 `ComputeDispatchTemplate.java`
  - [ ] 编写失败单测复现 `VulkanDynamicQuadRing` 连续两次 `uploadSlotRange` 覆盖 pending copy 及外部 direct buffer 跳过拷贝 Bug，改为多区域 pending copy 队列并清理 `DynamicQuadRingBuffer` 过时参数名
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew test` 验证无双轨回归

## Phase 3: Runtime / Viewport / Arena DTO 瘦身与实机 Validation 验收
*Goal: 拆分超 600 行上帝类并消除 15~69 参构造器债，配合实机 Validation Layer 验收零同步 hazard。*

- [ ] Task: 拆分 `VmaVulkanRuntime` 与 `ViewportResourceSet`
  - [ ] 删除 `VmaVulkanRuntime` 尾部重复的 `vkDevice()`/`vmaAllocator()`，拆分核心设备/分配管理与每帧资源环（`< 600` 行）
  - [ ] 将 `ViewportResourceSet`（24 字段）按 World / Sky / Hand 分组嵌套并删除传 `null` 埋 NPE 的 21 参兼容构造器
- [ ] Task: 引入 `SectionUploadPayload` 与分组 `SkyAndCloudUniforms`
  - [ ] 编写单元测试覆盖 `SectionUploadPayload`、`SkyAndCloudUniforms` 分组子 record/Builder，以及移除 `SectionMetaLayout.computeSortedBounds` 退化无 sidecar 重载
  - [ ] 落地改造并拆分 `VmaRegionArena`（609 行 → `< 600` 行）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行全 6 模块 `./gradlew build`、`npx jscpd < 3%`
  - [ ] 运行 `:voxelc-adapter:runClientWithAgent`（开启 Vulkan Validation Layer）实机核验 World / Sky / Hand / Diff View 零 sync/layout hazard，拉取 `/api/metrics` 确认 Sky/Hand Timestamp 正常上报
