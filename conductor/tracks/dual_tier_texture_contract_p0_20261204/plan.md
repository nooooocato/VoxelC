# Implementation Plan: Dual-Tier Bindless Texture System, `voxelc-texture` Offline BCn/Macro-Block Pipeline & GPU Binary Contract De-Overloading (`P0`)

## Phase 1: Tech-Stack Governance, `voxelc-api` SPI & GPU Binary Contract De-Overloading
*Goal: Register `voxelc-texture` & BCn encoder dependencies in `tech-stack.md`, define pure-Java Mod sprite registration SPI in `voxelc-api`, and clean all `MaterialEntry` / `MaterialVariant` / `DynamicAnimFrame` / `GeneralQuad` / `StaticGeneralLodSidecar` / `MacroMaskHeader` layouts with zero visual regression on existing 16² pipelines.*

- [ ] Task: Governance — Update `conductor/tech-stack.md`, `gradle/libs.versions.toml`, and `settings.gradle` for `voxelc-texture` & BCn Encoder
  - [ ] Evaluate and select the third-party BC7/BC4 encoder dependency (preferring FFM binding or high-performance pure-Java; bundled multi-platform JNI as fallback) and document exact coordinates/rationale in `conductor/tech-stack.md`
  - [ ] Add `voxelc-texture` module skeleton to `settings.gradle` and register encoder coordinates in `gradle/libs.versions.toml`
  - [ ] Write Gradle module-boundary & compilation smoke test verifying `voxelc-texture` has zero Vulkan/LWJGL/MC dependencies
- [ ] Task: `voxelc-api` Mod Texture Registration SPI (Pure JDK 25)
  - [ ] Write failing unit tests in `voxelc-api` for `SpriteRegistration`, `SpriteFormatHint`, and no-op default `TextureRegistryApi`
  - [ ] Implement pure-Java `SpriteRegistration`, `SpriteFormatHint`, and `TextureRegistryApi` in `voxelc-api` (JDK 25 stdlib only)
- [ ] Task: GPU Binary Struct Layouts & `v2_types.slang` De-Overloading
  - [ ] Write failing Java serialization round-trip tests and SPIR-V 1.5 `ArrayStride` contract tests for updated `MaterialEntryLayout` (32B), `MaterialVariantLayout` (24B with `colorTexHandle`), `DynamicAnimFrameLayout` (32B with `ANIM_FLAG_LAYER_MODE`), cleaned `GeneralQuadLayout` (80B: `[11] hasBakedVertexLight`, `[12] isTriangle`, `[13] hasLodSidecar`, `[31:16] materialId / Tier B bindlessSlot`, `+76 auxFlags`), `StaticGeneralLodSidecarLayout` (8B), and `MacroMaskHeaderLayout` (16B)
  - [ ] Update Java layout/codec classes in `voxelc-core` and matching structs/bitfield helpers (`resolveGeneralTexHandle`, `StaticGeneralLodSidecar`, `MacroMaskHeader`) in `shaders/common/v2_types.slang`
  - [ ] Wire `StaticGeneralLodSidecar` parallel buffer into `quad_setup_general.slang` & persistent arena uploaders so `blit_general` and `raster_translucent` incur zero sidecar bandwidth
  - [ ] Run `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`) and confirm `0/0` register spills and VGPR ceilings (`QUAD_SETUP <= 64`, `BLIT_VOXEL <= 64`, `RASTER_LARRABEE <= 64`, `RASTER_TRANSLUCENT <= 96`)
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] Run `./gradlew test` and `ShaderStaticMetricsReportTest`
  - [ ] Run `:voxelc-adapter:runClientWithAgent` (vanilla 16² + entities/overlays + Micro-LOD V3) and inspect `/api/shader-isa` + `/api/metrics` for zero regression

## Phase 2: Dual-Tier Bindless Descriptor Set (`set = 1`) & Layer-Mode Animation
*Goal: Expand `VulkanBindlessDescriptorSet` to 3 bindings (`g_Tex2D[4096]`, `g_ColorArrays[64]`, `g_AlphaArrays[64]`), implement dynamic `(width, height, VkFormat)` Tier A pooling with `textureCompressionBC` runtime fallback, and enable zero-copy Tier A layer-interpolated animation.*

- [ ] Task: Dual-Tier Bindless Descriptor Set (`set = 1`, bindings `0/1/2`)
  - [ ] Write failing unit tests (using `voxelc-core` `testFixtures`) for `BindlessTextureRegistry` and `VulkanBindlessDescriptorSet` supporting bindings `0` (`Sampler2D[4096]`), `1` (`Sampler2DArray[64]`), and `2` (`Sampler2DArray[64]`)
  - [ ] Extend `VulkanBindlessDescriptorSet` and pipeline layout builders for the 3-binding `UPDATE_AFTER_BIND | PARTIALLY_BOUND` descriptor set
- [ ] Task: Dynamic `(width, height, VkFormat)` Tier A Pool Allocator & Hardware BCn Fallback
  - [ ] Write failing unit tests for `TierATextureArrayPoolManager`: dynamic pool creation per `(width, height, VkFormat)`, contiguous `N`-layer allocation for animated sprites, pool capacity guards (`<= 64`), and automatic `BC7_SRGB -> RGBA8_SRGB` / `BC4_UNORM -> R8_UNORM` fallback when `textureCompressionBC == false`
  - [ ] Implement `TierATextureArrayPoolManager` and Vulkan `VkImage` (`VK_IMAGE_TYPE_2D` array + mipmaps) upload/resize lifecycle in `voxelc-core`
- [ ] Task: Unified Slang Sampling Helpers & `DynamicAnimFrame` Layer Interpolation
  - [ ] Write failing shader compilation & SPIR-V inspection tests verifying single-helper Tier A/B dispatch (no double-inlining of shading functions) and `ANIM_FLAG_LAYER_MODE` interpolation
  - [ ] Implement minimal `sampleTieredColor()` / `sampleTieredAlpha()` helpers in `shaders/common/material_eval.slang` and update `blit_voxel.slang`, `blit_general.slang`, and `raster_translucent.slang`
  - [ ] Verify `ShaderStaticMetricsReportTest` stays at `0/0` spill and within VGPR ceilings
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] Run `./gradlew test` and `ShaderStaticMetricsReportTest`
  - [ ] Run `:voxelc-adapter:runClientWithAgent` verifying animated blocks (water/lava/prismarine/fire), random multi-texture variants, and entity Tier B fallback + pull `/api/shader-isa`

## Phase 3: Standalone `voxelc-texture` Module (JSON Rules, Mips, Macro-Blocks, BC4/BC7 & Pack Cache)
*Goal: Deliver the pure-Java offline/async texture processing pipeline in `voxelc-texture` with 3-tier JSON rules, coverage-preserving alpha mips, dynamic 2-bit macro-blocks, third-party BC4/BC7 encoding, and pack-scoped persistent disk caching.*

- [ ] Task: 3-Tier Layered JSON Rule Engine
  - [ ] Write failing unit tests for rule parsing and 3-tier precedence merging (`defaults` resolution thresholds → wildcard `overrides` → exact single-sprite overrides) plus invalid-config fallback
  - [ ] Implement `TextureRuleConfig` and `TextureRuleResolver` in `voxelc-texture`
- [ ] Task: Coverage-Preserving Alpha Mips & Dynamic 2-Bit Macro-Block Baker
  - [ ] Write failing unit tests for coverage-preserving alpha mip chain generation (verifying alpha coverage preservation across mip levels) and dynamic `cellSize` 2-bit macro-block grid packing (`empty`/`solid`/`mixed` -> `g_MacroMaskWords` + `MacroMaskHeader`)
  - [ ] Implement `CoveragePreservingMipGenerator` and `MacroBlockMaskBaker` in `voxelc-texture`
- [ ] Task: Pluggable `BlockCompressionEncoder` & Third-Party BC4/BC7 Backend
  - [ ] Write failing unit tests for BC4 and BC7 block encoding (dimensions, mip-level block padding down to `1×1`, alpha preservation, deterministic output, and graceful uncompressed pass-through when `bcEnabled == false`)
  - [ ] Implement `BlockCompressionEncoder` SPI and the selected third-party BC4/BC7 encoder backend in `voxelc-texture`
- [ ] Task: Pack-Scoped Persistent Disk Cache, Async Batch Pre-Encoding & Progressive Encoding
  - [ ] Write failing unit tests for `SHA-256(rawBytes + mcmeta + effectiveConfig + encoderVersion + bcFlag)` cache keying, startup batch pre-encoding, hot-reload incremental single-sprite re-encoding, progressive on-demand encoding, Magic + CRC32 corruption self-healing, and stale/orphan entry GC (without fixed MiB quota thrashing)
  - [ ] Implement `PackTextureDiskCache` and multithreaded `AsyncTextureCompiler` in `voxelc-texture`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] Run `./gradlew :voxelc-texture:test` (verify `> 80%` coverage) and full `./gradlew test`

## Phase 4: Cutout Rasterization Switch, Adapter Integration & Real-GPU High-Res Validation
*Goal: Switch `raster_larrabee` `CutoutPolicy` to analytic-derivative macro-block + `g_AlphaArrays` sampling, wire `voxelc-adapter` resource reload & mod sprite fallback, and verify performance/ISA gates on real GPU.*

- [ ] Task: `raster_larrabee` `CutoutPolicy` Analytic-Derivative + Macro-Block + `g_AlphaArrays` Integration
  - [ ] Write failing shader contract & static metrics tests for `g_MacroMaskWords` + `MacroMaskHeader[]` SSBO bindings and `CutoutPolicy` near-range macro-block (`empty` discard / `solid` opaque promote / `mixed` `g_AlphaArrays` sample) vs mid/far-range direct analytic-mip sampling
  - [ ] Update `raster_larrabee.slang` (`CutoutPolicy`) and remove obsolete fixed 16×16 `CutoutAlphaMask` (64B) path once parity is verified
  - [ ] Verify `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` / `sm_86`): `0/0` spill, `RASTER_LARRABEE <= 64` VGPRs
- [ ] Task: `voxelc-adapter` Resource-Pack Reload, Mod API Bridge & Tier B UV-Escape Fallback
  - [ ] Write failing integration/unit tests for adapter sprite ingestion, `TextureRegistryApi` mod registration into Tier A, and automatic Tier B `g_Tex2D[]` fallback for unregistered/non-PoT/UV-escaping models
  - [ ] Integrate `AsyncTextureCompiler` and `TierATextureArrayPoolManager` into `voxelc-adapter` resource-pack startup/hot-reload and progressive mod-sprite hooks
- [ ] Task: Final Quality Gates & Real-GPU High-Res Validation
  - [ ] Run full `./gradlew build` across all 6 Gradle modules
  - [ ] Run `npx jscpd voxelc-api voxelc-texture voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify `< 3%` duplication
  - [ ] Run `:voxelc-adapter:runClientWithAgent` on vanilla 16² and high-res (`128²–1024²`) cutout foliage scenes; capture `/api/shader-isa` + `/api/metrics` (`VulkanTimestampProfiler`) and verify VGPR/spill health and cutout frame-time reduction
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
