# Specification: Slang Orthogonal Modularization, On-Demand Sidecar & VGPR Preservation (Track D)

**Track Type:** Refactor + Bug Fix  
**Dependencies:** Requires Track A (`arch_paradigms_and_p0_stabilization_20261205`). Runs in parallel with Tracks B and C.

## 1. Overview
Eliminate the multi-pass UV divergence and heuristic workarounds introduced when `StaticGeneralLodSidecar` was split out of `GeneralQuad`, restore clean orthogonal boundaries across Slang common libraries (`v2_types.slang`, `material_eval.slang`, `shading_common.slang`), remove duplicate sampling helpers and dead code, and preserve VoxelC's strict register ceilings (**live driver ISA `/api/shader-isa` `<= 64` VGPR target, offline `ptxas <= 76` for hot passes, `0/0` register spills**).

## 2. Functional Requirements

### FR-D1: On-Demand Sidecar Reads & Multi-Pass Chain Stretch Unification
1. **Conditional Sidecar Binding (`blit_general`, `raster_translucent`, `debug_blit`)**: Bind `uStaticGeneralLodSidecars` in those passes (updating `ComputePassId`, `DescriptorPlan`, and `ShaderDescriptorBindingParityTest`) and guard all reads strictly under `if (hasGeneralLodSidecar(gq))` so non-sidecar / Stream 2 quads incur zero extra bandwidth.
2. **Delete Full-Table Profile Scan & Restored Cutout Gating**: Remove `[unroll] for (uint pid = 1u; pid < 16u; ++pid)` in `cutout_lod.slang:161-192` so clear glass (without `LOD_ACTION_TRANSLUCENT_TO_OPAQUE`) is never forcibly solidified and each translucent material uses its own `solidifyDist`; restore `LOD_ACTION_HOLE_RGB_FALLBACK` / `solidifyPreblend` and `ALPHA_CUTOFF_0_1` gating in `shading_common.slang` so non-foliage grass/crops do not trigger 4–6× hole-fallback texture fetches.
3. **Unify 1D Chain Stretch Across Passes**: Align 1D chain stretch geometry and tiled UV semantics across `quad_setup_general`, `raster_larrabee`, `blit_general`, and `debug_blit` (eliminating `raster_larrabee` 1× stretched alpha-test vs. `blit_general` `uv < 0 || uv > 1` heuristic tiling and per-cell `capAniso` mip seams), and remove dead `applyStream1ChainStretchIfNeeded` overloads.

### FR-D2: Slang Common Library Orthogonal Splitting & Deduplication
1. **Purify `v2_types.slang` (701 lines -> `< 600` lines)**: Restrict `v2_types.slang` to pure `std430` POD structs and pure bitfield accessors; move `StructuredBuffer<MaterialEntry>` resource lookups (`resolveGeneralMaterialBinding`, `getCutoutMaskId`, etc.) into `material_eval.slang`; align `getGeneralOverlayFlags` bit mask with Java `GeneralQuadLayout` `[19:16]`.
2. **Deduplicate `material_eval.slang`**: Extract shared `resolveTierALayers(...)` to remove 4× duplicated Tier A layer animation code, and remove `shading_common.slang`'s redundant `sampleGeneralAlbedo*` duplicates of `sampleTierBColor*`.
3. **Split `shading_common.slang` (756 lines -> `< 600` lines each)**: Decompose into focused orthogonal modules (e.g., `lighting_fog.slang`, `general_quad_resolve.slang`, `general_shading.slang`), expose `public waveBroadcastGeneralQuad` to remove `blit_general.slang`'s 11-line hand-rolled broadcast, and clean stale `TranslucentAlphaMeta.flags` patches, dead functions, and outdated header comments (`blit_voxel.slang`, `raster_translucent.slang`).

### FR-D3: Compile-Time Specialization, Hot-Path VGPR Guard & `sky_and_clouds` Refinement
1. **Protect `blit_voxel` & `raster_translucent` VGPR Budgets**: Strip unnecessary dual-frame dynamic animation expansion from `blit_voxel.slang`'s grass-side overlay, use Slang compile-time polymorphism / specialization constants where possible, and trim `raster_translucent.slang` Stage 2 alpha-pruning to avoid duplicating the full color shading path.
2. **Refine `sky_and_clouds.slang`**: Factor `reconstructViewRay` to eliminate 2/3 redundant `float4x4` matrix multiplies, promote magic constants to named constants, handle interior cloud-cell shading + DDA step ceiling cleanly, and reconcile unused `SkyAndCloudUniforms` fields.

## 3. Non-Functional Requirements & Acceptance Criteria
- `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` / `sm_86`): strict `0/0` register spills across all passes, hot passes `ptxas <= 76`, and `ShaderDescriptorBindingParityTest` passes cleanly.
- Live `:voxelc-adapter:runClientWithAgent` `/api/shader-isa` confirms real driver VGPR `<= 64` target where achievable and zero spills, with visual parity on stretched vine chains, clear/stained glass, water, grass overlays, and sky/clouds.
- All refactored `.slang` common files `< 600` lines; `npx jscpd < 3%`.

## 4. Out of Scope
- Switching `raster_larrabee` `CutoutPolicy` to Phase 4 macro-block masks + `g_AlphaArrays` (handled when `dual_tier_texture_contract_p0_20261204` Phase 4 resumes).
- `RenderGraph` Java execution orchestration (Track B) or `voxelc-adapter` lifecycle refactoring (Track C).
