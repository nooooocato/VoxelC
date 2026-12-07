# Implementation Plan: Priority 0 — Anti-Bloat Sanitization, Dead-Bonsai Amputation, Zero-Shift Descriptor Scaffolding, Intra-Gen Chip Routing & Method-Level PMD Gate

## Phase 1: 未接线盆景清退（含 `2 GiB` 死 `OCCUPANCY_BITMAP` / `R64_UINT` / `ILightGrid`）、同代芯片五级路由与零返工描述符脚手架 [checkpoint: 496d59a]
*Goal: 拔除全部未接线盆景，将 `BackendProfile` 收敛为 3 档 SSBO + 五级芯片簇路由，并一次性铺好 `Set 0 [0..20]`、`UNIFORM_READ` 常量屏障、`PushDescriptorWriter[16]` 与显式 `CONSTANT_IDS[]` 底座，令后续 5 个 Track 零散弹返工。*

- [x] Task: 清退 `MinecraftHostWorldPort/ModelPort`、`lwjgl-opencl`（`OpenClDeviceProber*`/`VulkanOpenClDeviceMatcher`）、死 `OCCUPANCY_BITMAP` 池（槽 `9` 绑 `64B` 占位缓冲待 `P4` 原位替换）、`ILightGrid`、`VisBufferImageR64`（`R64_UINT`）与 `USE_SHARED_INT64_ATOMICS`（严保 `P4` Phase 1/2 完好） [496d59a]
  - [x] 在 `VulkanPhysicalDeviceProber` 中以纯 Vulkan 原生 `pNext` 链替代 OpenCL：接入 `VK_NV_shader_sm_builtins`（`shaderSMCount` / `shaderWarpsPerSM`）、可选 `VK_ARM_shader_core_properties`（与现有 `VK_AMD_shader_core_properties` 统一汇入 `computeUnits`）及 `VK_KHR_shader_integer_dot_product`（探测 `hasPackedDp4a`），更新边界与单测，保留 `VoxelCFeatureSets.SHARED_INT64_ATOMICS` 探测位 [496d59a]
- [x] Task: 升级 `GpuProfileRegistry` 五级芯片簇级联（`... -> arch -> chip`）与 `CapabilityEvaluator` / `clampProfile`，并铺设 `EngineGlobalDescriptorSet`、`VK_ACCESS_2_UNIFORM_READ_BIT`、`PushDescriptorWriter[16]` 与 `SpecializationConstants.CONSTANT_IDS[]` [496d59a]
  - [x] 编写失败单测覆盖 `GP104` vs `GP100` / `TU116` vs `TU106` 路由、动态 `count > 0` `VkDescriptorPoolSize`、`switch(res)` 全覆盖、`UNIFORM_READ` Sync2 屏障、显式 `CONSTANT_IDS[]` 防移位及 `SpirvTestAssertions` 拒绝裸 `SAMPLED_IMAGE` [496d59a]
- [x] Task: Phase 1 Commit & Verification (`./gradlew fastTest contractTest`) [496d59a]

## Phase 2: `GP104` `LDG.E.CI` / `TLD.LZ` 只读缓存恢复、`RED.E` 原子修正、`renderOit` 补漏、`voxelc_api.slang` 一次冻结与 SFU 补盲 [checkpoint: f3c20d0]
*Goal: 零算法改动下恢复 `GP104` 只读缓存与无停顿原子，堵住原版 OIT 漏水，并以不透明 `struct VisPayload` 一次性定型公开 SDK（后续 4 个 Track 零破坏）。*

- [x] Task: 切换 `tile_prefix_sum` `uSetupCountBuf` / `OCCLUDED_LIST` 为只读（`LDG.E.CI`），切换 `sky_and_clouds` `uOutDepth` 与 `raster_translucent` `uCloudLayer` 为 `Sampler2D.Load`（`COMBINED_IMAGE_SAMPLER` -> `TLD.LZ`，豁免共享 PSO 的 `quad_setup*` 并延后 `hiz_build` `uSrcMip` 至 Stage 1），并移除 `quad_setup` / `tile_prefix_sum` 无用 `out dummy` 原子参数 [74fa09e]
  - [x] 编写 SPIR-V 契约与 `gpuSmoke` 测试确认 `0` VVL 告警 [74fa09e]
- [x] Task: 补齐 `ChunkSectionsToRenderMixin` `renderOit` 拦截，重构 `shaders/api/voxelc_api.slang`（`import` Set 0/2、`0` Set-1 全局数组、不透明 `struct VisPayload { uint lo32; uint hi8; }`、`voxelcGetFrame()`/`voxelcSampleSmoothLight()`），并补齐 `SpirvInspector` `OpFDiv`/`Length`/`Pow` 统计 [74fa09e]
  - [x] 运行 `PublicSdkBindingCollisionTest` 与 `ShaderStaticMetricsReportTest` 记录真实基线 `SFU Ops` [74fa09e]
- [x] Task: Phase 2 Commit & Verification (`./gradlew fastTest contractTest gpuSmoke`) [74fa09e]

## Phase 3: 热点方法拆解、方法级阻断 `ci-blocking-ruleset.xml`（`methodReportLevel=80`）与 8 模块文档祛魅签收 [checkpoint: 4b1732f]
*Goal: 在独立重构提交中拆薄三大热点方法，启用首日即绿灯的方法级 PMD 硬门禁（绝不逼拆 13+ 个内聚大类），完成文档祛魅与真机 OIT 签收。*

- [x] Task: 拆解 `ClientFramePipeline`、`GpuRenderSession`、`SkyAndCloudExtractor.extractFrameState` 超长热点方法（`0 B` 堆分配），并将独立 `config/pmd/ci-blocking-ruleset.xml`（`methodReportLevel=80`, `classReportLevel=999999`）接入 `./gradlew check` [13a9ae5]
  - [x] 验证全 8 模块 `./gradlew check` 100% 绿灯且注入 `> 80` 方法时确定性阻断 [13a9ae5]
- [x] Task: 刷新 `AGENTS.md`、`architecture-paradigms.md`、`product.md`、`tech-stack.md`、`README*.md`（同步 `lwjgl-opencl` 与 `HostWorldPort/ModelPort` 物理删除后的终态）并完成 Phase 3 Commit & 全仓签收（`./gradlew repoAtlas build gpuSmoke` + 8 模块 `npx jscpd < 3%` + 真机 `runClientVvl`） [13a9ae5]

## Phase: Review Fixes
- [x] Task: Apply review suggestions f8a468a
