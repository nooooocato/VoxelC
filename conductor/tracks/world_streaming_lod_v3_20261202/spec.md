# Specification: Autonomous World Streaming, Arena V3, Clipmap Voxel LOD & 4-Port Cross-Loader Decoupling

## 1. Overview
This track performs a unified architectural overhaul of VoxelC's world ingestion, asynchronous streaming, persistent GPU memory allocation, multi-scale voxel LOD, client-side disk caching, and cross-loader boundaries:
- Sever parasitic dependence on Minecraft's `SectionCompiler` and `LevelRenderer.visibleSections()`, replacing it with **pure event-driven dirty tracking + main-thread microsecond Copy-on-Write (COW) slicing** so VoxelC coexists conflict-free with threading and chunk optimization mods (C2ME, Noisium, ScalableLux, etc.).
- Sink world streaming, Clipmap LOD management, local `.vclod` disk persistence, stateless multi-camera culling, and Size-Class Slab Arena V3 cleanly into pure-Java **`voxelc-core`** (zero `net.minecraft.*` / Fabric API dependencies), thinning `voxelc-adapter` into a 4-port platform glue layer ready for future NeoForge / Forge / 1.20.1 support.
- Preserve 64-bit `visBuffer` bandwidth and VGPR footprint while rebalancing 32-bit `PrimId`, decoupling pooled `LightGrid`/`BiomePalette` slots, and enabling 3-bit LOD scaling to support **64–256 chunk render distances (with 512+ headroom)**, high-speed flight prediction, and client-side `.vclod` disk caching.

*(Note: Builds on the completed baselines of `native_visibility_compute_opt_20261202` and `physical_cutout_lod_20261202`.)*

## 2. Functional Requirements

### FR-1: GPU Binary Contract Evolution (`PrimId`, `SectionMeta` & Pooled Auxiliaries)
- **32-bit `PrimId` Rebalance** (`PrimId.java` & `v2_types.slang`):
  - `[31:30]` `streamType` (2b): `0 = Static Voxel 8B`, `1 = Static General 80B`, `2 = Dynamic General 80B`, `3 = Reserved`.
  - `[29:13]` `ownerSlot` (17b): supports up to **`131,072`** logical section/brick slots (covering 32-chunk full LOD 0 plus 256–512 chunk Clipmap LOD).
  - `[12:0]` `localIndex` (13b): up to **`8,192`** static primitives per logical slot; sections exceeding `8,192` quads in Stream 0 or Stream 1 are transparently split by CPU uploaders across adjacent logical `ownerSlot` entries with zero shader branches.
- **`SectionMeta` Evolution (preserving `std430 ArrayStride = 48`)**:
  - Expand `lodAndFlags` LOD field from `[1:0]` (2b) to `[2:0]` (3b, supporting **`LOD 0..7`**, primary `LOD 0..5` for `1m, 2m, 4m, 8m, 16m, 32m` voxel scales); shift `active` and `hasTranslucent` flags accordingly and update SPIR-V contract assertions.
  - Decouple `LightGrid` (5,832B) and `BiomePalette` (1,024B) from 1:1 `sectionSlot` binding via pooled auxiliary indices (with `INVALID_SLOT = 0xFFFFFFFFu` sentinel): only near-field `LOD 0` sections allocate dedicated smooth `LightGrid`/`BiomePalette` slots, while far-field and `LOD >= 1` bricks use baked/simplified shading or shared defaults, saving ~100+ MiB VRAM and >75% far-field upload bandwidth.
- **Minimal Decoupled Shader Glue** (transparent to `voxelc_api.slang` shader pack SDK):
  - Update `v2_types.slang` `PrimId` and `SectionMeta` helpers.
  - Multiply Stream 0 `pos`/`size` by `float(1u << unpackSectionLod(g_Meta))` in `quad_setup.slang` (and scale frustum/Hi-Z section bounds accordingly).
  - Support fallback lighting/mipmap sampling in `blit_voxel.slang` when `lightGridSlot == INVALID_SLOT`, plus blue-noise screen-space dither cross-fading across LOD overlap bands.

### FR-2: Size-Class Slab Persistent Arena V3 (`voxelc-core`)
- **`2^n` Size-Class Slab Allocator** (replacing `RegionArenaAllocator`'s single `TreeMap` variable-fit allocator):
  - Manage `QUAD_DATA` and `STATIC_GENERAL_QUAD` pools with power-of-two size classes (`64..8192` slots) / fixed-page slabs, guaranteeing $O(1)$ alloc/free and **zero external fragmentation** during sustained high-speed flight without GPU compaction passes.
  - Size pool capacities dynamically against available device VRAM (adaptive for desktop IMR and mobile TBDR).
- **High-Water Guard & LOD-Weighted Eviction**:
  - Differentiate `LOD 0` vs `LOD 1..5` eviction priority; high-water admission guards prevent far/out-of-frustum uploads from evicting near/in-frustum `LOD 0` nodes and reject gracefully without throwing exceptions.
- **Dual-Budget Staging Inheritance**:
  - Retain `RingStagingBelt` coalesced transfers and `2ms` CPU / `75%` staging watermark dual-budget drains adapted for V3 pooled buffers.

### FR-3: Autonomous Event Streaming & Velocity-Aware Flight Scheduler (`voxelc-core` + Thin Adapter)
- **Retire `SectionCompilerMixin` Parasitic Ingestion**:
  - Listen solely to official loader chunk load/unload and block/light dirty coordinate events (`onChunkLoaded`, `onChunkUnloaded`, `onSectionDirty`).
  - Silence vanilla `SectionRenderDispatcher` terrain compilation while VoxelC takeover is active (zero duplicate traversal/meshing), restoring via `allChanged()` on switch to `OFF` or `F10` Diff.
- **Main-Thread Microsecond COW Slicing & Lazy Coordinate Queue**:
  - Store only compact `long` coordinates and dirty masks in pending queues (zero retained snapshots).
  - On the main thread under per-frame budget, invoke `PalettedContainer.copy()` (COW slice) + light capture for top-priority dequeued sections, passing pure DTO `VoxelSectionSnapshot` payloads to `voxelc-core` workers.
- **High-Speed Flight Streaming**:
  - Score pending coordinates using camera position + velocity lookahead prediction cone; $O(1)$ lazy-discard coordinates that fall behind retention bounds.
  - **Coarse-Before-Fine**: allow distant newly arrived chunks during fast flight to display fast coarse LOD bricks (`<5 us`) immediately to prevent horizon holes before asynchronously upgrading to `LOD 0`.

### FR-4: Multi-Scale Clipmap Voxel LOD Engine (`LOD 0..5`) & Smooth Transitions (`voxelc-core`)
- **Clipmap Spatial Pyramid & User Controls**:
  - Maintain camera-centered Clipmap nodes (`16^3` macro-voxel bricks at `1m..32m` scales covering 64–256 chunks, extensible to 512+).
  - Expose render distance, `lodDistanceScale`, and hysteresis ring widths (>=2-chunk hysteresis gap to prevent boundary flickering) via `TerrainConfig`, `voxelc-api`, and Web Inspector `/api/config`.
- **Surface-Preserving Physical Downsampling**:
  - `2x2x2 -> 1` downsampling prioritizes air-exposed surface materials and outer silhouettes (preventing underground stone from swallowing grass/roofs).
  - Reuse `physical_cutout_lod` physical classification: merge high-fill volumetric foliage into opaque 8B `QuadData`, cull thin non-colliding clutter at `LOD 1+`, and emit far `LOD 1..5` water as opaque 8B `QuadData` tagged with `TINT_WATER` (zero K-Buffer translucent overhead while remaining identifiable to shader packs for water reflections/fog).
  - Feed `LOD 1..5` bricks directly through `GreedyMesher` into `QuadData`.
- **Dithered Boundary Cross-Fade**:
  - Briefly overlap adjacent LOD rings in the transition band using deterministic blue-noise screen-space dithering in `blit_voxel.slang` with zero translucent sorting cost.

### FR-5: Client-Side `.vclod` Disk Cache (LZ4 + SSD-Safe Write-Behind) (`voxelc-core`)
- **Region File Format & Compression**:
  - Store LZ4-compressed `16^3` macro-voxel bricks (material palette + compact indices + baked light/biome) grouped by `(worldId, dimensionId, regionX, regionZ)` (32x32 chunk regions) in `.vclod` files, automatically re-meshing when resource packs or shader packs change.
  - Document the LZ4 library dependency and `.vclod` format in `conductor/tech-stack.md` and `gradle/libs.versions.toml` prior to implementation.
- **Four-Layer SSD Wear Protection**:
  1. **Structural Hash Deduplication**: zero disk writes when revisiting cached terrain or applying minor non-LOD edits whose macro-voxel hash is unchanged.
  2. **Write-Behind Batch Coalescing**: accumulate dirty bricks in memory and flush grouped sequentially by `(regionX, regionZ)` on a periodic timer (e.g., 20–30s), batch watermark (4–8 MiB), or world unload.
  3. **No Per-Chunk `fsync` + CRC32 Self-Healing**: treat `.vclod` as a regenerable read-through cache without `SYNC`/`fsync` stalls; validate entries with CRC32 and silently discard/re-extract corrupted entries.
  4. **User Controls & Quota**: expose `diskLodCacheEnabled` toggle and `diskLodCacheMaxSizeMb` LRU region eviction cap.

### FR-6: Thin 4-Port Adapter Decoupling & Stateless Multi-Camera Culling (`voxelc-core` & `voxelc-adapter`)
- **4-Port Adapter Boundary**:
  - Keep all streaming, Clipmap LOD, disk cache, visibility traversal, and Arena V3 logic in pure-Java `voxelc-core`.
  - Consolidate `voxelc-adapter` behind 4 clean platform ports (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort`) to minimize surface area for future NeoForge / Forge / 1.20.1 ports.
- **Stateless `CameraView` Parameterization**:
  - Parameterize `SectionVisibilityTraverser` and `SectionSortOrder` over a stateless `CameraView` descriptor (view kind, frustum planes, camera position, allowed LOD mask, max distance) so primary views run `15-bit BFS + frustum + Two-Phase Hi-Z` while future shadow/reflection orthographic views can reuse the same Arena and LOD tree with zero refactoring.

### FR-7: Cross-Track Architecture Audit & Shared Foundation Hardening (Phase 6)
- **Unified Three-Track Consolidation**:
  - Review the combined surface of `native_visibility_compute_opt_20261202`, `physical_cutout_lod_20261202`, and `world_streaming_lod_v3_20261202`, extracting shared low-level foundations (degradable JDK 25 Vector API SIMD kernels, `VoxelSectionSnapshot` DTOs, physical block classification, 4-port adapter boundaries, and Arena V3 pool abstractions).
  - Retire transitional compatibility shims and duplicated helpers so module boundaries (`AGENTS.md`), `< 600`-line file cohesion, and `< 3%` `npx jscpd` duplication hold across the entire repository.

### FR-8: Native Visibility & Autonomous Streaming / Arena V3 Integration (Phase 7)
- **Zero-Loss High-Throughput Residency & Visibility**:
  - Unify `native_visibility_compute_opt_20261202`'s 256-bit Vector API visibility graph, 33.5 KB camera-centered 3D bitset octant-monotonic BFS, 8-wide SIMD batch frustum culler, 0-quad CPU-only opaque occluder index, and physical `cameraInsideSolid` cave bypass with V3's 131,072-slot `PrimId`, `2^n` fragmentation-free Slab Arena, and autonomous event-driven streaming.
  - Retire passive `SectionCompiler` dirty-recovery heuristics (`MissingSectionVisitor` dirty-guessing) in favor of V3's authoritative chunk residency table, guaranteeing sustained high-throughput streaming with zero permanent section loss above or below ground.

### FR-9: Physical Cutout LOD & Clipmap Voxel LOD Deep Integration (Phase 8)
- **Seamless Foliage, Cutout & Far-Water LOD Continuity**:
  - Integrate `physical_cutout_lod_20261202`'s physical cutout classification and mip-level opaque promotion rules directly into V3's `MacroVoxelDownsampler`, `ClipmapLodMesher`, and `blit_voxel.slang` blue-noise dithered cross-fade rings.
  - Validate visual and bandwidth continuity across `LOD 0 -> LOD 1..5` transitions (zero canopy disappearance, zero boundary flicker, and low memory bandwidth across desktop IMR and mobile TBDR).
  - Prepare joint final `/conductor-review` and co-archiving of `native_visibility_compute_opt_20261202` and `world_streaming_lod_v3_20261202` upon completion.

## 3. Non-Functional Requirements
- **Strict Module Isolation (`AGENTS.md`)**: `voxelc-core` imports zero `net.minecraft.*`, `com.mojang.*`, or Fabric API types; all new and refactored Java files remain cohesive and `< 600` lines.
- **Zero Per-Frame GC**: Hot-path culling, Clipmap active-set updates, `CameraView` dispatch, and staging writes perform zero per-frame heap allocations.
- **Portability**: Pure Vulkan 1.2+ compute pipeline benefitting desktop IMR and mobile TBDR GPUs equally; no hardware rasterization fallback.
- **Quality Gates**: Full GPU-free `./gradlew build` green across all 5 modules, updated SPIR-V `ArrayStride` contract checks passing, and `npx jscpd` duplication `< 3%`.

## 4. Acceptance Criteria
1. `PrimId` (17b slot / 13b local), `SectionMeta` (3b LOD + pooled auxiliary indices), `v2_types.slang`, `quad_setup.slang`, and `blit_voxel.slang` pass all Java serialization, multi-slot splitting (>8,192 quads), and SPIR-V 1.5 contract tests.
2. Size-Class Slab Arena V3 sustains 100,000+ randomized alloc/free cycles simulating high-speed flight with 0 external fragmentation, $O(1)$ operations, and non-throwing high-water eviction guards.
3. `WorldStreamingScheduler` passes unit tests for compact `long` dirty queues, velocity-cone prediction, behind-camera lazy discard, `worldEpoch` isolation, and Coarse-Before-Fine scheduling with zero references to `SectionCompilerMixin` or `LevelRenderer.visibleSections()`.
4. `ClipmapLodManager` and `MacroVoxelDownsampler` pass unit tests for `LOD 0..5` scales, hysteresis anti-flicker, surface-preserving downsampling, opaque `TINT_WATER` marking, and stateless multi-`CameraView` (perspective + orthographic shadow frustum) traversal.
5. `.vclod` + LZ4 disk cache passes round-trip, hash-deduplicated zero-write revisit, write-behind batch coalescing, CRC32 corruption recovery, and LRU quota eviction tests.
6. `./gradlew build` and `npx jscpd < 3%` pass across all 5 modules, and real-GPU `:voxelc-adapter:runClient` validates 64–256 chunk render distances and high-speed flight.

## 5. Out of Scope
- Implementing actual shader-pack shadow or planar reflection render passes (only stateless `CameraView` culling/dispatch hooks are provided).
- Server-side world generator hooking or offline cross-dimension pre-generation (far LODs come exclusively from client-visited `.vclod` regions and server-sent loaded chunks).
- Multi-loader Gradle project restructuring or OpenGL-Vulkan interop backends for 1.20.1 / NeoForge / Forge (prepared via `voxelc-core` sinking and 4-port separation only).
