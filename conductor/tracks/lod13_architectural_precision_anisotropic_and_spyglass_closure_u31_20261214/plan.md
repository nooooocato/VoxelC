# Implementation Plan: Track U3.1 — Consolidated `world` Foundation & Epoch-4 Volumetric `LOD 1..4` Pyramid

> **Track ID**: `lod13_architectural_precision_anisotropic_and_spyglass_closure_u31_20261214`  
> **Specification**: [spec.md](./spec.md)  
> **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261215-01]`  
> **Workflow**: Follow [conductor/workflow.md](../../workflow.md) — outcome-milestone commits with `git notes`, 4-lane E2A verification, and zero-bonsai subtraction.

---

## Phase 1 (M1): `world` Foundation, Unified Ingest, `128 m` Quadrant Storage, `F3+T` & Control-Plane Anti-Deadlock

- [ ] **Task: Upgrade `core.world` Contracts (`flags64`, `faceMat6`, `modelMask4x4x4`, `BakeDictionary v2`) & Enforce Acyclic Module DAG**
  - Add failing L1/L0 tests covering `64-bit` `BlockStateFlagBit` (`long[] flags64`), 6-cardinal `faceMat6`/`faceTintMask6` isolation, reload-baked wait-free `long[] modelMask4x4x4` + `F3+T` clearing, `BakeDictionary.bin v2` round-trip, `PackedNodeKey` unification, and `IntraModulePackageCycleGuardTest` (`core.world` zero `lod/streaming/arena` imports).
  - Implement `BlockStateDescriptorTable` v2, `BlockStateDescriptorBaker` updates, `BakeDictionaryCodec` v2, and separate `adapter.{world,lod,storage}` + pure-Java `core.lod` (`PyramidPageRecord`, pure quadtree cut-set solver); delete duplicate `NodeKey`, internal `VclodCodec.packV4*` keys, and `~810 LOC` 0-caller dead code (keeping `SectionExtractScratch.brickSolid64` untouched for `P6 FR-4`).
  - Verify via `.\gradlew :voxelc-core:contractTest :voxelc-core:fastTest :voxelc-adapter:fastTest`.
- [ ] **Task: Land `CanonicalColumnSectionCarrier`, `128 m` `(1, rx, rz)` `"VCLD"` Storage, `<= 64 B/sec` Sidecar & `F3+T` / Exit Closure**
  - Add failing L0/L1.5 tests proving: (a) live `CanonicalColumnSectionCarrier` propagates real `octantFullOpaque8`, live `ColumnOpticalState` (`24 m` seabed/kelp), and `centerOnlyAir()` edit tombstones (fixing `:413`, `:714`, `:541/:701`); (b) `(1, rx, rz)` standard `"VCLD"` `LOD 1` records perform quadrant-local RMW on warm partial edits, `1.0×` diagonal-flight writes, `DIRTY_SYNC_EDIT`-first exit flush (`< 150 ms` target), and `F3+T` pre-reload dirty MP flush via pre-reload `s.keyLookup`; (c) `<= 64 B/sec` sidecar (`solidCellMask512 + opt fluidMask512 + 16 B top64 + 4 B CellOpticalWord`, `0 B` on air/`fullOpaque8==0xFF`, `4 B -> 2 B` fallback kill-switch) preserves `Epoch 4` round-trip (`PyramidPageLifecycleFuzzTest` + `HeadlessMcaBakerMain`/`VclodInboxAdopter`).
  - Implement `CanonicalColumnSectionCarrier`, `VclodPyramidDiskStore` `(1, rx, rz)` framing + `Epoch 4` sidecar, `VclodRegionDiskCache.setMaterialPaletteAdapter` pre-reload flush, and `HeadlessMcaBakerMain` parity.
  - Verify via `.\gradlew build` and `.\gradlew replayTrace`.
- [ ] **Task: Unblock `Phase 0.5` & Add `2%` `Phase C` Coarsen Reserve + 2-Step `N+3` `COARSEN_DRAINING` Escape**
  - Add failing L0 tests proving `>= 85%` VRAM never buries `LOD 0` under `LOD 2..4` super-nodes (`Phase 0.5` super-node-only retire fallback) and `98–100%` pool saturation never deadlocks `Phase C` (`2%` net-reducing reserve + out-of-frustum 2-step `N+3` `COARSEN_DRAINING`).
  - Implement `RadialHorizonQuadtreeStreamer.runUrgentLod0OverlapPass` & `VmaRegionArena` `2%` reserve / `COARSEN_DRAINING`.
  - Verify via `.\gradlew build`, `.\gradlew replayTrace`, and Phase 1 clean-context E2A checkpoint (`git note`).

---

## Phase 2 (M2): Zero-VGPR Shader Precision, Water Parity, Volumetric Pyramid, `2:1` Skirts, TLSF-Legal Glass & Bounded `fine1m`

- [ ] **Task: Land Zero-VGPR GPU Precision (`FLAG_FINE_1M_CELLS`, `word1[16]` `macroFluidInset`, 16-Step `topDrop4`) & Beer-Lambert Water Parity**
  - Add failing L1/L0 tests (`ShaderStructLayoutParityTest`, `GeometryLayoutsTest`) locking `FLAG_FINE_1M_CELLS`, `word1[16]` `macroFluidInset` (`0.1121 m`) + 16-step `topDrop4` gated on `sectionLod != 0u` (`0.0000 m` `Y = 62.8879 m` parity across `L0..4` + `0..15 m` `L4` relief), `(isMacro1 | cellShift3)` in `biomeAndLodWord[27:24]`, and unified `L0<->L1` Beer-Lambert attenuation.
  - Update `SectionMetaLayout.java`, `v2_types.slang`, `quad_setup.slang` (`:130` `bmin.y -= select(sectionLod > 0u, 2.0 * cellScale, 0.0)`, hoist `g_LodPacked`, delete `:197` & `:268`), and `blit_voxel.slang` (dedup `loadVoxelQuad`, remove `:384,393` extra water multipliers, tune untinted `FLAG_FLORA_SPLAT` `0.55 -> 0.85`); keep `RASTER_TRANSLUCENT` (`64` VGPR) untouched (`0` lines).
  - Verify via `.\gradlew :voxelc-core:contractTest`, `ShaderStaticMetricsReportTest`, and Lane-1 `.\gradlew gpuSmoke` (`BLIT_VOXEL <= 48` `TierA=1` / `<= 56` `TierA=0`, `QUAD_SETUP <= 48`, `LocalMem == 0 B`, `0/0` spills).
- [ ] **Task: Wire Volumetric `PorterDuffPyramidRollup`, `2:1` Restricted Quadtree, `2.0 * cellScale` Skirts & Bounded `fine1m`**
  - Add failing L0/L1.5 tests proving: (a) volumetric `PorterDuffPyramidRollup` (`6`-cardinal `faceMat[6]`, grounded `GOAL-1` crests, `volFill >= 0.38..0.45` `GOAL-2` caves, exposed-top `preferFluid` `1 m` cave rivers, cross-node `fluidMask` `L2..4` outer aqueduct walls) replaces `foldStream0Octants2x2x2`; (b) `2:1` restricted quadtree buffers `fine1m` (`structureVoxelCount >= 16 && exposedStructureFaceCount >= 24` + `< 12 µs` SWAR thin-shell wall detector, `<= 48c` & `<= 256 MiB` disk cap, `<= 2,048` slots, `VOXEL_QUADS < 65%` zero-I/O `foldSingleFine1mTo2m`, isolated kill-switch) inside `2 m LOD 1`; (c) `2.0 * cellScale` skirts obey `selfFloorSolid && !isOuterSolidOccluded && isLowerSectionFaceCulledOrCollapsed` (`0` floating curtains, `0` coplanar overlap, `0` cracks).
  - Implement volumetric `PorterDuffPyramidRollup`, `2:1` `core.lod` quadtree + `BackgroundSectionPacker.packVclodEntry(..., allowFine1m)`, and non-contradictory `MacroSectionMesher` skirt & water occlusion predicates.
  - Verify via `.\gradlew build` and `.\gradlew replayTrace`.
- [ ] **Task: Implement Pure-Glass `P0` See-Through + TLSF-Legal Tier-A/B `slotP0Count[]` Stripping & `gpuSmoke` / VVL Checkpoint**
  - Add failing L0 tests proving pure-glass `P0` Stream-1 see-through (`solidFillCount == 0`), watertight mixed wall+window `2 m / 4 m` cells (`+1/16 m` `P0`), `(gpuSurvKey DESC, prio2 ASC)` card sort, and TLSF-legal Tier-A (`>= 72%`, `slotP0Count == 0` whole-slab) + Tier-B (`>= 78%` fresh compact copy + `N+3` whole-slab free, or `>= 85%` atomic `commitNodeSwap` Stream-0 `MAT_CLASS_GLASS` fallback) with `0` `SizeClassSlabAllocator:162` errors.
  - Implement `MacroStream1ProxyExtractor`, `MacroSectionMesher`, `ArenaResidentTracker.slotP0Count[]`, and `VmaRegionArena` two-tier strip.
  - Verify via `.\gradlew build`, `npx jscpd < 3%`, `.\gradlew gpuSmoke`, and Phase 2 clean-context E2A checkpoint (`git note`).

---

## Phase 3 (M3): Night Lighting/Beacons, L1/L2 Flora, Spyglass/`FM-3` Closure & Full Lane 1–4 `128c/256c/512c` Sign-Off

- [ ] **Task: Deliver `GOAL-5` Night Lighting (`(selfEmit4, haloBlk4)`, `P1` Fixtures, Stream-2 Beacons) & `GOAL-6` Flora (`y=0` Farmland, `LOD 2 P3`)**
  - Add failing L0/L1.5 tests covering dual `(selfEmit4, haloBlk4)` area-weighted rollup (`emit >= 3` cave glow + village street halos, `-2/octave` lone-torch decay), `P1` `EMISSIVE_FIXTURE` lanterns/torches (`emit >= 4`), sparse `<= 8/page` Stream-2 beacon beams (`L1..4` to `Y=320`), `y=0` `BLOCKS_MOTION && !FLUID` farmland crops, stratified `evenPitch`-first trim, and pack-time `dSurv`-filtered `LOD 2 P3 <= 32..48` (`<= 2.2 MiB`, skipped `>= 64%` pool util).
  - Implement `(selfEmit4, haloBlk4)` rollup, `P1` fixtures, page beacon persistence + Stream-2 emission, `MacroStream1ProxyExtractor` farmland/Morton trim, and `BackgroundSectionPacker`/`OffHeapPageDecodeScratch` `LOD 2 P3` `dSurv` filter.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest` and `.\gradlew replayTrace`.
- [ ] **Task: Close Full-Lens `7.25°` Spyglass, Pan `staleCheck`, `FM-3` Accounting & Subterranean `LiveChunkUnloadRescuer` / `ClipmapLodManager`**
  - Add failing L0 tests covering aspect-aware `7.25°` `targetConeCosForProjM11` (16:9 & 21:9), `omegaDegPerSec` pan gate + `VclodAsyncIoWorker` `BAND_URGENT` `staleCheck` (`0` disk I/O at `120°/s` pan) + `150 ms` debounce / `0 m` release snap-back, Spyglass-priority Stream-1 rehydration (`62–72%` out-of-frustum borrow + `pinnedNodeKeys`), `zoomDriven` `50/50` exemption from `restrictToLiveLod0Only`, exact `tile.residentSlotCount` (`:1107, :1761, :1928`), 3D Euclidean `ClipmapLodManager` + `isCameraUnderSolidRoof`, and `camSecY ± 3` `LiveChunkUnloadRescuer` backpressure.
  - Implement closures across `FocalZoomConeScheduler`, `RadialHorizonQuadtreeStreamer`, `ClipmapLodManager`, and `LiveChunkUnloadRescuer`.
  - Verify via `.\gradlew build`, 8-module `npx jscpd < 3%`, `.\gradlew replayTrace`, `.\gradlew coverageReport`, and `.\gradlew repoAtlas`.
- [ ] **Task: Final 4-Lane E2A (`128c/256c/512c`) & Joint `U3` + `U3.1` Human E2E Sign-Off** (Refer to `conductor/workflow.md` — run clean-context E2A across Lanes 1–4: `gpuSmoke` GP104 ISA + `Stage 2 uPrevLightHistory` headroom check, `runClientVvl` `e2a-run` / `ProbeCommand`, `runClientSyncVal`, and VVL-free `e2a-live` `128c/256c/512c` verifying `>= 55 FPS` 1% Low, `<= 2.0 ms` RT p99, `exitFlushMs < 150 ms`, and `0` holes; clear carried-forward `Track U3` Phase 4 + `U3.1` `GOAL-1..6` visual sign-off with user approval and record final `git note`).
