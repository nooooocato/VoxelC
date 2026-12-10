# Implementation Plan: Track U2 — Band-1 Live Optical/Topological `LOD 0` (`M0..M3`), `0 ms` Focal Zoom & Configurable Preset UI

**Track ID:** `band1_live_optical_lod_and_focal_zoom_u2_20261210`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Completed & signed-off `Track U1` (`unified_lod_backbone_and_watertight_floor_u1_20261210`)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: 3-File `RASTER_MICRO_CUTOUT` Split & `QUAD_SETUP_GENERAL` VGPR Lock (`FR-1`)

*Goal: Split micro-cutout rasterization out of `QUAD_SETUP_GENERAL` into an indirect compute pass, retiring the `90/96` temporary exemption permanently.*

- [ ] Task: Implement `RASTER_MICRO_CUTOUT` pass and lock `QUAD_SETUP_GENERAL` `STRICT_BUDGETS <= 74 ptxas`
  - [ ] Write failing L1 shader contract & budget tests (`ShaderStaticMetricsReportTest`, `RenderGraphContractTest`) asserting `QUAD_SETUP_GENERAL <= 74 ptxas` (`<= 48` live), `RASTER_MICRO_CUTOUT` `0/0` spills & `0 B LocalMem`, and `0` Set-0 binding shifts
  - [ ] Add `RASTER_MICRO_CUTOUT` across `quad_setup_general.slang`, `ComputePassId`, and `ProductionRenderGraphBuilder`, removing inline cutout scatter from `QUAD_SETUP_GENERAL`, and verify `./gradlew contractTest gpuSmoke` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, `npx jscpd`, Lane-3 `runClientSyncVal`, and attach verification git note)

---

## Phase 2: Zero-Alloc $O(n)$ `TopologicalQuadClassifier`, `A2` Rules & V3 Sidecar Retirement (`FR-2`)

*Goal: Replace $O(n^2)$ `QuadLodBaker` and reflection-based `CutoutSpriteMaskCache` with `2.2 KB` L1 SWAR topological classification, Forest 3-Shell Early-Z, and full category rules while reclaiming `32 MiB` VRAM.*

- [ ] Task: Implement `Stream1SectionScratch`, `TopologicalQuadClassifier` (`18³` SWAR flood-fill + `zMin`), Forest 3-Shell Early-Z, and `FLUID_TRANSLUCENT`/`CUBE_GLASS`/`A2` rules
  - [ ] Write failing L0/L2 tests (`TopologicalQuadClassifierTest`, `ForestThreeShellTest`, `A2CategoryRulesTest`) verifying: (a) stairs, pipes, hoppers, louvers, open courtyards (`0` false `SEALED` holes) vs sealed cavities (`0 m` cull); (b) $O(n)$ timing on 4,096-quad micro-sculpture + `0 B` `ThreadMXBean` alloc; (c) `Shell >= 3` cull, `Shell 0` never blurred, `Shell 1` `packedMeta[15]` Early-Z + `#voxelc:disable_volumetric_cutout`; (d) `CUBE_GLASS` inner cull, `lightEmission >= 4` min `1.0 px` energy-conserving fire/torch clamp, `< 0.35 px` thin clutter cull with `STRUCTURAL_LATTICE` exemption, and `> 64 m` static BE proxies
  - [ ] Implement `Stream1SectionScratch` and `TopologicalQuadClassifier` in `voxelc-core`, switch `uFrame.tuningParams.z` to physical focal scale $S_{\text{micro}}$, and verify `./gradlew fastTest integrationTest` pass
- [ ] Task: Clean `BLIT_GENERAL` / `RASTER_TRANSLUCENT` and physically delete V3 heuristics & `32 MiB` `uStaticGeneralLodSidecars`
  - [ ] Write failing L1 contract tests asserting `BLIT_GENERAL <= 56` live VGPRs, `0` references to `uStaticGeneralLodSidecars` / `CutoutSpriteMaskCache` / `QuadLodBaker` / `VanillaModelPrototypeScanner`, and `Set 0 [7]` cleanly bound to `64 B fallbackStorageBuffer`
  - [ ] Migrate `VOLUMETRIC_HIGH_FILL_CUTOUT` to `MacroMaskRegistry`, strip V3 LOD/fallback code from `BLIT_GENERAL` and `RASTER_TRANSLUCENT`, add `uv = clamp(uv, 0.0, 0.9999)` guard, and physically delete the retired V3 classes and `32 MiB` SSBO, verifying `./gradlew build gpuSmoke` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, `npx jscpd`, verify `32 MiB` VRAM reduction in `gpu-smoke-report.md`, and attach verification git note)

---

## Phase 3: `<= 0.85 × R_live` Optical Convergence, SyncVal-Safe Water Handoff, `LightGrid` Valve & Preset UI (`FR-3`, `FR-4`)

*Goal: Achieve seamless `M0..M3 -> LOD 1` transitions across `RD ∈ [2..32]`, `0 ms` Spyglass zoom-to-HD, safe `LightGrid` scaling at `RD = 16..32`, and clean 4-preset configurability.*

- [ ] Task: Clamp Band-1 curves to `<= 0.85 × R_live`, implement same-pixel SyncVal-safe water convergence & `0 ms` Spyglass zoom, add dynamic `LightGrid` valve, and upgrade quad pools to `O(1)` TLSF
  - [ ] Write failing L0/L1/L2 tests verifying: (a) all `M0..M3` transitions complete before `0.85 * R_live` at `RD = 2, 5, 12, 32`; (b) `lodFocalGain = 10x` restores `M0` buckets & transparency in 1 frame with `0` CPU remesh; (c) `RASTER_TRANSLUCENT` uses strictly same-pixel depth + analytical Beer-Lambert (`<= 64` live VGPRs, `0` off-pixel `RWTexture2D` reads); (d) `FLAG_UNIFORM_LIGHT` valve activates for non-uniform sections beyond `16c` or at `>= 85%` `lightGridSlotAllocator` occupancy; (e) `O(1)` TLSF quad allocator enforces its theoretical above-min-block rounding bound (e.g., `<= 1 / SL` worst-case), `<= 16 MiB` combined host metadata, `0 B` steady-state heap alloc, `0` premature OOM below `80%` logical load across `100,000+` mixed-size flight churn cycles, and `100%` full-free boundary-tag coalescing back to `capacity`
  - [ ] Implement `0.85 * R_live` clamping, same-pixel water convergence, dynamic `LightGrid` valve, and `O(1)` TLSF quad allocator, verifying `./gradlew build gpuSmoke` pass
- [ ] Task: Implement 4-Preset + 3-Knob UI and cold-reload `lod_policy.json` -> `LodPolicyCompiler`
  - [ ] Write failing L0 tests (`LodPolicyCompilerTest`, `LodPresetSolverTest`) verifying 4 presets auto-seeded by `AdaptiveParameterSolver`, JSON cold-reload parsing, and hard rejection/clamping of any non-monotonic, `LIVE > RD`, Nether-HF, or watertight-disabling override
  - [ ] Implement `LodPolicyCompiler` (`voxelc-core`), cold-reload `Gson` loader (`voxelc-adapter`), and 4-preset + 3-knob UI, verifying `./gradlew fastTest` passes
- [ ] Task: Full 4-Lane Real-GPU A/B Benchmark & Quality Gates
  - [ ] Run Lane-1 `./gradlew gpuSmoke`, Lane-2 `runClientVvl` + `e2a-run` (verifying `RD = 2, 5, 12, 32` transitions and `0 ms` Spyglass zoom), Lane-3 `runClientSyncVal` (`0` `SYNC-*`), and Lane-4 VVL-free `e2a-live` A/B forest/ocean/plains FPS comparison vs `U1`
  - [ ] Refresh `./gradlew repoAtlas`, `./gradlew coverageReport`, and 8-module `npx jscpd < 3%`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present Band-1 visual/FPS/zoom Track E2E Verification Checklist to user, await explicit sign-off, attach verification git note, and prepare archival before `Track U3`)
