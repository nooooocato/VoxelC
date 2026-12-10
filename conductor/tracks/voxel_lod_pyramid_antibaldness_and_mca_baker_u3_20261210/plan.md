# Implementation Plan: Track U3 — `3D` Voxel Pyramid `LOD 1..4` (`≤ 512c`), Anti-Baldness Silhouettes, Zoom Cone & Isolated Child-JVM `.mca` Pre-Baker

**Track ID:** `voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Completed & signed-off `Track U2` (`band1_live_optical_lod_and_focal_zoom_u2_20261210`)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: Scaled Super-Nodes (`nodeShift[10:8]`), `64`-Tree Collapse & Porter-Duff Anti-Baldness (`FR-1`, `FR-2`)

*Goal: Scale Stream-0 voxels to `256 m³` (`LOD 4`) up to `512c` inside the existing `128 MiB` pool while preserving buildings, towers, forest canopies, and night village lights.*

- [ ] Task: Wire `SectionMeta.lodAndFlags[10:8]` `nodeShift`, proportional `LOD 4` `topDrop4`, and `4×4×4` 64-tree `nodeFullOpaque8` super-node collapse
  - [ ] Write failing L0/L1 tests (`SuperNodeLayoutTest`, `ShaderStructLayoutParityTest`, `ShaderStaticMetricsReportTest`) asserting: (a) `quad_setup.slang` computes `sectionExtent = float(16u << nodeShift)` and passes `cellShift` to `evalQuadTopDropMeters` (`0..15 m` exact `1 m` at `LOD 4`); (b) `BLIT_VOXEL` stays `+0` VGPR (`<= 56` live) and `QUAD_SETUP <= 76 ptxas`; (c) `nodeFullOpaque8` collapses buried solid and empty `64 m³ / 256 m³` super-nodes to `0` slots while keeping all exposed boundaries watertight
  - [ ] Implement `nodeShift[10:8]` in `SectionMetaLayout`, `VmaRegionArena`, `quad_setup.slang`, and `WorldSectionResidencyTable` Restricted Octree subdivision via `commitNodeSwap`, verifying `./gradlew build gpuSmoke` pass
- [ ] Task: Implement Porter-Duff anti-baldness `LOD 1 → 4` rollup and quantized `BiomePalette` anti-overflow
  - [ ] Write failing L0 tests (`AntiBaldnessRollupTest`, `BiomePaletteQuantizationTest`) verifying: (a) `1 m` castle walls (`α_XZ = 100%`) and `2.5×` structure vote survive to `LOD 4`; (b) skyline `h_max` preserves spires/roofs via `topDrop4`; (c) forest canopy floors `τ = {0.22, 0.18, 0.14, 0.10}` prevent bald hills; (d) `emit >= 8` night lights propagate via `MAX` to `blk4`; (e) `256 m³` multi-biome nodes never alias onto slot `255`
  - [ ] Implement Porter-Duff feature-preserving aggregation and quantized `BiomePalette` interning in `voxelc-core`, verifying `./gradlew fastTest` passes
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, `npx jscpd`, and attach verification git note)

---

## Phase 2: Windows-11-Safe `.vclod` v5 Batched `256 m` Pyramid Store & Two-Stage Focal Zoom Cone (`FR-3`, `FR-4`)

*Goal: Deliver zero-GC off-heap `.vclod` v5 streaming (`2 m <= 256c`, `4..16 m <= 512c`) safe under Windows 11 FFM mapping and `0`-hole Band-2 Spyglass zoom refinement.*

- [ ] Task: Implement `.vclod` v5 `256 m` batched codec (`formatVersion=5 | geometryEpoch | opticalPolicyHash` + CRC32) and Windows-11-safe single-writer FFM mmap store
  - [ ] Write failing L0/L2 tests (`VclodV5CodecTest`, `VclodMmapQuiescenceTest`) verifying: (a) 28 B header hard-drops on `geometryEpoch` mismatch and soft-serves `STALE` on `opticalPolicyHash` mismatch; (b) `256 m` batched pages eliminate per-`16 m` header bloat and enforce `2 m <= 256c` budget; (c) IO thread decodes LZ4 into off-heap cached scratch + remaps `MaterialKey` before `memcpy` to `RingStagingBelt` (`0 B` Java heap); (d) `Arena.ofShared().close()` waits for Render-Thread epoch/refcount quiescence fence (`0` concurrent access violations); (e) backpressure flush replaces silent drop on `MAX_DIRTY_RAM_REGIONS`
  - [ ] Implement `VclodCodec` v5 (`voxelc-core`) and `VclodPyramidDiskStore` (`voxelc-adapter`), wiring incremental live-worker `LOD 1` seeding and bottom-up `LOD 2..4` rollup, verifying `./gradlew fastTest integrationTest` pass
- [ ] Task: Implement front-to-back 2-stage Band-2 Spyglass zoom refinement (`<= 4,096` extra slots, `0` zoom holes) & async GPU Hi-Z visibility-feedback eviction (`uSectionVisibleBits`)
  - [ ] Write failing L0/L1 tests (`FocalZoomConeSchedulerTest`, `GpuVisibilityFeedbackEvictionTest`) verifying: (a) Stage-1 (`LOD 2` `64 m`) and Stage-2 (`LOD 1` `32 m` crosshair patch) promotion strictly within `<= 4,096` extra GPU slots, coarse parent retention until children commit via `commitNodeSwap`, front-to-back ordering (no CE-3 coarse-in-front-of-fine holes), and graceful ceiling when disk lacks finer tiers; (b) `uSectionVisibleBits` (`<= 32 KiB` on vacated `Set 0 [7]`, `0` Set-0 shifts) marks survival in BOTH `quad_setup.slang` and `quad_setup_general.slang` (folding continuation slices to primary `ownerSlot`), stays within existing `QUAD_SETUP` (`<= 76` ptxas) / `QUAD_SETUP_GENERAL` (`<= 74` ptxas) `0/0`-spill & `0 B LocalMem` ceilings, reads back asynchronously over signaled frame-in-flight ring slots (`0` blocking waits, `0` SyncVal hazards), respects newly-uploaded / fast-turn / recycled-slot grace guards, and drives `ArenaResidentTracker` to evict in-frustum GPU-occluded sections before visible sections while never evicting visible in-frustum `LOD 0`
  - [ ] Implement frustum-cone zoom scheduling in `WorldStreamingScheduler` / `ClipmapLodManager` and async ring-buffered `uSectionVisibleBits` feedback across `quad_setup.slang`, `quad_setup_general.slang`, `RenderGraph` (`VulkanSync2`), and `ArenaResidentTracker`, verifying `./gradlew build gpuSmoke` and Lane-3 `runClientSyncVal` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, Lane-2 `runClientVvl` checking `512c` zoom & zero holes, Lane-3 `runClientSyncVal`, and attach verification git note)

---

## Phase 3: Isolated Headless Pure-JDK Child-JVM `.mca` Pre-Baker & Final `U3` Sign-Off (`FR-5`)

*Goal: Pre-bake existing singleplayer `.mca` saves up to `512c` in an isolated headless child JVM with zero game-JVM GC impact and full production Jar-in-Jar compatibility.*

- [ ] Task: Implement pure-core baker entrypoint, `BakeDictionary.bin` exporter, Jar-in-Jar classpath extractor, and `.vclod-inbox` Game-JVM adopter
  - [ ] Write failing L0/L2 tests (`BakeDictionaryTest`, `ChildJvmBakerHarnessTest`, `McaPureJdkReaderTest`) verifying: (a) `BakeDictionary.bin` maps `name[props]`, swamp/dark-forest grass, and biome blends hash-bound to modset/resource packs; (b) Fabric Jar-in-Jar hash extraction builds a valid standalone `-cp` (`0` MC/Fabric boot); (c) pure-JDK `.mca` reader verifies `xPos/zPos`, survives torn/corrupt sectors and zlib errors, and filters `DataVersion`; (d) child JVM writes immutable `.vclod-inbox` batches adopted solely by the Game JVM IO thread (zero Windows `ERROR_USER_MAPPED_FILE`), honors `3`-thread `MIN_PRIORITY` default & parent-PID watchdog, and falls back to 1-thread pause-only if subprocess launch is restricted
  - [ ] Implement pure-JDK `.mca` reader, Jar-in-Jar child-JVM launcher, `.vclod-inbox` adopter, and world-select/menu progress/resume/cancel UI in `voxelc-adapter` (sharing `voxelc-core` compiler/codec), verifying `./gradlew build` passes
- [ ] Task: Full 4-Lane Real-GPU Verification, Production JAR Launch Audit & Quality Gates
  - [ ] Run Lane-1 `./gradlew gpuSmoke`, Lane-2 `runClientVvl` (`512c` Overworld/Nether/End, `RD = 2, 4, 5, 12, 32`, anti-baldness & Spyglass zoom), Lane-3 `runClientSyncVal`, and Lane-4 `e2a-live` (confirming `0` GC spillover during offline child-JVM bake & `<= 250 ms` exit)
  - [ ] Refresh `./gradlew repoAtlas`, `./gradlew coverageReport`, and 8-module `npx jscpd < 3%`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present `512c` anti-baldness, `RD = 2/4`, Spyglass zoom, and child-JVM baker Track E2E Verification Checklist to user, await explicit sign-off, attach verification git note, and prepare archival before unlocking `Track U3.5`)
