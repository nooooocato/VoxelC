# Specification: Track U3 — `3D` Voxel Pyramid `LOD 1..4` (`≤ 512c`), Anti-Baldness Silhouettes, Zoom Cone & Isolated Child-JVM `.mca` Pre-Baker

**Track ID:** `voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210`  
**Track Type:** Feature & Horizon Infrastructure  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261212-01]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** Completed & signed-off `Track U1` and `Track U2`.  
**Priority:** **Track U3** — Executes strictly after `Track U2` and ahead of `Track U3.5` (`Stream 3` `512–2048c`).

---

## 1. Overview
Track `U3` scales VoxelC's 3D baked voxel horizon cleanly to **`512` chunks (`8.2 km`)** using a **`LOD 1..4` Stream-0 backbone + `LOD 1..2` sparse hybrid `MacroCard16` Stream-1 proxy architecture** (`LOD 3..4` stays `100% Stream 0`, `+0` VGPR on `BLIT_VOXEL`) inside the existing **`192 MiB` Stream-0** and **`640 MiB` `STATIC_GENERAL_QUAD`** pools (`<= 49 MiB` worst-case / `8.9–23.8 MiB` typical for `LOD 1..2` proxies, strictly stripped before `LOD 0` eviction), while moving heavy `.mca` offline pre-baking into an isolated headless pure-JDK child JVM so the live game JVM never suffers G1GC `1% low` stalls.

---

## 2. Functional Requirements

### FR-1: Scaled Octree Super-Nodes (`nodeShift[10:8]`, `LOD 1..4`) & `4×4×4` Solid/Air Collapse
1. **GPU Super-Node Decoding (`0 B` Struct Growth, `+0` VGPR on `BLIT_VOXEL`)**:
   - Wire `SectionMeta.lodAndFlags[10:8] = nodeShift (0..4)` across `SectionMetaLayout`, `VmaRegionArena`, `quad_setup.slang`, and `quad_setup_general.slang` (`sectionExtent = float(16u << nodeShift)`), paired with `U2` Phase 4b's zero-reg sign-bit `g_SecMinDistEff` gate (`< 0` for `LOD >= 1`) and keeping `sectionCoord` in `16 m` units so `BLIT_VOXEL` requires zero `nodeShift` math (`+0` VGPR).
   - Activate `LOD 1` (`2 m`, `16 m³` `n=0` 1-chunk `RD` collar + `32 m³` `n=1` interior/zoom), `LOD 2` (`4 m`, `64 m³` `n=2`), `LOD 3` (`8 m`, `128 m³` `n=3`), and `LOD 4` (`16 m`, `256 m³` `n=4` up to `512c`, or `R_max` in Nether/End) with proportional `topDrop4 = float(d) * float(1u << (cellShift - 4u))` preserving exact `1 m` (`0..15 m`) vertical roof/ridge height at `LOD 4`. Stage-3 ShaderPack vertex-wind gates on `liveDetailFactor` (`0.0` for `LOD >= 1`).
2. **Restricted Octree Partition, Recursive Watertightness & 64-Tree Collapse**:
   - Generalize `octantFullOpaque8` to `nodeFullOpaque8` (`1 B/node`: bit `q = 1` iff all 8 child octants are `0xFF`) across `2×2×2` folding and `4×4×4` (`16 m → 64 m → 256 m`) super-node solid/air collapse (buried solid rock and empty sky collapse to `0` GPU slots & `0 B` disk).
   - Transition parent↔child nodes atomically via `Track U1`'s `VmaRegionArena.commitNodeSwap` (`0` overlap Z-fighting, `0` sky moats) with all-6-face closed-hull + downward skirts on exposed rims.

### FR-2: Porter-Duff Feature-Preserving Anti-Baldness Aggregation (`LOD 2..4`, `0` Extra ABI Bits)
Replace volume-averaging attenuation (`solidFill >= 0.25`) during `LOD 1 → 2 → 3 → 4` `2×2×2` rollup with four feature-preserving operators:
1. **Skyline Max-Envelope**: Propagate $h_{\max}(\text{parent}) = \max_{c \in 2^3} h_{\max}(c)$ into `topDrop4` (`1 m` exact through `LOD 4`) so ridges, spires, and roofs never shrink.
2. **Directional Projected-Area Opacity $(\alpha_{XZ}, \alpha_Y)$ (Porter-Duff Over)**: Stack children via $\alpha_{\text{stack}} = \alpha_{\text{front}} + (1 - \alpha_{\text{front}})\alpha_{\text{back}}$ averaged over perpendicular faces so `1 m`-thick castle walls (`\alpha_{XZ} = 100%`) survive through `LOD 4`.
3. **Semantic Survival Floors & Vote Boosts (`BlockStateDescriptorTable`)**:
   - Structures (`STRUCTURE / GLASS / ROOF`): survive at $\max(\alpha_{XZ}, \alpha_Y) \ge 0.12$ with `2.5×` material vote boost (`MAT_CLASS_GLASS` retained).
   - Tree Canopies (`FOLIAGE_CANOPY`): optical survival $1 - e^{-\Sigma/\text{slice}} \ge \tau_L$ with $\tau_{1..4} = \{0.22, 0.18, 0.14, 0.10\}$, tagged `MAT_CLASS_FOLIAGE` + `porosityAo2`.
   - **Revised `K1` (Natural-Trunk / Canopy-Dominance Rule)**: Keep ALL `#minecraft:logs` inside unified `P_solid` & `hasBoundarySolid` (`0` log-cabin erasure, `0` `P_solid` sky leaks); bake `BlockStateFlagBit[12] = NATURAL_LEAVES` (`LeavesBlock.PERSISTENT == false`) + `[13] = VERTICAL_LOG` (`#minecraft:logs && AXIS == Y`) and restrict `VERTICAL_COLUMN` to non-cube stalks (bamboo/cactus/sugar cane). Add `trunkSupportSigma` and in `MacroCellAggregator.resolveMacroCellIntoSoa` allow `writeCanopyCell` (emitting a watertight `FLAG_SOLID | FLAG_BOUNDARY_SOLID_ANCHOR` cell with `effectiveMaxY = max(canopy.maxY, maxBoundarySolidY)`) to beat `writeSolidCell` (even on `hasBoundarySolid` cells) **iff** `naturalLeafSamples > 0 && canopySurvival >= tau_L && nonLogSolidCount == 0 && logFillY < s^-1.5` (`s = 2^lod`, separating `1×1` trunks `s^-2` from `1`-thick log cabin walls `s^-1` across all LODs while preserving `2×2` jungle trunks through `LOD 3` and log cabins through `LOD 4`).
   - **Revised `K4` (Zero-Shader-Cost Canopy Lighting & Flora Cleanup)**: Compute directional/crown-height `porosityAo2` (`-Y` dark underside, shaded lower sides, lit upper/`+Y` top), apply `FLORA_SPLAT_KAPPA = 1.45f` using true alpha-weighted `bakedSpriteArgb` + 2-block tall-grass single-column deduplication, and suppress bare non-cube stalks at `LOD 3..4`.
   - **Submerged Kelp / Seagrass / Coral (`2.5 KB` Column Pass)**: Execute a `2.5 KB` (`256`-column) bottom-up chunk-column pass carrying `seabedY/Rgb` and `kelpTopY/Rgb` across stacked `16 m` sections into Stream-0 water (`+0` Stream-1 quads, `+0` VGPR).
   - Night Lights (`EMISSIVE`, `emit >= 8`): pure `MAX` propagation into `QuadData.word0[26:23]` (`blk4`) so distant villages and lava glow at night.
   - Dust-Speck Suppression: prune isolated non-boundary, non-structure, non-emissive specks (`fill < 0.06`).
4. **Quantized `BiomePalette` Anti-Overflow (`128 m³..256 m³` Nodes)**:
   - Quantize CPU intern keys to 5-5-5 RGB (+ quantized flora alpha) for terrain and 4-4-4 tint + `waterDepth4` + `seabedLuma3` for water, falling back to nearest-ARGB L1 match at `256` entries instead of clobbering slot `255`.

### FR-2b: `LOD 1..2` Sparse Hybrid `MacroCard16` Stream-1 Architecture (`LOD 3..4` Stays `100% Stream 0`)
1. **Canonical `MacroCard16` (`16 B = 4 × uint32`) in `.vclod` v5**:
   - `w0`: `ox9 | oy9 | oz9` (`0.25 m`, `0..127.75 m`) | `orient3` (`0..5` cardinal, `6..7` diagonal cutout-only storing axis-aligned span units to avoid `1.41×` over-tiling) | `biasMode2` (`+1/16 m` vine/glass hull outset, `+0.01 m` crop lift).
   - `w1`: `spanU-1` (`8b`) | `spanV-1` (`8b`, `<= 64 m`) | `regionMatIdx12` (`0..4095`) | `layer2` | `dbl1` | `noDirShade1`.
   - `w2`: `tintRgb24` (straight to `GeneralQuad.packedColor.rgb`, zero `BiomePalette` dependency/overflow on `2×2×2` rollup; `0xFFFFFF` for untinted sprites) | `dSurv8` (`exp2(code * 0.0625)`).
   - `w3`: `light8` (`sky4 | blk4`) | `uvTemplate4` | `tilePitchLog2 U2 | V2` | `prio2` (`P0..P3`) | `depthBias2` | `emit1` | `lattice1` | `alphaMode2` | `rsv8`.
   - Zero atlas UVs on disk; zero-MC child-JVM `.mca` baker synthesizes directly from `BakeDictionary.bin` (`+~8 B/state` + biome colormap table); exact integer `2×2×2` coplanar span stitching; LZ4 disk `~0.8–2.1 MiB` active `[17..85.7c]`, `~16–23 MiB` full `256c`.
2. **Full-Category `LOD 1..2` Rules (Anchored to Resolved `MacroCellGridSoa` Hull to Prevent Z-Fighting/Burial)**:
   - **`P0` Clear/Stained Glass, Panes, Ice, Portals**: Removed from `LOD 1..2` Stream 0; single-sided outward translucent shells (same-class inner-wall culled; `doubleSided` only for 1-thin panes/portals; `4 m` interior partition cull in `LOD 2`; hands off to Stream-0 `MAT_CLASS_GLASS` at `LOD 3` `~1.37 km`; `K=4` hardware cap requires `<= 2` overlapping hollow towers in Stage-3 `ITranslucentOperator` SDK).
   - **`P1` Fences, Iron Bars, Chains, Grates, Mangrove Roots, Scaffolding**: Grates/roots removed from Stream-0 solid bloat -> tiled cutout panels; wooden fences reload-baked as `1.0 m` `K3a`-mipped cutout panels (`MaterialKey("...#fence_lod1")`, connected runs only, `isGeneralStructuralLattice = false` on `LOD >= 1`); unified anti-shimmer physics law `d_max = f_y * H_card * clamp(0.72 * opaqueRatio, 0.18, 0.38)` (wood fences `~380–400 m` at `1×` / `3.8 km` at `10×` Spyglass; thin bars/chains `~185–255 m` at `1×` / crisp at `10×` Spyglass). `P0/P1` exempt from `< 4`-card dust cull (restrict `< 4`-card cull strictly to `P3`).
   - **`P2` Bamboo, Sugarcane, Hanging Vines**: Removed from `2 m` solid Stream-0 bloat -> greedy-merged vertical ribbons & `+1/16 m` hull-outset vine sheets (tall bamboo `H >= 4 m` persists into `LOD 2`).
   - **`P3` Crops/Wheat, Flowers, Tall Grass**: Staggered `2 m / 4 m` pitch X+Z tiled ribbons (`odd ~380 m`, `even ~650 m`, `+0.01 m` above resolved Stream-0 surface; bounds `10×` Spyglass `R_0` density step to `<= 2–2.8×`) fading into `FLAG_FLORA_SPLAT` (`LOD 2..4`).
3. **Strip-Before-Evict Arena Governance (`VmaRegionArena` + `STATIC_GENERAL_QUAD`)**:
   - Enforce per-node `MacroCard16` caps (`<= 256` `n=1`, `<= 192` `n=2`, trimmed `P3 -> P2 -> P1 -> P0` with Stream-0 fallback) and global `LOD 1..2` quota `min(1.50M, 0.70 * free_above_lod0)` (`<= 49 MiB` worst-case, `8.9–23.8 MiB` typical, `0.58–3.02 MiB` `TLSF(16)` waste inside `640 MiB` `STATIC_GENERAL_QUAD`).
   - At `GENERAL_QUADS >= 72%`, run in-place Stream-1-only strip across `LOD >= 1` (`Out-of-Frustum LOD2 -> Out-of-Frustum LOD1 -> GPU-Occluded -> In-Frustum LOD2 -> In-Frustum LOD1`) strictly **before** Tier 2–3 (`out-of-frustum LOD 0`) and **never** blocking or rejecting Stream-0 terrain (`0` sky moats, `0` `LOD 0` cannibalization); `>= 78%` admits Stream-0-only; lazy re-hydrate at `<= 62%`.

### FR-3: Two-Stage Band-2 Focal Zoom Cone (`<= 4,096` Extra GPU Slots, `0` Zoom Holes)
- Drive Band-2 focal zoom strictly within the narrowed view cone by `px/cell <= 3.5` (using CPU/disk pyramid tile Y-envelopes with `0` zoom-specific GPU readback buffers; eviction occlusion feedback reuses vacated `Set 0 [7]` below), hard-capped at **`<= 4,096` extra GPU slots (`<= 8 MiB` Stream-0)**:
  - **Stage 1 (`1–2` frames)**: Promote visible zoomed frustum cone to `LOD 2` (`4 m / 64 m` nodes).
  - **Stage 2 (`2–4` frames, `30–60 ms` SSD packed pages)**: Refine frontmost crosshair ridge patch to `LOD 1` (`2 m / 32 m`, `nodeShift = 1`).
- **Strict Zero-Hole Zoom & GPU Visibility-Driven Eviction Feedback (`uSectionVisibleBits`)**:
  - Coarse parents remain resident on GPU until replacement children finish uploading and swap atomically via `commitNodeSwap`; refine strictly front-to-back (never placing coarse `LOD 4` in front of a finer `LOD 2` patch without vertical rim sealing); if fine tiers are absent on disk, stay at the finest available tier with zero synchronous stalls.
  - Reuse the `Track U2`-vacated `Set 0 [7]` binding (`0` Set-0 shifts) for a compact `uSectionVisibleBits` SSBO (`ceil(maxSectionSlots / 32) * 4 B`, `<= 32 KiB` at `262,144` slots) written via wave-coalesced `InterlockedOr` after Phase-2 Hi-Z survival and copied asynchronously into a per-frame-in-flight host-visible readback ring (`2–3` frames latency aligned with signaled GPU fences, cleared via `vkCmdFillBuffer`) to update `lastGpuVisibleFrame[slot]` in `ArenaResidentTracker`.
  - **Hard Visibility-Feedback Constraints**:
    1. **Zero Pipeline Stalls & Zero SyncVal Hazards**: Never block the Render Thread on `vkWaitFences` for visibility readback; route all `CLEAR -> SHADER_WRITE -> TRANSFER_READ -> CLEAR` transitions strictly through `RenderGraph` / `VulkanSync2` (`0` Lane-3 `SYNC-*` hazards).
    2. **Complete Stream-0 + Stream-1 + Continuation Coverage**: Both `quad_setup.slang` (Stream 0) and `quad_setup_general.slang` (Stream 1) must record survival (folding continuation slice bits onto their primary `ownerSlot` on CPU readback) so Stream-1-only sections (ocean water, glass, foliage) and multi-slice sections are never misclassified as GPU-occluded.
    3. **Warmup, Fast-Rotation & Slot-Recycle Safety**: Newly uploaded sections (within `framesInFlight + grace`), fast-rotation / Hi-Z-bypass frames (`hiZMode == 0`), and recently recycled `ownerSlot`s (guarded by upload frame/epoch) must remain protected from occlusion classification until a fresh valid readback completes.
    4. **Pass Ceilings & Non-Regression**: Keep `QUAD_SETUP` (`<= 76` ptxas / `<= 3,000` SPIR-V insts / `<= 48` live) and `QUAD_SETUP_GENERAL` (`<= 72 sm_61/sm_75 / <= 75 sm_70` ptxas / `<= 48` live) within their `0/0` spill & `0 B LocalMem` budgets; eviction prioritizes `Out-of-Frustum -> In-Frustum GPU-Occluded -> Visible LOD >= 1` while strictly preserving the hard invariant that visible in-frustum `LOD 0` sections are never evicted by background pressure relief (falling back to coarse parent nodes rather than opening sky holes).

### FR-4: Windows-11-Safe `.vclod` v5 Batched `256 m` Pyramid Store (`0 B` Band-2 Java Heap)
- **Batched `256 m` Pack Format**: Group entries into `256 m` per-level pack pages with shared page palettes (eliminating per-`16 m` 20 B header bloat), 28 B header splitting **`u16 formatVersion = 5 | u16 geometryEpoch`** (hard-drop on topology fixes) + **`i64 opticalPolicyHash`** (`STALE` soft-serve + background rebake), per-section `1 B` `octantFullOpaque8`, and per-page CRC32. Enforce disk budget policy: `2 m` baked `<= 256c` (`~68 MB` raw), `4..16 m` `<= 512c`. Replace silent drop at `MAX_DIRTY_RAM_REGIONS` with forced async backpressure flush.
- **Zero-GC Off-Heap Windows 11 Mapping & Cache-Friendly Decompression**:
  - Store fixed-size append-segmented pack files mapped via JDK 25 FFM `FileChannel.map(READ_WRITE, ..., Arena.ofShared())` with **the Game JVM as the sole pack-file writer** (no Windows `MoveFileEx` on mapped files, no cross-process mapped coherence races).
  - Execute `arena.close()` strictly on the IO owner thread **after** an epoch/refcount quiescence fence acknowledged by the Render Thread (preventing native `memCopy`/JNI `EXCEPTION_ACCESS_VIOLATION`).
  - Decompress LZ4 into a reusable **off-heap cached IO scratch buffer** and perform `MaterialKey -> runtimeId` remapping there before a single contiguous `memcpy` into NVIDIA Write-Combined `RingStagingBelt` (`0 B` Java heap).
- **In-Game Incremental Seeding**: Live `LOD 0` workers emit `LOD 1` seeds from the same `26.8 KB` L2 IR (`+5–10%` worker cost); `vclod-io` rolls up `LOD 2..4` parents incrementally bottom-up.

### FR-5: Isolated Headless Pure-JDK Child-JVM `.mca` Pre-Baker (`voxelc-adapter`, `0` New Modules)
- **Production Fabric Jar-in-Jar Packaging Support**: Resolve nested `voxelc-core` / `voxelc-api` JARs from `FabricLoader` `ModContainer` / `CodeSource`, extract hash-named copies to `<gameDir>/voxelc/baker/`, and construct an explicit `-cp` (including runtime `lz4`/`slf4j`/`joml`) invoking a pure-core baker entrypoint (`0` `net.minecraft.*` / Fabric boot).
- **Process & GC Isolation**: Launch via `ProcessHandle.current().info().command()` with `-Xmx2G`, ParallelGC, default **`3` threads** (configurable, cap `4`) at `Thread.MIN_PRIORITY`, and a parent-PID watchdog. Export a modset/resource-pack-hash-bound `BakeDictionary.bin` (keyed by `name[props]`, including swamp/dark-forest grass, biome blending, and **`NATURAL_LEAVES` / `VERTICAL_LOG`** flags) at runtime.
- **Torn-Read Safety & Inbox Adoption**: Read `.mca` files read-only (verifying `xPos/zPos`, tolerating torn sectors/zlib failures, filtering `DataVersion` with live backfill for un-upgraded legacy chunks, skipping active `serverRd + 4` open regions). Write baked batches to **immutable `.vclod-inbox` files** that the Game JVM IO thread validates and appends safely into its mapped pack segments. Expose explicit world-select/menu trigger with progress bar, resume, and cancel; fall back to 1-thread pause-only baking if subprocess launch is blocked.

---

## 3. Non-Functional Requirements
- **8 GB GPU Budgets (`<= 512c`)**: Stream-0 fits cleanly inside existing `192 MiB` pool (`~32–48 MiB` active at `512c`); `LOD 1..2` `MacroCard16` Stream-1 fits within `640 MiB` `STATIC_GENERAL_QUAD` (`<= 49 MiB` worst-case / `8.9–23.8 MiB` typical, `0.58–3.02 MiB` `TLSF(16)` waste); `QUAD_SETUP <= 48` live / `<= 76` ptxas (`<= 3,000` SPIR-V insts); `BLIT_VOXEL <= 56` live VGPRs (`+0` VGPRs from `nodeShift`); `RASTER_TRANSLUCENT <= 64` live; `0 B LocalMem` & `0/0` spills.
- **Host & OS Hygiene**: `0 B` Java heap per loaded Band-2 tile; `0` live-game G1GC stalls during offline `.mca` pre-bake; clean Windows 11 unmap & teardown (`<= 250 ms` on exit/reload); strict 8-module isolation (`0` 9th Gradle module, `0` disk I/O in `voxelc-core`), `jscpd < 3%`, `pmdBlocking` `0` violations.

---

## 4. Acceptance Criteria
1. **L0 / L1 / L2 Gates**: `./gradlew build`, 8-module `npx jscpd < 3%`, `./gradlew repoAtlas`, and `./gradlew coverageReport` (`> 80%` Tier-1 coverage radar) pass. L0 tests verify `nodeFullOpaque8` collapse, Porter-Duff wall/tree/emissive survival, quantized `BiomePalette`, `.vclod` v5 round-trip + CRC + `geometryEpoch` vs `opticalPolicyHash`, Jar-in-Jar classpath builder, and quiescence-fenced unmap.
2. **Lane-1 Headless GPU (`./gradlew gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `LocalMem == 0 B`.
3. **Lane-2 Live VVL (`runClientVvl` + `e2a-run` + `ProbeCommand`)**: `0` holes/cracks across `LOD 0..4` up to `512c` (including `RD = 2, 4, 5, 12, 32` and Nether/End), expressive non-bald distant castles/villages/forests/night lights, and `0`-hole 2-stage Spyglass zoom refinement (`<= 4,096` extra slots).
4. **Lane-3 SyncVal (`runClientSyncVal`)**: `0` `VoxelC::*` `SYNC-*` hazards.
5. **Lane-4 VVL-Free Perf (`e2a-live` + Child-JVM `.mca` Bake Test)**: Verified `0` live-game GC/RT interference during child-JVM bake (and verified production Jar-in-Jar launch), SSD zoom latency `30–60 ms`, `<= 250 ms` exit teardown.
6. **Mandatory User Visual Sign-Off**: Player signs off on `512c` distant villages/forests/mountains (non-bald, night glow, zero cracks), `RD = 2 / 4` visual tolerance, Spyglass zoom refinement, and offline `.mca` baker UX.

---

## 5. Out of Scope (Strictly Deferred)
- `Stream 3` (`PRIM_STREAM_HORIZON_HF = 3u`) 2.5D smooth heightfield (`LOD 5..7`, `512–2048c`), `BLIT_HORIZON`, and Pack-0 aerial perspective -> **`Track U3.5`**.
- Fabric FRAPI / Continuity CTM & `.ktx2` JFA -> **`Track U4`**.
- Seed-based procedural distant world synthesis for ungenerated chunks -> Strictly out of `U`-series (ungenerated areas render clean fog).
- **Permanently Rejected**: `K2` (`CANOPY_RISE` / `PILLAR` GPU shapes) and `K4` `(x>>1)^(z>>1)` `2×2` canopy merge cap.
