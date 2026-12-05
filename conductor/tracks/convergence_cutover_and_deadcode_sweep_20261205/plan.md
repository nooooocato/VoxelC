# Implementation Plan: Cross-Module DTO Cutover, Shim Deletion, Zero-Orphan Audit & Live VVL Torture Gate (Track E)

## Phase 1: 跨模块不可变 DTO 全面切换与过渡 `@Deprecated` 垫片清零 [checkpoint: 6620805]
*Goal: 将合并后的 `voxelc-adapter` 全面接入 Track B 的 `FrameDispatchRequest` / `SectionUploadPayload` / 嵌套 `ViewportResourceSet` / 分组 `SkyAndCloudUniforms`，彻底删除所有并行期兼容壳。*

- [x] Task: 切换 `voxelc-adapter` 至新 DTO 并删除全部 `@Deprecated(forRemoval = true)` 垫片 a48e8c3
  - [x] 将拆分后的 `VoxelCGpuBridge` / 帧调度组件切换至 `FrameDispatchRequest`、`HandSubFrameRequest`（每帧调用 `dynamicQuadRing.beginFrame(frameIndex)`）与嵌套 `ViewportResourceSet`
  - [x] 将 `SectionUploadController`、`SkyAndCloudExtractor` 及 `voxelc-adapter/src/test` 相关测试切换至 `SectionUploadPayload` 与分组 `SkyAndCloudUniforms`
  - [x] 删除 `VulkanFrameExecutor`、`VmaRegionArena`、`ViewportResourceSet`、`VmaVulkanRuntime`、`SkyAndCloudUniformsLayout` 中全部 `@Deprecated(forRemoval = true)` 过渡方法与构造器
- [x] Task: 对齐 `RenderGraph` × `ComputePassId` 并固化零悬空/零白名单自动化门禁 6620805
  - [x] 核验 `RenderGraphExecutor` 资源读状态机与 Track D 更新后的 `ComputePassId`（含 `staticGeneralLodSidecars` 与移除 `RASTER_TRANSLUCENT` `hiZSampler`）完全一致，收敛 `RenderGraphProductionPlanTest` 与 `VulkanRuntimeTest`
  - [x] 确认 `ArchitectureBoundaryGuardTest` 临时 Renderpearl 白名单为 `0`，新增零 `@Deprecated(forRemoval = true)` 残留、`< 600` 行上限与 ReBAR `mapSlot` 激活集成断言
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) 6620805
  - [x] 运行全 6 模块 `./gradlew build`、`ShaderStaticMetricsReportTest`（`sm_61` / `sm_86`）与 6 模块 `npx jscpd < 3%`

## Phase 2: 实机 Vulkan Validation Layer + 生命周期全场景高压验收 [checkpoint: 5d779ff]
*Goal: 在真实 GPU + Khronos Validation Layer 开启下跑通全部渲染、状态机、热重载、切维度、退主菜单、窗口最小化与材质边界场景，不留任何隐性暗伤。*

- [x] Task: 执行实机 VVL + Web Inspector 全矩阵验收 (`:voxelc-adapter:runClientWithAgent`) 5d779ff
  - [x] 核验主帧 / 双阶段 SPD Hi-Z / 天空云层 / 第一人称手部零 VVL sync/layout/descriptor 告警；拉取 `GET /api/shader-isa`（核实热核 VGPR `<= 64` 目标与 `0/0` spill）及 `GET /api/metrics`（核实 `ENV_SKY_CLOUDS` 与 `HAND_SUBFRAME` 耗时上报且 `gpuTotalMs <= gpuSpanMs`）
  - [x] 逐项压测：`F8` 全调试模式切换、`F10` Diff View、`F1`/`F5`/旁观者模式、`F3+T` 资源与 `lod_profiles` 热重载、下界/末地传送门切维度、单人 *"Save & Quit to Title"* 显存释放并重进世界、窗口最小化（`0x0`）5 秒后恢复
  - [x] 目视核验双区块活塞伸缩、区块卸载防复活、1–4 格藤蔓拉伸链（平铺 UV + 光照 + 雾）、清晰/染色玻璃、火把旁水体平滑光照、草地侧面叠加、楼梯/半砖 UV 裁剪及苦力怕/TNT 白闪动画
- [x] Task: Final Campaign Sign-Off (Refer to `conductor/workflow.md`) 5d779ff
  - [x] 归档验收指标，解锁 `dual_tier_texture_contract_p0_20261204`（Phase 3/4）与 `world_streaming_lod_v4_20261203`
