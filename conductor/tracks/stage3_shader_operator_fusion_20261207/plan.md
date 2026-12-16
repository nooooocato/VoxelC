# Implementation Plan: Priority 5 (Stage 3) — Unified `CanvasSurface` + `TRANSLUCENT_SURFACE_SHADE` Narrow Waist, $O(N)$ Composable Slang LayerStack & Non-DDA `voxelcConeTrace` SDK

## Phase 1: 单一 `CanvasSurface`（跨 `LOD 0..4` 全流统一 + 保留 `Stream 3` 钩子）、`TRANSLUCENT_SURFACE_SHADE`、懒加载 LabPBR 1.3 与胶水编译底座（`FR-1`, `FR-4`）
*Goal: 将 Stream 0 体素（`LOD 0..4`）、Stream 1 异形、Stream 2 实体、`HandTileRoi` 手部、`<0.1%` 兜底与 K-Buffer 半透明水体/玻璃全面统一到同一套 `CanvasSurface` 创作者契约下，并保留 `PRIM_STREAM_HORIZON_HF = 3u` / `HORIZON_HF` 钩子供后置 `Track U3.5` 直接写入 `CanvasSurface`（Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语后置入 Post-Core 突破池 #1）。*

- [ ] Task: 在 `voxelc-api` 定义 `OperatorDomain`（`TILE_SURFACE_SHADE`、`TRANSLUCENT_SURFACE_SHADE`、`TILE_SKY_CLOUD`、`FULLSCREEN_POST`）、`ResolutionScale`（`FULL`/`HALF`/`QUARTER`）、`SAMPLE`/`STORAGE` 读取意图与 `ShadingFusionTopology` 纯 JDK 25 契约
  - [ ] 编写失败单测校验 `ShaderOperatorDescriptor` 扩展保持 `ShaderPackHookDescriptor` 100% 二进制与源码兼容
  - [ ] 实现纯 JDK 25 算子描述契约，验证 `./gradlew :voxelc-api:fastTest` 通过
- [ ] Task: 实现 `CanvasSurface`、懒加载变体级 LabPBR 1.3 契约（`[DEC-20261208-02]`）、窄门面材质 SDK 与按需 `0 B` 水体折射快照
  - [ ] 编写失败 L0/L1 测试（`LabPbrMipAndCodecContractTest`、`CanvasSurfaceSdkContractTest`、`ShaderStructLayoutParityTest`）验证：(a) `MaterialEntry (32 B)` 与 `MaterialVariant (24 B)` 冻结不变，`kEnablePbrMaps == 0`（Pack-0 或非 PBR 包）时 `_n/_s/_e` 保持 `0 ms / 0 B / 0 VGPR`；(b) 开启 PBR 时变体级 `uMaterialVariantPbr[] (8 B)` + `Set 2 [3..4]` 线性法线/高光数组池遵守 `.mcmeta` `labPbrSync` 锁步推进，`_n`（严禁 `BC5`，默认线性 `BC7_UNORM` + 可选无损 POM `R8G8B8A8_UNORM`，线性 3D 归一化 Mip + 可选 Toksvig 方差折叠 + `LINEAR+aniso`）与 `_s`（默认 `R8G8B8A8_UNORM`，位精确门控 `BC7_UNORM` + 8GB 连续 PBR `BC7` 档位，兼容旧 `_e -> _s.a`，保护 `G ∈ [230..255]`、`B @ 64/65` 与 `A == 255` 哨兵的不混叠 Mip）；(c) 窄门面仅导出 `voxelcSampleMaterial`、可选原始 LabPBR 查询、`voxelcSampleHeight`（消费 `U4` 未翻转 `[0,1]^2` UV + D4 手性位推导 POM 切线，区分 `getMaterialPbrEmissive`、`getMaterialLightEmission` 与 `U4` `EMISSIVE_OVERLAY`）且严禁导出 `common.material_eval`；(d) `opaque_scene_color/depth` 在 Pack-0 未读取时自动裁剪为 `0 B` 与 `0` 拷贝 Pass，`ITranslucentOperator` 明确约束 `U3` `K=4`（`<= 2` 层重叠中空玻璃塔），顶点/植被风受 `U3` `liveDetailFactor`（`LOD >= 1` 为 `0.0`）门控
  - [ ] 实现 `CanvasSurface`（`1× R32_UINT` 双 `oct16` `geoNormal/shadedNormal`）、`TranslucentContext`、`LitSurfacePayload`、`PostColorPayload`、`FallbackSurfaceAdapter`、`voxelcCamRelToWorldMod`、LabPBR 编码/绑定与窄门面 SDK
- [ ] Task: 实现 `SlangOperatorGlueGenerator`（基于 `VirtualShaderOverlay` 的内存胶水生成 + `P6` `mountReferenceOverlay` 开发钩子）
  - [ ] 编写失败编译契约测试验证 Set-1/Set-2 零死绑定裁剪、传递性 SHA-256 `ShaderCacheKey`、报错可读转储、单包冷编译 `<= 3.0 s` / `<= 16` PSO，以及 `mountReferenceOverlay` 临时挂载与自动还原（正式版 `0 B` 污染）
  - [ ] 实现 `SlangOperatorGlueGenerator`，验证 `./gradlew fastTest contractTest` 通过

## Phase 2: 三元非 DDA `voxelcConeTrace` SDK（按需激活 `uClipmapVolume3D`）、`DP4A` 球谐与 Pack-0 全链路狗食重构（`FR-2`）
*Goal: 基于 `Set 0 [18..19]` 双采样器 `uClipmapVolume3D`/`Max`（仅在 `usesClipmapConeTrace == true` 时退出 `1×1×1` 占位符）跑通跨 `2,048+ m` 锥追软阴影与水面远景反射，并将内置 Pack-0（`blit_voxel`、`blit_general`、`hand_blit_general` 与 `raster_translucent`，保留 `PRIM_STREAM_HORIZON_HF = 3u` 钩子供后置 `U3.5` 直写 `CanvasSurface`）全量迁移至新算子栈。*

- [ ] Task: 实现 `voxelcConeTraceShadow`、`voxelcConeTraceIrradiance`、`voxelcConeTraceSpecular` 与 `IPackedMath` `DP4A` `voxelcEvalQuantizedShL1`（预留 `PRIM_STREAM_HORIZON_HF = 3u` 钩子供后置 `U3.5` 接入 `voxelcSampleHorizonNormal`/`Shadow`）
  - [ ] 编写失败 L1 着色器契约测试验证：`voxelcConeTraceShadow`（12–16 步 `uClipmapVolume3DMax.a == 0` 空域跳跃覆盖 `256–2,048+ m`、`geoNormal * 1.25 * v0` 消除法线贴图自阴影黑斑、浮点指数整数位提取 `0` `MUFU.LG2`、Beer-Lambert `1 - exp2` `0` `pow`）、`Irradiance`（5–8 步）、`Specular`（6–8 步）及 `OpSDot` `DP4A` 球谐求值
  - [ ] 实现锥追与球谐 SDK，并在未声明 `usesClipmapConeTrace` 时维持 `Set 0 [18..19]` `1×1×1` 占位符
- [ ] Task: 将内置 `blit_voxel`、`blit_general`、`hand_blit_general` 与 `raster_translucent` 重构为 Pack-0 `CanvasSurface` + `TRANSLUCENT_SURFACE_SHADE` 算子组（保留 `PRIM_STREAM_HORIZON_HF = 3u` 钩子供后置 `U3.5` 直接落地 `BLIT_HORIZON`）
  - [ ] 编写失败契约与 GPU 冒烟测试断言 Pack-0 默认 `DIRECT_FUSED` 维持 `0 B` G-Buffer、`0 B` `opaque_scene_*`、Pascal 热路径 `<= 64` 活 VGPR、`0/0` spill 与 `Local Memory == 0 B`，且稠密 `pipelineSlot` + `VmaGraphResourceAllocator` 3 帧 `DeferredCloseQueue` 裁剪零泄漏
  - [ ] 完成 Pack-0 全链路狗食重构，验证 `./gradlew build gpuSmoke` 与 `ShaderStaticMetricsReportTest` 通过

## Phase 3: 五级芯片簇 `DeterministicIsaFusionGate`（`0 B` LMem 一票否决 + `/api/gpu-profile`）、标杆光影包与 4-Lane 实机签收（`FR-3`）
- [ ] Task: 扩展五级 `/gpu_profiles/*.json` `maxFusedShadingVgprs`（`GP104` `64` / Ampere+&RDNA2+ `96`）、落地 `DeterministicIsaFusionGate` 与 `/api/gpu-profile` 拓扑上报
  - [ ] 编写失败单测与集成测试验证：`Local Memory > 0 B`、任何 spill 或超 VGPR 自动回退 `SPLIT_GBUFFER`，Stage-0 帧边界原子共切，`F8`/P0 冷路径 `FORCE_SPLIT` 自动解耦，以及 Web Inspector `/api/gpu-profile` 准确上报生效融合拓扑
  - [ ] 实现 `DeterministicIsaFusionGate` 与 `/api/gpu-profile` 遥测，验证 `./gradlew fastTest integrationTest` 通过
- [ ] Task: 构建全特性参考标杆光影包并在 GTX 1070 完成 4-Lane 全门禁与用户视觉签收
  - [ ] 构建覆盖 `LOD 0..4`（并保持 `PRIM_STREAM_HORIZON_HF = 3u` 钩子就绪以承接后置 `Track U3.5`）、远山锥追软阴影、LabPBR POM/高光、水体折射/Beer-Lambert/`voxelcConeTraceSpecular` 倒影及多算子 `FULLSCREEN_POST` 的参考光影包
  - [ ] 运行 `./gradlew build`、10 模块 `npx jscpd < 3%`、`./gradlew repoAtlas`、`./gradlew coverageReport`（`> 80%` Tier-1 雷达）、Lane-1 `./gradlew gpuSmoke`、Lane-2 `runClientVvl` + `liveGpuCheck`（覆盖 `DIRECT_FUSED` 与 `SPLIT_GBUFFER` 双拓扑）、Lane-3 `runClientSyncVal`（`0` `SYNC-*`）及 Lane-4 无 VVL `e2a-live`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present Track E2E Verification Checklist to user, await explicit visual sign-off, attach verification git note, and prepare archival ahead of `Track U3.5` & `P6`)
