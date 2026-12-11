# Specification: Track U1 — Unified LOD Backbone, Four-SSOT Consolidation & Watertight `LOD 0..1` Floor

**Track ID:** `unified_lod_backbone_and_watertight_floor_u1_20261210`  
**Track Type:** Core Architecture Refactor & Watertightness Floor  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** Archived `P3`/`P3.2` (`1b7d7ce4`) + `P3.3` Phases 1–3 (`036be511`). Carries forward the unresolved Phase-4 visual/watertight exit gate from superseded `lod_visual_rescue_and_zero_moat_handoff_20261210`.  
**Priority:** **Track U1 (Active Priority 1)** — Strictly ahead of `U2`, `U3`, `U3.5`, and `U4`. Zero `Stream 3`, `2048c`, or `P6` GPU code is permitted until `U1` passes every watertight oracle and user sign-off item.

---

## 1. Overview
VoxelC's downstream Vulkan compute rendering engine (`VisBuffer64`, `RenderGraph` + `VulkanSync2`, Arena V3 `SizeClassSlabAllocator` + `COW N+3`, `8 B QuadData` / `64 B SectionMeta`, `17/17` passes at `0 B LocalMem` & `0/0` spills) is proven and preserved unchanged. Upstream terrain extraction, residency tracking, visibility culling, and greedy meshing fragmented into 3 extraction planes, 5 split-brain residency state machines, 7 divergent culling layers, and 4 unshared 2D greedy meshers—producing chronic terrain holes, black rim walls, shoreline cracks, and shotgun-surgery regression loops.

Track `U1` establishes the clean, single-source **Four-SSOT Backbone** across four independently rollbackable steps (`U1a` → `U1b` → `U1c` → `U1d`), activating **`LOD 0` (`1 m` live `[0..RD]`) + `LOD 1` (`2 m` `16 m³` baked horizon)** with mathematically provable watertightness across `RD ∈ [2..32]` (even and odd), zero heap-allocating meshers, and honest GC-attributed Lane-4 performance verification.

---

## 2. Functional Requirements

### FR-0: Watertight Visual Oracles & GC-Attributed Lane-4 Calibration (`U1-0`)
1. **Automated Watertight & Seam Oracles (`voxelc-debug-core` + `tools/ProbeCommand.java`)**:
   - Wire deterministic Lane-2 visual/semantic oracles covering 5 mandatory scenes: (a) submerged seafloor, (b) cliff rims & black rim walls, (c) high-altitude fast yaw/pitch rotation, (d) `LOD 0 ↔ LOD 1` shallow-sand & deep-ocean water seams, and (e) unloaded horizon frontier (`semanticOraclesRun = true`).
   - Enforce `0` void/sky-leak pixels below terrain horizon and cross-seam water/terrain `ΔE` bounds (keeping `ClientCaptureService` frozen `< 800L` and `0 B` dev-debug leakage in release `voxelc.jar`).
2. **GC-Attributed Lane-4 `1% low` Gate Calibration (`tools/E2aLiveEvaluator.java` + `voxelc-adapter/build.gradle`)**:
   - Report both raw `onePercentLowFps` and GC-pause-excluded VoxelC-attributed `1% low` alongside `jdk.GarbageCollection` pause telemetry (`rtVoxelCP99Ms <= 1.5 ms`, `voxelcAttributedSpikesOver50Ms == 0`).
   - Standardize Lane-4 JVM args with `-Xms8G` and `-XX:+UseCompactObjectHeaders` (JEP 519) to eliminate 512 MB heap-growth young-GC noise while preserving realistic G1GC parity.

### FR-1: Typed `55-bit NodeKey`, Single-Thread Residency & Seqlock `octantFullOpaque8` (`U1a`)
1. **Dedicated `NodeKey` (`voxelc-core`, `55 bits`)**:
   - Pack `[54:52] nodeShift (0..4)` | `[51:30] signed nx (22b)` | `[29:8] signed nz (22b)` | `[7:0] signed ny (8b)`.
   - Keep `NodeKey` strictly distinct from Minecraft `SectionPos.asLong` (`22+22+20`) with explicit conversion utilities at the `voxelc-adapter` boundary (zero silent mutation of existing `SectionPos` call sites).
2. **Render-Thread-Owned `WorldSectionResidencyTable` (`voxelc-core`)**:
   - Consolidate `ChunkResidencyTable` and retire `HorizonColumnTable` (`voxelc-adapter`) and `SectionCompileHooks.knownNonEmptySections` (`StampedLock` + `fastutil`).
   - Maintain single-threaded Render-Thread ownership (open-addressing primitive SoA: `sourceAuthority`, `compileState` fenced by `(worldEpoch, generation)`, `gpuInstalledLod`, `visMask`, `octantFullOpaque8`); preserve `compileStartNanos` strictly for `removeTransientBlocksInSection` while replacing `0L/-1L` magic sentinels with an explicit `enum SectionSourceKind`.
   - Enforce `WorldStreamingScheduler` as the **sole job producer** into `TerrainCoordinator` (explicitly migrating `VclodHorizonStreamer`'s direct enqueue paths so `VclodHorizonStreamer` shrinks into a stateless cache I/O feeder).
3. **Lock-Free Cross-Thread `octantFullOpaque8` Certificate (`1 B/node`)**:
   - Owner worker computes `octantFullOpaque8` (8 bits, 1 per `8 m³` octant: bit `q = 1` iff all `512` 1 m voxels satisfy `P_solid = FULL_OPAQUE_CUBE && !BE && !fluid`; single-value `PalettedContainer` resolves `O(1)` at capture) and publishes via an **MPSC ring handoff** (reusing the `MpscSectionDropRing` paradigm) to the Render Thread.
   - Render Thread updates `WorldSectionResidencyTable` and mirrors `octantFullOpaque8` into a **Seqlocked side table** (reusing the `SeqlockedColumnTopTable` paradigm) for lock-free worker neighbor reads (unbaked neighbor reads `0x00 = open` conservatively). Any `1 -> 0` transition dirties the 6 touching face neighbors.
4. **Configuration Hygiene (`voxelc-api`)**:
   - Keep `MAX_FRUSTUM_DISTANCE` strictly for live retention/BFS; add dedicated `HORIZON_MAX_DISTANCE` (`2..2048`, default `256`), `LOD_PRESET`, and `HORIZON_BACKEND_MODE`; add `ReloadImpact.POLICY`; fix `ConfigKey.STARTUP_ONLY_MASK` (`(1L << COUNT) - 1` wrap bug at `COUNT = 64`).

### FR-2: `26.8 KB` L2 Brick-Major IR, Refcounted Halo Pool & Shared `PlanarGreedyMergeKernel` (`U1b`)
1. **Single-Pass `SectionExtractScratch` (`~26.8 KB/worker` in `voxelc-core`, fits 2 SMT siblings inside `256 KB` L2)**:
   - Decode once per worker into `short[5832]` palette index (`11.7 KB`) + `byte[5832]` light (`5.8 KB`) + `6 × int[324]` `18³` row-major SWAR bitplanes (`7.8 KB`, 18-bit X rows for single-op exposed-face masks) + **`long[64]` (`512 B`) brick-major `4×4×4` 64-tree index** (`P_solid` + `long nonEmpty64, fullSolid64`, packed in `< 80 ns` for `O(1)` empty/solid skip, 8-mask `octantFullOpaque8`, and future zero-copy `P6` Brickmap) + `1 KB` `16×16` greedy slice scratch.
   - Retire `SubchunkExtractor`'s `BlockClassification[5832]` record array and `CowSectionSnapshot.toCoreSnapshotForMacro()` redundant 5,832-cell decode.
2. **Safe Bounded Halo Pool (`CowSectionSnapshot` in `voxelc-adapter`)**:
   - Keep `CowSectionSnapshot` implementing `BlockAndTintGetter` (recognizing MC's `PalettedContainer.copy()` is MC-owned and unpoolable). Pool self-owned `5832 B` light halo and `1736` border arrays via a **refcounted, release-on-drop bounded free-list** (with drop hooks on cancelled/pruned `Supplier` lambdas; never overwrite-in-order fixed ring). Use narrow 6-cardinal capture for macro/light-only jobs.
3. **Shared Zero-Alloc `PlanarGreedyMergeKernel` (`voxelc-core/meshing`)**:
   - Unify Stream-0 `LOD 0`, Macro `LOD 1..4`, Stream-1 Axial, and Flat Fluid merging onto one `1 KB` L1d primitive `16×16` kernel with open-addressing int-key bucketing and SoA `int[20·n]` Stream-1 builder.
   - Physically delete `FluidQuadGreedyMerger`'s hot-path `HashMap` / `MergeBucketKey` / `GridCell[16][16]` allocations and `MacroSectionMesher.buildStream1Quad` (`LOD >= 1` emits `0` Stream-1 quads).

### FR-3: `CompiledLodPolicyTable`, Infinite Reversed-Z, Watertight Culling & Core Shader Fixes (`U1c`)
1. **`§1.7` `CompiledLodPolicyTable[0..7]` (`voxelc-core`)**:
   - Define the 8-row `enum LodTier` schema (`LOD 0..7`) with orthogonal `(geomLevel, opticalTier, representation, nodeShift)` columns; activate **`LOD 0` (`LIVE_HYBRID`, `[0..RD]`) + `LOD 1` (`BAKED_VOXEL`, `2 m`, `16 m³`, `[RD..horizon]`)** in `U1` (zero unwired GPU shader stubs for `LOD 2..7`).
2. **Provably Watertight Culling & Skirt Law (`0` Void Holes)**:
   - Delete `SubchunkExtractor.sealUnloadedHorizontalBorders`; `LOD 0` perimeter chunks consult Band-2 `octantFullOpaque8` so unloaded cliffs never vanish while buried subterranean faces (`Y = -64..surfaceY`) stay culled.
   - Enforce on all 6 outer boundary slices (`±X, ±Y, ±Z`) of `LOD 1`: `FLAG_BOUNDARY_SOLID_ANCHOR` overrides `solidFill < 0.25f` whenever ANY touching boundary voxel satisfies `P_solid`, clamps `effectiveMaxY = max(winnerMaxY, maxBoundarySolidY)` across ALL winning channels (fixing `MacroCellAggregator:594-605,709`), disables `0.125 m` `fluidInset` when `maxBoundarySolidY >= effectiveMaxY`, and culls outer faces ONLY when neighbor's touching `octantFullOpaque8` bit `= 1`.
   - Fix `MacroSectionMesher:305` skirt loop from `v = 1` to **`v = 0 .. dim - 1`** (covering `Y = 16*sy` floor cells) and emit 1-cell downward skirts unconditionally on exposed outer rims (including unloaded borders).
   - Disable vertical side-face greedy merge (`h = 1`) whenever `drop4 > 0` (`MacroSectionMesher:129,155` + `quad_setup.slang:202`), and lift hardcoded `topDrop4 & 7` wrap (`:256,274,447,461`).
   - Run `SectionVisibilityBuilder` SWAR `C(6,2)` flood-fill across `LOD 0` and `LOD 1`; retire open-sky CPU monotonic BFS and `fastRotateSurfaceBypass` from `SectionVisibilityTraverser`, retaining only a `~60`-line strictly-conservative **non-monotonic** `(section, enteredFace)` portal BFS gated on `cameraUnderSolidRoof` (`r <= 8`, `< 40 µs`).
3. **Core GPU Precision, Hi-Z, Water & UV Fixes (Zero ABI Struct Growth)**:
   - **Infinite Reversed-Z (`m22 = 0, m32 = zNear`)** in `RenderpearlCameraExtractor` / `ClientFramePipeline` (eliminates far-plane `q24 == 0` sky clipping up to `46.3 km+`).
   - **Strip dormant `fadePhase8 / fadeIn` (`SectionMeta.lodAndFlags[16:8]`)** across Java (`SectionMetaLayout`, `SectionUploadPayload`, `ClipmapLodManager`) and `blit_voxel.slang:41,468-478`, reclaiming 9 bits and `1` static branch / `1–2` VGPRs.
   - **Phase-2 Per-Quad Hi-Z Fix**: Gate `tryCullQuadByHiZ` strictly to `hiZMode == 2u` with compile-time `recordOccluded = false` in `quad_setup.slang` and `quad_setup_general.slang` (eliminates Phase-1 temporal matrix mismatch and frees `QUAD_SETUP` VGPR/SPIR-V headroom via DCE).
   - **Water & UV Continuity**: Raise `FluidQuadExtractor.FACE_INSET` from `0.001f` to `>= 0.005f` (with `4-bit depthBiasTier`); enable `probeWaterColumn` for **all `LOD >= 1`** (`MacroCellAggregator:159`); encode `LOD 1` Stream-0 water (`MAT_CLASS_WATER = 1`) with clean unbaked `waterTint` in `biomeRgba.rgb`, `[7:4] waterDepth4` (`d4 + d4²/16`) | `[3:0] seabedLuma4` in `biomeRgba.a`, and `seabedHue2` in `word1[23:22]` (suppressing water-on-water interior depth wall while retaining surface lip skirt); evaluate Pack-0 Beer-Lambert **branchlessly (`select`)** inside `BLIT_VOXEL` with `select(isMacroWater, 3.0, porAo)` and `word1[17:16] = 0`; encode `LOD 1` glass as Stream-0 `MAT_CLASS_GLASS = 2`; replace `blit_voxel.slang:168` `rel / lodScale` with clamped physical-meter `relMeters` (`meterCell = min(floor(relMeters), sizeMeters - 1.0)`, `localFrac = relMeters - meterCell`, saving `1 MUFU.RCP` with zero `1.0 -> 0.0` AO wrap); pass `cellShift` to `evalQuadTopDropMeters` at `quad_setup.slang:195`.

### FR-4: `NodeKey` Arena Indexing, Variable-Extent Buckets & Atomic `commitNodeSwap` (`U1d`)
1. Key `SectionSlotIndex` and `ArenaResidentTracker` by `NodeKey` (preventing parent/child `(sx, sy, sz)` aliasing).
2. Generalize `ArenaRegionBuckets` and `foldBoxExtentIntoPlanes` to honor `16 << nodeShift` node bounds (`16 m .. 256 m`).
3. Implement all-or-nothing `VmaRegionArena.commitNodeSwap(NodeKey[] retire, UploadSpec[] install)`: pre-reserve all slots and pool memory, pin `retire ∪ install` against eviction, mutate tracker atomically once, defer `retire` via `COW N+3`, and enforce per-frame swap budgeting to avoid `RingStagingBelt` overflow hitches.
4. **U1d Closure & Hygiene (`0` GPU ABI Changes, No `U1.5` Track, No `K1–K5` Pulled into `U1d`)**:
   - **Eviction Order**: Out-of-frustum far `LOD 0` (`dist > 12`) evicts ahead of in-frustum `LOD >= 1`, strictly preserving the `dist <= 12` near rotational guard.
   - **Turn-Recovery Freeze Fix (`FM-3`)**: Cap `readmitCooldownFrames <= 15` with in-frustum `LOD 0` exemption/turn reset; subtract `DeferredArenaFreeRing` pending units in `evictPressureVictims` instead of triggering a hard blackout when `deferredFreePendingCount > 0`.
   - **Observability & Latent Bug Hygiene**: Expose real `maxResidentSections`, `vox%/gen%/lgt%`, and `[PAUSED]` in `CompactF3HudFormatter`; fix `commitNodeSwap` byte multipliers (`80L`/`8L`), `QuadData.unpack` preserving `word1[23:22]`, and the `blit_voxel.slang:455` `sectionLod == 0u` gate.

---

## 3. Non-Functional Requirements
- **GP104 Silicon & CI Ceilings (`kEnableTierATextures = 1`)**: `0/0` register spills and `Local Memory == 0 B` across all passes; `BLIT_VOXEL <= 56` live VGPRs (`<= 162` static branches, `<= 3,500` SPIR-V insts); `QUAD_SETUP <= 48` live / `<= 76` ptxas (`<= 3,000` SPIR-V insts); `RASTER_TRANSLUCENT <= 64` live VGPRs.
- **Host Allocation & Concurrency Hygiene**: `0 B` steady-state worker heap allocation on `PlanarGreedyMergeKernel` & `SectionExtractScratch` (`ThreadMXBean` verified); single-threaded Render-Thread mutation of `WorldSectionResidencyTable`; `<= 3` unified mesher threads (`6C/12T`).
- **Codebase & Module Boundaries**: Strict 8-module isolation (`ArchitectureBoundaryGuardTest`), blocking method PMD `0` violations, 8-module `npx jscpd < 3%`, `0 B` debug leakage in release `voxelc.jar`.

---

## 4. Acceptance Criteria
1. **L0 / L1 / L2 Gates**: `./gradlew build`, 8-module `npx jscpd < 3%`, `./gradlew repoAtlas`, and `./gradlew coverageReport` (`> 80%` Tier-1 coverage radar on changed classes) pass. Randomized L0 property tests prove 0 watertight holes across `LOD 0 <-> LOD 1` (including overhangs, ledges, shorelines, `v = 0` floors, and `1 -> 0` `octantFullOpaque8` updates) and residency commutativity.
2. **Lane-1 Headless GPU (`./gradlew gpuSmoke`)**: `VVL: ACTIVE (errors=0, syncVal=true)`, `0` VMA leaks, `0/0` spills, `Local Memory == 0 B`, `BLIT_VOXEL <= 56` live VGPRs.
3. **Lane-2 Live VVL + Watertight Oracles (`runClientVvl` + `e2a-run` + `ProbeCommand`)**: `0` VVL errors, `0` void/sky-leak pixels across all 5 mandatory scenes (`1440p/70°`), `0` moat frames, `0` `abaFlicker`/`rotationalHole`, green water/terrain `ΔE` across `LOD 0 ↔ LOD 1`.
   - **`RD = 32` Gate Policy**: `RD = 2, 5, 12` remain 360°-strict Vanilla-only VVL; `RD = 32` permits explicit `-Dvoxelc.perfCompat=true` + temporary `RD >= 24` frustum-scoped audit waiver (re-audited post-`U2`); contingency **ONLY** if live `RD = 32` still thrashes after the `FM-3` + eviction-tier fix is pulling zero-ABI `VOXEL_QUADS` `TLSF(16, SL=8)` forward (NOT the `LightGrid` valve).
4. **Lane-3 SyncVal (`runClientSyncVal`)**: `0` `VoxelC::*` `SYNC-*` hazards.
5. **Lane-4 VVL-Free Perf (`e2a-live --mode warm` + `verify-verdict`)**: `rtVoxelCP99Ms <= 1.5 ms`, `voxelcAttributedSpikesOver50Ms == 0`, GC-attributed `1% low` green under `-Xms8G -XX:+UseCompactObjectHeaders`.
6. **Mandatory User Visual Sign-Off**: Explicit human sign-off on all 5 real-world gameplay scenes (seafloor, cliff walls, high-altitude turns, `LOD 0↔1` water shoreline, unloaded frontier).

---

## 5. Out of Scope (Strictly Deferred)
- Band-1 `RASTER_MICRO_CUTOUT`, `M0..M3` optical tuning, **`64 MiB` (`8 B` actual) `uStaticGeneralLodSidecars`** retirement, `K3a/b`, and 4-preset UI -> **`Track U2`**.
- `LOD 2..4` super-nodes (`nodeShift >= 1`), `.vclod` v5 batched mmap store, Porter-Duff anti-baldness, `K1/K4`, Band-2 zoom cone, and child-JVM `.mca` baker -> **`Track U3`**.
- `Stream 3` (`PRIM_STREAM_HORIZON_HF = 3u`) 2.5D smooth heightfield (`512..2048c`), `BLIT_HORIZON`, `K5`, and Pack-0 aerial perspective -> **`Track U3.5`**.
- Fabric FRAPI / Continuity CTM & `.ktx2` JFA -> **`Track U4`**.
- Temporal history, `CanvasSurface` SDK, and `P6` secondary-ray Brickmap -> **`Stage 2` / `Stage 3` / `P6`**.
- **Permanently Rejected**: `K2` (`CANOPY_RISE` / `PILLAR` GPU shapes) and `K4` `2×2` canopy merge cap.
