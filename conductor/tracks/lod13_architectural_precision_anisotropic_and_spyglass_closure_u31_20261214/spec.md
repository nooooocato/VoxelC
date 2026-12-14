# Specification: Track U3.1 — Bounded Adaptive `1m` Architectural `LOD 1`, 6-Cardinal Anisotropy, `+Y` `topDrop4` Shift-Pyramid & Spyglass/`FM-3` Closure

**Track ID:** `lod13_architectural_precision_anisotropic_and_spyglass_closure_u31_20261214`  
**Track Type:** Feature & Architecture Refinement  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261214-01]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** `Track U3` (`voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210`) Phases 1–3 + post-U3 streaming/I/O baseline (`HEAD 256733de`: single-writer quadtree, `PyramidPageRecord` parallel encode, 3-pool FFM I/O, typed eviction sync, progressive Stream-1 rehydration).  
**Carried-Forward Unchecked Gate:** `Track U3` Phase 4 live visual & Lane-4 `e2a-live` sign-off (`e2a_live_verdict.json` currently stale at `79f6e75eb`, `128c`) MUST be cleared green before or jointly at `U3.1` final E2E sign-off.  
**Priority:** **Track U3.1** — Executes strictly after `Track U3` and ahead of `Track U3.5` (`Stream 3` `512–2048c`).

---

## 1. Overview

In `Track U3` (`HEAD 256733de`), every `LOD 1` record in `.vclod` v5 and `RESIDENT_LOD1` already allocates a `16³` (`nodeShift = 0`) section with 4-bit (`0..15`) `QuadData` coordinates, yet downsamples buildings to `8³` (`2 m` cells) and merges all four horizontal walls + underside into one `sideMat` channel—yielding `113.2 px/cell` Duplo blocks at `208 m` under `10×` Spyglass zoom and roof-to-wall color bleed across `LOD 1..4`. In addition, three `FM-3` streaming/zoom gaps remain open on `256733de`: `countZoomBoostedSubtree` hardcodes `16` slots per `RESIDENT_LOD1` tile (undercounting `48–160` actual slots by `3×–10×`), `restrictToLiveLod0Only` still defers `zoomDriven` Spyglass refinements during outer `LOD 4` skeleton bursts, and `scheduleStrippedStream1Rehydration` lacks Spyglass-cone priority and `P0` glass protection.

Track `U3.1` upgrades `LOD 1..4` architectural silhouette fidelity and full-lens `10×` Spyglass sharpness across **both Singleplayer and Multiplayer** while preserving **frozen GPU binary contracts** (`VisBuffer64`, `8 B QuadData`, `80 B GeneralQuad`, `SectionMeta`, `Set 0[0..19]`, `Stage 3 CanvasSurface` LabPBR), **`+0.0 MiB` Arena V3 growth**, and **`-43` SPIR-V insts / `+0` live GP104 VGPRs on `BLIT_VOXEL`**.

---

## 2. Functional Requirements (`FR-1..FR-4`)

### FR-1: Zero-VGPR-Delta GPU Precision (`FLAG_FINE_1M_CELLS`, `+Y` `topDrop4` Shift-Pyramid & `BLIT_VOXEL` Dedup)
1. **Free `SectionMeta` Flag (`0 B` Struct Growth)**:
   - Allocate unused bit `SectionMeta.lodAndFlags[11] = FLAG_FINE_1M_CELLS` (`SectionMetaLayout.java`, `v2_types.slang`). When set on a `nodeShift == 0` `LOD 1` section, `cellScale = 1.0 m` (`16³` grid) while retaining `LOD >= 1` per-quad 8-bit `(sky4 | blk4)` macro lighting (`0 B` `LIGHT_GRID`).
2. **Unified `+Y` `topDrop4` Shift-Pyramid**:
   - Upgrade `evalQuadTopDropMeters` (`v2_types.slang` + Java parity) to `float(d & 7u) * (cellScale * 0.125)`: **`0.125 m`** on `1m` `LOD 1`, **`0.25 m`** on `2m` `LOD 1`, **`0.50 m`** on `LOD 2`, and **`1.0 m`** on `LOD 3..4`, keeping `word1[21]` `0.1121 m` fluid inset orthogonal and `QuadData` `8 B` layout untouched.
3. **Shader Hoisting & Deduplication (Live GP104 Verified Ceiling)**:
   - Hoist `g_LodPacked` to `gtid == 0` in `quad_setup.slang` (deleting per-quad `OpBitCount` roundtrip at `:197` and dead `:268` `word1` load) and deduplicate `loadVoxelQuad` drop/skirt evaluation in `blit_voxel.slang`.
   - Leave `QUAD_SETUP_GENERAL`, `BLIT_GENERAL`, `RASTER_LARRABEE`, `RASTER_LARRABEE_CUTOUT`, and `RASTER_TRANSLUCENT` untouched (`+0` insts, `+0` branches, `+0` regs).

### FR-2: 6-Cardinal Anisotropic Materials, Reload `modelMask4x4x4` & Watertight Non-Excluding `MacroCard16`
1. **6-Cardinal Anisotropic Surfaces (`LOD 1..4`, `0 B` VRAM Delta)**:
   - Replace CPU-only 2-channel `MacroCellGridSoa.{topMat, sideMat}` with 6-cardinal `faceMat[6] / faceArgb[6] / faceTintMask6` across `MacroCellAggregator`, `PorterDuffPyramidRollup`, `MacroSectionMesher`, and `VclodV5Codec.rollupStream0Quads2x2x2` (preferring outermost-slice directional winners so roofs never bleed onto walls and `±X/±Z` facades stay distinct).
2. **Wait-Free Reload `uint64 modelMask4x4x4`**:
   - Bake a dense `long[stateCount] modelMask4x4x4` (`4×4×4` sub-block occupancy, `~195 KiB` RAM, `0 B` VRAM; cleared and rebaked on `F3+T` alongside `BlockProfileRegistry.IdentityProfileTable`) driving exact 3-axis `(alphaX, alphaY, alphaZ)`, `topDrop4`, and `0.25 m` `MacroCard16` sub-meter architectural accents (stair risers, thin walls/fences/grates, `0.5 m` `emit >= 12` lanterns, `P0` glass). Keep strict-AND `FULL_OPAQUE_CUBE` / `octantFullOpaque8` for hidden-surface removal.
3. **Watertight Stream-0 Backing & CPU `slotP0Count[]` Glass Protection**:
   - **Hard Invariant**: NEVER exclude opaque/structure cells from Stream-0 under strippable `MacroCard16` overlays (place overlays at `+1/16 m` `BIAS_HULL_OUTSET`, yielding `38..19` `revZ24` ULPs at `300..600 m` -> `0` Z-fighting and `0` strip sky-holes; do not rely on dead `depthBias2 = 1`).
   - Track per-slot `P0` prefix counts in CPU-side `ArenaResidentTracker.slotP0Count[maxSectionSlots]` (`short[]`, `~512 KiB` RAM, `0 B` VRAM; never colliding with `SectionMeta.reserved.y` `stream1BoundsHigh`) so `>= 72%` Stream-1 stripping trims `P1..P3` before touching `P0` glass.

### FR-3: Bounded Adaptive `1m` Architectural `LOD 1`, `.vclod` v5 `Epoch 4` Parallel Rollup & Zero-I/O `2m` Fallback
1. **Strict Architectural Bake Predicate**:
   - Bake a `16³` (`nodeShift = 0`) `LOD 1` section as `fine1m` **iff** `structureVoxelCount >= 16 && exposedStructureFaceCount >= 24`, counting strictly `STRUCTURE | GLASS_SHELL | WOODEN_FENCE | STRUCTURAL_LATTICE` (explicitly excluding `FLUID`, bare `emit >= 8` lava/glowstone/torches, caves, leaves, and natural stone/netherrack/basalt/dirt).
2. **Zero-Growth Wire Bit & Mixed-Octant Parallel Rollup (`CURRENT_GEOMETRY_EPOCH 3 -> 4`)**:
   - Store `FLAG_NODE_FINE_1M = 0x02` in free bit 1 of `.vclod` v5 `24 B` node header `+11` (`nodeFlags`) and `lodByte[7]` (`0x80`) in `VclodCodec.RegionEntry`; bump `VclodV5Codec.CURRENT_GEOMETRY_EPOCH` `3 -> 4` for clean auto-rebake.
   - Propagate `fine1m` cleanly through `VclodPyramidPageFlusher.partitionSnapshotByLod` -> `VclodPyramidDiskStore.preEncodeLod1AndRollupParents` (`PyramidPageRecord` parallel encode pipeline) and fix `VclodV5Codec.foldStream0Octants2x2x2` (`childDownsample2x = downsample2x || (targetLod == 1 && child.fine1m())`, `topDrop4` rollup `((1 - (cy & 1)) << 2) | (d >>> 1)`) so mixed `1m` (`16³`) and `2m` (`8³`) sibling octants roll up losslessly (**eliminates `87.5%` coord amputation**).
3. **Bounded Disk & Zero-I/O Mega-City Residency Guard (SP + MP Parity)**:
   - SP `HeadlessMcaBakerMain` pre-bakes `fine1m` strictly within `R_bake_1m <= 48c` (`768 m`), honoring live/dirty RAM precedence (`0` stale `.mca` ghost buildings). SP + MP live writes enforce a `<= 256 MiB` cumulative `fine1m` soft disk cap (folding distant/coldest LRU regions `1m -> 2m` during compaction, never deleting terrain).
   - Inside `QuadtreeSectionPayloadBuilder` -> `BackgroundSectionPacker.packVclodEntry(..., boolean allowFine1m)`, admit native `1m` (`FLAG_FINE_1M_CELLS`) **iff** (`dist <= R_live + 96 m` near-seam OR active dynamic Spyglass cone `dist <= 640 m`) AND `residentFine1mSlots < 2,048` AND `VOXEL_QUADS < 65%` (`124.8 MiB`, resume `<= 58%`). Any `fine1m` section outside those bounds executes zero-alloc in-RAM `foldSingleFine1mTo2m` (`~15–30 µs`, `0` extra disk I/O), upgrading/demoting in-place via atomic `commitNodeSwap` with counters synchronized on `f426359f` typed arena evictions.

### FR-4: Remaining `FM-3` Spyglass & Control-Plane Closure (On `256733de` Baseline) + Dead-Code Deletion
1. **Dynamic Full-Lens Spyglass Cone (`0%` Unrefined Viewport Corners)**:
   - Replace hardcoded `CROSSHAIR_COS_THRESHOLD = 0.9945` (`6.0°`) in `FocalZoomConeScheduler` with aspect-aware `targetConeCosForProjM11(targetAbsProjM11, aspect)` at `1.02×` margin (`7.25°`, `cos = 0.9920` on 16:9 covering full `7.11°` diagonal half-FOV; auto-scales on 21:9).
2. **Pan Angular-Velocity Gate & `VclodAsyncIoWorker` `staleCheck`**:
   - Compute `omegaDegPerSec` in `FocalZoomConeScheduler`: Stage-1 (`9.9°`, `L4/3 -> L2`: `omega <= 35°/s`, `>= 60 ms`), Stage-2 (`7.25°`, `L2 -> L1/1m`: `omega <= 15°/s`, `>= 120 ms`, Stage-1-before-Stage-2 front-to-back). Pass zero-alloc cone/generation `staleCheck` into `VclodAsyncIoWorker`'s existing `BAND_URGENT` queue (`0` disk I/O on `120°/s` pan), with `150 ms` pan-out debounce while scoping and `0 m` snap-back on release.
3. **Close Remaining `256733de` `FM-3` Tails**:
   - Extend `scheduleStrippedStream1Rehydration` with Spyglass-cone priority (borrowing out-of-frustum Tier-0 strip when `GENERAL_QUADS` is `62–72%`) + active-cone `pinnedNodeKeys`.
   - Exempt `zoomDriven` and near `<= r2` candidates from `restrictToLiveLod0Only` (`RadialHorizonQuadtreeStreamer:600,1307`) via a `50/50` Phase-A (`LOD 4` skeleton) / Phase-B swap & staging split.
   - Replace hardcoded `16` at `RadialHorizonQuadtreeStreamer:1107` with exact `tile.residentSlotCount` (`residentNodeKeys.length`), enforcing `activeZoomSlots <= 4,096` and `residentFine1mSlots <= 2,048` across all `commitNodeSwap` and external eviction paths.
4. **Mandatory Subtraction (Zero Bonsai)**:
   - Delete 0-caller `FocalZoomConeScheduler.{planRefinements, commitRefinementSwap}`, 0-caller `ClipmapLodManager.selectSectionLod`, 2-channel `MacroCellGridSoa.{topMat, sideMat}`, `quad_setup.slang:197` per-quad `countbits` & `:268` dead `word1` load, and duplicate `blit_voxel.slang` drop/skirt eval. Keep `SectionExtractScratch.brickSolid64` (`512 B`, `0 B` GPU default) intact for deferred `P6 FR-4`.

---

## 3. Non-Functional Invariants & SSOT Numeric Budgets

- **GP104 `sm_61` Silicon Ceilings (`LocalMem == 0 B`, `Spills == 0/0`)**:
  - `QUAD_SETUP`: `<= 3,000` SPIR-V (`~2,980`), `<= 200` branches (`171`), `<= 76` ptxas (`73`), `<= 48` live GP104 VGPR (`+0`).
  - `BLIT_VOXEL`: `<= 3,500` SPIR-V (`~3,438`, `-43`), `<= 162` branches (`158`, `-1`), `<= 76` ptxas (`68/69`), **`<= 48` live GP104 VGPR (`TierA=1`) / `<= 56` (`TierA=0`) (`+0/+0`)**.
  - `QUAD_SETUP_GENERAL` (`72/72`), `BLIT_GENERAL` (`64/64`), `RASTER_LARRABEE` (`60/76`), `RASTER_LARRABEE_CUTOUT`, `RASTER_TRANSLUCENT` (`94/94`): **`+0` delta**.
- **8 GB Memory & Disk Budgets**:
  - Arena V3 stays **`1,514.0 / <= 1,843.2 MiB`** (`+0.0 MiB`, `STATIC_GENERAL_QUAD = 640 MiB` preserved for RD12/16 jungles).
  - `VOXEL_QUADS` stays `<= 124.8 MiB` (`65%`) even in 80% mega-cities at `R1 = 768 m` (`~109.1 MiB` modeled).
  - Cumulative `fine1m` `.vclod` disk overhead `<= 256 MiB` soft cap (`~2–32 MiB` typical within `R <= 48c`).
- **Host, Module & Code-Quality Guardrails**: `0` blocking syscalls or worker-shared monitors on Render Thread; `0 B` steady-state Java heap per loaded section; strict 8-module boundaries (`0` disk I/O in `voxelc-core`, `0 B` dev-debug leakage in release JAR); `pmdBlocking` `0` violations; `npx jscpd < 3%`.
- **Lane-4 Perf Gate (`GTX 1070 8 GB`, 1440p, RD 12 + Horizon, VVL-free)**: `1% Low >= 55 FPS` (`Avg >= 80 FPS`), `rtVoxelCP99Ms <= 2.0 ms`, `horizonHoleCount == 0`, `lod0PressureEvictionCount == 0`.

---

## 4. Proportionate Acceptance Criteria (`L0`–`L3` Oracles)

1. **L0 / L1 Gates (`.\gradlew build` + 8-module `npx jscpd < 3%`)**:
   - Unit/contract tests verifying `FLAG_FINE_1M_CELLS` layout parity, `topDrop4` integer rollup (`0.125 m -> 0.25 m -> 0.50 m -> 1.0 m`), 6-cardinal `faceMat[6]` isolation (`0` roof-to-wall bleed), `modelMask4x4x4` baking & `F3+T` clearing, mixed `1m`/`2m` `VclodV5Codec.foldStream0Octants2x2x2` (`0` coord amputation), `foldSingleFine1mTo2m` pressure fallback, `slotP0Count[]` glass-last strip ordering, dynamic `7.25°` cone + `omegaDegPerSec` pan gate + exact `tile.residentSlotCount` accounting, extended `PyramidPageLifecycleFuzzTest`, and `ShaderStaticMetricsReportTest`.
2. **L1.5 Trace (`.\gradlew replayTrace`)**: High-density urban + fast-flight scenario confirming `residentFine1mSlots <= 2,048`, `VOXEL_QUADS < 65%` stability, and `0` zoom-slot overrun.
3. **Lane-1 Headless GPU (`.\gradlew gpuSmoke`)**: Live GP104 `VK_KHR_pipeline_executable_properties` confirms `BLIT_VOXEL <= 48 (TierA=1) / <= 56 (TierA=0)` VGPR, `QUAD_SETUP <= 48` VGPR, `LocalMem == 0 B`, `0/0` spills, `0` VVL/SyncVal/VMA leaks.
4. **Lane-2 Live VVL (`runClientVvl` + `e2a-run` + `ProbeCommand`) & Lane-3 SyncVal (`runClientSyncVal`)**: `0` VVL/SyncVal hazards, `0` strip sky-holes under forced `>= 72%` Stream-1 pressure, `0` holes across `1m <-> 2m` `commitNodeSwap` and Spyglass zoom/release.
5. **Lane-4 VVL-Free Perf (`e2a-live`) & Final Human E2E Sign-Off**: Fresh nonce-signed `e2a_live_verdict.json` (`>= 55 FPS` 1% Low, `<= 2.0 ms` RT p99) + user visual sign-off on distant cities/villages (`LOD 1..3` zero roof-to-wall bleed, `10×` full-lens Spyglass `1 m × 0.125 m` architectural sharpness, fast pan smoothness, SP+MP parity, clearing carried-forward `Track U3` Phase 4 visual baseline jointly).

---

## 5. Kill-Switch & Out of Scope (Strictly Deferred)

- **Kill-Switch**: Trigger immediate re-evaluation if `gpuSmoke` measures `BLIT_VOXEL TierA=1 > 48` / `TierA=0 > 56` VGPR or any `LocalMem > 0 B`; if mega-city `R1 = 768 m` breaches `VOXEL_QUADS >= 65%` fallback; if Stream-1 strip opens any opaque building sky-hole; or if `e2a-live` `1% Low` regresses below `55 FPS` (`> 3%` vs pre-U3.1 baseline).
- **Out of Scope (Strictly Forbidden to Pre-Build)**:
  - Primary-view 64-tree `uint64` DDA, `16 B` `BC1` / `AxialQuad16` Stream-0, `2.5D` `silMask16` / `8×8` footprint convolution, bidirectional `+Y/-Y` `isSoffitSide`, independent `.vclod0m` / `.mca LOD 0` fovea, `BLIT_VOXEL` Pass-#30 split, and `2^L` scaled flora.
  - `Stream 3` heightfield (`Track U3.5`), FRAPI/CTM (`Track U4`), and `P6 FR-4` RT brickmap GPU upload (`0 B` until pack-requested in `P6`).
