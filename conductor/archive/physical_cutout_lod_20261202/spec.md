# Specification: Data-Driven Physical Cutout LOD & Mip-Level Opaque Promotion

## 1. Overview

In dense vegetation biomes (such as Minecraft jungles, dark forests, and mangrove swamps), Stream 1 `LAYER_CUTOUT` geometry causes severe GPU compute bottlenecks (`RASTER_LARRABEE` ~52% and `QUAD_SETUP` ~36% of GPU frame time on GTX 1070 at 1080p, >625k rasterized/micro-scattered quads/frame, >7.1M cutout mask hits/frame, and ~29% heavy-tile splits).

Instead of maintaining brittle block-ID or mod-specific whitelists, this track introduces a **zero-mod-patch, pure physical-property Cutout LOD system** that classifies static Stream 1 cutout quads during chunk meshing using three objective physical signals—`CutoutAlphaMask` opaque fill ratio, `18³` neighborhood geometry/topology, and block collision properties—and executes zero-remesh dynamic LOD culling and mip-level opaque promotion on the GPU in `quad_setup.slang`.

## 2. Functional Requirements

### FR-1: Zero-Expansion Binary Contract (`GeneralQuad.packedMeta` & `FrameUniforms.tuningParams`)
- Reuse the currently unused 3 bits `packedMeta[15:13]` of the frozen 80B `GeneralQuad` struct (`v2_types.slang` and `GeneralQuadLayout.java`) as `cutoutLodTag` (`0..7`), preserving `ArrayStride = 80`:
  - `0`: **Protected / Default** (glass, iron bars, ladders, rails, structural/colliding cutouts, dynamic Stream 2 quads, unknown structural mod blocks) — never culled or promoted.
  - `1`: **Volumetric High-Fill Shell 0** (outer surface of full-cube high-fill cutout volumes) — always retained in distance culling; eligible for small-area opaque promotion.
  - `2`: **Volumetric High-Fill Shell 1** (1 block deep inside volume) — dynamically distance-culled in `quad_setup`.
  - `3`: **Volumetric High-Fill Shell 2** (2 blocks deep inside volume) — dynamically distance-culled in `quad_setup`.
  - `4`: **Volumetric High-Fill Shell 3** (3 blocks deep inside volume) — dynamically distance-culled in `quad_setup`.
  - `5`: **Non-Solid Clutter** (non-full, non-colliding, non-emissive cutout foliage/decoration) — never promoted to opaque; smoothly thinned/culled at far distance via deterministic `primId` hash.
  - `6`: Reserved (defaults to Protected).
  - `7`: **Solid-Backed Overlay** (non-colliding thin cutout quad sitting `< 0.125` blocks off an adjacent `solidOpaque` face with outward-facing normal) — never promoted to opaque; safely culled when projected area falls below sub-pixel/micro threshold.
- Reuse the reserved `FrameUniforms.tuningParams.zw` slots (preserving `ArrayStride = 272`):
  - `tuningParams.z`: packed `uint8x4` distance thresholds in meters `(shell1MaxDist, shell2MaxDist, shell3MaxDist, clutterMaxDist)` (e.g., defaults `36m, 22m, 12m, 56m`; `0` disables culling for that tier).
  - `tuningParams.w`: packed `(opaquePromoMaxPixels [7:0], overlayCullMaxPixels [15:8], ditherHalfBandMeters [23:16], lodFlags [31:24])` (e.g., defaults `opaquePromoMaxPixels = 16`, `overlayCullMaxPixels = 1`, `ditherHalfBandMeters = 4`, `lodFlags = ENABLE_ALL`).

### FR-2: Pure Physical-Property Auto-Classification & Canopy Shell Depth (`voxelc-adapter`)
- Compute `opaqueRatio` directly in O(1) from the precomputed 64B `CutoutAlphaMask` (`popcount(opaqueBits) / 256.0`) with zero hardcoded block IDs or mod class checks.
- During `SubchunkExtractor` meshing (using the existing `18³` padded neighborhood cache):
  - Identify **Volumetric High-Fill Cutout** cells purely by physical properties: full-cube model bounds + `LAYER_CUTOUT` + `opaqueRatio >= 0.55`.
  - Run a fast 3-step Manhattan distance field on the `18³` grid from non-volume-cutout cells to compute each cell's shell depth (`0..4+`).
  - For each face `(x, y, z, dir)` of a Volumetric High-Fill cell:
    - If neighbor `(x+nx, y+ny, z+nz)` is **not** a Volumetric High-Fill cell -> tag `1` (Shell 0 outer skin).
    - Otherwise, assign shell depth `min(cellDepth, neighborDepth) + 1`: depths `1..3` map to tags `2..4`; **depth `>= 4` is statically culled on CPU** (never emitted to `stream1`, saving SSBO memory and GPU setup bandwidth).
  - For non-full, non-colliding (`!blocksMotion()`), non-emissive `LAYER_CUTOUT` quads:
    - If the quad lies within `0.125` blocks of an adjacent `solidOpaque` cell with outward normal -> tag `7` (Solid-Backed Overlay).
    - Otherwise -> tag `5` (Non-Solid Clutter).
  - All other quads (including glass, iron bars, panes with `opaqueRatio < 0.55`, colliding cutouts, translucent quads) receive tag `0` (Protected).
  - Preserve `BlockProfileRegistry` custom rule override hook as an optional escape hatch (not required for vanilla or mods).

### FR-3: GPU Distance Culling & Mip-Level Opaque Promotion (`quad_setup.slang` & `blit_general.slang`)
- **Early Distance Culling (before `preSetupClipQuad` matrix transforms)**:
  - In `processStream1Quad`, read `cutoutLodTag` from `gq.packedMeta[15:13]`.
  - For tags `2..4` (Shell 1..3), compare camera-relative squared distance `distSq` against the corresponding distance threshold in `tuningParams.z` with a deterministic `localIdx` hash dither across `±ditherHalfBandMeters` to prevent popping; `return` immediately if culled.
  - For tag `5` (Clutter), apply smooth hash-based stochastic thinning beyond `clutterMaxDist`.
- **Small-Area / Mip-Level Opaque Promotion**:
  - For tag `1` (Volumetric Shell 0) after `finalizeClipQuad`, if `opaquePromoMaxPixels > 0` and `setup.pixelArea <= opaquePromoMaxPixels`:
    - Promote runtime `renderLayer` from `RENDER_LAYER_CUTOUT` to `RENDER_LAYER_OPAQUE` (routing micro-quads to `rasterizeMicroQuadOpaque` and larger quads to Larrabee Subpass 0 / `LARRABEE_OPAQUE_ONLY=1` PSO without setting `kTileFlagHasCutout`).
  - For tag `7` (Solid-Backed Overlay), if `overlayCullMaxPixels > 0` and `setup.pixelArea <= overlayCullMaxPixels`, cull immediately.
- **Alpha-Hole RGB Fallback (`shading_common.slang` / `blit_general.slang`)**:
  - When shading a tag `1` (`Volumetric Shell 0`) pixel whose sampled `texSample.a < 0.5` (transparent PNG hole promoted to opaque), replace the hole's potentially black `(0,0,0)` RGB using a higher-mip/solid-color fallback from the same sprite (compatible with arbitrary resource packs and MC mipmap=0 settings).
- **Generic Micro-Cutout Atomic Contention Fix (`quad_setup_common.slang`)**:
  - Aggregate `DIAG_CUTOUT_MASK_HITS` in `rasterizeMicroQuadCutout` with `WaveActiveSum` + `WaveIsFirstLane()` before `InterlockedAdd`, eliminating per-lane global atomic contention across all cutout micro-quads.

### FR-4: Runtime Control & Web Inspector Exposure (`voxelc-api`, `voxelc-adapter`, `voxelc-agent`)
- Expose cutout LOD runtime controls (master enable, shell distances, clutter distance, opaque promotion pixel-area threshold, overlay cull threshold) through the existing runtime control bridge (`voxelc-api`) and Web Inspector `/api/config` schema (`voxelc-agent`), flowing cleanly into `FrameUniforms.tuningParams.zw` without shader recompilation or chunk remeshing.

## 3. Non-Functional Requirements

- **Strict Binary & Module Guardrails**: Preserve `GeneralQuad` (80B) and `FrameUniforms` (272B) `std430` layouts, SPIR-V `ArrayStride` contracts, and all 5-module dependency boundaries (`AGENTS.md`).
- **Zero Overhead When Disabled / Non-Foliage Scenes**: Setting thresholds to `0` or disabling the flag restores vanilla behavior for tags `1..7` (except static depth `>= 4` cull); non-cutout scenes incur only a single bit-extract check on Stream 1 quads.
- **Portability & Shader Pack Freedom**: Do not mutate vanilla `uBlockAtlas` textures; maintain full compatibility with custom resource packs, third-party mods, desktop IMR, and mobile TBDR GPUs.
- **Quality Gates**: All GPU-free `./gradlew test` tests pass, and `npx jscpd` duplication stays below `3%`.

## 4. Acceptance Criteria

1. Unit tests verify `GeneralQuadLayout` `cutoutLodTag` (`[15:13]`) pack/unpack round-trips, `FrameUniformsLayout` `tuningParams.zw` encoding, and SPIR-V `ArrayStride` invariants (80B / 272B).
2. Unit tests verify pure physical classification: high-fill full cubes get Shell `0..3` and static depth `>= 4` cull; low-fill glass (`opaqueRatio < 0.55`) stays tag `0`; solid-backed thin quads get tag `7`; non-colliding foliage gets tag `5`.
3. Shader contract tests verify `quad_setup.slang` early culling, opaque promotion, `blit_general`/`shading_common` hole RGB fallback, and `WaveActiveSum` aggregation on `DIAG_CUTOUT_MASK_HITS`.
4. Web Inspector `/api/config` schema tests verify live adjustment of cutout LOD parameters.
5. Real-GPU validation in a dense jungle biome shows substantial reduction in `rasterizedQuads`, `microRasterizedQuads`, `cutoutMaskHits`, `splitHeavyTiles`, and `QUAD_SETUP` + `RASTER_LARRABEE` GPU time with no visual holes on glass or black dots on distant leaves.

## 5. Out of Scope

- Direct CPU mutation of Minecraft's shared `uBlockAtlas` mipmap chain.
- Dynamic Stream 2 entity LOD.
- Hardcoded mod-specific block ID whitelists.

## 6. Composable Micro-LOD V2 Extension (Data-Driven Profiles, Multi-Axis Chains & Two-Tier JSON)

Extending Phases 1–4 into a general, imperceptible GPU load-reduction framework without expanding `GeneralQuad` (80B) or introducing per-block shader `if` jungles:

### FR-5: 4-Bit `lodProfileId` & 16-Entry `LodProfileGpu` Table (`std430`, 32B/entry)
- Reclaim unused `packedMeta[11]` (since `normalDirHint` `0..6` uses only 3 bits `[10:8]`) combined with `packedMeta[15:13]` to address 16 LOD profiles (`0..15`), remaining 100% backward compatible for tags `0..7` (`GeneralQuad` stays 80B).
- Define a 16-entry `LodProfileGpu` table (32B each, `512B` total, `std430 ArrayStride = 32`) uploaded per frame with zero chunk remesh, composing 4 orthogonal GPU reduction primitives:
  1. **Shell / Plane Decimation** (`leaves_shell_0..3`, `clear_glass_inner`, `stained_glass_inner`).
  2. **Plane Collapse** (`cross_plant` 2→1→0; `crop_grid` `#` 4→2→1→0 using camera-position-invariant `centerCamRel.xz` selection).
  3. **X/Y/Z 1D Chain Stride-Stretch** (`chain_1d` generalized across Y/X/Z axes with automatic CPU break on normal/UV/color/plane mismatch, strictly guarded by `dirHint < 6`).
  4. **Layer Promotion / Solidification & Terminal Cull** (`CUTOUT -> OPAQUE` with optional hole RGB fallback; `TRANSLUCENT Bin 1 -> OPAQUE Bin 0` at extreme far/sub-pixel for `stained_glass_outer`; sub-pixel/far cull for `single_face`).
- **Clear Glass Outer Wall Note**: By default, outer clear glass faces stay protected (inner multi-layer glass shells cull at mid distance). Full far-distance culling of outer clear glass is opt-in via JSON; **Stream 1 planar glass greedy merging + projected-area-gated far cull** is documented as the recommended future evolution path so large glass walls never vanish while tiny distant windows can be culled.

### FR-6: Two-Tier JSON Configuration & Blacklist Engine
- **Layer 1 (Base Presets)**: Resource-pack JSON under `assets/voxelc/lod_profiles/*.json` (reloaded on `F3+T`).
- **Layer 2 (Highest Priority Override)**: User config file `config/voxelc_micro_lod.json` (live-editable and synced with Web Inspector `/api/config`).
- **Precedence**: Global `disabledBlocks` blacklist (`modid:block` & `#tag`) > explicit `blockOverrides` > pure physical auto-classifier > per-profile `excludeBlocks`.
- Distance/threshold/flag edits update GPU `LodProfileGpu[16]` with zero remesh; blacklist/override edits trigger `rebuildSections()`.
