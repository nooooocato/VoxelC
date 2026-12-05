# Implementation Plan: Slang Orthogonal Modularization, On-Demand Sidecar, Zero-Binding Chain Stretch & VGPR Guard (Track D)

## Phase 1: 按需 Sidecar（置换 `RASTER_TRANSLUCENT` 死绑定）与四 Pass 零额外绑定 1D 拉伸链统一
*Goal: 删除 `cutout_lod.slang` 1..15 全表扫描与猜 UV 补丁，用 `RasterQuad` 4-bit `span` 实现 `raster_larrabee` 零额外绑定拉伸链平铺，保证 `blit_general` 光照/雾坐标与 mip 完全一致。*

- [x] Task: 绑定 `staticGeneralLodSidecars`、移除 `RASTER_TRANSLUCENT` 死 `uHiZSampler` 并恢复精确 `pid` 门控 (580aeb4)
  - [x] 编写失败 Shader 契约测试（升级 `ShaderDescriptorBindingParityTest` 校验 SPIR-V `OpName`）覆盖：清晰 `glass_inner` 不被错误实心化、水流与染色玻璃各自独立 `solidifyDist`、非树叶外壳 Cutout 不触发 4–6× 孔洞 RGB 回退、`RASTER_TRANSLUCENT` Set 0 保持 `< 19` 绑定
  - [x] 更新 `ComputePassId`（`BLIT_GENERAL`、`DEBUG_BLIT`、`RASTER_TRANSLUCENT` 加 `staticGeneralLodSidecars`，`RASTER_TRANSLUCENT` 删 0 引用的 `hiZSampler`），在 `resolveGeneralQuad*` 内以 `!isDynamic && hasGeneralLodSidecar(gq)`（配合 `WaveReadLaneFirst` 合并）单次读取并按值传递 `sidecarLodMeta`，删除 `cutout_lod.slang` 1..15 全表扫描并恢复 `isSidecarSolidifyPreblend` / `LOD_ACTION_HOLE_RGB_FALLBACK` / `ALPHA_CUTOFF_0_1` 门控
- [x] Task: 通过 `RasterQuad` 4-bit `span` 统一 `quad_setup_general` / `raster_larrabee` / `blit_general` / `debug_blit` 拉伸链 (77fe82f)
  - [x] 编写失败契约测试覆盖拉伸链（`span = 1..4`）在 `quad_setup_general` 微图元、`raster_larrabee` Cutout Alpha 测试、`blit_general` 着色（含跨 3 格的 `sectionLocalPos` 光照与 `camRelPos` 雾坐标精确性及统一 `capAniso = !isStretched`）与 `debug_blit` 线框的一致性
  - [x] 在 `RasterQuad.rasterFlags[22:19]`（清理 0 调用 `getRasterMaterialId`）与 `QuadHomography` 编码 `(spanU - 1, spanV - 1)`，同步更新 `blit_general` / `debug_blit` 中拉伸后的 `(gq.origin, gq.edgeU, gq.edgeV, originCamRel)`，删除 `uv < 0 || uv > 1` 猜测补丁、死分支 `!inUnitUv` 与废弃 `applyStream1ChainStretchIfNeeded` / `resolveActiveGeneralQuadCount`
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) [checkpoint: 77fe82f]
  - [x] 运行 `ShaderDescriptorBindingParityTest` 与 `ShaderStaticMetricsReportTest`（确认 `BLIT_GENERAL <= 76`、`RASTER_TRANSLUCENT <= 96`、全 Pass `0/0` spill）

## Phase 2: Slang `common/` 全员 `< 600` 行正交拆分、去重与苦力怕/TNT 白闪保护
*Goal: 将 `v2_types`、`cutout_lod`、`shading_common`、`quad_setup_common` 全部正交拆至 `< 600` 行，保持 `api/voxelc_api.slang` 兼容且不丢失白闪动画强度。*

- [x] Task: 净化 `v2_types.slang`（701 行 → `< 600` 行）、保护白闪强度并去重 `material_eval.slang` (7fab5c2)
  - [x] 编写契约测试验证 `getGeneralOverlayFlags` `[19:16]` 与新增 `getGeneralWhiteFlashIntensity` `[23:20]` 共同驱动 `applyDynamicOverlay`（确保苦力怕/TNT 引信白闪不归零）
  - [x] 将材质查表函数迁入 `material_eval.slang`、`DEBUG_MODE_*`/`DIAG_*` 迁入 `config.slang`、`SKY_*`/`SkyAndCloudUniforms` 迁入 `sky_types.slang`；在 `material_eval.slang` 抽取 `resolveTierALayers(...)` 消除 4× 重复并公开 `sampleTierBColor*` 删除 `sampleGeneralAlbedo*`
- [x] Task: 拆分 `cutout_lod.slang`（679 行）、`shading_common.slang`（756 行）与 `quad_setup_common.slang`（1209 行） (2c1fffd)
  - [x] 将 1D 拉伸链拆为 `common/chain_lod.slang`；将 `shading_common.slang` 拆为 `lighting_fog.slang`、`general_quad_resolve.slang`（公开 `waveBroadcastGeneralQuad` 消除 `blit_general` 手写重复）与 `general_shading.slang`，保留薄 `__exported import` 门面 `shading_common.slang` 兼容 `api/voxelc_api.slang`；将 `quad_setup_common.slang` 拆出 `micro_quad_raster.slang` 与 `quad_clip_homography.slang`，确保 `shaders/common/*.slang` 全员 `< 600` 行
  - [x] 清理 `TranslucentAlphaMeta.flags` 死位、`dynamicStableHash`、`resolveGeneralQuadCoalesced` 及过期注释，同步更新受影响的 Shader 契约测试
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) [checkpoint: 2c1fffd]
  - [x] 运行全量 Shader 契约测试与 6 模块 `npx jscpd < 3%`

## Phase 3: 热路径 VGPR 压缩与 `sky_and_clouds.slang` 精炼（严守并行写边界）
*Goal: 压降 `BLIT_VOXEL` 与 `RASTER_TRANSLUCENT` 寄存器占用，优化天空矩阵与 3D 云内部着色/远距 DDA，零改动 `SkyAndCloudUniformsLayout.java`。*

- [x] Task: 压缩 `blit_voxel.slang` 与 `raster_translucent.slang` VGPR 活变量范围 (2a4484d)
  - [x] 将 `blit_voxel.slang` 草地侧面叠加切换为单次静态 `sampleTieredColorStaticGrad`
  - [x] 缩减 `raster_translucent.slang` Stage 2 循环内 `TranslucentAlphaMeta` 标量存活数（合并 `effectiveMinAlpha`、仅在 `pruneAlpha` 时懒加载 UV）并改用单通道 `.a` `sampleTieredColorAlphaGrad`（严禁引入 Cutout 专用 `g_AlphaArrays`）
- [x] Task: 精炼 `sky_and_clouds.slang`（冻结 320B 布局不改 Java Layout） (04e08b3, 921aa10)
  - [x] 提取 `reconstructViewRay` 公共 `base + colZ * z` 省去 2/3 矩阵乘（保留 Track A 的 NaN 与懒写保护）、实现相机处于 3D 云块内部的出射面方向着色、将固定 `48` 步 DDA 改为按射线跨度有界步数（`<= 128` 消除对角线 `~407m` 截断）、常量具名化并接入 `starUpAndHorizon.w`（`horizonBias`）
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) [checkpoint: 921aa10]
  - [x] 运行全 6 模块 `./gradlew build`、`ShaderStaticMetricsReportTest`（`sm_61` / `sm_86` 全 Pass `0/0` spill，热路径 `ptxas <= 76`）与 6 模块 `npx jscpd < 3%`
  - [x] 运行 `git status` 确认未触碰 `SkyAndCloudUniformsLayout.java`、`rendergraph/**` 或 `voxelc-adapter/**`
