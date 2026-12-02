# Implementation Plan: Autonomous World Streaming, Arena V3, Clipmap Voxel LOD & 4-Port Cross-Loader Decoupling

## Phase 1: GPU Binary Contract Evolution & Minimal Shader Glue (FR-1)

- [ ] Task: Update `PrimId`, `SectionMetaLayout`, and `FrameUniformsLayout` for 17-bit slot addressing & 3-bit LOD
  - [ ] Write failing unit tests in `voxelc-core` validating `PrimId` (`2b stream | 17b ownerSlot [0..131,071] | 13b localIndex [0..8,191]`), `SectionMetaLayout` 3-bit `LOD 0..7` + independent `lightGridSlot` / `biomePaletteSlot` (`INVALID_SLOT = -1`) preserving `BYTE_SIZE = 48`, and `FrameUniformsLayout` (`MAX_RESIDENT_SECTIONS = 131_072`)
  - [ ] Implement updated bitfield codecs and constants in `PrimId`, `SectionMetaLayout`, `FrameUniformsLayout`, and `TerrainConfig`
  - [ ] Run `./gradlew :voxelc-core:test` to verify Java binary layout tests pass

- [ ] Task: Update `v2_types.slang`, `quad_setup.slang`, and `blit_voxel.slang` with LOD scaling & fallback shading
  - [ ] Write/update failing SPIR-V contract tests (`AllPassesSpirvContractTest`, `GeometryLayoutsTest`) verifying updated `PrimId` bitmasks, `SectionMeta` 48B `ArrayStride`, LOD coordinate scaling in `quad_setup.slang`, and `lightGridSlot == 0xFFFFFFFFu` baked-light/dither path in `blit_voxel.slang` (preserving `voxelc_api.slang` SDK surface)
  - [ ] Update `v2_types.slang`, `quad_setup.slang`, `quad_setup_common.slang`, and `blit_voxel.slang` to compile cleanly to SPIR-V 1.5
  - [ ] Run `./gradlew :voxelc-core:test` to verify all shader & SPIR-V contract tests pass

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 2: Size-Class Slab Arena V3 & Pooled Auxiliaries (FR-2)

- [ ] Task: Implement `SizeClassSlabAllocator` (`2^n` bucketing) and adaptive VRAM capacity sizing
  - [ ] Write failing unit & stress tests in `voxelc-core` verifying $O(1)$ power-of-two slab allocation/freeing, zero external fragmentation across 100,000+ randomized alloc/free flight cycles, and decoupled `VmaBufferFactory` auxiliary pool specs (`LIGHT_GRID` / `BIOME_PALETTE` sized independently from `maxResidentSections`)
  - [ ] Implement `SizeClassSlabAllocator` and update `VmaBufferFactory` / `AdaptiveParameterSolver` for decoupled pool sizing
  - [ ] Run `./gradlew :voxelc-core:test` to verify allocator tests pass

- [ ] Task: Upgrade `VmaRegionArena` to V3 (multi-slot splitting, pooled `LightGrid`/`BiomePalette`, LOD-weighted eviction)
  - [ ] Write failing unit tests in `voxelc-core` covering transparent multi-slot splitting for sections exceeding `8,192` quads, optional `LightGrid`/`BiomePalette` slot allocation (`LOD 0` near-field vs `LOD >= 1` shared/omitted), and high-water priority eviction protecting near/in-frustum `LOD 0` nodes
  - [ ] Refactor `VmaRegionArena` and `SectionUploadController` / `RingStagingBelt` integration to support multi-slot section descriptors, pooled auxiliary slots, and clean non-throwing rejection
  - [ ] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify Arena V3 tests pass

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 3: Autonomous World Streaming, Stateless `CameraView` & 4-Port Adapter Decoupling (FR-3 & FR-6)

- [ ] Task: Parameterize `SectionVisibilityTraverser` & `SectionSortOrder` with stateless `CameraView` in `voxelc-core`
  - [ ] Write failing unit tests verifying stateless `CameraView` traversal for primary perspective views (15-bit cave BFS + near-camera guarantees + LOD bypass) and auxiliary orthographic/reflection views (frustum + LOD mask without primary BFS mutation)
  - [ ] Refactor `SectionVisibilityTraverser` and `SectionSortOrder` in `voxelc-core` to accept `CameraView` with zero per-frame heap allocation
  - [ ] Run `./gradlew :voxelc-core:test` to verify multi-view visibility tests pass

- [ ] Task: Implement pure-Java `WorldStreamingScheduler` & `VoxelSectionSnapshot` pipeline in `voxelc-core`
  - [ ] Write failing unit tests covering compact `long` dirty coordinate queue (zero snapshot retention), velocity-cone predictive priority scoring, $O(1)$ stale behind-camera discard, `worldEpoch` invalidation, and Coarse-Before-Fine placeholder scheduling
  - [ ] Implement `WorldStreamingScheduler`, `VelocityPredictor`, and `VoxelSectionSnapshot` DTO + meshing orchestration in `voxelc-core`
  - [ ] Run `./gradlew :voxelc-core:test` to verify scheduler tests pass

- [ ] Task: Thin `voxelc-adapter` to 4 pure ports (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort`) & retire `SectionCompilerMixin`
  - [ ] Write failing adapter unit tests for event-driven chunk load/unload/dirty tracking, main-thread budgeted COW `PalettedContainer.copy()` snapshot slicing, and `SectionRenderDispatcher` compile silencing / F10 Diff restoration
  - [ ] Refactor `voxelc-adapter` behind the 4 ports, remove `SectionCompilerMixin` parasitic extraction and `LevelRenderer.visibleSections()` dependencies, and wire `WorldStreamingScheduler`
  - [ ] Run `./gradlew test` across all modules to verify green tests

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 4: Multi-Scale Clipmap Voxel LOD Engine (`LOD 0..5`) & Smooth Transitions (FR-4)

- [ ] Task: Implement Clipmap spatial pyramid (`LOD 0..5`), hysteresis rings, and runtime config controls
  - [ ] Write failing unit tests covering `LOD 0..5` ring bounds (`1m..32m`), `lodDistanceScale` tuning, `>= 2`-chunk hysteresis anti-flicker, and `voxelc-api` / `TerrainConfig` / `voxelc-agent` `/api/config` control exposure
  - [ ] Implement `ClipmapLodManager` in `voxelc-core` and expose LOD distance/quality controls through `voxelc-api`, `voxelc-adapter`, and `voxelc-agent`
  - [ ] Run `./gradlew :voxelc-core:test :voxelc-agent:test` to verify Clipmap & config tests pass

- [ ] Task: Implement surface-preserving physical downsampler & dithered LOD boundary cross-fade
  - [ ] Write failing unit tests verifying `2x2x2 -> 1` downsampling preserves air-exposed surface materials, promotes high-fill foliage (`physical_cutout_lod` rules) to opaque 8B `QuadData`, culls non-colliding clutter at `LOD 1+`, marks far water with `TINT_WATER` opaque `QuadData`, and generates valid `GreedyMesher` bricks
  - [ ] Implement `MacroVoxelDownsampler` + `ClipmapLodMesher` in `voxelc-core` and wire LOD cross-fade overlap & dither parameters into `SectionVisibilityTraverser` / `blit_voxel.slang`
  - [ ] Run `./gradlew test` to verify LOD generation and shader contract tests pass

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 5: `.vclod` Disk Cache (LZ4 + SSD-Safe Write-Behind) & Final Quality Gates (FR-5)

- [ ] Task: Document LZ4 dependency & `.vclod` specification in `tech-stack.md` and `gradle/libs.versions.toml`
  - [ ] Update `conductor/tech-stack.md` with dated note and add verified LZ4 library coordinate to `gradle/libs.versions.toml` and `voxelc-core/build.gradle`
  - [ ] Verify `./gradlew :voxelc-core:dependencies` resolves cleanly

- [ ] Task: Implement `.vclod` 32x32 region disk cache with 4-layer SSD wear protection (`voxelc-core`)
  - [ ] Write failing unit tests covering `(worldId, dimensionId, regionX, regionZ)` `.vclod` read/write round-trips, LZ4 brick compression, structural-hash deduplication (0 bytes written on unchanged revisits), Write-Behind batched flushing, CRC32 corruption self-healing, and `diskLodCacheEnabled` / `diskLodCacheMaxSizeMb` LRU eviction
  - [ ] Implement `VclodRegionStore`, `VclodCodec`, and `WriteBehindCacheFlusher` in `voxelc-core`, and connect read-through / write-behind hooks to `WorldStreamingScheduler` & `HostWorldPort`
  - [ ] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify disk cache tests pass

- [ ] Task: Full Quality Gate & Real-GPU Ultra-Far / High-Speed Flight Verification
  - [ ] Run `./gradlew build` across all 5 modules (`voxelc-api`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`)
  - [ ] Run `npx jscpd voxelc-api voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify `< 3%` duplication; audit all new/modified Java files stay `< 600` lines
  - [ ] Run `./gradlew :voxelc-adapter:runClient` for real-GPU verification (64–256 chunk render distance, elytra/creative high-speed flight, `.vclod` persistence across reconnect, F8/F10 mode switching)

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 6: Cross-Track Architecture Audit & Shared Foundation Hardening (FR-7)

- [ ] Task: Audit all three tracks (`native_visibility_compute_opt_20261202`, `physical_cutout_lod_20261202`, `world_streaming_lod_v3_20261202`) and design unified consolidation blueprint
  - [ ] Inventory overlapping abstractions across visibility, SIMD kernels, physical block classification, snapshots, Arena V3 pools, and 4-port adapter boundaries; document the consolidation map
  - [ ] Extract shared primitives into cohesive `voxelc-core` packages, retire transitional shims, and verify every modified/new Java file remains `< 600` lines with zero boundary violations (`AGENTS.md`)
  - [ ] Run `./gradlew build` and `npx jscpd` (`--threshold 3`) to verify green tests and `< 3%` duplication

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 7: Native Visibility & Autonomous Streaming / Arena V3 Integration — High Throughput, Zero Section Loss (FR-8)

- [ ] Task: Integrate native visibility (Vector API flood-fill, 3D bitset octant-monotonic BFS, SIMD batch frustum, 0-quad CPU occluders, `cameraInsideSolid` bypass) with Arena V3 & `WorldStreamingScheduler`
  - [ ] Write failing integration & stress tests verifying 131,072-slot zero-fragmentation residency, 0-quad CPU-only occluder integration, `cameraInsideSolid` underground cave visibility, and zero permanent section loss across rapid 32–128 chunk flight without passive `SectionCompiler` dirty-recovery loops
  - [ ] Retire legacy passive dirty-recovery shims, wire authoritative residency state directly with `SectionVisibilityTraverser` (`CameraView`), and validate high-throughput zero-hole streaming in headless tests and `:voxelc-adapter:runClient`
  - [ ] Run `./gradlew build` and `npx jscpd` (`--threshold 3`) to verify all gates pass

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 8: Physical Cutout LOD & Clipmap Voxel LOD Deep Integration + Joint Archive Readiness (FR-9)

- [ ] Task: Integrate `physical_cutout_lod_20261202` physical classification & mip opaque promotion into V3 `ClipmapLodMesher` & `blit_voxel.slang`
  - [ ] Write failing unit & shader contract tests verifying seamless `LOD 0 -> LOD 1..5` canopy/foliage/cutout promotion, opaque `TINT_WATER` far-water continuity, blue-noise cross-fade transitions, and zero canopy loss in dense jungle biomes
  - [ ] Wire physical cutout LOD rules end-to-end across `MacroVoxelDownsampler`, `ClipmapLodMesher`, and `blit_voxel.slang`, and validate on real GPU via `:voxelc-adapter:runClient` (32–256 chunk jungle & underground flight)
  - [ ] Run full `./gradlew build` and `npx jscpd` (`--threshold 3`), then run joint `/conductor-review` across `native_visibility_compute_opt_20261202` and `world_streaming_lod_v3_20261202` before co-archiving both tracks

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)
