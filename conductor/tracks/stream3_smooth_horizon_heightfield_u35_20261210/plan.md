# Implementation Plan: Track U3.5 — `Stream 3` 2.5D Smooth Horizon Heightfield (`LOD 5..7`, `512–2048c = 32.8 km`), Mountain Relief & Vegetated Canopy Optics

**Track ID:** `stream3_smooth_horizon_heightfield_u35_20261210`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Completed & signed-off `Track L-4`, `Track U4`, `Stage 2`, and **`Stage 3`** (`stage3_shader_operator_fusion_20261207`, executing strictly after `Stage 3` per `[DEC-20261210-02]`)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: `Stream 3` ABI Wiring, `12 B` 4-Plane SoA Clipmaps & Zero-GC Toroidal Host Storage (`FR-1`, `FR-2`, `FR-4`)

*Goal: Wire `PRIM_STREAM_HORIZON_HF = 3u` buffers, 4-corner dilated `MaxMip` clipmaps (`H0`/`H1`), and zero-GC toroidal HF storage cleanly (via single-pass `HorizonHfCellSummary` in `SectionVisualIR`) without shifting `Set 0` or exceeding `BLIT_VOXEL <= 64` live VGPRs / `LocalMem == 0 B`.*

- [ ] Task: Wire `Stream 3` `26-bit` payload + `payload[28:26] = csgFace3`, `uTileTotalCounts` bit 28, `TileMeta` bit 5, `3× uTileMeta`, `9+hiZMips uIndirectArgs`, `debug_blit`, and `VulkanFrameDescriptorBinder`
  - [ ] Write failing L0/L1 contract tests (`Stream3AbiContractTest`, `ViewportSizingTest`, `ShaderStructLayoutParityTest`) asserting: (a) `26-bit` `ring:2|layer:1|triHalf:1|cellX:11|cellZ:11` + `payload[28:26] = csgFace3` (`9` bits `[37:29]` reserved) round-trip; (b) `kTileFlagHasHorizon = 0x10000000u` & `kTileCountMask = 0x0FFFFFFFu` (zero collision with bits `31..29`); (c) `clear.slang` resets `uIndirectArgs[8+hiZMips]` `.x=0, .yz=1`; (d) `tile_classify.slang` guards both `:142` and `:151` (`UNIFORM_VOXEL_PRIM`) with `&& !hasHorizon`; (e) `debug_blit` handles `stream == 3u` with zero OOB reads; (f) `RuntimeResourceStateTracker` elides Stream-3 passes cleanly at `0.00 ms / 0 B` when disabled (`HORIZON_MAX_DISTANCE <= 512`) or in Nether
  - [ ] Implement buffer sizing, `clear.slang`, `tile_classify.slang`, `debug_blit.slang`, and `VulkanFrameDescriptorBinder` updates, verifying `./gradlew contractTest integrationTest` pass
- [ ] Task: Implement `12 B` 4-plane SoA + `uHorizonCsg` (`R32_UINT`, `+0 B` net VRAM replacing optional `uHorizonDual`) toroidal `H0/H1` clipmaps, 4-corner dilated `MaxMip` builder, live incremental HF column emitter, and child-JVM fast HF-only `.mca` mode with selective overhang scan
  - [ ] Write failing L0/L2 tests (`HorizonClipmapStorageTest`, `HorizonCsgCodecTest`, `DilatedMaxMipTest`, `FastHfMcaBakeTest`) verifying: (a) `H0 (2048²@16m = ±1024c = 74.7 MiB with uHorizonCsg)` and `H1 (2048²@32m = ±2048c, total 149.3 MiB with uHorizonCsg, allocated ONLY when HORIZON_MAX_DISTANCE > 1024)` exact radius mapping (`2.01..1.00 px/texel`), `0 == UNPOPULATED` sentinel (`valid >= 1`), `uHorizonCsg` (`[10:0] carveFloorY11` @ `0.5 m`/`0=VOID_FLOOR` | `[18:11] upperSlabThick8` `0.5k + k²/512` | `[29:19] floorYCoCg533` `32` exact neutral grays | `[31:30] floorAo2`), and `3×3` neighborhood macro-normal + E-W horizon angle baking at mip/upload time; (b) 4-corner dilated `Mip 0` catches grazing peak counterexamples (`H[2,0]=300m` inside `Mip 1` `x1=0`) without `uHorizonCsg` polluting `MaxMip`; (c) live workers emit HF columns in `< 5 µs/chunk` with `0 B` heap into append-segmented FFM mmap tiles; (d) child-JVM fast HF mode reads NBT `Heightmaps` + top palette and runs Selective `.mca` HF Overhang Scan **ONLY** on bottom-section single-entry `air` palette (End/floating islands) OR `max(MBNL) - min(MBNL) >= 8 m` across chunk + 4-neighbors / overhang biome tags (unpacking only sections overlapping `[minMBNL..maxMBNL]`), writing `.vclod-inbox` cleanly
  - [ ] Implement toroidal HF + `uHorizonCsg` clipmap storage, 4-corner dilated Max-Mip + `3×3` normal/horizon builder, live column emitter, and child-JVM fast HF `.mca` mode with selective overhang scan, verifying `./gradlew fastTest integrationTest` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, and attach verification git note)

---

## Phase 2: `STREAM3_HORIZON_TRACE`, `BLIT_HORIZON` (Direct `CanvasSurface`), Vegetated Optics, Aerial Perspective & `voxelcSampleHorizonNormal`/`Shadow` (`FR-1`, `FR-3`)

*Goal: Deliver non-blocky sunlit mountain relief (`6.46×`), `16–32 km` cast shadows, compute-safe vegetated canopy optics, Pack-0 aerial perspective, and direct Stage-3 `CanvasSurface` + `voxelcSampleHorizonNormal`/`voxelcSampleHorizonShadow` parity while keeping `BLIT_VOXEL <= 64` live VGPRs & `LocalMem == 0 B`.*

- [ ] Task: Implement `STREAM3_HORIZON_TRACE` (after `phase2_hiz_build`, before `tile_classify`) with lazy `uHorizonCsg` evaluation, slope-safe ceiling, entry vertical skirt, and active voxel/zoom column mask
  - [ ] Write failing L1 shader contract & GPU smoke tests (`Stream3TraceShaderTest`, `ShaderStaticMetricsReportTest`) asserting: (a) stackless register DDA stays `<= 42` live VGPRs, `0 B LocalMem`, `0/0` spills; (b) runs strictly on `VisBuffer64 == EMPTY` sky pixels (`0` VisBuffer atomics) with `32×32` coalesced `InterlockedOr(bit 28)`; (c) fetches `uHorizonCsg` lazily **ONLY** after a `2 B` `uHorizonMaxMip` Mip-0 hit, evaluates slope-safe ceiling `effCeil = min(H_cell - thick, H_tri - 1.0) > carveFloorY`, and writes `payload[28:26] = csgFace3`; (d) `rayY(t_enter) <= H(t_enter)` triggers immediate vertical-skirt hit (zero `512c` tunneling); (e) active `LOD 0..4` and zoomed Band-2 column tiles mask out `H0` (zero Spyglass ghost-horizon fill behind carved peaks)
  - [ ] Implement `stream3_horizon_trace.slang` and wire it via `Set 1` Push Descriptors into `ProductionRenderGraphBuilder`, verifying `./gradlew contractTest gpuSmoke` pass
- [ ] Task: Implement `BLIT_HORIZON` directly onto Stage-3 `CanvasSurface` (before `env_sky_clouds` & `raster_translucent`), stateless FP32 `csgFace3` re-intersection, Nyquist dual-mode canopy optics, Pack-0 aerial perspective, and `voxelcSampleHorizonNormal` / `voxelcSampleHorizonShadow` SPI
  - [ ] Write failing L1 shader contract & optics tests asserting: (a) stateless FP32 triangle + `csgFace3` CSG re-intersection (`0` barycentric stair-stepping under 10× zoom, backlit arch-ceiling downward normal + `0.35×` AO & `floorAo2` strictly in `CanvasSurface.ao`); (b) writes `uOutDepth = revZ` and respects `FRAME_FLAG_VANILLA_SOLID_FALLBACK`; (c) `BLIT_VOXEL` stays strictly `<= 64` live GP104 VGPRs & `LocalMem == 0 B` (`0/0` spills, `<= 162` branches); (d) compute-safe analytic `length(dPdx)` + `voxelcWrapWorldPos` crown-dome micro-normals (zero `fwidth()`) + Nyquist dual-mode split (`csg != 0` only when gap `>= max(6.0 m, 0.40 * dx_ring)` or `VOID_FLOOR`; sub-Nyquist ordinary forest `csg = 0` with `0.38×` lower-35% groove AO + `25%` trunk tint via `canopyThickness4`); (e) `pbrClass3` preserves ocean Fresnel/rain/snow/foliage SSS and `emissive4` preserves `32.8 km` night cities; (f) `voxelcSampleHorizonNormal(camRelPos)` blends `[256c..512c]` `LOD 3..4` natural terrain `CanvasSurface.shadedNormal` cleanly and `voxelcSampleHorizonShadow(camRelPos, sunDir)` takes 1-tap E-W fast-path for vanilla sun and 8–12 tap `uHorizonHeight` march for tilted `sunPathRotation`; (g) Pack-0 aerial perspective never mutates `CanvasSurface.baseAlbedo`
  - [ ] Implement `blit_horizon.slang` (direct `CanvasSurface` prologue) and `voxelcSampleHorizonNormal` / `voxelcSampleHorizonShadow` in `voxelc_api.slang`, verifying `./gradlew build gpuSmoke` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, Lane-3 `runClientSyncVal` verifying `0` `SYNC-*` across `STREAM3 -> tile_classify -> BLIT_HORIZON -> sky -> translucent`, and attach verification git note)

---

## Phase 3: `512c` Voxel↔HF Oracles, Full 4-Lane `1024c / 2048c` Verification & Final Sign-Off

*Goal: Prove zero seams, zero ghost halos, and sub-`0.20 ms` GTX 1070 performance across `1024c` and `2048c`, and deliver user visual sign-off.*

- [ ] Task: Add `512c` Voxel↔HF seam, `10×` zoom ghost-halo, ocean continuity, and Nether-fallback oracles in `voxelc-debug-core` + `tools/ProbeCommand.java`
  - [ ] Write failing L0 tests for the `512c` seam & ghost-halo oracles
  - [ ] Implement oracles in `voxelc-debug-core` / `ProbeCommand` (observing `AGENTS.md` `>= 1,000L` extract-first / net `<= 0` LOC rule and `0 B` release leakage), verifying `./gradlew fastTest` passes
- [ ] Task: Full 4-Lane Real-GPU Verification (`1024c` & `2048c`) & Quality Gates
  - [ ] Run Lane-1 `./gradlew gpuSmoke`, Lane-2 `runClientVvl` + `e2a-run` (`1024c` & `2048c` Overworld, `512c` seam & zoom, Nether auto-fallback), Lane-3 `runClientSyncVal`, and Lane-4 VVL-free `e2a-live` (confirming `Stream 3 <= 0.20 ms` @ 1440p, `~1,461.1 / 1,535.7 MiB` [`< 2.45 GiB` cap] Arena V3 + Volume + Stream-3 VRAM, `BLIT_VOXEL <= 64 VGPR` & `LocalMem == 0 B`)
  - [ ] Refresh `./gradlew repoAtlas`, `./gradlew coverageReport`, and 10-module `npx jscpd < 3%`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present `1024c`/`2048c` mountain relief, vegetated canopy feel, `512c` ocean/zoom continuity Track E2E Verification Checklist to user, await explicit sign-off, attach verification git note, and prepare archival ahead of `P6`)
