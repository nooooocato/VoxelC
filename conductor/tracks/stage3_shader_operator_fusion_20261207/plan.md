# Implementation Plan: Priority 5 (Stage 3) — Unified `CanvasSurface` + `TRANSLUCENT_SURFACE_SHADE` Narrow Waist, $O(N)$ Composable Slang LayerStack & Non-DDA `voxelcConeTrace` SDK

## Phase 1: 单一 `CanvasSurface`（双 `oct16` `geoNormal`/`shadedNormal`）、`TRANSLUCENT_SURFACE_SHADE`（按需 `0 B` 水体折射快照）与胶水编译底座
*Goal: 将不透明地形、异形、实体、`HandTileRoi` 手部、`<0.1%` 兜底与半透明水体/玻璃全面统一到同一套 `CanvasSurface` 创作者契约下（Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语正式后置归入 Post-Core 突破池 #1）。*

- [ ] Task: 在 `voxelc-api` 定义 `OperatorDomain`（`TILE_SURFACE_SHADE`、`TRANSLUCENT_SURFACE_SHADE`、`TILE_SKY_CLOUD`、`FULLSCREEN_POST`）、可选 `ResolutionScale`（`FULL`/`HALF`/`QUARTER`）及 `ShadingFusionTopology` 纯 JDK 25 契约
- [ ] Task: 实现 `CanvasSurface`（`1× R32_UINT` 双 `oct16` `geoNormal/shadedNormal`、引擎单次解码的 LabPBR 1.3 `pbrProps`、语义 `materialFlags`）、按需懒加载的变体级 `uMaterialVariantPbr[] (8B)` + `Set 2 [3..4]` 线性法线/高光池契约（`_n` 线性 3D 归一化 Mip、`_s` 保护 `[230..255]` 金属枚举与 `A=255` 哨兵的无混叠 Mip、`kEnablePbrMaps=0` 时 Pack-0 零编码/零显存/零 VGPR）、窄门面 `voxelcSampleMaterial` / `voxelcSampleHeight`（严禁导出 `common.material_eval`）、`TranslucentContext`、`FallbackSurfaceAdapter`、`voxelcCamRelToWorldMod` 及活跃度裁剪的 `opaque_scene_color/depth` 只读 `Sampler2D` 快照
- [ ] Task: 实现 `SlangOperatorGlueGenerator`（Set-1/2 零死绑定裁剪、可读转储、传递性 SHA-256 缓存摘要，严守单包冷编译 `<= 3.0 s` 与 `<= 16` PSO）
- [ ] Task: Phase 1 Verification (`./gradlew fastTest contractTest`)

## Phase 2: 三元非 DDA `voxelcConeTrace` SDK（12–16 步跨级 `Shadow` / `Irradiance` / `Specular`）、`IPackedMath` `DP4A` 球谐与 Pack-0 全链路狗食重构
*Goal: 基于 `P5` `Set 0 [18..19]` 双采样器 `uClipmapVolume3D`/`Max` 跑通跨 2,048m 远山锥追软阴影与水体远景反射，并将内置 Pack-0（含 `hand_blit_general` 与 `raster_translucent`）全量迁移至新算子栈。*

- [ ] Task: 实现 `voxelcConeTraceShadow`（12–16 步利用 `uClipmapVolume3DMax.a == 0` 空域跳跃覆盖 `256–2,048+ m`、`geoNormal * 1.25 * v0` 防自阴影黑斑、浮点指数整数位提取免 `MUFU.LG2`、Beer-Lambert `1 - exp2` 免 `pow`）、`voxelcConeTraceIrradiance`、`voxelcConeTraceSpecular` 与 `IPackedMath` `DP4A` `voxelcEvalQuantizedShL1`
- [ ] Task: 将内置 `blit_voxel`、`blit_general`、`hand_blit_general` 与 `raster_translucent` 重构为 Pack-0 `CanvasSurface` + `TRANSLUCENT_SURFACE_SHADE` 算子组，打通稠密 `pipelineSlot` 与 `VmaGraphResourceAllocator` 3 帧延迟显存裁剪
- [ ] Task: Phase 2 Verification (`./gradlew build gpuSmoke` + `ShaderStaticMetricsReportTest`)

## Phase 3: 五级芯片簇 `DeterministicIsaFusionGate`（含 `Local Memory > 0 B` 一票否决）、水体+锥追标杆包与 GTX 1070 实机签收
- [ ] Task: 扩展五级 `/gpu_profiles/*.json` `maxFusedShadingVgprs`（`GP104` `64` / Ampere+&RDNA2+ `96`）并落地 `DeterministicIsaFusionGate`（`Local Memory > 0 B` 或超 VGPR 自动切 `SPLIT_GBUFFER`，冷启动两段握手 + Stage-0 帧边界原子共切）与 `F8`/P0 冷路径按需 `FORCE_SPLIT`
- [ ] Task: 构建含远山锥追软阴影 + 水体折射/Beer-Lambert 吸收/`voxelcConeTraceSpecular` 远景倒影 + 多算子后处理的参考标杆光影包，在 GTX 1070 完成 `repoAtlas build gpuSmoke`、8 模块 `npx jscpd < 3%` 与真机 `runClientVvl` + `liveGpuCheck` 终审签收
