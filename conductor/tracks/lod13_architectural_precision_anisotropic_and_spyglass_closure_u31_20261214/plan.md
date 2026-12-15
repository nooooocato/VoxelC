# Implementation Plan: Track U3.1 — Consolidated `world` Foundation & Epoch-4 Volumetric `LOD 1..4` Pyramid

> **Track ID**: `lod13_architectural_precision_anisotropic_and_spyglass_closure_u31_20261214`  
> **Specification**: [spec.md](./spec.md)  
> **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261215-01]`  
> **Workflow**: Follow [conductor/workflow.md](../../workflow.md) — bounded tasks (`1–2` subsystems, `<= 3–4` invariants), pre-feature extraction on `>= 1,000L` stateful controllers, 2-fix circuit-breaker, mid-track audits at Phase 2 & Phase 4, and 4-lane E2A verification.

---

## Phase 1: `core.world` Contracts, Dead-Code Purge & Stateful Controller Pre-Extraction (`FR-1`) [checkpoint: e95ed676]

- [x] **Task: Upgrade `core.world` Descriptors (`flags64`, `faceMat6`, `modelMask4x4x4`) & `BakeDictionary.bin` v2**
  - Add failing L1/L0 tests covering `64-bit` `BlockStateFlagBit` (`long[] flags64`), 6-cardinal `faceMat6`/`faceTintMask6`, wait-free reload-baked `long[] modelMask4x4x4` + `F3+T` clearing, and `BakeDictionary.bin` v2 round-trip.
  - Implement `BlockStateDescriptorTable` v2, `BlockStateDescriptorBaker` updates, `BakeDictionaryCodec` / `BakeDictionaryExporter` v2, and `McaPureJdkDecoder` v2 consumer.
  - Verify via `.\gradlew :voxelc-core:contractTest :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [x] **Task: Unify `PackedNodeKey`, Purge `~810 LOC` Dead Code & Extract Pure `core.lod` Solvers (Acyclic DAG)**
  - Add failing L1/L0 tests locking `IntraModulePackageCycleGuardTest` (`core.world` imports zero `lod/streaming/arena`), `PackedNodeKey` unification, and extracted pure-Java `PyramidPageRecord` + quadtree cut-set solver parity.
  - Separate `adapter.{world,lod,storage}`, move pure-Java `PyramidPageRecord` & quadtree cut-set solver into `core.lod` (slimming `RadialHorizonQuadtreeStreamer` before feature edits), and delete duplicate `NodeKey`, internal `VclodCodec.packV4*` keys, and genuinely `0`-caller stubs (`~810 LOC`, preserving `SectionExtractScratch.brickSolid64` for `P6 FR-4`; keep active `VclodV5Codec.foldStream0Octants2x2x2` at `:532,:991` live until Phase 4 replaces it atomically).
  - Verify via `.\gradlew :voxelc-core:contractTest :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [x] **Task: Wire Unified `CanonicalColumnSectionCarrier` Across Live SP/MP, Unload Rescue & `.mca` Baker**
  - Add failing L0 tests proving live `CanonicalColumnSectionCarrier` propagates real `octantFullOpaque8` (fixing `VclodPyramidPageFlusher:413`), runs live `ColumnOpticalState` (`24 m` seabed/kelp, fixing `CowSectionStreamDriver:714`), emits `TOMBSTONE` on `centerOnlyAir()` edits (fixing `:541,:701`), and exposes lightweight `16 m` `HorizonColumnSample` hooks for deferred `U3.5`.
  - Implement `CanonicalColumnSectionCarrier` and wire it uniformly into `CowSectionStreamDriver`, `LiveChunkUnloadRescuer`, and `HeadlessMcaBakerMain`.
  - Verify via `.\gradlew build` and Phase 1 clean-context E2A checkpoint (`git note`).

---

## Phase 2: `128 m` Quadrant Storage, Epoch-4 Sidecar, `F3+T` Flush & Anti-Deadlock (`FR-2`, `FR-3.4`) [checkpoint: a70b3a06]

- [x] **Task: Key `LOD 1` per `128 m` `(1, rx, rz)` `"VCLD"` Quadrant + Exit Priority & `F3+T` Pre-Reload Dirty MP Flush**
  - Add failing L0/L2 tests (`PyramidPageLifecycleFuzzTest` + storage tests) proving quadrant-local `(1, rx, rz)` RMW on warm partial edits, `1.0×` write amp on diagonal flight, `DIRTY_SYNC_EDIT`-first exit flush (`< 150 ms` target / `< 240 ms` cap), and `VclodRegionDiskCache.setMaterialPaletteAdapter` pre-reload dirty MP flush using pre-reload `s.keyLookup`.
  - Refactor `VclodPyramidDiskStore` (extracting quadrant-framing helper to keep stateful store lean), `VclodRegionDiskCache`, `HeadlessMcaBakerMain`, and `VclodInboxAdopter` to `(1, rx, rz)` framing while preserving `"V5RC"`/`"VCLD"` lock-free FFM reads.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest :voxelc-adapter:integrationTest`.
- [x] **Task: Add Lean `<= 64 B/sec` Volumetric Sidecar & Bump `VclodV5Codec` `geometryEpoch 3 -> 4`**
  - Add failing L0/L1.5 tests proving `geometryEpoch 3 -> 4` clean auto-rebake, `<= 64 B/sec` amortized `LOD 1` sidecar (`solidCellMask512 + opt fluidMask512 + 16 B top64 + 4 B CellOpticalWord`, `0 B` on air/`fullOpaque8 == 0xFF`, `0 B` on `LOD 2..4`), and `4 B -> 2 B` fallback kill-switch when sidecar exceeds `+25%` bytes or `2.5 ms/page`.
  - Implement Epoch-4 sidecar encode/decode in `VclodV5Codec` and wire it through `VclodPyramidDiskStore` & `HeadlessMcaBakerMain`.
  - Verify via `.\gradlew build` and `.\gradlew replayTrace`.
- [x] **Task: Unblock `Phase 0.5` & Add `VmaRegionArena` `2%` `Phase C` Coarsen Reserve + 2-Step `N+3` `COARSEN_DRAINING`**
  - Add failing L0 tests proving `>= 85%` VRAM never buries `LOD 0` under `LOD 2..4` super-nodes (`Phase 0.5` super-node-only retire fallback) and `98–100%` pool saturation never deadlocks `Phase C` (`2%` net-reducing reserve + out-of-frustum 2-step `N+3` `COARSEN_DRAINING`).
  - Extract a pure coarsen/anti-deadlock policy helper before updating `VmaRegionArena` (`2%` reserve / `COARSEN_DRAINING`) and `RadialHorizonQuadtreeStreamer.runUrgentLod0OverlapPass`.
  - Verify via `.\gradlew build`, `.\gradlew replayTrace`, `.\gradlew repoAtlas`, **Mid-Track Audit** (review Phase 1–2 diff/atlas/large-files before Phase 3), and Phase 2 clean-context E2A checkpoint (`git note`).

---

## Phase 3: Zero-VGPR Shader Precision & `L0 <-> L1..4` Water Parity (`FR-4.1`, `FR-4.2`) [checkpoint: bd0fd6b3]

- [x] **Task: Land `FLAG_FINE_1M_CELLS`, `word1[16]` `macroFluidInset` & 16-Step `topDrop4` (`sectionLod != 0u`)**
  - Add failing L1/L0 tests (`ShaderStructLayoutParityTest`, `GeometryLayoutsTest`) locking `FLAG_FINE_1M_CELLS`, `word1[16]` `macroFluidInset` (`0.1121 m`) + 16-step `topDrop4` gated strictly on `sectionLod != 0u` (`0.0000 m` `Y = 62.8879 m` parity across `L0..4` + `0..15 m` `L4` relief), and `(isMacro1 | cellShift3)` in `biomeAndLodWord[27:24]`.
  - Update `SectionMetaLayout.java`, `v2_types.slang` (`evalQuadTopDropMeters` + `word1[16]` `macroFluidInset`; keep `evalQuadFloorSkirtMeters` at `1.0 * lodScale` until Phase 4 lands the anti-curtain predicate atomically), `quad_setup.slang` (conservatively expand `:130` `bmin.y -= select(sectionLod > 0u, 2.0 * cellScale, 0.0)`, hoist `g_LodPacked`, delete `:197` & `:268`), and `blit_voxel.slang` (dedup `loadVoxelQuad`); keep `RASTER_TRANSLUCENT` (`64` VGPR) untouched (`0` lines).
  - Verify via `.\gradlew :voxelc-core:contractTest` and `ShaderStaticMetricsReportTest`.
- [x] **Task: Unify `L0 <-> L1` Beer-Lambert Water & Cross-Node `fluidMask` Outer Aqueduct Walls**
  - Add failing L0/L1 tests verifying `BLIT_VOXEL` matches `RASTER_TRANSLUCENT` Beer-Lambert attenuation (`0` dark moat at `R_live`), untinted farmland `FLAG_FLORA_SPLAT` (`0.55 -> 0.85`), and cross-node `fluidMask` preserves `L2..4` outer aqueduct/waterfall walls while culling internal ocean faces.
  - Remove `:384,:393` extra multipliers and tune `FLAG_FLORA_SPLAT` in `blit_voxel.slang`, and replace `MacroSectionMesher:239` unconditional fluid cull with cross-node `fluidMask` lookup.
  - Verify via `.\gradlew build`, Lane-1 `.\gradlew gpuSmoke` (`BLIT_VOXEL <= 48` `TierA=1` / `<= 56` `TierA=0`, `QUAD_SETUP <= 48`, `RASTER_TRANSLUCENT <= 64`, `LocalMem == 0 B`, `0/0` spills), and Phase 3 clean-context E2A checkpoint (`git note`).

---

## Phase 4: 6-Cardinal `LOD 1`, Volumetric Rollup, `2:1` Skirts, Bounded `fine1m` & TLSF-Legal `P0` Glass (`FR-3.1..3.3`, `FR-4.3`) [checkpoint: ca890ceb]

- [x] **Task: Upgrade `LOD 1` `MacroCellGridSoa` / `MacroCellAggregator` / `MacroSectionMesher` to 6-Cardinal `faceMat6`**
  - Add failing L0 tests verifying 6-cardinal directional material isolation (`±X, ±Y, ±Z` outermost-slice winners via `BlockStateDescriptorTable.faceMat6` / `faceTintMask6`) on thin directional roofs/walls/facades across `LOD 1`.
  - Migrate `MacroCellGridSoa`, `MacroCellAggregator`, and `MacroSectionMesher` from 2-channel `(topMat, sideMat)` to 6-cardinal `faceMat6` and delete legacy `(topMat, sideMat)` fields.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [x] **Task: Wire Volumetric `PorterDuffPyramidRollup` (`GOAL-1`/`GOAL-2`) & Retire `foldStream0Octants2x2x2`**
  - Add failing L0 tests proving volumetric `PorterDuffPyramidRollup` (driven by Epoch-4 sidecar + 6-cardinal `faceMat[6]`) delivers grounded `GOAL-1` crests/spires without floating border specks, `volFill >= 0.38..0.45` `GOAL-2` caves, exposed-top `preferFluid` `1 m` cave rivers, and portal-dead-end-only cave throttling.
  - Wire `PorterDuffPyramidRollup` across live flushes and `.mca` baking, replacing active callers `VclodV5Codec.java:532,:991` and deleting `foldStream0Octants2x2x2` atomically in the same commit.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [x] **Task: Implement `2:1` Restricted Quadtree & Non-Contradictory `2.0 * cellScale` Watertight Skirts**
  - Add failing L0/L1 tests proving `2:1` (`ΔLOD <= 1`) tile balance across `fine1m -> 2m -> 4m -> 8m -> 16m`, `2.0 * cellScale` skirts obeying `selfFloorSolid && !isOuterSolidOccluded && isLowerSectionFaceCulledOrCollapsed` (`0` floating curtains, `0` coplanar overlap, `0` cracks), `v > 0` 2-cell step fill, and CPU frustum AABB `bmin.y` parity.
  - Implement `2:1` balance in the extracted `core.lod` quadtree solver, land `v2_types.slang:187` `evalQuadFloorSkirtMeters` `2.0 * lodScale` atomically with non-contradictory skirt emission in `MacroSectionMesher`.
  - Verify via `.\gradlew :voxelc-core:contractTest :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [x] **Task: Implement Bounded Adaptive `fine1m` (`< 12 µs` SWAR Thin-Shell Detector, Write-Time Disk Gate & `< 65%` Zero-I/O Fold)**
  - Add failing L0/L1.5 tests covering `structureVoxelCount >= 16 && exposedStructureFaceCount >= 24` + `< 12 µs` SWAR thin-shell wall detector (excluding leaves/fluid/bare lava/buried rock), stateless write-time disk gate (`R_bake_1m <= 48c`, and once cumulative `fine1m` disk bytes `>= 256 MiB` newly archived sections encode directly as `2 m` with `0` LRU tables and zero-decode `MemorySegment.copy` compaction preserved), `fine1m` buffered strictly inside `2 m LOD 1` (`<= 2,048` slots, `VOXEL_QUADS < 65%` zero-I/O `foldSingleFine1mTo2m`), and isolated kill-switch.
  - Implement thin-shell detection, stateless `256 MiB` write-time gate in `HeadlessMcaBakerMain` / `VclodPyramidDiskStore` (preserving pure `MemorySegment.copy` compaction), and `QuadtreeSectionPayloadBuilder` -> `BackgroundSectionPacker.packVclodEntry(..., allowFine1m)`.
  - Verify via `.\gradlew build` and `.\gradlew replayTrace`.
- [x] **Task: Implement Pure-Glass `P0` See-Through + TLSF-Legal Tier-A/B `slotP0Count[]` Stripping**
  - Add failing L0 tests proving pure-glass `P0` see-through (`solidFillCount == 0`), watertight mixed wall+window `2 m / 4 m` cells (`+1/16 m` `P0`), `(gpuSurvKey DESC, prio2 ASC)` card sort, and TLSF-legal Tier-A (`>= 72%`, `slotP0Count == 0` whole-slab) + Tier-B (`>= 78%` fresh compact copy + `N+3` whole-slab free, or `>= 85%` atomic `commitNodeSwap` Stream-0 `MAT_CLASS_GLASS` fallback) with `0` `SizeClassSlabAllocator:162` errors.
  - Implement `MacroStream1ProxyExtractor`, `MacroSectionMesher`, `ArenaResidentTracker.slotP0Count[]`, and `VmaRegionArena` two-tier strip.
  - Verify via `.\gradlew build`, `npx jscpd < 3%`, `.\gradlew replayTrace`, `.\gradlew gpuSmoke`, `.\gradlew repoAtlas`, **Mid-Track Audit** (review Phase 3–4 diff/atlas/large-files before Phase 5), and Phase 4 clean-context E2A checkpoint (`git note`).

---

## Phase 5: `GOAL-5` Night Lighting/Beacons, `GOAL-6` Flora & `7.25°` Spyglass/`FM-3`/Subterranean Closure (`FR-5`) [checkpoint: 938c68b1]

- [x] **Task: Deliver `GOAL-5` Dual `(selfEmit4, haloBlk4)` Night Lighting, `P1` Fixtures & Sparse Stream-2 Beacons**
  - Add failing L0 tests covering dual `(selfEmit4, haloBlk4)` area-weighted rollup (`emit >= 3` cave glow + village street halos, `-2/octave` lone-torch decay), `P1` `EMISSIVE_FIXTURE` lanterns/torches (`emit >= 4`, exempt from `< 6`-card dust cull), and sparse `<= 8/page` dynamic Stream-2 beacon beams (`L1..4` to `Y=320`, retiring `MacroCard16` beacons).
  - Implement `(selfEmit4, haloBlk4)` rollup, `P1` fixtures, page beacon persistence, and Stream-2 beam emission.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [x] **Task: Deliver `GOAL-6` Farmland `y=0` Fix, Stratified Morton `P3` Trim & `dSurv`-Filtered `LOD 2 P3 <= 32..48`**
  - Add failing L0/L1.5 tests covering `y=0` `(FULL_OPAQUE_CUBE || BLOCKS_MOTION) && !FLUID` farmland crop support, stratified `evenPitch`-first Morton trim (`0` half-chunk baldness), and pack-time `dSurv <= 650 m`-filtered `LOD 2 P3 <= 32..48` (`<= 2.2 MiB`, skipped when `STATIC_GENERAL_QUAD >= 64%`).
  - Implement farmland/Morton fixes in `MacroStream1ProxyExtractor` and `dSurv` filter in `BackgroundSectionPacker`/`OffHeapPageDecodeScratch`.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest` and `.\gradlew replayTrace`.
- [x] **Task: Close Full-Lens `7.25°` Spyglass, Pan Velocity `staleCheck` & `FM-3` `residentSlotCount` Accounting**
  - Add failing L0 tests covering aspect-aware `7.25°` `targetConeCosForProjM11` (16:9 & 21:9), `omegaDegPerSec` pan gate + `VclodAsyncIoWorker` `BAND_URGENT` `staleCheck` (`0` disk I/O at `120°/s` pan) + `150 ms` debounce / `0 m` release snap-back, Spyglass-priority Stream-1 rehydration (`62–72%` out-of-frustum borrow + `pinnedNodeKeys`), `zoomDriven` `50/50` exemption from `restrictToLiveLod0Only`, and exact `tile.residentSlotCount` (`:1107, :1761, :1928`).
  - Implement closures across `FocalZoomConeScheduler`, `VclodAsyncIoWorker`, and `RadialHorizonQuadtreeStreamer`.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [x] **Task: Upgrade Subterranean 3D Euclidean `ClipmapLodManager` & `LiveChunkUnloadRescuer` `camSecY ± 3` Priority**
  - Add failing L0 tests covering 3D Euclidean `ClipmapLodManager` + `isCameraUnderSolidRoof` subterranean mode and `camSecY ± 3` + top-2 surface `LiveChunkUnloadRescuer` backpressure (`<= 1.50 ms/f`).
  - Implement updates in `ClipmapLodManager` and `LiveChunkUnloadRescuer`.
  - Verify via `.\gradlew build`, 8-module `npx jscpd < 3%`, `.\gradlew replayTrace`, `.\gradlew coverageReport`, `.\gradlew repoAtlas`, and Phase 5 clean-context E2A checkpoint (`git note`).

---

## Phase 6: Final 4-Lane E2A (`128c/256c/512c`) & Joint `U3` + `U3.1` Human E2E Sign-Off

- [ ] **Task: Full 4-Lane Real-GPU E2A (`128c/256c/512c`) & Joint `U3` + `U3.1` Human E2E Sign-Off**
  - Run clean-context E2A across all 4 lanes per [conductor/workflow.md](../../workflow.md): Lane-1 `.\gradlew gpuSmoke` (GP104 ISA + `Stage 2 uPrevLightHistory` headroom), Lane-2 `runClientVvl` `e2a-run` / `ProbeCommand`, Lane-3 `runClientSyncVal`, and Lane-4 VVL-free `e2a-live` `128c/256c/512c` (`>= 55 FPS` 1% Low, `<= 2.0 ms` RT p99, `exitFlushMs < 150 ms`, `0` holes, `0` `LOD 0` evictions).
  - Present the joint `Track U3` Phase 4 + `Track U3.1` `GOAL-1..6` (SP + MP) Human E2E Verification Checklist, await explicit user sign-off, attach the final verification `git note`, and run final `conductor-review` before archival.
