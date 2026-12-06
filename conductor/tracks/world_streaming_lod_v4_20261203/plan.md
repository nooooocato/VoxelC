# Implementation Plan: Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD (with Micro-LOD V3 Continuity) & 4-Port Cross-Loader Decoupling (`v4`)

> **Prerequisite:** Execute as Priority 4 after Tracks A–E (`convergence_cutover_and_deadcode_sweep_20261205`), `stage1_tile_dispatch_and_blit_opt_20261206` (Dual `visBufferRing`, `8x8 TILE_CLASSIFY`, LOD-scaled direct axis-aligned `BLIT_VOXEL` solver), `stage2_temporal_substrate_and_light_cache_20261206` (`176B TemporalUniforms`, `SectionMeta.+28 packedModifyStamps`, `uLightHistory` Ping-Pong cache), and `dual_tier_texture_contract_p0_20261204` (Phase 3/4 `voxelc-texture` KTX2 & `MacroBlockMaskBaker`).

## Phase 1: GPU Binary Contract Evolution on 64B `SectionMeta` & Dual-PSO LOD Scaling (FR-1)

- [ ] Task: Rebalance `PrimId` (17b slot / 13b local) and wire 64B `SectionMeta` V4 fields (`biomePaletteSlot`, `LOD 0..7`) in `voxelc-core` while preserving Stage-2 `+28 packedModifyStamps`
  - [ ] Write failing unit tests in `voxelc-core` (`GeometryLayoutsTest`, `PrimIdTest`, `ViewportSizingTest`) validating `PrimId` (`2b streamType | 17b ownerSlot [0..131,071] | 13b localIndex [0..8,191]`), Stream 2 unchanged 30-bit `dynamicIndex`, `FrameUniformsLayout.MAX_RESIDENT_SECTIONS = 131_072`, and 64B `SectionMetaLayout` (`LOD_MASK = 0x7` for `0..7`, preserved `+28 packedModifyStamps`, `INVALID_LIGHT_SLOT = -1`, `uniformLightAndReserved[31:8]` 24-bit `biomePaletteSlot` with `INVALID_BIOME_SLOT_24 = 0xFFFFFF`)
  - [ ] Implement updated `PrimId`, `SectionMetaLayout` 24-bit `biomePaletteSlot` pack/unpack helpers (preserving `+28 packedModifyStamps`), `FrameUniformsLayout`, and `TerrainConfig` LOD/streaming settings in `voxelc-core`
  - [ ] Run `./gradlew :voxelc-core:test` to verify Java binary layout tests pass

- [ ] Task: Update `v2_types.slang`, `quad_setup.slang`, `quad_setup_general.slang`, and `blit_voxel.slang` for LOD scaling, pooled biome sentinel, and dither cross-fade (preserving Stage-1 solver & Stage-2 temporal reprojection)
  - [ ] Write failing SPIR-V contract tests (`AllPassesSpirvContractTest`, `SlangCommonLibraryContractTest`, `TemporalReprojectShaderContractTest`) verifying 17b/13b `PrimId` bitmasks (with `temporal_reproject.slang` inheriting `v2_types.slang` helpers cleanly), 64B `SectionMeta` (`ArrayStride = 64`, `+28 packedModifyStamps`), `stepX/Y/Z * float(1u << lod)` scaling in `quad_setup.slang`, LOD AABB scaling in `quad_setup_general.slang`, `biomePaletteSlot == 0xFFFFFFu` fallback, and blue-noise LOD cross-fade dither in `blit_voxel.slang` (preserving Stage-1 `getSectionLod(meta)` ray-plane solver, Stage-2 `uPrevLightHistory`, and `api/voxelc_api.slang`)
  - [ ] Implement shader updates across `common/v2_types.slang`, `common/quad_setup_common.slang`, `passes/quad_setup.slang`, `passes/quad_setup_general.slang`, and `passes/blit_voxel.slang`
  - [ ] Run `./gradlew :voxelc-core:test` and `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_86`) to verify SPIR-V contracts, `0/0` spill, and VGPR ceilings (`QUAD_SETUP <= 64`, `BLIT_VOXEL <= 64`)

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 2: Unified `BlockStateDescriptorTable` & Size-Class Slab Arena V3 (FR-2 & FR-3)

- [ ] Task: Implement `BlockStateDescriptorTable` in `voxelc-core` and unify `voxelc-adapter` block/Micro-LOD V3 baking
  - [ ] Write failing unit tests in `voxelc-core` and `voxelc-adapter` covering dense palette ID indexing, unified physical/render/Micro-LOD V3 properties (`ModelPrototype`, `lodProfileId`, `opaqueRatio`, `solidOpaque`, `aoSolid`, `lightBlocking`, `blocksMotion`, fluid/tint flags), and precomputed `lodProxyMaterialId` (matching `solidifyPreblend` / `TINT_WATER` fallback colors)
  - [ ] Implement `BlockStateDescriptor` & `BlockStateDescriptorTable` in `voxelc-core`, wire single-pass resource-reload baking in `voxelc-adapter` (unifying `BlockMaterialRegistry`, `VanillaModelPrototypeScanner`, `MicroLodGsonLoader`, and opaque coverage metadata from `dual_tier_texture_contract_p0` Phase 3/4 `MacroBlockMaskBaker` / sprite alpha analysis), and retire duplicated classification helpers across `SubchunkExtractor` / `PhysicalCutoutLodClassifier`
  - [ ] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify descriptor table and extraction equivalence tests pass

- [ ] Task: Implement `SizeClassSlabAllocator` (`2^n` bucketing) and adaptive decoupled pool sizing
  - [ ] Write failing unit & stress tests in `voxelc-core` verifying $O(1)$ power-of-two slab allocation/freeing (`64..8,192` slots), zero external fragmentation over 100,000+ randomized alloc/free flight cycles, and decoupled `VmaBufferFactory` / `AdaptiveParameterSolver` pool capacities for `LIGHT_GRID` and `BIOME_PALETTE` independent of `131,072` section slots
  - [ ] Implement `SizeClassSlabAllocator` and update `VmaBufferFactory` / `AdaptiveParameterSolver` in `voxelc-core`
  - [ ] Run `./gradlew :voxelc-core:test` to verify allocator and pool-sizing tests pass

- [ ] Task: Upgrade `VmaRegionArena` to V3 (multi-slot splitting, pooled auxiliaries, LOD-weighted high-water eviction & Stage-2 `packedModifyStamps` invariance)
  - [ ] Write failing unit tests in `voxelc-core` and `voxelc-adapter` covering transparent multi-slot splitting when Stream 0 or Stream 1 exceeds `8,192` quads, optional `LIGHT_GRID` / `BIOME_PALETTE` slot allocation (`LOD 0` near-field vs `LOD >= 1` / `FLAG_UNIFORM_LIGHT` / `INVALID_BIOME_SLOT_24` fallback), LOD-weighted high-water guards protecting near/in-frustum `LOD 0` sections, and exact `SectionMeta.+28 packedModifyStamps` (`geoModifyFrame16` / `lightModifyFrame16`) stamping across multi-slot splits, `17b ownerSlot` recycling, light-only updates, and Clipmap `LOD 0 <-> LOD 1..5` swaps so `uPrevLightHistory` never ghosts
  - [ ] Refactor `VmaRegionArena`, `SectionUploadController`, and `BackgroundSectionPacker` integration to support multi-slot descriptors, pooled auxiliary slots, 64B `SectionMeta` packing (stamping `packedModifyStamps` on every geometry/slot-reuse/LOD upload and light-only refresh), and clean non-throwing rejection
  - [ ] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify Arena V3 tests pass

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 3: Stateless `CameraView`, Authoritative Event-Driven World Streaming & 4-Port Adapter Decoupling (FR-4 & FR-7)

- [ ] Task: Parameterize `SectionVisibilityTraverser` & `SectionSortOrder` over stateless `CameraView` in `voxelc-core`
  - [ ] Write failing unit tests verifying stateless `CameraView` traversal for primary perspective views (34 KB 3D bitset octant-monotonic BFS + 0-quad CPU occluders + `cameraInsideSolid` bypass + SIMD frustum culler + LOD bypass) and auxiliary orthographic/reflection views (frustum + allowed LOD mask with zero primary-BFS mutation and zero per-frame heap allocation)
  - [ ] Refactor `SectionVisibilityTraverser` and `SectionSortOrder` in `voxelc-core` around `CameraView`
  - [ ] Run `./gradlew :voxelc-core:test` to verify multi-view visibility tests pass

- [ ] Task: Implement pure-Java `ChunkResidencyTable`, `WorldStreamingScheduler` & `VoxelSectionSnapshot` DTO pipeline in `voxelc-core`
  - [ ] Write failing unit & stress tests covering authoritative chunk load/unload/dirty tracking, zero-retention packed `long` dirty queues, `VelocityPredictor` lookahead cone scoring, $O(1)$ stale behind-camera discard, `worldEpoch` invalidation, Coarse-Before-Fine placeholder scheduling, and zero permanent section loss under rapid simulated flight
  - [ ] Implement `ChunkResidencyTable`, `WorldStreamingScheduler`, `VelocityPredictor`, and `VoxelSectionSnapshot` (referencing `BlockStateDescriptorTable` IDs) in `voxelc-core`
  - [ ] Run `./gradlew :voxelc-core:test` to verify scheduler and residency tests pass

- [ ] Task: Wire COW streaming & descriptor baking onto the 4 pure-Java ports (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort`, `HostClientPort`) & retire `SectionCompilerMixin` parasitic ingestion
  - [ ] Write failing adapter unit tests covering loader chunk load/unload & block/light dirty events, main-thread budgeted COW `PalettedContainer.copy()` snapshot slicing, `SectionRenderDispatcher` compile silencing / `F10` Diff restoration, and the 4-port contracts
  - [ ] Build on the 4 pure-Java ports (`dev.voxelc.api.host.*`) already established in Tracks A & C (whose 5 legacy ports were already retired), wiring COW `VoxelSectionSnapshot` extraction and `BlockStateDescriptorTable` baking, removing `SectionCompilerMixin` parasitic extraction, `KNOWN_NON_EMPTY_SECTIONS`, and `MissingSectionVisitor` dirty-recovery loops, and wiring `WorldStreamingScheduler` while retaining `VoxelCoptions.txt` thread budgeting & 2D column biome tint caching
  - [ ] Run `./gradlew test` across all 6 modules to verify green tests and `AGENTS.md` boundary compliance

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 4: Multi-Scale Clipmap Voxel LOD (`LOD 0..5`) & Micro-LOD V3 Continuity (FR-5 & FR-2)

- [ ] Task: Implement `ClipmapLodManager` (`LOD 0..5`), `>= 2`-chunk hysteresis rings, and runtime config exposure
  - [ ] Write failing unit tests covering `LOD 0..5` ring bounds (`1m..32m` covering 64–256+ chunks), `lodDistanceScale` tuning, `>= 2`-chunk hysteresis anti-flicker, and `voxelc-api` / `TerrainConfig` / `voxelc-agent` `/api/config` controls
  - [ ] Implement `ClipmapLodManager` in `voxelc-core` and wire controls through `voxelc-api`, `voxelc-adapter`, and `voxelc-agent`
  - [ ] Run `./gradlew :voxelc-core:test :voxelc-agent:test` to verify Clipmap and config tests pass

- [ ] Task: Implement surface-preserving `MacroVoxelDownsampler` & `ClipmapLodMesher` with Micro-LOD V3 continuity
  - [ ] Write failing unit & shader contract tests verifying `2x2x2 -> 1` downsampling preserves air-exposed silhouettes, promotes `CUBE_VOLUMETRIC` foliage via `lodProxyMaterialId` (matching `Micro-LOD V3` `solidifyPreblend`), promotes `FLUID_TRANSLUCENT` / solidifiable `CUBE_GLASS` to opaque Stream 0 `QuadData` (with `TINT_WATER` / proxy material), culls non-colliding `CROSS` / `CROP_GRID` / `PARTIAL_OVERLAY` / clear-glass clutter at `LOD 1+`, emits 6-direction bucketed `GreedyMesher` bricks, and cross-fades cleanly in `blit_voxel.slang`
  - [ ] Implement `MacroVoxelDownsampler` + `ClipmapLodMesher` in `voxelc-core` and wire LOD transition overlap & blue-noise dither uniforms into `SectionVisibilityTraverser` / `VulkanFrameExecutor`
  - [ ] Run `./gradlew test` and `ShaderStaticMetricsReportTest` to verify LOD generation, SPIR-V contracts, and `0/0` spill

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 5: `.vclod` Disk Cache (LZ4 + SSD-Safe Write-Behind) & Final Quality Gates (FR-6)

- [ ] Task: Document LZ4 dependency & `.vclod` binary format in `conductor/tech-stack.md` and `gradle/libs.versions.toml`
  - [ ] Update `conductor/tech-stack.md` with a dated note detailing the LZ4 library and `.vclod` format, and add the verified LZ4 coordinate to `gradle/libs.versions.toml` and `voxelc-core/build.gradle`
  - [ ] Run `./gradlew :voxelc-core:dependencies` to verify dependency resolution succeeds cleanly

- [ ] Task: Implement `.vclod` `32x32` region disk cache with 4-layer SSD wear protection (`voxelc-core`)
  - [ ] Write failing unit tests covering `(worldId, dimensionId, regionX, regionZ)` `.vclod` read/write round-trips, LZ4 brick compression, resource-pack descriptor digest invalidation, structural-hash deduplication (0 bytes written on unchanged revisits), write-behind batch coalescing (timer / watermark / unload), CRC32 corruption self-healing, and `diskLodCacheEnabled` / `diskLodCacheMaxSizeMb` LRU region eviction
  - [ ] Implement `VclodCodec`, `VclodRegionStore`, and `WriteBehindCacheFlusher` in `voxelc-core`, and wire read-through / write-behind hooks into `WorldStreamingScheduler` & `HostWorldPort`
  - [ ] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify disk cache tests pass

- [ ] Task: Full Quality Gate, Static Shader Metrics, Duplication Audit & Real-GPU Ultra-Far Flight Verification
  - [ ] Run `./gradlew repoAtlas` and `./gradlew build` across all 6 modules (`voxelc-api`, `voxelc-texture`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`)
  - [ ] Run `./gradlew :voxelc-core:contractTest --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --rerun-tasks --info` and verify `0/0` spill and VGPR ceilings
  - [ ] Run `npx jscpd voxelc-api voxelc-texture voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` (`< 3%`) and inspect `build/reports/atlas/large-files.md`
  - [ ] Run `./gradlew gpuSmoke` and real-GPU `./gradlew :voxelc-adapter:runClientVvl` / `runClientWithAgent` + `./gradlew liveGpuCheck` for real-GPU verification: 64–256 chunk render distance, high-speed elytra/creative flight with zero horizon holes or lost sections, dense jungle `LOD 0 <-> LOD 1..5` Micro-LOD continuity, underground caves, `.vclod` persistence across reconnect, `F8 TEMPORAL_REUSE` zero ghosting across LOD transitions, `F10` mode switching, and `/api/shader-isa` occupancy checks

- [ ] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)
