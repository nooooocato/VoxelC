# Specification: Stage 2 — Universal Temporal Reprojection Substrate, Declarative Ping-Pong History SDK, Cross-Frame Smooth Light Cache, and Motion-Aware Hi-Z Gating

**Track ID:** `stage2_temporal_substrate_and_light_cache_20261206`  
**Track Type:** Feature (Temporal Infrastructure & Performance Optimization)  
**Prerequisite Baseline:** `stage1_tile_dispatch_and_blit_opt_20261206` (Dual `visBufferRing`, `8x8` `TILE_CLASSIFY` & `16B TileMeta`, direct axis-aligned `BLIT_VOXEL` solver, `IMR_SSBO_MODERN_FP16`)  
**Priority:** Priority 2 — Executes immediately after `stage1_tile_dispatch_and_blit_opt_20261206` and ahead of `dual_tier_texture_contract_p0_20261204` (Phase 3/4) and `world_streaming_lod_v4_20261203`

## 1. Overview
This track establishes VoxelC's policy-free temporal reprojection and cross-frame history caching substrate across `voxelc-api`, `voxelc-core`, `voxelc-adapter`, and `voxelc-agent`, separating the core temporal mechanism from downstream shading policies while delivering immediate native-frame GPU speedups and pre-wiring Stage-4 frame extrapolation and anti-coord-exploit stochastic materials:

1. **Zero-Rebreak Temporal Binary & Descriptor Contracts (`uTemporal` & `SectionMeta` Frame Stamps)**: Add a triple-buffered `176B` `TemporalUniforms` ring at persistent `Set 0 binding 18` (`uTemporal`, preserving `FrameUniforms` `272B` ABI) with Far-Lands-safe camera-relative delta vectors and reserved 64-bit `worldSeedSalt`; repurpose the unreferenced `SectionMeta` offset `+28` (`occupancyOffset`, deterministically `sectionSlot << 6`) into `packedModifyStamps = geoModifyFrame16 | (lightModifyFrame16 << 16)`, keeping `SectionMeta` strictly at `64B` and preserving `reserved.xy` (Stream 1 bounds), `uniformLightAndReserved[31:8]` (`v4` biome slot), and `lodAndFlags[31:7]` (25 Stage-4 contextual bits).
2. **Declarative Liveness-Driven Ping-Pong History & Public Slang Reprojection SDK**: Upgrade `RenderGraph` and `ViewportResourceSet` so any target whose `"prev_<name>"` counterpart appears in `liveResources` (including `prev_custom_colortex0..7` and built-in `prev_light_history`) automatically allocates a zero-copy `(Curr, Prev)` dual-slot pair with `VulkanSync2` `GENERAL <-> SHADER_READ_ONLY_OPTIMAL` transitions, without changing `ShaderPackHookDescriptor`'s signature. Expose stateless `voxelcGetTemporal()`, `voxelcReadPrevVisBuffer()`, and `voxelcReprojectPixel()` in `api/voxelc_api.slang` unifying Stream 0 & Stream 1 static geometry with zero-intrusion conservative fallback on Stream 2 dynamic geometry.
3. **Default `SHADED` `4B/px` Smooth Light Cache (`R16G16_UNORM`)**: Wire the built-in `SHADED` pipeline as the first client of the generic Ping-Pong substrate, reusing C1 `smoothLightCoord` across frames on near/mid-field 9-tap `BLIT_VOXEL` (`voxelFootprint < 0.55`) and smooth-light `BLIT_GENERAL` pixels while sampling crisp texel `albedo` and live `uLightmap` fresh every frame (zero pixel-art blur, zero day/night/lightning lag, and automatic backward-pruning to `0 B` when replaced by a Shader Pack).
4. **Prev-Camera Phase-1 Hi-Z Projection & Zero-Hole Rotational Phase-2 Skip**: Fix Phase-1 `quad_setup` / `quad_setup_general` to query previous-frame `uHiZSampler` in its true `prevCamRelViewProj` space (passing newly rotated-in out-of-prev-viewport bounds directly to Phase 1), enabling `Phase2SkipPolicy` to skip all 9 Phase-2 passes with 100% Zero-Hole mathematical certainty during pure camera rotation / FOV zoom (plus an optional `aggressiveSinglePhaseHiZ` config toggle for low-end GPUs).
5. **Disoccluded-Tile Indirect Queue & `F8 TEMPORAL_REUSE` Observability**: Populate `HAS_DISOCCLUSION` and `TEMPORAL_VALID` in `TILE_CLASSIFY`, emit a compacted `disoccludedTiles` worklist for Stage-4 frame extrapolation, add `DebugViewMode.TEMPORAL_REUSE` (`ID = 4`), and expose `kEnableDiagCounters`-gated temporal hit/disocclusion metrics in Web Inspector (`/api/metrics`).

## 2. Functional Requirements

### FR-1: `TemporalUniforms` (`Set 0 binding 18`) & `SectionMeta.+28` Modify Frame Stamps
- **`TemporalUniforms` (`176 Bytes = 11 x vec4`, `std430 ArrayStride = 176`)**:
  - `+0..63`: `float4x4 prevCamRelViewProj` (previous World frame camera-relative ViewProj).
  - `+64..127`: `float4x4 currInvCamRelViewProj` (inverse of current `camRelViewProj` for 1-multiply camera-relative unprojection).
  - `+128..143`: `float4 currToPrevCamDelta` (`.xyz` computed in `double` on CPU as `(currSec - prevSec) * 16.0 + (currFrac - prevFrac)` so `posCamRelPrev = posCamRelCurr + delta.xyz` preserves sub-millimeter precision at `±30,000,000`; `.w = eyeTranslationMeters`).
  - `+144..159`: `float4 jitterAndPrevJitter` (`currJitterPx.xy`, `prevJitterPx.xy`; `(0,0,0,0)` when unjittered).
  - `+160..175`: `uint4 temporalStateAndSalt`:
    - `.x`: `currFrame16` (`[15:0]` wrapping `uint16` World render counter incremented by `+1` per World frame).
    - `.y`: `temporalFlags` (`bit 0 = TEMPORAL_HISTORY_VALID`, cleared to `0` on Frame 0, world load/unload, dimension change, viewport resize, `F9` shader reload, or camera teleport `> 64m`; `bit 1 = AGGRESSIVE_SINGLE_PHASE_HIZ`; `bit 2 = PURE_ROTATION_NO_PARALLAX`).
    - `.z`, `.w`: `worldSeedSaltLo`, `worldSeedSaltHi` (64-bit salt plumbed from `TerrainConfig` / `HostClientPort` for Stage 4; forced to `0` when disabled or when `F10` Vanilla Diff View is active).
  - Bind as `EngineGraphResource.U_TEMPORAL` (`FRAME_RING`, `Set 0 binding 18`, `SET0_BINDING_COUNT = 19`) in `common/frame_bindings.slang`.
- **`SectionMeta` Dual 16-bit Modify Stamps (`SectionMetaLayout.java` & `v2_types.slang`, `64B` preserved)**:
  - Replace offset `+28` (`occupancyOffset`, zero shader readers; derivable via `sectionSlot << 6u`) with `uint packedModifyStamps = (geoModifyFrame16 & 0xFFFFu) | ((lightModifyFrame16 & 0xFFFFu) << 16u)`.
  - `VmaRegionArena.uploadSection(...)` stamps both `geoModifyFrame16` and `lightModifyFrame16` with `currFrame16`; add `VmaRegionArena.updateSectionLighting(...)` stamping only `lightModifyFrame16` while preserving `geoModifyFrame16`.

### FR-2: Declarative Ping-Pong History Resources & Unified Slang Reprojection SDK
- **`VisBuffer` Curr/Prev Frame-Order Invariant**:
  - Preserve Stage-1's 2-slot `visBufferRing`: during World Frame `N`, `Curr = N & 1` is written by World passes while `Prev = (N ^ 1) & 1` retains the complete untouched World `VisBuffer` from Frame `N - 1`; Hand Sub-Graph executes strictly after World Frame `N` completes and reuses `Prev` (`(N ^ 1) & 1`, which becomes `Curr` in Frame `N + 1`) as its ROI scratch buffer.
- **Liveness-Driven `prev_` Ping-Pong Allocation (`RenderGraph` & `ViewportResourceSet`)**:
  - Keep `ShaderPackHookDescriptor` binary/source compatible.
  - Recognize canonical `"prev_vis_buffer"`, engine-internal `"prev_light_history"`, and public `"prev_custom_colortex0..7"`.
  - When `CompiledRenderGraph.liveResources()` contains `"prev_<X>"`, allocate `<X>` as a 2-slot `(Curr, Prev)` Ping-Pong resource (`Curr` as `VK_IMAGE_USAGE_STORAGE_BIT` in `GENERAL` layout; `Prev` transitioned via `Sync2BarrierEmitter` -> `VulkanSync2` to `VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL` with linear-clamp + texel-load/gather support); when `"prev_<X>"` is absent, keep `<X>` single-buffered (`0` extra VRAM).
- **Stateless Reprojection & Bilateral Validation Kernel (`common/temporal_reproject.slang` & `api/voxelc_api.slang`)**:
  - Implement `ReprojectionHit` (`float2 prevUv`, `float2 motionPx`, `uint geoTapMask4`, `uint lightTapMask4`, `uint minGeoAge`, `uint minLightAge`, `bool exactPrimMatch`, `bool isDynamic`).
  - **Stream 0 & Stream 1 Unified Fast Path**: Reproject via `uTemporal`, fetch the `2x2` texel neighborhood of `uPrevVisBuffer`, validate `TEMPORAL_HISTORY_VALID`, screen bounds, plane/depth consistency against `expectedPrevRevZ`, and `SectionMeta` `geoAge >= 1` / `lightAge >= 1`, accepting both exact `PrimId` matches and coplanar same-section greedy-quad neighbors (`sameSlot && samePlaneNormal && coplanarDepthMatch`, respecting `getSectionLod(meta)` `1u << lod` plane-offset scaling and matching `getSectionLod(currMeta) == getSectionLod(prevMeta)` when slots are inspected).
  - **Forward-Compatible `PrimId` Helper Discipline (`world_streaming_lod_v4` Handoff #2)**: Hardcoding `14b/16b` `PrimId` shifts or bitmasks (`>> 16u`, `0x3FFFu`, `0xFFFFu`) is strictly prohibited across `common/temporal_reproject.slang`, `passes/tile_classify.slang`, `passes/blit_voxel.slang`, `passes/blit_general.slang`, `passes/debug_blit.slang`, and `api/voxelc_api.slang`; all `PrimId` decoding MUST delegate exclusively to `common/v2_types.slang` helpers (`unpackPrimStreamType`, `unpackPrimOwnerSlot`, `unpackPrimLocalIndex`, `unpackPrimDynamicIndex`) so `world_streaming_lod_v4_20261203`'s `17b ownerSlot | 13b localIndex` rebalance works transparently with zero temporal-shader edits.
  - **Stream 2 Zero-Intrusion Conservative Path**: Pixels with `streamType == PRIM_STREAM_DYNAMIC_GENERAL` return `isDynamic = true`, `geoTapMask4 = 0`, `lightTapMask4 = 0` (zero entity Mixin hooks, zero extra bindings in `BLIT_VOXEL`, 100% compatibility with third-party entity rendering mods).
  - Expose `voxelcGetTemporal()`, `voxelcReadPrevVisBuffer(uint2)`, `voxelcReprojectPixel(uint2, float, uint)`, and `g_PrevCustomColortex[8]` in `api/voxelc_api.slang`.

### FR-3: Default `SHADED` `4B/px` Smooth Light History (`uLightHistory`)
- Allocate viewport Ping-Pong image `light_history` / `prev_light_history` (`VK_FORMAT_R16G16_UNORM`, `4 Bytes/px`, storing normalized `(smoothBlockLight, smoothSkyLight)` in `[0, 1]`; automatically pruned by `RenderGraph` when `blit_voxel` and `blit_general` are replaced by a pack).
- In `passes/blit_voxel.slang`:
  - For near/mid-field pixels (`voxelFootprint < 0.55`) where `lightTapMask4 != 0`, reconstruct `smoothLightCoord` via mask-weighted `2x2` bilateral filtering from `uPrevLightHistory`, skipping all 9 `uLightGridWords` SSBO loads and B-Spline evaluations; for misses or far-field 1-tap pixels (`voxelFootprint >= 0.55`), evaluate directly and write current `smoothLightCoord` to `uLightHistory`.
  - Always evaluate crisp `albedo`, register-resident 4-corner `smoothAo`, and `uLightmap` live on the current frame.
- In `passes/blit_general.slang`:
  - Apply the same `uPrevLightHistory` bilateral reuse for static Stream 1 quads with `useGeneralSmoothLightGrid(gq) == true`, writing fresh `smoothLightCoord` on misses and `0` sentinel/no-read on Stream 2 / vertex-baked quads.

### FR-4: Prev-Camera Phase-1 Hi-Z Culling & Motion-Aware Phase-2 Skip Policy
- **Coordinate-Correct Phase-1 Hi-Z (`passes/quad_setup.slang` & `passes/quad_setup_general.slang`)**:
  - When `hiZMode == 1u` and `TEMPORAL_HISTORY_VALID` is set, transform static section AABBs and static quad clip corners into previous-frame clip space (`prevCamRelViewProj` + `currToPrevCamDelta.xyz`) before querying `uHiZSampler`.
  - Any section or quad whose projected footprint in Frame `N - 1` clips behind `prevNear` or extends outside `[0, 1]^2` UV of the previous viewport immediately returns **not occluded** so newly rotated-in frustum-edge geometry renders in Phase 1 rather than churning Phase 2.
  - When `TEMPORAL_HISTORY_VALID == 0`, bypass Phase-1 `uHiZSampler` culling (`hiZMode = 0` behavior).
- **Upgraded `Phase2SkipPolicy` (`voxelc-core`)**:
  - Skip all 9 Phase-2 passes with **100% Zero-Hole guarantee** whenever `TEMPORAL_HISTORY_VALID` is set, `eyeTranslationMeters <= 1e-4f` (pure camera rotation or FOV/spyglass zoom), `hadPendingUploads == false`, and `prevFrameDynamicQuadCount == 0`.
  - Add configurable `aggressiveSinglePhaseHiZ` (`default = false` in `TerrainConfig` & Web Inspector `/api/config`): when enabled by the user on low-end GPUs, also skip Phase 2 during smooth translation (`eyeTranslationMeters <= 2.0f` and `!hadPendingUploads`).

### FR-5: `TILE_CLASSIFY` Disocclusion Queue & `F8 TEMPORAL_REUSE` Observability
- **`TILE_CLASSIFY` Stage-2 Extension (`passes/tile_classify.slang`)**:
  - Populate `TileMeta.word0` bit `6` (`HAS_DISOCCLUSION`, set when any pixel in the `8x8` block has `geoTapMask4 == 0` or `isDynamic`) and bit `7` (`TEMPORAL_VALID`, set when all non-sky pixels in the `8x8` block hit valid `lightTapMask4 != 0`).
  - Emit compacted `uint32` `(tx8 | (ty8 << 16))` `disoccludedTiles` buffer and dedicated `uIndirectArgs` slot for Stage-4 frame extrapolation.
- **Debug View & Telemetry (`voxelc-api`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`)**:
  - Insert `DebugViewMode.TEMPORAL_REUSE(4, "Temporal Reuse", BlitBranch.DEBUG_BLIT, false, false, false)` in `DebugViewMode` and `passes/debug_blit.slang` (color-coding: green = exact `PrimId` hit, cyan = coplanar section hit, red = disocclusion / `age == 0` modified section, yellow = Stream 2 dynamic, dark = sky).
  - Under `kEnableDiagCounters != 0`, record `temporalHitPixels`, `temporalMissPixels`, and `disoccludedTileCount`, surfacing hit-rate % and disoccluded-tile % in `FrameTelemetryRecord`, F7 Detailed HUD, and Web Inspector (`/api/metrics`).

## 3. Non-Functional Requirements & Guardrails
- Strict 6-module isolation (`AGENTS.md`), zero per-frame heap allocations (`ThreadMXBean` `0 B`), cohesive single-purpose Slang/Java modules (`>= 800` lines tracked via `large-files.md` soft review radar without hard line caps), and 6-module `npx jscpd < 3%`.
- `ShaderStaticMetricsReportTest`: `0/0` register spills across all compute passes, `BLIT_VOXEL` and `QUAD_SETUP` within `ptxas <= 76` and live `/api/shader-isa <= 64` VGPR target (Stream 2 logic strictly excluded from `BLIT_VOXEL`).
- Honest telemetry (`null` / `n/a` when `kEnableDiagCounters == 0` or `TEMPORAL_HISTORY_VALID == 0`).

## 4. Acceptance Criteria
1. `TemporalUniforms` (`176B`, `Set 0 binding 18`) and `SectionMeta.+28` (`packedModifyStamps`, `64B` preserved) pass Java codec tests, Far-Lands (`X = 30,000,000`) precision tests, `ShaderDescriptorBindingParityTest`, and `ShaderStructLayoutParityTest`.
2. `RenderGraph` automatically upgrades `custom_colortexN` and `light_history` to `(Curr, Prev)` Ping-Pong pairs iff `"prev_<name>"` is live, emits valid `VulkanSync2` layout transitions (`0` VVL errors), compiles external Shader Pack test hooks importing `voxelcReprojectPixel` from `api/voxelc_api.slang`, and passes static/source contract checks confirming zero hardcoded `0x3FFFu` / `>> 16u` `PrimId` bitmasks outside `common/v2_types.slang`.
3. `BLIT_VOXEL` and `BLIT_GENERAL` reuse `uPrevLightHistory` with zero ghosting on block break/place or light-only updates (`age == 0` refreshes in 1 frame), zero pixel-art blur during mouse rotation, and visual equivalence in `F10` Vanilla Diff View (`worldSeedSalt == 0`).
4. Pure camera rotation / spyglass zoom skips all 9 Phase-2 passes with zero missing-geometry holes; `TILE_CLASSIFY` emits accurate `HAS_DISOCCLUSION` / `disoccludedTiles`, verified visually in `F8 TEMPORAL_REUSE` and quantitatively in `/api/metrics`.
5. `./gradlew repoAtlas`, `./gradlew build`, `ShaderStaticMetricsReportTest`, 6-module `npx jscpd < 3%`, `./gradlew gpuSmoke`, and live `./gradlew :voxelc-adapter:runClientVvl` + `./gradlew liveGpuCheck` pass cleanly.

## 5. Out of Scope
- Stage-4 extrapolated sub-frame rendering pass consuming `disoccludedTiles` ("向量补帧" execution pass).
- Stage-4 GPU `pcg3d` variant hashing and CPU non-colliding foliage offset randomization consuming `worldSeedSalt`.
- World-space persistent voxel-face hash tables (`SpatialHashCache`) and per-entity rigid/skeletal motion tables for Stream 2.
