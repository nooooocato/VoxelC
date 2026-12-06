# Specification: Slang Orthogonal Modularization, On-Demand Sidecar, Zero-Binding Chain Stretch & VGPR Guard (Track D)

**Track Type:** Refactor + Bug Fix  
**Dependencies:** Requires Track A (`arch_paradigms_and_p0_stabilization_20261205`). Runs in parallel with Tracks B and C; final cross-track descriptor count reconciliation runs in Track E (`convergence_cutover_and_deadcode_sweep_20261205`).

## 1. Overview & Parallel Write-Scope Isolation
Eliminate the multi-pass UV/position divergence and heuristic workarounds introduced when `StaticGeneralLodSidecar` was split out of `GeneralQuad`, unify 1D chain stretch across `quad_setup_general`, `raster_larrabee`, `blit_general`, and `debug_blit` with zero extra descriptor bindings in `raster_larrabee`, split all oversized Slang common libraries (`v2_types.slang`, `cutout_lod.slang`, `shading_common.slang`, `quad_setup_common.slang`) orthogonally below `600` lines each while preserving Creeper/TNT white-flash and `api/voxelc_api.slang` compatibility, and guard VoxelC's strict register ceilings (**live driver ISA `/api/shader-isa` `<= 64` VGPR target, offline `ptxas <= 76` for hot passes, `0/0` register spills**).

- **Strict Parallel Write Scope**: Exclusively `voxelc-core/src/main/resources/assets/voxelc/shaders/**`, `ComputePassId.java`, and `voxelc-core/src/test/java/dev/voxelc/core/shader/**` (+ `VulkanRuntimeTest` descriptor count assertions if needed). Track D MUST NOT edit `SkyAndCloudUniformsLayout.java`, `DescriptorPlan.java`, `rendergraph/**`, or `voxelc-adapter/**`.

## 2. Functional Requirements

### FR-D1: On-Demand Sidecar Reads, Dead `hiZSampler` Swap & Zero-Binding 1D Chain Stretch
1. **Conditional Sidecar Binding & Dead `hiZSampler` Removal (`ComputePassId.java`)**:
   - Append `.ssbo("staticGeneralLodSidecars")` to `ComputePassId.{BLIT_GENERAL, DEBUG_BLIT, RASTER_TRANSLUCENT}` (automatically resolved via `ArenaPoolId.STATIC_GENERAL_LOD_SIDECAR` in `VulkanFrameDescriptorBinder`; `DEBUG_BLIT` keeps `bindlessSet1(false)`, and `DescriptorPlan.java` requires zero edits).
   - **Remove the 0-reference dead `uHiZSampler` (`0:16`) binding from `RASTER_TRANSLUCENT`** (`raster_translucent.slang:35` & `ComputePassId.java:305`) so Set 0 stays at `0:0..0:18` (19 bindings total, satisfying `TranslucentShaderContractTest` `< 19` and saving descriptor/VGPR pressure).
   - Guard all sidecar reads strictly under `!isDynamic && hasGeneralLodSidecar(gq)` (triple-guarded for Stream 2 safety), load `uStaticGeneralLodSidecars[globalIdx]` **once** inside `resolveGeneralQuadForPrim` / `resolveGeneralQuadAndInvH` (wave-coalesced via `WaveReadLaneFirst` in `blit_general`), and pass scalar `uint sidecarLodMeta` + `float2 chainTileSpan` by value into shading helpers so `globalIdx` is never held live across `sampleGrad`.
   - Strengthen `ShaderDescriptorBindingParityTest` to verify SPIR-V `OpName` alignment (preventing swapped same-type SSBO binding indices from passing silently).
2. **Delete Full-Table Profile Scan & Restore Exact Cutout/Translucent Gating**:
   - Remove `[unroll] for (uint pid = 1u; pid < 16u; ++pid)` in `cutout_lod.slang:161-192` so clear `glass_inner` (without `LOD_ACTION_TRANSLUCENT_TO_OPAQUE`) is never forcibly solidified at `44.1m..48m` and `fluid_water` uses its own `160m` `solidifyDist` rather than `stained_glass_outer`'s `140m`; gate translucent pre-blend on `isSidecarSolidifyPreblend(sidecar)` + `LOD_ACTION_TRANSLUCENT_TO_OPAQUE`.
   - Restore `LOD_ACTION_HOLE_RGB_FALLBACK` and `ALPHA_CUTOFF_0_1` (`0.1` vs `0.5`) gating on `sampleCutoutShellHoleFallbackRgb` in `general_shading.slang` so non-foliage cutout rules (`cross_plant`, `crop_grid`, `chain_1d`, `emissive_multiplane`) do not trigger 4–6× hole-fallback texture fetches.
3. **Zero-Binding Multi-Pass 1D Chain Stretch Unification (`quad_setup_general`, `raster_larrabee`, `blit_general`, `debug_blit`)**:
   - Pack 4 bits `(spanU - 1)[1:0]` and `(spanV - 1)[1:0]` (`span` in `1..4`) into unused bits of `RasterQuad.rasterFlags[22:19]` (retiring 0-caller `getRasterMaterialId`) and `QuadHomography`, allowing `RASTER_LARRABEE_CUTOUT` (`g_Batch[q]` in LDS) and `quad_setup_general` micro-quad cutout (`rasterizeMicroQuadCutoutHomography`) to evaluate exact tiled `frac(quadUv * chainTileSpan)` and scaled derivatives **with zero extra descriptor bindings and zero VRAM fetches** (removing dead `!inUnitUv` at `raster_larrabee.slang:191`).
   - In `blit_general` (`resolveGeneralQuadAndInvH`) and `debug_blit`, update stretched **`(gq.origin, gq.edgeU, gq.edgeV, originCamRel)`** together (preserving exact `sectionLocalPos` for 3×3 B-spline LightGrid and exact `camRelPos` for fog across all `span` blocks!), evaluate `frac(uv * chainTileSpan)` + `duv * chainTileSpan` with uniform `capAniso = !isStretched` (eliminating `uv < 0 || uv > 1` heuristic guesses and Cell 0 vs. Cell `1..3` mip seams), and delete dead `applyStream1ChainStretchIfNeeded` / `resolveActiveGeneralQuadCount` overloads.

### FR-D2: Orthogonal Slang Common Library Splitting (`< 600` Lines) & White-Flash Preservation
1. **Purify `v2_types.slang` (`701L -> < 600L`) & Preserve Creeper/TNT White-Flash**:
   - Move `GeneralMaterialBinding` / `resolveGeneralMaterialBinding` / `resolveGeneralTexHandle` / `getCutoutMaskId` (`42L`) into `material_eval.slang`, move `DEBUG_MODE_*` + `DIAG_*` (`34L`) into `common/config.slang`, and move `SKY_*` + `SkyAndCloudUniforms` (`31L`) into `common/sky_types.slang` (bringing `v2_types.slang` to `~594` lines, strictly `< 600`).
   - **White-Flash Bitfield Guard**: Expose **both** `getGeneralOverlayFlags(q)` (`(q.auxFlags >> 16u) & 0xFu`, matching `GeneralQuadLayout.overlayFlags` `[19:16]`) **and** `getGeneralWhiteFlashIntensity(q)` (`(q.auxFlags >> 20u) & 0xFu`, matching `GeneralQuadLayout.whiteFlashIntensity` `[23:20]`) and pass both to `applyDynamicOverlay` so Creeper fuse / TNT white-flash intensity is never zeroed!
2. **Deduplicate `material_eval.slang` & Split `cutout_lod.slang` (`679L`), `shading_common.slang` (`756L`), and `quad_setup_common.slang` (`1,209L`)**:
   - Extract `resolveTierALayers(...)` in `material_eval.slang` (eliminating 4× duplicated Tier A layer animation blocks) and make `sampleTierBColorGrad`/`Level` `public` to delete `shading_common.slang`'s duplicate `sampleGeneralAlbedo*`.
   - Split 1D chain stretch (`~195L`) out of `cutout_lod.slang` (`679L -> ~460L`) into `common/chain_lod.slang`.
   - Split `shading_common.slang` (`756L`) into `lighting_fog.slang`, `general_quad_resolve.slang` (exposing `public waveBroadcastGeneralQuad` to delete `blit_general.slang`'s 11-line duplicate), and `general_shading.slang`, **retaining `common/shading_common.slang` as a thin `__exported import` umbrella** so `api/voxelc_api.slang` Shader Pack SDK remains 100% compatible; clean `TranslucentAlphaMeta.flags` dead bits, `dynamicStableHash`, `resolveGeneralQuadCoalesced`, and outdated header comments in `blit_voxel.slang` & `raster_translucent.slang`.
   - Split micro-quad rasterization and clipping/homography helpers out of `quad_setup_common.slang` (`1,209L`) into `common/micro_quad_raster.slang` and `common/quad_clip_homography.slang` so **every `.slang` file in `shaders/common/` is `< 600` lines**.
   - Update affected shader contract tests (`PhysicalCutoutLodShaderContractTest`, `BinaryContractDeOverloadingTest`, `BlitWaveOptContractTest`, `Tier3FastHalfProfileContractTest`, `TranslucentShaderContractTest`).

### FR-D3: Hot-Path VGPR Guard & `sky_and_clouds.slang` Refinement
1. **Protect `blit_voxel` (`64` regs) & `raster_translucent` (`90 / 96` regs) VGPR Budgets**:
   - Switch `blit_voxel.slang`'s grass-side overlay (`animSlot == 0` always in `BlockMaterialRegistry`) to a static single-tap `sampleTieredColorStaticGrad` helper (eliminating inlined dual-frame animation + `lerp`).
   - In `raster_translucent.slang`, shrink `TranslucentAlphaMeta` live scalar footprint across the `sbMask` + `insertKBufferLayer` loop (folding `effectiveMinAlpha = minAlpha / max(vertAlpha, 1e-6)` and loading quad UVs lazily when `pruneAlpha == true`) and use a scalar `.a`-only `sampleTieredColorAlphaGrad` helper (**strictly without** binding cutout-only `g_AlphaArrays`).
2. **Refine `sky_and_clouds.slang` (Zero `SkyAndCloudUniformsLayout.java` Edits)**:
   - Factor `reconstructViewRay` (`base + colZ * z`) to eliminate 2/3 of `float4x4` matrix multiplies while preserving Track A's `sampleCelestialBillboard` / `evaluateOverworldSky` NaN guards and `!isSky` lazy `uOutColor` writes.
   - Implement proper exit-face directional shading (`1.0 / 0.9 / 0.8 / 0.7`) when the camera is inside a Fancy 3D cloud cell, replace the hardcoded `48`-step DDA cap (which clipped clouds diagonally at `~407m`) with a ray-span bounded step limit (`<= 128`), promote magic constants to named constants, and wire `starUpAndHorizon.w` (`horizonBias`) while keeping the 320B `SkyAndCloudUniforms` layout (`moonPhase` & `sunAngleRad` `.w`-lane Shader Pack uniforms) 100% frozen without touching `SkyAndCloudUniformsLayout.java`.

## 3. Non-Functional Requirements & Acceptance Criteria
- `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` / `sm_86`): strict `0/0` register spills across all 14 passes, all 10 hot passes `ptxas <= 76` (`ENV_SKY_CLOUDS <= 64`), heavy passes within budget (`RASTER_TRANSLUCENT <= 96`), and `ShaderDescriptorBindingParityTest` (with `OpName` check) passes cleanly.
- **Every** `.slang` file in `shaders/common/` is `< 600` lines; `npx jscpd` across all 6 modules `< 3%`.
- Zero edits to `SkyAndCloudUniformsLayout.java`, `rendergraph/**`, or `voxelc-adapter/**`.

## 4. Out of Scope
- Switching `raster_larrabee` `CutoutPolicy` to Phase 4 macro-block masks + `g_AlphaArrays` (handled when `dual_tier_texture_contract_p0_20261204` Phase 4 resumes).
- `RenderGraph` Java execution orchestration (Track B) or `voxelc-adapter` lifecycle refactoring (Track C).
