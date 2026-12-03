# Implementation Plan: GPU Bandwidth, Geometry Fast-Paths & Binary Contract Optimization

## Phase 1: 64B Binary Contracts (`SectionMeta` & `RasterQuad`) & Compact Homography Math (FR-1 & FR-3) [checkpoint: 95d067a]

- [x] Task: Upgrade `SectionMetaLayout` (48B -> 64B) and `RasterQuadLayout` (144B -> 64B) in `voxelc-core` c302405
  - [x] Write failing unit tests in `voxelc-core` (`GeometryLayoutsTest` / `ViewportSizingTest`) validating `SectionMetaLayout.BYTE_SIZE == 64` (preserving `Stream1Bounds` at `+40`, `voxelDirEnd01/23/45` at `+48..+56`, `uniformLightAndReserved` at `+60` with `[31:8]` reserved for future pooled `biomePaletteSlot`, 3-bit `LOD_MASK = 0x7` at `[2:0]`, `FLAG_ACTIVE = 1 << 3`, `FLAG_HAS_TRANSLUCENT = 1 << 4`, `FLAG_HAS_STREAM1_BOUNDS = 1 << 5`, `FLAG_UNIFORM_LIGHT = 1 << 6`) and `RasterQuadLayout.BYTE_SIZE == 64` (`invH_row0..2`, `depthPlane`, `primId`, `rasterFlags`, `maxNdcZ`, `edgeCornerBits`)
  - [x] Update `SectionMetaLayout`, `RasterQuadLayout`, `ViewportSizing`, `VmaRegionArena`, `BackgroundSectionPacker`, and `SectionUploadController` to support the 64B layouts
  - [x] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify Java binary layout tests pass

- [x] Task: Upgrade `v2_types.slang`, `quad_setup_common.slang`, setup passes, and rasterizers to 64B structs 95d067a
  - [x] Update `SlangCommonLibraryContractTest` and SPIR-V contract tests to expect `SectionMeta ArrayStride = 64` and `RasterQuad ArrayStride = 64` and verify red-phase failure against old shaders
  - [x] Update `v2_types.slang`, `common/quad_setup_common.slang` (4-dot homography edge evaluation & 8x4 subblock reconstruction using `edgeCornerBits`), `quad_setup.slang`, `quad_setup_general.slang`, `quad_setup_dynamic.slang`, `raster_larrabee.slang`, and `raster_translucent.slang`
  - [x] Run `./gradlew :voxelc-core:test` and `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_86`) to verify SPIR-V contracts, `0/0` spill, and register ceilings pass

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) 95d067a

## Phase 2: Stream 0 6-Direction Bucketing, Basis-Vector 3-FMA Projection & `UNIFORM_LIGHT` Fast Path (FR-1 & FR-2)

- [x] Task: Implement Stream 0 6-direction bucketing in `GreedyMesher` & strict `UNIFORM_LIGHT` detection in uploaders a20b750
  - [x] Write failing tests in `GreedyMesherTest` and `SectionUploadControllerTest` verifying contiguous `QuadDirection` (`0..5`) emission with accurate `dirEnds[6]`, plus strict `18^3` `LightGrid` equality detection (`minLight == maxLight` sets `FLAG_UNIFORM_LIGHT`; single-voxel difference disables it)
  - [x] Implement `dirEnds[6]` output in `GreedyMesher.MeshResult` and strict `UNIFORM_LIGHT` packing in `SectionUploadController` / `BackgroundSectionPacker` / `VmaRegionArena`
  - [x] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify meshing and uploader tests pass

- [x] Task: Implement Section basis-vector 3-FMA projection & 6-direction backface skipping in `quad_setup.slang` 3dc2690
  - [x] Write failing shader contract tests verifying `kUseSectionBasisProjection` specialization/config switch, 3-FMA basis projection in `quad_setup.slang`, and camera-outside 6-direction bucket skipping
  - [x] Implement section-level `clipOrigin` + `stepX/Y/Z` precomputation, compile-time fallback path, and direction-bucket range culling in `common/config.slang`, `common/quad_setup_common.slang`, and `passes/quad_setup.slang`
  - [x] Run `./gradlew :voxelc-core:test` and `ShaderStaticMetricsReportTest` to verify `QUAD_SETUP <= 64` regs and `0/0` spill

- [x] Task: Implement `FLAG_UNIFORM_LIGHT` SSBO bypass in `blit_voxel.slang` (and `blit_general.slang`) affd051
  - [x] Write failing shader contract tests verifying `sectionHasUniformLight(meta)` (including `lightGridSlot == 0xFFFFFFFFu` fallback) skips `uLightGridWords` reads while preserving emissive/AO/lightmap shading
  - [x] Implement the `UNIFORM_LIGHT` fast path in `blit_voxel.slang` and `blit_general.slang`
  - [x] Run `./gradlew :voxelc-core:test` and `ShaderStaticMetricsReportTest` to verify `BLIT_VOXEL <= 64` regs and `0/0` spill

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) [checkpoint: 75d4970]

## Phase 3: `VisBufferSsbo` Tile-Subblock-Major Layout & Portable Wave Atomic Coalescing (FR-4 & FR-5)

- [x] Task: Switch `VisBufferSsbo` to Tile-Subblock-Major layout (`backend_interfaces.slang`, `clear.slang`, `ViewportSizing`) d47de54
  - [x] Write failing unit and shader contract tests verifying bijective 32x32 Tile / 8x4 Subblock / 32-lane SSBO indexing, `ViewportSizing` padded tile buffer bytes (`totalTiles * 1024 * 8`), `VisBufferImageR64` remaining 2D, and zero raw linear indexing across passes & `voxelc_api.slang`
  - [x] Implement Tile-Subblock-Major addressing in `VisBufferSsbo` (`common/backend_interfaces.slang` / `common/visibility.slang`), update `clear.slang`, `ViewportSizing`, and `VulkanFrameExecutor` `clear` dispatch range
  - [x] Run `./gradlew :voxelc-core:test` to verify all VisBuffer layout and SPIR-V contract tests pass

- [x] Task: Implement cross-platform Wave atomic coalescing in Binning & Micro-Scatter f4c0507
  - [x] Write failing shader contract tests verifying portable Vulkan 1.2 subgroup coalescing (`WaveActiveAllEqual` / `WaveActiveMax`) in `recordTileBins`, `tile_scatter.slang`, and Micro-Scatter with zero `WaveMatch` or unbounded `while` loops
  - [x] Implement single-tile wave coalescing in `quad_setup_common.slang` & `tile_scatter.slang`, and uniform-pixel / bounded `<= 2`-step reduction in `rasterizeMicroQuadOpaqueHomography`
  - [x] Run `./gradlew :voxelc-core:test` and `ShaderStaticMetricsReportTest` to verify SPIR-V validity and `0/0` spill

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) 8e6efbf

## Phase 4: Zero-Cost Phase 2 Empty Skip, Hardware Fast Clear Sky Skip & `R32_SFLOAT` Fallback (FR-6 & FR-7)

- [x] Task: Eliminate wasted Phase 2 GPU work on zero-resurrection frames
  - [x] Write failing tests in `VulkanFrameExecutor` / shader contract tests verifying that when Phase 1 produces 0 occluded sections/quads (`uOccludedList[0] == 0 && uOccludedQuads[0] == 0`), Phase 2 `TILE_PREFIX_SUM` and downstream passes execute zero workgroups while preserving full Two-Phase Hi-Z accuracy when items resurrect
  - [x] Implement GPU indirect gating for Phase 2 `TILE_PREFIX_SUM` / downstream dispatch in `VulkanFrameExecutor`, `quad_setup.slang`, `quad_setup_general.slang`, and `clear.slang`
  - [x] Run `./gradlew :voxelc-core:test` to verify Phase 2 empty-skip and resurrection tests pass

- [x] Task: Implement hardware Fast Clear (`vkCmdClearColorImage`) + empty sky tile early `return` in `blit_voxel.slang`
  - [x] Write failing tests for `VulkanSync2` / `VulkanFrameExecutor` Fast Clear barrier transitions and `blit_voxel.slang` zero-store early exit on `(g_TileTotal & 0x7FFFFFFFu) == 0u` and `isSkyVis(packed)`
  - [x] Implement `vkCmdClearColorImage` zero clear for `uOutColor`/`uOutDepth` with proper `VulkanSync2` layout transitions in `VulkanFrameExecutor` / `VulkanSync2`, and remove sky stores from `blit_voxel.slang`
  - [x] Run `./gradlew :voxelc-core:test` to verify barrier, Fast Clear, and shader tests pass

- [x] Task: Add `R32_SFLOAT` `STORAGE_IMAGE_BIT` capability probe & `RenderpearlResolveBridge` fallback
  - [x] Write failing tests in `CapabilityEvaluatorTest` and `RenderpearlResolveBridge` target tests verifying fallback routing to internal copy path when `R32_SFLOAT` lacks `VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT`
  - [x] Extend `CapabilityEvaluator.CapabilityInput` / `CapabilityDecision`, probe `vkGetPhysicalDeviceFormatProperties` in the Vulkan device probe, and wire internal copy fallback in `RenderpearlResolveBridge`
  - [x] Run `./gradlew :voxelc-core:test :voxelc-adapter:test` to verify all capability & resolve bridge tests pass

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)

## Phase 5: Full Quality Gates, Static Metrics Regression & Real-GPU Verification

- [x] Task: Run full build, static shader metrics gate, duplication gate, and file cohesion audit
  - [x] Run `./gradlew build` across all 5 modules (`voxelc-api`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`)
  - [x] Run `./gradlew :voxelc-core:test --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest -Dvoxelc.ptxas.arch=sm_61 -Dvoxelc.metrics.profile=IMR_SSBO_MINMAX --rerun-tasks --info` and verify `0/0` spill and register ceilings
  - [x] Run `npx jscpd voxelc-api voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` (`< 3%`) and verify modified Java files stay `< 600` lines

- [x] Task: Real-GPU validation via `:voxelc-adapter:runClient`
  - [x] Launch `./gradlew :voxelc-adapter:runClient` (with `voxelc-agent` attached) to verify `SHADED`, `F10` Vanilla Diff View, `F8` debug views, block-break Two-Phase Hi-Z zero-flicker, empty-sky resolve without ghosting, and `/api/shader-isa` occupancy metrics

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) c32c20d

## Phase: Review Fixes
- [x] Task: Apply review suggestions d101529
