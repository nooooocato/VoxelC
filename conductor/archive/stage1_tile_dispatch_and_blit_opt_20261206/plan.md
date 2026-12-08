# Implementation Plan: Priority 1 (Stage 1) — 40-Bit `VisBuffer64` (`revZ24`), `GP104` Official Pascal Tuning Guide & Modern GPU SASS Optimization, `HandTileRoi` & `8x8` `TILE_CLASSIFY`

## Phase 1: 40-Bit `VisBuffer64`（防 `29.1 GiB` OOM 容量解耦 + `edgeCornerBits[31:24]` + `uint2 uOccludedQuads`）、`EngineGlobalDescriptorSet` `UBO` 切换、`IPackedMath` `DP4A` 与全仓 `Local Memory == 0 B` 硬门禁 [checkpoint: 460f09c]
*Goal: 零显存膨胀解锁 419 万槽 ABI，激活 Set-0 (`0..2`) `LDC` 硬件常量折叠（配 `UNIFORM_READ` 屏障）与 `GP104` `4x8BitPacked` `DP4A`，并用无数组流式裁剪清零全仓 `Local Memory`。*

- [x] Task: 拆分 `PrimId.ABI_MAX_OWNER_SLOTS (1<<22)` 与运行时 `TerrainConfig.maxResidentSections (16384)`，升级 `VisBuffer64` (`revZ24 != 0u` + `maxZBits | 0xFFu`)、`RasterQuad.edgeCornerBits[31:24]`（修 `quad_clip_homography:141` `& 0xFFFFFCFFu`）、`RWStructuredBuffer<uint2> uOccludedQuads` 与 `VisPayload` / X-Ray 解码器 `3741a6f`
  - [x] 编写失败单测与契约测试：校验 8GB 卡首帧无 `29.1 GiB` OOM、深度偏置面片与 Phase-2 复活 Stream-1 面片在 `ownerSlot > 65535` 下高 8 位零丢失、亚正规小深度不误判天空，且 `raster_larrabee` 保持 0 原子 32b SoA `3741a6f`
- [x] Task: 在 `EngineGlobalDescriptorSet` & `frame_bindings.slang`（含 `quad_clip_homography:55,234`）将 Set 0 `0..2` 切为 `ConstantBuffer<T>` (`UNIFORM_BUFFER` + `VK_ACCESS_2_UNIFORM_READ_BIT`)，并在 `IPackedMath` 接入 `4x8BitPacked` `DP4A` `c59aa53`
  - [x] 验证 Phase-2 `vkCmdUpdateBuffer` VVL `0` 告警且 `IPackedMath.dot4I8Packed` 产出 `OpSDot`/`OpSUDot`（禁 `DP2A`） `c59aa53`
- [x] Task: 重写 `quad_clip_homography.slang` 为零数组流式裁剪、消 `quad_setup_general` 二次读 `gq` 并焊死全仓 `Local Memory == 0 B` CI 门禁 `1372727`
  - [x] 验证 100% Pass `Local Memory (val & 0xFFFFFFFFL) == 0 B` 且 `QUAD_SETUP_GENERAL <= 64` VGPR (`Occ >= 50.0%`) `1372727`
- [x] Task: Phase 1 Verification (`./gradlew fastTest contractTest gpuSmoke` + `ShaderStaticMetricsReportTest`) `460f09c`

## Phase 2: `HIZ_BUILD` Pass A/B 双入口拆分（`32B` LDS + Pass B `TLD.LZ`）、2 轮 `VOTE.BALLOT` 原子剥离、`TileWorkItem.flags[31:4]` 与全覆盖 `HandTileRoi` [checkpoint: 160034a]
*Goal: 将 `HIZ_BUILD` Pass A 陪绑 LDS 砍掉 640 倍，用 2 轮 Ballot-Peeling 降 8–16× L2 原子，并用覆盖 `hand_debug_blit` / `hand_raster_translucent` 的 `HandTileRoi` 退役 `hand_fast_*`。*

- [x] Task: 拆分 `HIZ_BUILD_PASS_A`（`8×4` 子块 `256B` 合并读 + `SHFL.XOR` + `32B` LDS，`<= 32–40` VGPR）与 `HIZ_BUILD_PASS_B`（`20KB` LDS, 1 WG, `Sampler2D.Load` `TLD.LZ` 读 Mip 4） `073dac5`
  - [x] 验证奇偶分辨率保守深度 0 误差、Pass A `Drv-LDS <= 256 B`、`720p HIZ_BUILD <= 0.11 ms` `073dac5`
- [x] Task: 实现 `common/subgroup_ballot.slang`（`kMaxPeelIters = 2` + `RED.E.ADD`）并在闲置 `TileWorkItem.flags[31:4]` 打包 `(tx14 | (ty14 << 14))`（保持 `+0 tileId` 线性） `3fa1b99`
  - [x] 静态断言 `0` `OpGroupNonUniformPartitionNV` 并消除 `raster_larrabee`/`raster_translucent` 每 WG `/ numTilesX, %` `3fa1b99`
- [x] Task: 落地双槽 `visBufferRing` + `HandTileRoi`（完整覆盖 `hand_clear`、`hand_blit_general`、`hand_raster_translucent` 与 **`hand_debug_blit`**）并清退 `hand_fast_raster.slang` `3ff76a7`
  - [x] 验证持不透明/半透明物品按 `F8` 各调试视图 `0` 屏外旧帧残影，且 1440p `HAND_SUBFRAME <= 0.06 ms` `3ff76a7`
- [x] Task: Phase 2 Verification (`./gradlew build gpuSmoke`) `160034a`

## Phase 3: `8x8` `TILE_CLASSIFY`、`swizzleQuad8x4` 与 `ID_DEBUG_VIEW_MODE = 6`（默认 `5 = SHADED`） [checkpoint: 2f4d714]
*Goal: 建立间接块分类与同图元免读短路，并以默认值为 `5 (DEBUG_MODE_SHADED)` 的特化常量将生产态 `RASTER_TRANSLUCENT` 压回 `<= 64` VGPR (`Occ >= 50.0%`)。*

- [x] Task: 实现 `16B TileMeta`、`passes/tile_classify.slang` 与 `[numthreads(64,1,1)]` `swizzleQuad8x4(gtid)` `9747b5d`
- [x] Task: 在 `SpecializationConstants.CONSTANT_IDS[]` 接入 `ID_DEBUG_VIEW_MODE = 6`（**默认值严锁 `5 = DEBUG_MODE_SHADED`**）+ `raster_translucent` 40-bit tie-break 寄存器缓存 `26f1ab3`
  - [x] 验证生产 `SHADED` 态 `RASTER_TRANSLUCENT <= 64` VGPR (`Occ >= 50.0%`) 且 `F8` 切换冷特化正常 `26f1ab3`
- [x] Task: Phase 3 Verification (`./gradlew build gpuSmoke` + `ShaderStaticMetricsReportTest`) `2f4d714`

## Phase 4: `BLIT_VOXEL` & `ENV_SKY_CLOUDS` 伪加速大扫除与 GTX 1070 实机签收 [checkpoint: 4a6f78d]
*Goal: 扫清 `3×3` 求逆、`64×64` 变体乘法、128 步云 `%` 取模与近景冗余 `MUFU.RSQ`，完成全门禁真机签收。*

- [x] Task: 落地 `BLIT_VOXEL` 3-FMA 轴对齐求交（`|rayDir[axis]| >= 1e-6` + 常驻上传 `invCamRelViewProj` + `1u << lod`）、自适应光照 LOD、`material_eval` `32×32->64 mulhi` + PoT 移位 + `waveUniformVoxel` 外提，以及 `lighting_fog` `sphSq <= minStart^2` 早退 `63b3cd9`
- [x] Task: 改造 `sky_and_clouds.slang` 为 `invTexDim` FMA + `SkyAndCloudExtractor:361` 强制 `nearestRepeat` 采样器 + 移除常量 `sky.texSlots` 的 `NonUniformResourceIndex` `0306098`
- [x] Task: 全 8 模块 `repoAtlas build gpuSmoke`、`ShaderStaticMetricsReportTest`、8 模块 `npx jscpd < 3%` 与 GTX 1070 `liveGpuCheck` + `F10` 终审签收 `4a6f78d`

## Phase: Review Fixes
- [x] Task: Apply review suggestions 79def74
