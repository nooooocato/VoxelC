# Implementation Plan: Track U3.1 — Bounded Adaptive `1m` Architectural `LOD 1`, 6-Cardinal Anisotropy, `+Y` `topDrop4` Shift-Pyramid & Spyglass/`FM-3` Closure

> **Track ID**: `lod13_architectural_precision_anisotropic_and_spyglass_closure_u31_20261214`  
> **Specification**: [spec.md](./spec.md)  
> **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261214-01]`  
> **Workflow**: Follow [conductor/workflow.md](../../workflow.md) — outcome-milestone commits with `git notes`, 4-lane E2A verification, and zero-bonsai subtraction.

---

## Phase 1: GPU Shaders & Binary Contracts (`FLAG_FINE_1M_CELLS`, `+Y` Shift-Pyramid & `BLIT_VOXEL` Dedup)

- [ ] **Task: Wire `SectionMeta.lodAndFlags[11]` (`FLAG_FINE_1M_CELLS`), `+Y` `topDrop4` Shift-Pyramid & Shader Deduplication**
  - Add failing L1 parity/unit tests (`ShaderStructLayoutParityTest`, `GeometryLayoutsTest`) locking `FLAG_FINE_1M_CELLS` packing and `0.125 m..1.0 m` `topDrop4` step math across `1m-LOD1`, `2m-LOD1`, and `LOD 2..4` (with `word1[21]` fluid inset orthogonal).
  - Update `SectionMetaLayout.java`, `v2_types.slang`, `quad_setup.slang` (hoist `g_LodPacked` to `gtid == 0`, delete per-quad `OpBitCount` and dead `:268` `word1` load), and `blit_voxel.slang` (deduplicate `loadVoxelQuad` drop/skirt evaluation); leave all 5 Stream-1/Raster/Translucent shaders untouched (`+0` insts/branches/regs).
  - Verify via `.\gradlew :voxelc-core:contractTest`, `ShaderStaticMetricsReportTest`, and Lane-1 `.\gradlew gpuSmoke` (`BLIT_VOXEL <= 48` `TierA=1` / `<= 56` `TierA=0` live GP104 VGPR, `QUAD_SETUP <= 48`, `LocalMem == 0 B`, `0/0` spills).
- [ ] **Task: Phase Verification & Checkpoint** (Refer to `conductor/workflow.md` — run `.\gradlew build` + `.\gradlew gpuSmoke`, execute clean-context Lane-1 E2A verifying live GP104 ISA ceilings, and record checkpoint `git note`).

---

## Phase 2: 6-Cardinal Anisotropic Materials, Reload `modelMask4x4x4` & Watertight `MacroCard16`

- [ ] **Task: Upgrade `MacroCellGridSoa` & `LOD 1..4` Rollup to 6-Cardinal Anisotropic Faces + Wait-Free `modelMask4x4x4`**
  - Add failing L0 tests proving zero roof-to-wall and 4-wall material bleed across `LOD 1..4` (e.g., red roof + white plaster north wall + dark timber east wall) and reload-baked `4×4×4` sub-block mask fidelity/clearing on `F3+T` for stairs, slabs, walls, fences, and lanterns.
  - Replace 2-channel `MacroCellGridSoa.{topMat, sideMat}` with 6-cardinal `faceMat[6] / faceArgb[6] / faceTintMask6` + outermost-slice preference across `MacroCellAggregator`, `PorterDuffPyramidRollup`, `MacroSectionMesher`, and `VclodV5Codec.rollupStream0Quads2x2x2`; bake wait-free `long[] modelMask4x4x4` in `BlockStateDescriptorTable` / `BlockStateDescriptorBaker` (`0 B` VRAM).
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest` and `ThreadMXBean` `0 B` hot-path allocation integration tests.
- [ ] **Task: Enforce Watertight Stream-0 Backing & CPU `slotP0Count[]` Glass-First Strip Protection**
  - Add failing L0 tests proving `MacroStream1ProxyExtractor` never excludes opaque/structure cells under strippable `MacroCard16` overlays (`+1/16 m` `BIAS_HULL_OUTSET`), emits `0.5 m` `emit >= 12` lantern accents, and `ArenaResidentTracker.slotP0Count[]` strips `P1..P3` before touching `P0` glass without colliding with `SectionMeta.reserved.y`.
  - Implement non-excluding `MacroCard16` emission and CPU `short[] slotP0Count` in `ArenaResidentTracker` / `VmaRegionArena`.
  - Verify via `.\gradlew build` + 8-module `npx jscpd < 3%`.
- [ ] **Task: Phase Verification & Checkpoint** (Refer to `conductor/workflow.md` — run `.\gradlew build` + `.\gradlew coverageReport` + `.\gradlew repoAtlas`, execute clean-context E2A, and record checkpoint `git note`).

---

## Phase 3: Bounded Adaptive `1m` `LOD 1`, `.vclod` v5 `Epoch 4` Parallel Rollup & Zero-I/O `2m` Fallback

- [ ] **Task: Implement `FLAG_NODE_FINE_1M` Bake Gate, `.vclod` v5 `Epoch 4` Wire Bit & Mixed-Octant Parallel Rollup**
  - Add failing L0/fuzz tests proving: (a) `structureVoxelCount >= 16 && exposedStructureFaceCount >= 24` excludes lava, glowstone, caves, fluid, and natural blocks; (b) `VclodV5Codec.foldStream0Octants2x2x2` losslessly rolls up mixed `1m` (`16³`) + `2m` (`8³`) sibling octants with `0` `87.5%` coord amputation; (c) `PyramidPageRecord` parallel encoders (`VclodPyramidPageFlusher` -> `VclodPyramidDiskStore`) preserve `fine1m` across RMW/compaction and honor `R_bake_1m <= 48c` + `<= 256 MiB` soft disk cap (`1m -> 2m` LRU fold).
  - Implement `FLAG_NODE_FINE_1M = 0x02` / `lodByte[7]` (`CURRENT_GEOMETRY_EPOCH 3 -> 4`), mixed-octant rollup, `HeadlessMcaBakerMain` `R_bake_1m <= 48c` cap, and live `fine1m` compaction budget.
  - Verify via `.\gradlew :voxelc-core:fastTest :voxelc-adapter:fastTest` (including extended `PyramidPageLifecycleFuzzTest`).
- [ ] **Task: Wire Zero-I/O `foldSingleFine1mTo2m` Admission Guard in `BackgroundSectionPacker` & `QuadtreeSectionPayloadBuilder`**
  - Add failing L0/L1.5 tests proving `80%` mega-city saturation at `R1 = 768 m` bounds `residentFine1mSlots <= 2,048` and `VOXEL_QUADS < 65%` by folding out-of-range/over-cap `fine1m` sections to `2m` in-RAM (`0` extra disk I/O), and upgrades/demotes atomically via `commitNodeSwap` + `f426359f` typed eviction callbacks.
  - Implement zero-alloc `foldSingleFine1mTo2m` in `BackgroundSectionPacker.packVclodEntry(..., allowFine1m)` and stamp `FLAG_FINE_1M_CELLS` on `SectionUploadPayload` when admitted at `1m`.
  - Verify via `.\gradlew build` and `.\gradlew replayTrace`.
- [ ] **Task: Phase Verification & Checkpoint** (Refer to `conductor/workflow.md` — run `.\gradlew build` + `.\gradlew replayTrace`, execute clean-context E2A, and record checkpoint `git note`).

---

## Phase 4: Full-Lens Spyglass Cone, `FM-3` Closure, Dead-Code Deletion & 4-Lane E2A Sign-Off

- [ ] **Task: Close Remaining `FM-3` Control-Plane Gaps & Delete 0-Caller Legacy Hooks**
  - Add failing L0 tests covering: (a) dynamic aspect-aware `targetConeCosForProjM11` (`7.25°` 16:9 full-lens, 21:9 scaling); (b) `omegaDegPerSec` pan velocity + dwell gate wired to `VclodAsyncIoWorker` `BAND_URGENT` `staleCheck` (`0` disk loads on `120°/s` pan) + `150 ms` pan-out debounce / `0 m` release snap-back; (c) Spyglass-prioritized `scheduleStrippedStream1Rehydration` (borrowing out-of-frustum Tier-0 strip when `GENERAL_QUADS` is `62–72%`) + active-cone `pinnedNodeKeys`; (d) `restrictToLiveLod0Only` `50/50` budget split exempting `zoomDriven` & `<= r2`; (e) exact `tile.residentSlotCount` replacing `:1107` hardcoded `16`.
  - Implement all 5 fixes across `FocalZoomConeScheduler`, `RadialHorizonQuadtreeStreamer`, and `VmaRegionArena`; delete 0-caller `FocalZoomConeScheduler.{planRefinements, commitRefinementSwap}` and `ClipmapLodManager.selectSectionLod` while keeping `SectionExtractScratch.brickSolid64` untouched for `P6 FR-4`.
  - Verify via `.\gradlew build`, 8-module `npx jscpd < 3%`, `.\gradlew replayTrace`, `.\gradlew coverageReport`, and `.\gradlew repoAtlas`.
- [ ] **Task: Phase Verification, 4-Lane E2A & Final Phase Human E2E Sign-Off** (Refer to `conductor/workflow.md` — execute clean-context E2A across Lanes 1–4: `gpuSmoke`, `runClientVvl` `e2a-run` / `ProbeCommand`, `runClientSyncVal`, and VVL-free `e2a-live` clearing carried-forward `U3` + `U3.1` gates; present Final Phase Human E2E Sign-Off checklist and record checkpoint `git note` upon user approval).
