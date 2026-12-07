# Specification: Priority 1 (Stage 1) — 40-Bit `VisBuffer64` (`revZ24`), `GP104` Official Pascal Tuning Guide & Modern GPU SASS Optimization, `HandTileRoi`, `8x8` `TILE_CLASSIFY` & `BLIT_VOXEL` De-Hotspotting

**Track ID:** `stage1_tile_dispatch_and_blit_opt_20261206`  
**Track Type:** Performance Optimization, GPU Binary Upgrade & Hardware SASS Specialization  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-03]`, `[DEC-20261207-06]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** `track0_anti_bloat_sanitization_20261207` (`EngineGlobalDescriptorSet` UBO plumbing, `VK_ACCESS_2_UNIFORM_READ_BIT`, `CONSTANT_IDS[]`, opaque `VisPayload` in `voxelc_api.slang`, `OCCUPANCY_BITMAP` removed).  
**Priority:** **Priority 1** — Executes immediately after `Track 0` and ahead of `dual_tier_texture_contract_p0_20261204` (Phase 3/4) and `world_streaming_lod_v4_20261203`.

## 1. Overview
This track attacks the top 74.2% of live GPU frame time (`BLIT_VOXEL` `0.545 ms` + `ENV_SKY_CLOUDS` `0.255 ms` + `HIZ_BUILD` `0.228 ms` + `HAND_SUBFRAME` `0.203 ms`), expands `VisBuffer64` ABI capacity to 4.19M sections without inflating runtime VRAM/heap, and executes every verified silicon optimization from NVIDIA's **Official Pascal Tuning Guide & Compute Capability 6.1 Throughput Table** (`GP104 / sm_61`, GTX 1070) alongside modern desktop `FP16` (`IMR_SSBO_MODERN_FP16`):

1. **40-Bit `VisBuffer64` (`revZ24 + 22b/16b`) + `29.1 GiB` OOM Decoupling + 0-Atomic 32-Bit SoA Larrabee (`[DEC-20261207-02]`)**:
   - Split `PrimId.ABI_MAX_OWNER_SLOTS = 1 << 22` (`4,194,304` bitfield ceiling) from runtime `TerrainConfig.maxResidentSections` (`16,384` default in Stage 1; scaled in P5) across `AdaptiveParameterSolver`, `VmaBufferFactory`, `ViewportSizing`, `ArenaResidentTracker`, `SectionVisibilityTraverser`, and frame-uniform `activeSectionSlotCap` (preventing `29.1 GiB` VRAM / `113.4 MB` Java heap blowouts!).
   - Pack `payloadHi8` (`[39:32]`) into unused `RasterQuad.edgeCornerBits[31:24]` (`64B` preserved, fixing `quad_clip_homography.slang:141` `applyDepthBiasTier` mask to `& 0xFFFFFCFFu`), widen `uOccludedQuads` to `RWStructuredBuffer<uint2>` (`+1.0 MiB` VRAM, 100% `STG.E.64` coalesced, 32-bit `[0].x` counter atomic), test `revZ24 != 0u` (subnormal sky-alias guard), and preserve `raster_larrabee`'s `2×2` checkerboard 0-atomic `uint32` SoA (`maxZBits = ((asuint(maxNdcZ) >> 6u) << 8u) | 0xFFu`).
2. **Set-0 `ConstantBuffer` (`LDC` `c[bank][off]`), `IPackedMath` `4x8BitPacked` `DP4A` & `Local Memory == 0 B` Hard Gate (`[DEC-20261207-01]`, `[DEC-20261207-06]`)**:
   - Switch Set 0 (`0..2`: `uFrame` `272B`, `uShading` `80B`, `uSkyCloud` `320B`) in **`EngineGlobalDescriptorSet`** & `frame_bindings.slang` (updating `quad_clip_homography.slang:55,234` params) to `ConstantBuffer<T>` (`UNIFORM_BUFFER`), protected by `VK_ACCESS_2_UNIFORM_READ_BIT` across mid-frame Phase-2 `vkCmdUpdateBuffer`.
   - Activate `DP4A` (`OpSDot`/`OpSUDot` `PackedVectorFormat4x8Bit`, `128/clk` = 512 INT8 MACs/clk on `GP104`) inside existing `IPackedMath` **iff** `integerDotProduct4x8BitPacked*Accelerated == true` (banning emulated `16Bit` `DP2A` / unpacked `8Bit`).
   - Rewrite `quad_clip_homography.slang` array-free + dedupe `quad_setup_general` `gq` loads, enforcing a repo-wide **`Local Memory == 0 B` hard CI gate** (`QUAD_SETUP_GENERAL <= 64` live VGPRs -> `Occ >= 50.0%` [32 warps/SM exact `sm_61` ceiling at `57..64` regs]).
3. **`HIZ_BUILD` Pass A/B Split (`20,480 B -> 32 B` LDS) & Bounded 2-Iter `VOTE.BALLOT` Atomic Peeling**:
   - Split `hiz_build.slang` into `HIZ_BUILD_PASS_A` (`8×4` subblock 2-ALU `((tileId<<10)|(sb<<5)|lane)` `256B` coalesced `LDG.E.64` + `SHFL.XOR` + **`32 B` LDS**, `Drv-LDS <= 256 B`, `<= 32` VGPRs = `100%` Occ [`<= 40` VGPRs = `>= 75%`]) and `HIZ_BUILD_PASS_B` (`20 KB` LDS, 1 WG, reading `Mip 4` via `Sampler2D.Load` `TLD.LZ`), cutting 720p `HIZ_BUILD` from `0.228 ms -> <= 0.11 ms`.
   - Add `common/subgroup_ballot.slang` (`kMaxPeelIters = 2` `VOTE.BALLOT` peel + 2-arg `RED.E.ADD` fallback; `0` `OpGroupNonUniformPartitionNV`) and pack `(tx14 | (ty14 << 14))` into `TileWorkItem.flags[31:4]` while keeping `+0 tileId` linear (`16B` preserved).
4. **Dual `VisBuffer` Ring + Complete `HandTileRoi` (`hand_debug_blit` Ghosting Guard & `hand_fast_*` Retirement) + `8x8` `TILE_CLASSIFY`**:
   - Restrict `hand_clear`, `hand_blit_general`, `hand_raster_translucent`, **and `hand_debug_blit`** to `HandTileRoi` inside `Prev` `visBufferRing` (preventing `F8` debug views from painting Frame `N-1`'s world across 85% of the screen!) and retire `hand_fast_*`.
   - Add `TILE_CLASSIFY` (`16B TileMeta` + `UNIFORM_VOXEL_PRIM` bypass) with `[numthreads(64,1,1)]` `swizzleQuad8x4(gtid)` and `[[vk::constant_id(6)]] kDebugViewMode` (**default `5 = DEBUG_MODE_SHADED`**, NOT `0 = OFF`!) + 40-bit tie-break key cache in `raster_translucent.slang` (`72 -> <= 64` VGPRs, `Occ >= 50.0%`).
5. **`BLIT_VOXEL` & `ENV_SKY_CLOUDS` Pseudo-Acceleration Purge**:
   - 3-FMA axis-aligned ray-plane solver (`|rayDir[axis]| >= 1e-6` grazing guard + always-uploaded `uSkyCloud.invCamRelViewProj` even when sky is off + `LOD 0..7` scale + adaptive light LOD);
   - Bit-exact `32×32->64` `mulhi` + power-of-2 shift + `waveUniformVoxel` hoist in `material_eval.slang` (`0` 64×64 `XMAD` chains);
   - Zero-modulo `invTexDim` FMA + **forced `nearestRepeat` cloud sampler** (`SkyAndCloudExtractor.java:361`) + `NonUniformResourceIndex` removal on uniform `sky.texSlots` in `sky_and_clouds.slang`;
   - Squared-distance `sphSq <= minStart^2` early-out in `lighting_fog.slang` skipping `2× MUFU.RSQ` + `2× FDiv` on ~80% of near/mid pixels.

## 2. Functional Requirements

### FR-1: 40-Bit `VisBuffer64`, Runtime Capacity Decoupling (`0` OOM) & Subnormal/Mask Guards
- **`VisBuffer64` & `VisPayload40`**: `[63:40] = revZ24` (`revZ24 != 0u` validity check in `raster_larrabee` & `micro_quad_raster`); `[39:38] = streamType`; `[37:16] = ownerSlot` (`ABI_MAX_OWNER_SLOTS = 4,194,304`); `[15:0] = localIndex` (`65,536`); `EMPTY_VIS_PAYLOAD_40 = 0xFF_FFFF_FFFFULL` (`voxelc_api.slang` `VisPayload { lo32, hi8 }` populated cleanly; `raster_translucent` `g_KPrimId` retains 32b `quadIdx` + full 40b tie-break comparison).
- **Runtime Capacity Decoupling**: Keep `TerrainConfig.maxResidentSections = 16,384` in Stage 1 (`AdaptiveParameterSolver`, `VmaBufferFactory`, `ViewportSizing`, Java resident/BFS trackers); replace `config.slang` `kMaxResidentSections = 16384u` shader clamps with `uFrame.activeSectionSlotCap`.
- **`64B RasterQuad` & `uint2 uOccludedQuads`**: Store `payloadHi8` in `RasterQuad.edgeCornerBits[31:24]` and fix `quad_clip_homography.slang:141` mask to `& 0xFFFFFCFFu` (`QuadHomography` carries `(payloadLo32, payloadHi8)`); widen `uOccludedQuads` to `RWStructuredBuffer<uint2>` (`[0].x` 32b count, `[1..N]` `uint2(lo32, hi8)`).

### FR-2: `EngineGlobalDescriptorSet` `ConstantBuffer` (`LDC`), `IPackedMath` `DP4A`, `0 B` LMem, `32B` `HIZ_BUILD` & Ballot-Peeling
- Switch Set 0 `0..2` (`uFrame`, `uShading`, `uSkyCloud`) in `EngineGlobalDescriptorSet` & `frame_bindings.slang` (`quad_clip_homography.slang:55,234`) to `ConstantBuffer<T>` (`UNIFORM_BUFFER` with `VK_ACCESS_2_UNIFORM_READ_BIT` on Phase-2 `vkCmdUpdateBuffer`).
- Wire `VK_KHR_shader_integer_dot_product` (`4x8BitPacked*Accelerated == true` only) into `IPackedMath.dot4I8Packed` / `dot4I8U8Packed`.
- Streamline `quad_clip_homography.slang` (`0` stack arrays) + dedupe `quad_setup_general` `gq` fetch; enforce **`Local Memory (val & 0xFFFFFFFFL) == 0 B`** across all passes (`QUAD_SETUP_GENERAL <= 64` VGPRs, `Occ >= 50.0%`).
- Split `HIZ_BUILD_PASS_A` (`32 B` LDS, `Drv-LDS <= 256 B`, `<= 32` VGPRs target / `<= 40` hard cap -> `75–100%` Occ) and `HIZ_BUILD_PASS_B` (`20 KB` LDS, 1 WG, `Sampler2D.Load` `TLD.LZ` on Mip 4); implement `common/subgroup_ballot.slang` (`kMaxPeelIters = 2`) and pack `(tx14 | (ty14 << 14))` into `TileWorkItem.flags[31:4]` (keeping `+0 tileId` linear).

### FR-3: `visBufferRing`, Complete `HandTileRoi`, `8x8` `TILE_CLASSIFY` & `ID_DEBUG_VIEW_MODE = 6`
- Allocate 2-slot `visBufferRing` (`Curr`/`Prev`), restrict `hand_clear`, `hand_blit_general`, `hand_raster_translucent`, and `hand_debug_blit` strictly to `HandTileRoi` (`0` `F8` full-screen ghosting, `<= 0.06 ms` at 1440p, including translucent held items), and retire `hand_fast_*`.
- Implement `passes/tile_classify.slang` (`16B TileMeta`, `swizzleQuad8x4(gtid)`) and `SpecializationConstants.ID_DEBUG_VIEW_MODE = 6` (**default `5 = DEBUG_MODE_SHADED`**), bringing production `RASTER_TRANSLUCENT <= 64` VGPRs (`Occ >= 50.0%`).

### FR-4: `BLIT_VOXEL` & `ENV_SKY_CLOUDS` Arithmetic / SFU De-Hotspotting
- 3-FMA axis-aligned ray-plane solver (`|rayDir[axis]| >= 1e-6`, always-uploaded `invCamRelViewProj`, `1u << lod` scale, adaptive light LOD hoisting `lightGridSlot * 1458u`);
- `material_eval.slang` `waveUniformVoxel`-hoisted `32×32->64` `mulhi` + PoT-shift exact LCG;
- `sky_and_clouds.slang` `invTexDim` FMA + forced `nearestRepeat` cloud sampler (`SkyAndCloudExtractor.java:361`) + uniform `sky.texSlots` de-waterfalling;
- `lighting_fog.slang` `minStart > 0 && sphSq <= minStart^2` bit-exact `MUFU.RSQ` bypass.

## 3. Acceptance Criteria
1. `VisBuffer64` (`revZ24 + 22b/16b`) passes Java/SPIR-V/X-Ray round-trip tests up to slot `4,194,303` & quad `65,535` (including depth-biased & Phase-2 resurrected Stream-1 cutouts) while Stage-1 runtime VRAM & Java heap match pre-upgrade `16,384`-slot footprint (`0` `29.1 GiB` blowup).
2. Live GTX 1070 (`/api/shader-isa` & `gpuSmoke`) reports **`0/0` register spills AND `Local Memory == 0 B` across 100% of passes**, `QUAD_SETUP_GENERAL <= 64` VGPRs (`Occ >= 50.0%`), production `RASTER_TRANSLUCENT <= 64` VGPRs (`Occ >= 50.0%`), `HIZ_BUILD_PASS_A` `Drv-LDS <= 256 B` (`720p HIZ_BUILD <= 0.11 ms`), `0` `OpGroupNonUniformPartitionNV`, `OpSDot` emitted under `IPackedMath`, and `0` VVL errors on Phase-2 `vkCmdUpdateBuffer` (`UNIFORM_READ`).
3. `hand_fast_*` is retired; `HandTileRoi` keeps 1440p `HAND_SUBFRAME <= 0.06 ms` with `0` `F8` ghosting on opaque & translucent held items; `BLIT_VOXEL` (1440p `<= 1.0 ms`) and `ENV_SKY_CLOUDS` (`720p <= 0.12 ms`) pass `F10` Vanilla Diff visual equivalence.
4. `./gradlew repoAtlas build gpuSmoke`, `ShaderStaticMetricsReportTest`, 8-module `npx jscpd < 3%`, and live GTX 1070 `liveGpuCheck` pass cleanly.
