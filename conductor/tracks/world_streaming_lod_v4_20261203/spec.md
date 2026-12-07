# Specification: Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD (with Micro-LOD V3 Continuity) & 4-Port Cross-Loader Decoupling (`v4`)

**Track Type:** Feature + Architectural Refactor  
**Prerequisite Baseline:** Tracks A–E (`arch_paradigms_and_p0_stabilization_20261205` -> `convergence_cutover_and_deadcode_sweep_20261205`), `stage1_tile_dispatch_and_blit_opt_20261206` (Dual `visBufferRing`, `8x8 TILE_CLASSIFY` & `16B TileMeta`, LOD-scaled direct axis-aligned `BLIT_VOXEL` solver), `stage2_temporal_substrate_and_light_cache_20261206` (`176B TemporalUniforms` at `Set 0 binding 18`, `SectionMeta.+28 packedModifyStamps`, `uLightHistory` Ping-Pong cache), `dual_tier_texture_contract_p0_20261204` Phase 3/4 (`voxelc-texture` KTX2 & `MacroBlockMaskBaker`), and `micro_lod_v3_architecture_20261203`

## 1. Overview
This track performs a unified overhaul of VoxelC's world ingestion, block descriptor representation, persistent GPU memory allocation, multi-scale Clipmap voxel LOD, client-side disk caching, and cross-loader adapter boundaries—explicitly resolving the residual upload-loss / missing-section problem from `native_visibility_compute_opt_20261202` and unifying `Micro-LOD V3` with far-field `Clipmap LOD 1..5`:

1. **Zero-Rebreak GPU Binary Contract Evolution on Top of 64B `SectionMeta`**: Reuse the forward-compatible 64B `SectionMeta` layout introduced in `gpu_bandwidth_geometry_opt_20261203` (3-bit `LOD 0..7` in `lodAndFlags[2:0]`, `lightGridSlot == 0xFFFFFFFFu` sentinel, and 24-bit pooled `biomePaletteSlot` in `uniformLightAndReserved[31:8]` with `0xFFFFFFu` sentinel), while rebalancing 32-bit `PrimId` to `17b ownerSlot (131,072) | 13b localIndex (8,192)` with transparent CPU multi-slot splitting and zero per-quad scaling cost via Section basis-vector `stepX/Y/Z * float(1u << lod)`.
2. **Unified `BlockStateDescriptorTable` & Micro-LOD V3 Continuity**: Consolidate fragmented block properties (`BlockMaterialRegistry`, `ModelPrototype`, `lodProfileId`, `opaqueRatio`, fluid/collision/light flags, and precomputed far-field `lodProxyMaterialId`) into a single `voxelc-core` palette-indexed descriptor table shared by `LOD 0` extraction and `LOD 1..5` `MacroVoxelDownsampler`, preventing canopy/foliage/water/glass popping at the `LOD 0 <-> LOD 1` seam.
3. **Size-Class Slab Arena V3**: Replace `RegionArenaAllocator`'s variable-fit `TreeMap` with a `2^n` Size-Class Slab Allocator ($O(1)$ alloc/free, zero external fragmentation during sustained high-speed flight) with decoupled `LightGrid`/`BiomePalette` pools and LOD-weighted high-water admission/eviction.
4. **Authoritative Event-Driven World Streaming**: Retire `SectionCompilerMixin` parasitic extraction, `KNOWN_NON_EMPTY_SECTIONS`, and `MissingSectionVisitor` dirty-guessing; replace them with loader chunk load/unload + block/light dirty coordinate events (`long` keys only), main-thread microsecond `PalettedContainer.copy()` COW slicing, velocity-cone flight prediction, and Coarse-Before-Fine scheduling.
5. **Clipmap Voxel LOD (`LOD 0..5`) + `.vclod` LZ4 Disk Cache**: Support `64–256` chunk render distances (extensible to `512+`) with `>= 2`-chunk hysteresis rings, blue-noise screen-space dithered boundary cross-fading in `blit_voxel.slang`, and a 4-layer SSD-safe `.vclod` write-behind region cache.
6. **4-Port Cross-Loader Boundary & Stateless `CameraView`**: Consolidate `voxelc-adapter` behind 4 pure-Java ports (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort`) and parameterize `SectionVisibilityTraverser` over a stateless `CameraView` descriptor for future shadow/reflection passes.

## 2. Functional Requirements

### FR-1: GPU Binary Contract Evolution (Reusing 64B `SectionMeta` & Dual-PSO Architecture)
- **32-bit `PrimId` Rebalance (`PrimId.java` & `v2_types.slang`)**:
  - `[31:30]` `streamType` (2b): `0 = Static Voxel 8B`, `1 = Static General 80B`, `2 = Dynamic General 80B`, `3 = Reserved`.
  - `[29:13]` `ownerSlot` (17b): supports up to **`131,072`** logical section/brick slots (`MAX_OWNER_SLOT = 131,071`).
  - `[12:0]` `localIndex` (13b): up to **`8,192`** static primitives per logical slot; sections exceeding `8,192` quads in Stream 0 or Stream 1 are transparently split across contiguous/linked logical `ownerSlot` entries by CPU uploaders with zero shader branches. Stream 2 (`dynamicIndex [29:0]`) remains unchanged.
- **64B `SectionMeta` Reuse (`SectionMetaLayout.java` & `v2_types.slang`, `std430 ArrayStride = 64`)**:
  - Preserve the exact 64B struct layout established by `gpu_bandwidth_geometry_opt_20261203` and refined by `stage2_temporal_substrate_and_light_cache_20261206`:
    - Preserve offset `+28` as Stage 2's `uint packedModifyStamps = (geoModifyFrame16 & 0xFFFFu) | ((lightModifyFrame16 & 0xFFFFu) << 16u)` (replacing legacy `occupancyOffset`), never overwriting it with legacy occupancy offsets.
    - Use `lodAndFlags[2:0]` (`LOD_MASK = 0x7`) for **`LOD 0..7`** (primary `LOD 0..5`: `1m, 2m, 4m, 8m, 16m, 32m` voxel scales).
    - Use `lightGridSlot == 0xFFFFFFFFu` (`INVALID_LIGHT_SLOT`) and `FLAG_UNIFORM_LIGHT` when `LOD >= 1` or when smooth `LightGrid` allocation is omitted, feeding directly into `blit_voxel.slang` / `blit_general.slang`'s existing SSBO-bypass path (using per-section baked/uniform light packed in `uniformLightAndReserved[7:0]`).
    - Use `uniformLightAndReserved[31:8]` (24-bit unsigned slot index, `INVALID_BIOME_SLOT_24 = 0xFFFFFFu`) for pooled `BiomePalette` addressing (`0..16,777,214` slots); when `biomePaletteSlot == 0xFFFFFFu`, `blit_voxel.slang` skips `uBiomePalette` reads or uses a shared default/un-tinted path.
- **Dual-PSO LOD Scaling & Dither Glue**:
  - In `passes/quad_setup.slang` (Stream 0 Voxel PSO): multiply section basis vectors `stepX/stepY/Z` (and fallback matrix scale + section AABB extent) by `float(1u << unpackSectionLod(meta))` and scale camera-inside-section bounds accordingly (`16.0 * scale`), keeping per-quad projection at 3 FMAs and preserving `QUAD_SETUP <= 64` VGPRs.
  - In `passes/quad_setup_general.slang` (Stream 1 General/Cutout PSO): scale section frustum/Hi-Z culling bounds by `float(1u << unpackSectionLod(meta))` for any non-LOD0 general geometry if present.
  - In `passes/blit_voxel.slang`: build directly on Stage 1's `float(1u << getSectionLod(meta))`-scaled direct axis-aligned ray-plane solver & `UNIFORM_VOXEL_PRIM` fast path and Stage 2's `uPrevLightHistory` Ping-Pong cache, adding blue-noise screen-space dither cross-fading across LOD overlap bands and `biomePaletteSlot == 0xFFFFFFu` sentinel handling without regressing Stage-1/2 fast paths, `BLIT_VOXEL <= 64` VGPRs, `0/0` spill, or `api/voxelc_api.slang` compatibility.

### FR-2: Unified `BlockStateDescriptorTable` & Micro-LOD V3 Continuity (`voxelc-core` + `voxelc-adapter`)
- **Single Source of Truth in `voxelc-core`**:
  - Introduce `BlockStateDescriptorTable` (indexed by dense palette ID) storing unified physical, rendering, and LOD metadata per block state:
    - `ModelPrototype`, 4-bit `lodProfileId` (`0..15`), `opaqueRatio`, `solidOpaque`, `aoSolid`, `lightBlocking`, `blocksMotion`, `lightEmission`, fluid kind/tint flags.
    - 6-direction Stream 0 `materialId` + biome tint flags.
    - Precomputed **`lodProxyMaterialId`** (derived from `Micro-LOD V3` profile + `solidifyPreblend` / `TINT_WATER` / atlas solid-color fallback) so `LOD 1..5` Stream 0 quads match `LOD 0` solid-promoted foliage/stained-glass brightness and color without black alpha-hole artifacts.
- **Adapter Resource-Reload Baking**:
  - `voxelc-adapter` populates `BlockStateDescriptorTable` once per resource/shader-pack reload (combining `BlockMaterialRegistry`, `VanillaModelPrototypeScanner`, `MicroLodGsonLoader`, and opaque coverage ratios from `voxelc-texture` `MacroBlockMaskBaker` / sprite alpha analysis after `dual_tier_texture_contract_p0_20261204` Phase 3/4 retires legacy fixed `CutoutAlphaMask`), replacing duplicated per-block classification logic across `SubchunkExtractor` and `PhysicalCutoutLodClassifier`.
- **Cohesive `LOD 0 <-> LOD 1..5` Promotion & Culling Rules**:
  - `CUBE_VOLUMETRIC` (e.g., leaves, mangrove roots): promoted to opaque 8B `QuadData` at `LOD 1..5` using `lodProxyMaterialId` (matching `Micro-LOD V3` `solidifyPreblend` visual tone).
  - `FLUID_TRANSLUCENT` (e.g., water) & `solidify`-enabled `CUBE_GLASS` (e.g., stained glass, ice): promoted to opaque 8B `QuadData` at `LOD 1..5` with `TINT_WATER` / proxy material tag (zero K-Buffer translucent overhead while remaining identifiable to shader packs).
  - Non-colliding `CROSS`, `CROP_GRID`, `PARTIAL_OVERLAY`, `FLAT_SHEET` clutter and un-solidified clear glass: culled at `LOD 1+` consistent with `Micro-LOD V3` terminal cull profiles.

### FR-3: Size-Class Slab Persistent Arena V3 & Pooled Auxiliaries (`voxelc-core`)
- **`2^n` Size-Class Slab Allocator**:
  - Implement `SizeClassSlabAllocator` managing `QUAD_DATA` and `STATIC_GENERAL_QUAD` pools with power-of-two size classes (`64..8,192` slots) over fixed-page slabs, guaranteeing $O(1)$ alloc/free and **zero external fragmentation** during sustained high-speed flight without GPU compaction passes.
  - Size total capacities adaptively from device VRAM (`AdaptiveParameterSolver` / `VmaBufferFactory`) for desktop IMR and mobile TBDR.
- **Decoupled Auxiliary Pools & LOD-Weighted Eviction**:
  - Size `LIGHT_GRID` (`5,832B`) and `BIOME_PALETTE` (`1,024B`) pools independently from `MAX_RESIDENT_SECTIONS` (`131,072`): allocate dedicated slots primarily for near-field `LOD 0` sections (reusing `FLAG_UNIFORM_LIGHT` when `18^3` light is uniform even at `LOD 0`), and assign `INVALID_LIGHT_SLOT` / `INVALID_BIOME_SLOT_24` on `LOD 1..5` bricks or when auxiliary pools are saturated.
  - Enforce high-water admission guards and LOD-weighted eviction priority (never allowing far/out-of-frustum `LOD 1..5` uploads to evict near/in-frustum `LOD 0` sections; return clean non-throwing status).
  - Retain `RingStagingBelt` coalesced transfers and `2ms` CPU / `75%` staging watermark dual-budget drains.
- **Stage-2 Temporal Modify-Stamp Invariant (`world_streaming_lod_v4` Handoff #3)**:
  - `VmaRegionArena` V3 MUST stamp `currFrame16` into **both** `geoModifyFrame16` and `lightModifyFrame16` (`SectionMeta.+28 packedModifyStamps`) on every initial upload, multi-slot (`> 8,192` quads) split slot write, `SizeClassSlabAllocator` / `17b ownerSlot` slot recycling, and Clipmap `LOD 0 <-> LOD 1..5` transition upload, and stamp `lightModifyFrame16` on light-only updates, guaranteeing zero stale `uPrevLightHistory` / `TemporalReproject` ghosting across recycled slots or LOD ring swaps.

### FR-4: Authoritative Event-Driven World Streaming & Velocity-Aware Scheduler (`voxelc-core` + Thin Adapter)
- **Retire Parasitic `SectionCompilerMixin` Ingestion & Patch-Loop Recovery**:
  - Replace `SectionCompilerMixin` extraction, `KNOWN_NON_EMPTY_SECTIONS`, and `VanillaVisibilityBridge` `MissingSectionVisitor` dirty-requeue loops with an authoritative `ChunkResidencyTable` driven exclusively by chunk load/unload and block/light dirty coordinate events (`onChunkLoaded`, `onChunkUnloaded`, `onSectionDirty`).
  - Silence vanilla `SectionRenderDispatcher` terrain compilation cleanly while VoxelC takeover is active, restoring via `requestAllSectionsRebuild()` when switching to `OFF` or `F10` Diff View.
- **Zero-Retention `long` Dirty Queue & Main-Thread Microsecond COW Slicing**:
  - Store only packed `long` section coordinates and dirty flags in pending queues (zero retained `RenderSectionRegion` snapshots on heap, eliminating 500ms+ G1GC pauses).
  - On the main thread under per-frame budget, perform `PalettedContainer.copy()` COW palette/index slice + light capture for top-priority dequeued sections, passing pure-Java `VoxelSectionSnapshot` DTOs (referencing `BlockStateDescriptorTable` IDs) to `voxelc-core` background workers.
- **Velocity-Aware Flight Scheduling & Coarse-Before-Fine**:
  - Score pending coordinates with camera position + velocity lookahead cone (`VelocityPredictor`); perform $O(1)$ lazy discard when coordinates fall outside retention bounds or `worldEpoch` advances.
  - Allow newly arrived distant chunks during high-speed flight to emit fast coarse `LOD 1..5` bricks immediately (Coarse-Before-Fine) to eliminate horizon holes while `LOD 0` upgrades asynchronously.
  - Maintain `VoxelCoptions.txt` conservative mesher thread budgeting (`3` default: `2` background + `1` priority) and 2D `(x, z)` column biome tint caching.

### FR-5: Multi-Scale Clipmap Voxel LOD Engine (`LOD 0..5`) & Smooth Transitions (`voxelc-core`)
- **Clipmap Spatial Pyramid**:
  - Maintain camera-centered Clipmap nodes (`16^3` macro-voxel bricks across `LOD 0..5`: `1m..32m`) covering `64–256` chunk render distances (extensible to `512+`).
  - Expose render distance, `lodDistanceScale`, and `>= 2`-chunk hysteresis ring widths via `TerrainConfig`, `voxelc-api`, and Web Inspector `/api/config`.
- **Surface-Preserving `MacroVoxelDownsampler` & `ClipmapLodMesher`**:
  - `2×2×2 → 1` recursive/hierarchical downsampling preserves air-exposed surface materials and outer silhouettes (preventing underground stone from swallowing surface grass/roofs/canopies) using `BlockStateDescriptorTable` + `Micro-LOD V3` promotion rules, feeding directly into `GreedyMesher` (6-direction bucketed Stream 0 `QuadData`).
- **Dithered Boundary Cross-Fade**:
  - Support brief ring overlap in transition bands with deterministic blue-noise screen-space dithering in `blit_voxel.slang` (zero translucent sorting cost).

### FR-6: Client-Side `.vclod` Disk Cache (LZ4 + 4-Layer SSD Wear Protection) (`voxelc-core`)
- **Region Format & Tech-Stack Governance**:
  - Document the verified LZ4 library coordinate and `.vclod` binary format in `conductor/tech-stack.md` and `gradle/libs.versions.toml` prior to implementation.
  - Store LZ4-compressed `16^3` macro-voxel bricks grouped by `(worldId, dimensionId, regionX, regionZ)` (`32×32` chunk regions) in `.vclod`, auto-invalidating/re-meshing when resource-pack `BlockStateDescriptorTable` digest changes.
- **Four-Layer SSD Wear Protection**:
  1. **Structural Hash Deduplication**: zero disk writes when revisiting cached terrain or applying minor edits whose macro-voxel hash is unchanged.
  2. **Write-Behind Batch Coalescing**: accumulate dirty bricks in memory and flush sequentially per `(regionX, regionZ)` on periodic timer (e.g., 20–30s), batch watermark (4–8 MiB), or world unload.
  3. **No Per-Chunk `fsync` + CRC32 Self-Healing**: treat `.vclod` as a regenerable read-through cache without `fsync` stalls; verify entries with CRC32 and silently discard/re-extract corrupted entries.
  4. **User Controls & Quota**: expose `diskLodCacheEnabled` toggle and `diskLodCacheMaxSizeMb` LRU region eviction cap.

### FR-7: 4-Port Cross-Loader Decoupling & Stateless `CameraView` Traversal (`voxelc-core` & `voxelc-adapter`)
- **4-Port Adapter Boundary (Extending Track A/C Foundation)**:
  - Build directly on the 4 pure-JDK ports in `dev.voxelc.api.host` (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort`) already established and wired by Track A and Track C (which retired the 5 legacy ports), wiring COW `VoxelSectionSnapshot` extraction and `BlockStateDescriptorTable` baking so all streaming, descriptor tables, Clipmap LOD, `.vclod` cache, visibility traversal, and Arena V3 live strictly in pure-Java `voxelc-core`, minimizing surface area for future NeoForge / Forge / 1.20.1 ports.
- **Stateless `CameraView` Parameterization**:
  - Parameterize `SectionVisibilityTraverser` (34 KB 3D bitset octant-monotonic BFS + 0-quad CPU-only occluders + `cameraInsideSolid` bypass + SIMD frustum culler) and `SectionSortOrder` over a stateless `CameraView` descriptor (view kind, frustum planes, camera position, allowed LOD mask, `bfsMaxDistance`), enabling primary perspective views and future orthographic shadow/reflection views to share the same Arena and Clipmap tree with zero per-frame heap allocation.

## 3. Non-Functional Requirements
- **Strict Module Isolation (`AGENTS.md`)**: `voxelc-api` JDK 25 stdlib only; `voxelc-texture` Vulkan/MC-free; `voxelc-shader-compiler` Vulkan-free; `voxelc-core` zero `net.minecraft.*`, `com.mojang.*`, Fabric API, `dev.voxelc.adapter.*`, `dev.voxelc.texture.*`, `voxelc-agent`, or `io.github.refux.slang.*` dependencies.
- **File Cohesion & Duplication**: Keep new and refactored Java and Slang modules single-purpose and cohesive (no hard file line-count cap; `>= 800` lines surfaced via `build/reports/atlas/large-files.md` soft review warning); 6-module `npx jscpd` across Java + Slang stays `< 3%`.
- **Shader Static Metrics & Occupancy Gate**: `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` / `sm_86`) maintains `0/0` register spills across all compute passes and preserves authoritative register ceilings (hot passes `ptxas <= 76`, live ISA `/api/shader-isa <= 64` target, `RASTER_TRANSLUCENT <= 96`).
- **Zero Per-Frame GC**: Hot-path visibility traversal, Clipmap active-set updates, `CameraView` dispatch, COW dequeue, and staging writes perform zero per-frame heap allocations.
- **Portability**: Pure Vulkan 1.2+ compute pipeline benefiting desktop IMR and mobile TBDR equally.

## 4. Acceptance Criteria
1. `PrimId` (17b slot / 13b local), 64B `SectionMeta` (3b LOD + preserved Stage-2 `+28 packedModifyStamps` + `lightGridSlot` sentinel + 24b `biomePaletteSlot` in `+60[31:8]`), `v2_types.slang`, `quad_setup.slang` (basis-vector `1<<lod` scaling), `quad_setup_general.slang`, and `blit_voxel.slang` (dither + sentinel fallback preserving Stage-1 ray-plane solver & Stage-2 `uPrevLightHistory`) pass all Java serialization, multi-slot splitting (`> 8,192` quads), SPIR-V 1.5 contract tests, and `ShaderStaticMetricsReportTest` (`0/0` spill + VGPR ceilings).
2. `BlockStateDescriptorTable` unifies physical/material/Micro-LOD V3 properties in `voxelc-core`, and `MacroVoxelDownsampler` preserves canopy/stained-glass/water continuity across `LOD 0 <-> LOD 1..5` while culling non-colliding clutter and un-solidified clear glass.
3. `SizeClassSlabAllocator` sustains 100,000+ randomized alloc/free flight cycles with `0` external fragmentation, $O(1)$ operations, decoupled auxiliary pools, non-throwing LOD-weighted high-water eviction, and exact `SectionMeta.+28 packedModifyStamps` stamping across `17b` multi-slot splits, slot recycling, and Clipmap LOD swaps (zero temporal ghosting in `F8 TEMPORAL_REUSE`).
4. `WorldStreamingScheduler` + `ChunkResidencyTable` pass unit/stress tests for zero-retention `long` dirty queues, COW `PalettedContainer.copy()` slicing, velocity-cone flight prediction, `worldEpoch` isolation, Coarse-Before-Fine scheduling, and zero permanent section loss (with `SectionCompilerMixin` parasitic extraction & `MissingSectionVisitor` removed).
5. `ClipmapLodManager` and stateless multi-`CameraView` `SectionVisibilityTraverser` pass unit tests for `LOD 0..5`, `>= 2`-chunk hysteresis, perspective + orthographic traversal, and zero per-frame allocations.
6. `.vclod` + LZ4 disk cache passes round-trip, structural-hash zero-write revisit, write-behind batch coalescing, CRC32 self-healing, and LRU quota eviction tests.
7. `./gradlew build` across all 6 modules (`voxelc-api`, `voxelc-texture`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`), `ShaderStaticMetricsReportTest`, 6-module `npx jscpd < 3%`, `./gradlew gpuSmoke`, and real-GPU `./gradlew :voxelc-adapter:runClientVvl` / `runClientWithAgent` + `./gradlew liveGpuCheck` (64–256 chunk render distance, high-speed elytra/creative flight, dense jungle + underground caves, `.vclod` persistence across reconnect, `F8 TEMPORAL_REUSE` zero ghosting across LOD transitions, `F10` mode switching) pass cleanly.

## 5. Out of Scope
- Implementing actual shader-pack shadow or planar reflection render passes (only stateless `CameraView` culling/dispatch hooks are provided).
- Server-side world generation hooking or offline cross-dimension pre-generation.
- Multi-loader Gradle project restructuring for NeoForge / Forge / 1.20.1 (prepared via `voxelc-core` sinking and 4-port decoupling only).
