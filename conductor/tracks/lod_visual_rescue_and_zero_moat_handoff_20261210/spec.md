# Specification: Priority 3.3 — LOD Visual Rescue, Vanilla-RD Cylindrical Boundary, Zero-Moat Atomic Handoff & Zero-ABI Per-Face Macro Lighting

**Track ID:** `lod_visual_rescue_and_zero_moat_handoff_20261210`  
**Track Type:** Bug Fix + Algorithmic Refactor  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261208-03]`, `[DEC-20261209-01]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** Archived `world_streaming_lod_v4_20261203` (`P3`) and `host_perf_and_streaming_stabilization_20261209` (`P3.2`, archived at `1b7d7ce4`).  
**Priority:** **Priority 3.3** — Executes strictly **ahead of** `P3.4` (Singleplayer `.mca` Pre-Baker) and `P3.5` (`frapi_ctm_hybrid_and_stream1_tier_a_20261208`) so every downstream stage inherits a watertight, accurately shaded `CanvasSurface` with zero performance regression against `P3.2`.

## 1. Overview
`P3` and `P3.2` established a stable, high-throughput GPU/host streaming chassis (`VisBuffer64`, `SizeClassSlabAllocator` Arena V3 + `COW N+3`, `ArenaRegionBuckets` `8×8` coarse frustum cull, `37×24×37` local-window BFS, unified `<= 3`-core worker governor, RAM-only LZ4 `.vclod`). However, live gameplay exposed six severe visual and continuity defects localized in ~650 LOC of CPU LOD policy, boundary handoff, and macro shading:
1. `LOD 1` (`2m` macro blocks, no Stream-1 foliage/stairs, no `uLightGridWords`) invades inside Vanilla Render Distance (`5.6–10.7` chunks on ground; `0.0` horizontal `LOD 0` chunks when flying at `Y = 200..400`), destroying mid-range fidelity.
2. `VclodHorizonStreamer` releases/skips `.vclod` proxy columns as soon as Vanilla loads a chunk into memory—before live `LOD 0` commits to GPU—creating an empty loading moat between built Vanilla chunks and the `.vclod` horizon.
3. Non-conservative cross-LOD border culling (`50%` `isHaloOccluded`, `maxSkyLight == 0` cave erasure, unloaded-border side culling) and shoreline fluid/solid flips leave see-through void holes on slopes, caves, cliffs, and coasts.
4. Dual inconsistent `LOD 2` builders (`foldLod1ToLod2IntoScratch` vs direct `buildGridSoaIntoScratch`) and missing `BambooStalkBlock` classification cause non-monotonic `ON -> OFF -> ON` vegetation popping and bald/distorted trees.
5. Buried dirt/stone outvotes surface grass in `4×4×4` cells, and `blit_voxel.slang:347` forces `blendW = 1.0` on `BIOME_TINTED` grass whenever any flora is present, corrupting mid/far colors.
6. Every `LOD >= 1` section discards per-face light into one `byte uniformLight` and writes constant `ao = 3,3,3,3` into `QuadData.word0[30:23]`, flattening canopy shadows, cave mouths, cliffs, and night village glow.

This track keeps 100% of the `P3.2` host/GPU performance chassis intact and replaces strictly these six policy defects with zero GPU struct size growth (`0 B` `QuadData`/`SectionMeta` ABI bloat).

## 2. Functional Requirements

### FR-1: Strictly Cylindrical Vanilla-RD Floor for `LOD 0` & True `1m`-Feature Optical Rings Beyond RD
- Enforce **`LOD >= 1` strictly outside Minecraft's effective Vanilla Render Distance** using **2D cylindrical XZ distance** (`R0_xz >= vanillaRdBlocks`, aligned with Vanilla chunk loading) so every live chunk inside Vanilla RD renders at full `LOD 0` + `uLightGridWords` + Stream-1 Micro-LOD—including during `Y = 200..400` high-altitude elytra flight and `/tp` (zero `0`-chunk horizontal `LOD 0` collapse).
- Outside Vanilla RD (`horizDist > R0_xz`), compute `LOD 1 -> LOD 2 -> LOD 3` transition radii in `LodParameterSolver` / `ClipmapLodManager` from screen-space focal length $f_y = \frac{1}{2}H|P_{11}|$, `quality.errorPx`, and `clipmapLod.scale` calibrated against real `1m`-feature error (no `0.25×` underestimation), using 3D Euclidean distance with `>= 2`-chunk (`32m`) hysteresis so distant horizons coarsen monotonically (`2m -> 4m -> 8m`) as projected pixel size shrinks.

### FR-2: Atomic GPU-Commit `.vclod -> Live LOD 0` Handoff (Zero Empty Moat)
- Never evict, drop, or skip a `.vclod` horizon column merely because `ClientChunkCache` received the live chunk (`VclodHorizonStreamer.onLiveChunkLoaded` / `pumpOutOfRdHorizon` `:145-150,339`).
- Gate `.vclod` proxy retirement strictly on **confirmed GPU residency of the replacement live `LOD 0` section slots** (atomic 1-frame swap via existing `COW N+3` `DeferredArenaFreeRing`), delivering `0` moat frames on chunk revisit and `/tp` (first-visit unexplored chunks with no `.vclod` data wait cleanly for Vanilla without inconsistent partial holes).
- Remove the broken column-wide `hasSkyLight && (firstEntry.uniformLight() & 0xF0) == 0` skip (`VclodHorizonStreamer:342`) that stranded dark-top/cave-first columns.
- Eliminate silent `.vclod` capture drops when the `0.3 ms/f` unload fallback budget (`VclodHorizonStreamer:272`) saturates during fast flight/TP by preserving existing resident macro slots or handing off bounded capture work cleanly without stranding permanent horizon holes.

### FR-3: Exposed-Surface-Only Color/Material Voting, `blendW` Fix & Single Monotonic `LOD 1..3` Builder
- **Exposed-Surface-Only Voting (`MacroCellAggregator`)**: Only voxels adjacent to air or non-full-opaque neighbors participate in `topMat` / `topArgb` / `sideMat` / `sideArgb` / `volumeAlbedo` voting and color averaging (buried interior dirt/stone beneath surface grass contributes `0` weight so grass plains remain green at `LOD 1..3`).
- **Fix `blit_voxel.slang:347` Texture Overwrite**: Remove the unconditional `matTintType != TINT_NONE -> blendW = 1.0` override so `BIOME_TINTED` grass/foliage retains its textured detail and blends flora proportionally to real coverage `w` and distance/top-down angle instead of wiping textures with flat `volumeAlbedo`.
- **Single Monotonic `LOD 1..3` Rollup**: Physically delete `MacroCellAggregator.foldLod1ToLod2IntoScratch` (eliminating the dual-builder divergence and single-cell `repSolidIdx` hijack); all `LOD 1..3` baking uses one monotonic rule set where any surviving feature at `LOD k` is guaranteed to survive at `LOD k - 1` (`0` `ON -> OFF -> ON` popping).
- **Bamboo & Tree Fidelity**: Classify `BambooStalkBlock` cleanly in `BlockStateDescriptorBaker` (never falling through the `BLOCKS_MOTION` gap), tune monotonic canopy survival (`tau(L)`) so crowns do not bald mid-range, and prevent isolated 1-block trunks/stalks from inflating into oversized `4m`/`8m` solid pillars when canopy/density criteria are unmet.

### FR-4: Watertight Conservative Cross-LOD Borders, Cave Preservation & Shoreline Continuity
- Remove all three hole-cutting heuristics in `MacroSectionMesher`:
  1. Delete the `50%` majority `isHaloOccluded` border cull (`:358`) — cull a macro section boundary face **only if `100%` of the aligned `LOD 0` halo slab consists of `FULL_OPAQUE_CUBE` (or matching fluid/glass for fluid/glass)**.
  2. Delete the `LOD >= 2 && maxSkyLightWithTopHalo() == 0 -> NONE_VISIBLE` cave-erasure shortcut (`:82-89`) so caves, ravines, and overhangs remain solid across `LOD 0/1 <-> LOD 2/3`.
  3. Delete `isCoveredAboveForUnloadedBorder` (`:292-295`) so cliffs bordering unloaded chunks never lose their exterior side walls.
- **Cross-LOD Seam Skirts & Shoreline Continuity**: Emit conservative `1`-cell downward seam skirts on exposed outer macro cliff/shore rims where neighbor LOD height quantization differs, and enforce consistent `topDrop4` + fluid/solid resolution across `LOD 0 <-> LOD 1 <-> LOD 2 <-> LOD 3` shorelines with zero underwater cracks.

### FR-5: Zero-ABI Per-Face Macro Lighting (`QuadData` Bit Reuse) & Automatic Stale `.vclod` Invalidation
- Keep `QuadData` strictly `8 B` (`0` struct growth, `0` new SSBOs, `0` extra `LDG` loads, `0` VGPR regression on `GP104`):
  - **`LOD == 0` unchanged**: `word0[30:23]` remains 4-corner smooth AO + `uLightGridWords` smooth lighting.
  - **`LOD >= 1` (`sectionLod > 0u`)**: Repurpose `word0[30:23]` (previously storing redundant `ao, ao, ao, ao`) to carry per-face **`(sky4 << 4) | blk4`** sampled by `MacroSectionMesher.accumulateLight`, and pack 2-bit **`porosityAo2`** into the two unused bits **`word1[23:22]`** (next to `topDrop4` at `word1[21:18]`).
  - Include per-face light in `MacroSectionMesher`'s `packS0Key` greedy key so uniformly lit oceans/plains still merge maximally while canopy shadows, cliff overhangs, cave entrances, and night village lights retain per-face shading.
  - Decode per-face `(sky4, blk4)` + `porosityAo2` in `blit_voxel.slang` and `debug_blit.slang` when `sectionLod > 0u`, eliminating flat section-wide plastic lighting.
- **Automatic Stale Disk Cache Invalidation**: Bump `VclodCodec.FORMAT_VERSION` to `4` so pre-`P3.3` `.vclod` v3 files holding legacy `ao` bits in `word0[30:23]` are transparently rejected and regenerated without manual user cache deletion.

### FR-6: Player-Scenario Visual & Continuity Oracles (Dev-Only, Zero Release Bloat)
- Add deterministic L0 unit tests (`fastTest`) and live Lane-2 visual/continuity checks in `voxelc-debug-core` + `tools/ProbeCommand.java` (keeping `ClientCaptureService` frozen `< 800L` and `0 B` in release JAR):
  - **Vanilla-RD Boundary Invariant**: `0` `LOD >= 1` sections inside Vanilla RD across `1080p/90°` & `1440p/70°` × `RD = 12, 16, 32` × `Y = ground, 200, 400`.
  - **Zero-Moat Revisit/TP Oracle**: `0` empty horizon/border frames during Vanilla <-> `.vclod` handoff on revisited/cached chunks and `/tp`.
  - **Monotonicity Invariant**: For bamboo, trees, canopies, and terrain blocks, any cell surviving at `LOD k` MUST survive at `LOD k - 1` (`0` `ON -> OFF -> ON` flips).
  - **Watertight Seam & Color Parity Oracles**: `0` sky-leaking void pixels across `LOD 0↔1↔2` slopes/caves/shorelines; grass/forest/beach cross-seam `ΔE` within tight threshold; non-flat per-face canopy/cave/torch light variance verified at `LOD 1..3`.

## 3. Non-Functional Requirements
- **Zero GPU ABI & Silicon Regressions**: `QuadData` remains `8 B`, `SectionMeta` remains `64 B`; `ShaderStructLayoutParityTest` & `ShaderStaticMetricsReportTest` pass with `0/0` register spills, `Local Memory == 0 B` under `kEnableTierATextures = 1`, and hot pass VGPR `<= 64` on GP104.
- **Performance Preservation vs. `P3.2`**: Lane-4 VVL-free `e2a-live` (`--mode warm`) meets all `P3.2` host RT p99, GC allocation, `<= 3`-core thread cap, `.vclod` write-amp, exit latency, and `1% low` gates with zero regression; VRAM stays `<= 1.8 GiB` on 8 GB GTX 1070 (`RD = 12..32` `LOD 0` slots `<= 10.3%` of `262,144`).
- **Codebase Hygiene**: `0` intra-module package cycles, `jscpd < 3%` across all 8 modules, `pmdBlocking` green, net-lean diff (deleting `foldLod1ToLod2IntoScratch` trims `MacroCellAggregator` back well below `800L`), and zero `net.minecraft.*` / disk I/O leakage into `voxelc-core`.

## 4. Acceptance Criteria
1. **L0 / L1 / L2 Build & Hygiene**: `./gradlew build`, 8-module `npx jscpd < 3%`, and `./gradlew repoAtlas` pass; Tier-1 coverage radar reviewed on changed LOD/meshing classes (`> 80%` target on changed branches).
2. **Lane-1 Headless GPU (`./gradlew gpuSmoke`)**: `VVL: ACTIVE (errors=0, syncVal=true)`, `0` VMA leaks, `0/0` shader spills, `Local Memory == 0 B`.
3. **Lane-2 Live VVL Visual & Continuity (`runClientVvl` + `e2a-run` + `T0/B1–B3` + `P3.3` Player Oracles)**:
   - `0` `LOD >= 1` inside Vanilla RD (`1080p/90°` & `1440p/70°`, `RD = 12/16/32`, ground + `Y = 200` + `Y = 400`).
   - `0` moat frames on revisit/TP; `0` `abaFlicker` / `0` `rotationalHole` / `0` VVL errors.
   - `0` `ON -> OFF -> ON` bamboo/tree monotonicity failures; `0` see-through holes on slopes, caves, cliffs, and coastlines; grass/forest/shoreline seam `ΔE` green; verified per-face canopy/cliff/cave/village light contrast at `LOD 1..3`.
4. **Lane-3 SyncVal (`runClientSyncVal`)**: `0` `VoxelC::*` `SYNC-*` hazards.
5. **Lane-4 VVL-Free Performance (`e2a-live --mode warm` + `verify-verdict`)**: Meets `P3.2` host RT / `1% low` / GC / `.vclod` write-amp / exit-time baselines without regression.

## 5. Out of Scope (Strictly Deferred)
- **Singleplayer local `.mca` offline pre-baking** -> Deferred cleanly to standalone **`P3.4`** (`voxelc-adapter` only, after `P3.3` locks final visual/cache format).
- **Continuity FRAPI/CTM & Stream-1 Tier-A Micro-LOD (`Option A + A2`)** -> Remains in **`P3.5`**.
- **`4×4×4` `64m³` Far Macro-Sections (`FLAG_MACRO_64M` for `RD = 256`)** -> Data-gated standalone **`P3.6`** after `P3.5` (previous `S1` retired as absorbed by `P3.2` `ArenaRegionBuckets`).
- **`uClipmapVolume3D` reactivation, Temporal Reprojection (`uLightHistory`), `CanvasSurface` / LabPBR, & Hybrid 1-Bit `4×4×4` Brickmap Secondary Rays** -> Deferred to **`Stage 2` / `Stage 3` / `P6`**.
- **Camera-facing billboard tree impostors, primary 64-tree raytracing, and `8³` sub-subchunk splitting** -> Explicitly rejected by S6 Council.
