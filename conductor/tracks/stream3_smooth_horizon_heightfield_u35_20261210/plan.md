# Implementation Plan: Track U3.5 — `Stream 3` 2.5D Smooth Horizon Heightfield (`LOD 5..7`, `512–2048c = 32.8 km`), Mountain Relief & Vegetated Canopy Optics

**Track ID:** `stream3_smooth_horizon_heightfield_u35_20261210`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Completed & signed-off `Track U3` (`voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210`)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: `Stream 3` ABI Wiring, `12 B` 4-Plane SoA Clipmaps & Zero-GC Toroidal Host Storage (`FR-1`, `FR-2`, `FR-4`)

*Goal: Wire `PRIM_STREAM_HORIZON_HF = 3u` buffers, 4-corner dilated `MaxMip` clipmaps (`H0`/`H1`), and zero-GC toroidal HF storage cleanly without shifting `Set 0` or adding VGPRs to `BLIT_VOXEL`.*

- [ ] Task: Wire `Stream 3` `26-bit` payload, `uTileTotalCounts` bit 28, `TileMeta` bit 5, `3× uTileMeta`, `9+hiZMips uIndirectArgs`, `debug_blit`, and `VulkanFrameDescriptorBinder`
  - [ ] Write failing L0/L1 contract tests (`Stream3AbiContractTest`, `ViewportSizingTest`, `ShaderStructLayoutParityTest`) asserting: (a) `26-bit` `ring:2|layer:1|triHalf:1|cellX:11|cellZ:11` round-trip; (b) `kTileFlagHasHorizon = 0x10000000u` & `kTileCountMask = 0x0FFFFFFFu` (zero collision with bits `31..29`); (c) `clear.slang` resets `uIndirectArgs[8+hiZMips]` `.x=0, .yz=1`; (d) `tile_classify` guards `UNIFORM_VOXEL_PRIM` with `!hasHorizon`; (e) `debug_blit` handles `stream == 3u` with zero OOB reads; (f) `RuntimeResourceStateTracker` elides Stream-3 passes cleanly when disabled or in Nether
  - [ ] Implement buffer sizing, `clear.slang`, `tile_classify.slang`, `debug_blit.slang`, and `VulkanFrameDescriptorBinder` updates, verifying `./gradlew contractTest integrationTest` pass
- [ ] Task: Implement `12 B` 4-plane SoA (+ optional `16 B` dual-layer) toroidal `H0/H1` clipmaps, 4-corner dilated `MaxMip` builder, live incremental HF column emitter, and child-JVM fast HF-only `.mca` mode
  - [ ] Write failing L0/L2 tests (`HorizonClipmapStorageTest`, `DilatedMaxMipTest`, `FastHfMcaBakeTest`) verifying: (a) `H0 (2048²@16m = ±1024c)` and `H1 (2048²@32m = ±2048c)` exact radius mapping (`2.01..1.00 px/texel`) and `0 == UNPOPULATED` sentinel; (b) 4-corner dilated `Mip 0` catches grazing peak counterexamples (`H[2,0]=300m` inside `Mip 1` `x1=0`); (c) live workers emit HF columns in `< 5 µs/chunk` with `0 B` heap into append-segmented FFM mmap tiles; (d) child-JVM fast HF mode reads NBT `Heightmaps` + top palette and writes `.vclod-inbox` cleanly
  - [ ] Implement toroidal HF clipmap storage, 4-corner dilated Max-Mip generation, live column emitter, and child-JVM fast HF `.mca` mode, verifying `./gradlew fastTest integrationTest` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, and attach verification git note)

---

## Phase 2: `STREAM3_HORIZON_TRACE`, `BLIT_HORIZON`, Vegetated Optics, Aerial Perspective & `voxelcSampleHorizonShadow` (`FR-1`, `FR-3`)

*Goal: Deliver non-blocky sunlit mountain relief (`6.46×`), `16–32 km` cast shadows, compute-safe vegetated canopy optics, Pack-0 aerial perspective, and zero-DH-hack `CanvasSurface` parity at `+0` VGPR on `BLIT_VOXEL`.*

- [ ] Task: Implement `STREAM3_HORIZON_TRACE` (after `phase2_hiz_build`, before `tile_classify`) with entry vertical skirt and active voxel/zoom column mask
  - [ ] Write failing L1 shader contract & GPU smoke tests (`Stream3TraceShaderTest`, `ShaderStaticMetricsReportTest`) asserting: (a) stackless register DDA stays `<= 42` live VGPRs, `0 B LocalMem`, `0/0` spills; (b) runs strictly on `VisBuffer64 == EMPTY` sky pixels (`0` VisBuffer atomics) with `32×32` coalesced `InterlockedOr(bit 28)`; (c) `rayY(t_enter) <= H(t_enter)` triggers immediate vertical-skirt hit (zero `512c` tunneling); (d) active `LOD 0..4` and zoomed Band-2 column tiles mask out `H0` (zero Spyglass ghost-horizon fill behind carved peaks)
  - [ ] Implement `stream3_horizon_trace.slang` and wire it via `Set 1` Push Descriptors into `ProductionRenderGraphBuilder`, verifying `./gradlew contractTest gpuSmoke` pass
- [ ] Task: Implement `BLIT_HORIZON` (before `env_sky_clouds` & `raster_translucent`), analytic canopy optics, Pack-0 aerial perspective, and `voxelcSampleHorizonShadow` SPI
  - [ ] Write failing L1 shader contract & optics tests asserting: (a) FP32 triangle re-intersection (`0` barycentric stair-stepping under 10× zoom); (b) writes `uOutDepth = revZ` and respects `FRAME_FLAG_VANILLA_SOLID_FALLBACK`; (c) `BLIT_VOXEL` stays strictly `+0` VGPR (`<= 56` live, `<= 162` branches); (d) compute-safe analytic `length(dPdx)` + `voxelcWrapWorldPos` crown-dome micro-normals (zero `fwidth()`); (e) `pbrClass3` preserves ocean Fresnel/rain/snow/foliage SSS and `emissive4` preserves `32.8 km` night cities; (f) `voxelcSampleHorizonShadow(camRelPos, sunDir)` takes 1-tap E-W fast-path for vanilla sun and 8–12 tap `uHorizonHeight` march for tilted `sunPathRotation`; (g) Pack-0 aerial perspective never mutates `CanvasSurface.baseAlbedo`
  - [ ] Implement `blit_horizon.slang` and `voxelcSampleHorizonShadow` in `voxelc_api.slang`, verifying `./gradlew build gpuSmoke` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, Lane-3 `runClientSyncVal` verifying `0` `SYNC-*` across `STREAM3 -> tile_classify -> BLIT_HORIZON -> sky -> translucent`, and attach verification git note)

---

## Phase 3: `512c` Voxel↔HF Oracles, Full 4-Lane `1024c / 2048c` Verification & Final Sign-Off

*Goal: Prove zero seams, zero ghost halos, and sub-`0.20 ms` GTX 1070 performance across `1024c` and `2048c`, and deliver user visual sign-off.*

- [ ] Task: Add `512c` Voxel↔HF seam, `10×` zoom ghost-halo, ocean continuity, and Nether-fallback oracles in `voxelc-debug-core` + `tools/ProbeCommand.java`
  - [ ] Write failing L0 tests for the `512c` seam & ghost-halo oracles
  - [ ] Implement oracles in `voxelc-debug-core` / `ProbeCommand` (keeping `ClientCaptureService < 800L` and `0 B` release leakage), verifying `./gradlew fastTest` passes
- [ ] Task: Full 4-Lane Real-GPU Verification (`1024c` & `2048c`) & Quality Gates
  - [ ] Run Lane-1 `./gradlew gpuSmoke`, Lane-2 `runClientVvl` + `e2a-run` (`1024c` & `2048c` Overworld, `512c` seam & zoom, Nether auto-fallback), Lane-3 `runClientSyncVal`, and Lane-4 VVL-free `e2a-live` (confirming `Stream 3 <= 0.20 ms` @ 1440p, `~800/858 MiB` total VRAM, `BLIT_VOXEL +0 VGPR`)
  - [ ] Refresh `./gradlew repoAtlas`, `./gradlew coverageReport`, and 8-module `npx jscpd < 3%`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present `1024c`/`2048c` mountain relief, vegetated canopy feel, `512c` ocean/zoom continuity Track E2E Verification Checklist to user, await explicit sign-off, attach verification git note, and prepare archival before `Track U4`)
