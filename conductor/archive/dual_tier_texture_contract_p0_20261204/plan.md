# Implementation Plan: Dual-Tier Bindless Texture System, `voxelc-texture` KTX2 (Basis Universal) Pipeline & GPU Binary Contract De-Overloading (`P0`)

## Phase 1: Tech-Stack Governance, `voxelc-api` SPI & GPU Binary Contract De-Overloading
*Goal: Register `voxelc-texture` & `org.lwjgl:lwjgl-ktx` (`3.4.3`) in `tech-stack.md`, define pure-Java Mod sprite registration SPI in `voxelc-api`, and clean all `MaterialEntry` / `MaterialVariant` / `DynamicAnimFrame` / `GeneralQuad` / `StaticGeneralLodSidecar` / `MacroMaskHeader` layouts with zero visual regression on existing 16² pipelines.*

- [x] Task: Governance — Update `conductor/tech-stack.md`, `gradle/libs.versions.toml`, and `settings.gradle` for `voxelc-texture` & `lwjgl-ktx` (95c8078)
  - [x] Document `voxelc-texture` module and `org.lwjgl:lwjgl-ktx:3.4.3` (Khronos `libktx` KTX2 + Basis Universal UASTC/ETC1S encode & multi-platform BC7/BC4/ASTC/EAC/RGBA8 transcode) in `conductor/tech-stack.md`
  - [x] Add `voxelc-texture` module skeleton to `settings.gradle` and register `lwjgl-ktx` (+ platform natives) in `gradle/libs.versions.toml`
  - [x] Write Gradle module-boundary & compilation smoke test verifying `voxelc-texture` has zero Vulkan/MC/Fabric dependencies
- [x] Task: `voxelc-api` Mod Texture Registration SPI (Pure JDK 25) (2b16792)
  - [x] Write failing unit tests in `voxelc-api` for `SpriteRegistration`, `SpriteCompressionProfile` (`LOSSLESS`, `UASTC`, `ETC1S`), and no-op default `TextureRegistryApi`
  - [x] Implement pure-Java `SpriteRegistration`, `SpriteCompressionProfile`, and `TextureRegistryApi` in `voxelc-api` (JDK 25 stdlib only)
- [x] Task: GPU Binary Struct Layouts & `v2_types.slang` De-Overloading (174b273)
  - [x] Write failing Java serialization round-trip tests and SPIR-V 1.5 `ArrayStride` contract tests for updated `MaterialEntryLayout` (32B), `MaterialVariantLayout` (24B with `colorTexHandle`), `DynamicAnimFrameLayout` (32B with `ANIM_FLAG_LAYER_MODE`), cleaned `GeneralQuadLayout` (80B: `[11] hasBakedVertexLight`, `[12] isTriangle`, `[13] hasLodSidecar`, `[31:16] materialId / Tier B bindlessSlot`, `+76 auxFlags`), `StaticGeneralLodSidecarLayout` (8B), and `MacroMaskHeaderLayout` (16B)
  - [x] Update Java layout/codec classes in `voxelc-core` and matching structs/bitfield helpers (`resolveGeneralTexHandle`, `StaticGeneralLodSidecar`, `MacroMaskHeader`) in `shaders/common/v2_types.slang`
  - [x] Wire `StaticGeneralLodSidecar` parallel buffer into `quad_setup_general.slang` & persistent arena uploaders so `blit_general` and `raster_translucent` incur zero sidecar bandwidth
  - [x] Run `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`) and confirm `0/0` register spills and VGPR ceilings (`RASTER_LARRABEE=61 <= 64`, `BLIT_VOXEL=64 <= 64`, `BLIT_GENERAL=64 <= 64`, `RASTER_TRANSLUCENT=80 <= 96`; `QUAD_SETUP=68` untouched, `QUAD_SETUP_GENERAL=87`, `0/0` spill across all passes)
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [x] Run `./gradlew test` and `ShaderStaticMetricsReportTest`
  - [x] Run `:voxelc-adapter:runClientWithAgent` (vanilla 16² + entities/overlays + Micro-LOD V3) and inspect `/api/shader-isa` + `/api/metrics` for zero regression

## Phase 2: Dual-Tier Bindless Descriptor Set (`set = 1`), Cross-Platform Format Negotiation & Layer-Mode Animation
*Goal: Expand `VulkanBindlessDescriptorSet` to 3 bindings (`g_Tex2D[4096]`, `g_ColorArrays[64]`, `g_AlphaArrays[64]`), implement dynamic `(width, height, VkFormat)` Tier A pooling with cross-platform hardware target negotiation (`BC7/BC4`, `ASTC_4x4/EAC_R11`, `RGBA8/R8`), and enable zero-copy Tier A layer-interpolated animation.*

- [x] Task: Dual-Tier Bindless Descriptor Set (`set = 1`, bindings `0/1/2`)
  - [x] Write failing unit tests (using `voxelc-core` `testFixtures`) for `BindlessTextureRegistry` and `VulkanBindlessDescriptorSet` supporting bindings `0` (`Sampler2D[4096]`), `1` (`Sampler2DArray[64]`), and `2` (`Sampler2DArray[64]`)
  - [x] Extend `VulkanBindlessDescriptorSet` and pipeline layout builders for the 3-binding `UPDATE_AFTER_BIND | PARTIALLY_BOUND` descriptor set
- [x] Task: Dynamic `(width, height, VkFormat)` Tier A Pool Allocator & Cross-Platform Hardware Target Negotiation
  - [x] Write failing unit tests for `GpuTextureFormatNegotiator` and `TierATextureArrayPoolManager`: dynamic pool creation per `(width, height, VkFormat)`, contiguous `N`-layer allocation for animated sprites, pool capacity guards (`<= 64`), and target selection across Desktop (`BC7_SRGB`/`BC4_UNORM`), Mobile TBDR (`ASTC_4x4_SRGB`/`EAC_R11_UNORM`), and uncompressed fallback (`RGBA8_SRGB`/`R8_UNORM`)
  - [x] Implement `GpuTextureFormatNegotiator`, `TierATextureArrayPoolManager`, and Vulkan `VkImage` (`VK_IMAGE_TYPE_2D` array + mipmaps) upload/resize lifecycle in `voxelc-core`
- [x] Task: Unified Slang Sampling Helpers & `DynamicAnimFrame` Layer Interpolation
  - [x] Write failing shader compilation & SPIR-V inspection tests verifying single-helper Tier A/B dispatch (no double-inlining of shading functions) and `ANIM_FLAG_LAYER_MODE` interpolation
  - [x] Implement minimal `sampleTieredColor()` / `sampleTieredAlpha()` helpers in `shaders/common/material_eval.slang` and update `blit_voxel.slang`, `blit_general.slang`, and `raster_translucent.slang`
  - [x] Verify `ShaderStaticMetricsReportTest` stays at `0/0` spill and within VGPR ceilings
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [x] Run `./gradlew test` and `ShaderStaticMetricsReportTest`
  - [x] Run `:voxelc-adapter:runClientWithAgent` verifying animated blocks (water/lava/prismarine/fire), random multi-texture variants, and entity Tier B fallback + pull `/api/shader-isa` (GTX 1070 @ 1920x1009, 7521 resident sections: GPU 2.68ms / ~148 FPS, real SASS VGPRs: RASTER_LARRABEE=46, RASTER_CUTOUT=56, BLIT_VOXEL=40, BLIT_GENERAL=48, RASTER_TRANSLUCENT=64, 0/0 spill)

## Phase 3: Standalone `voxelc-texture` Module (JSON Rules, Mips, Macro-Blocks, KTX2 Basis Universal & Pack Cache) [checkpoint: 65a64f7]
*Goal: Deliver the offline/async texture processing pipeline in `voxelc-texture` with 3-tier semantic JSON rules, coverage-preserving alpha mips, dynamic 2-bit macro-blocks, `lwjgl-ktx` Basis Universal (`UASTC`/`ETC1S`) encoding & multi-target transcoding, and GPU-agnostic pack-scoped persistent disk caching.*

- [x] Task: 3-Tier Layered Semantic JSON Rule Engine (1ed21e2)
  - [x] Write failing unit tests for rule parsing and 3-tier precedence merging (`defaults` resolution thresholds → wildcard `overrides` → exact single-sprite overrides) over semantic profiles (`LOSSLESS`, `UASTC`, `ETC1S`) plus invalid-config fallback
  - [x] Implement `TextureRuleConfig` and `TextureRuleResolver` in `voxelc-texture`
- [x] Task: Coverage-Preserving Alpha Mips & Dynamic 2-Bit Macro-Block Baker (7b61ea4)
  - [x] Write failing unit tests for coverage-preserving alpha mip chain generation (verifying alpha coverage preservation across mip levels) and dynamic `cellSize` 2-bit macro-block grid packing (`empty`/`solid`/`mixed` -> `g_MacroMaskWords` + `MacroMaskHeader`)
  - [x] Implement `CoveragePreservingMipGenerator` and `MacroBlockMaskBaker` in `voxelc-texture`
- [x] Task: `lwjgl-ktx` KTX2 Basis Universal (`UASTC` / `ETC1S`) Encoder & Multi-Target Transcoder (c462f92)
  - [x] Write failing unit tests for KTX2 encoding (`UASTC` + Zstd supercompression, `ETC1S`, and `LOSSLESS` RGBA8/R8), full mip-chain storage down to `1×1`, and runtime transcoding to `BC7_SRGB`, `BC4_UNORM`, `ASTC_4x4_SRGB`, `EAC_R11_UNORM`, `RGBA8_SRGB`, and `R8_UNORM`
  - [x] Implement `Ktx2TextureCodec` and `TextureTranscodeTarget` SPI in `voxelc-texture` backed by `org.lwjgl:lwjgl-ktx`
- [x] Task: GPU-Agnostic Pack-Scoped Persistent Disk Cache, Async Batch Pre-Encoding & Progressive Encoding (65a64f7)
  - [x] Write failing unit tests for GPU-agnostic `SHA-256(rawBytes + mcmeta + effectiveConfig + encoderVersion)` cache keying, startup batch pre-encoding, hot-reload incremental single-sprite re-encoding, progressive on-demand encoding, KTX2 header + CRC32 corruption self-healing, and stale/orphan entry GC (without fixed MiB quota thrashing)
  - [x] Implement `PackTextureDiskCache` and multithreaded `AsyncTextureCompiler` in `voxelc-texture`
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) (65a64f7)
  - [x] Run `./gradlew :voxelc-texture:test` (verify `> 80%` coverage) and full `./gradlew test`

## Phase 4: Cutout Rasterization Switch, Adapter Integration & Real-GPU High-Res Validation
*Goal: Switch `raster_larrabee` `CutoutPolicy` to analytic-derivative macro-block + `g_AlphaArrays` sampling, wire `voxelc-adapter` resource reload & mod sprite fallback, and verify performance/ISA gates on real GPU.*

- [x] Task: `raster_larrabee` `CutoutPolicy` Analytic-Derivative + In-Place `Set 0 (9 & 14)` Macro-Block + `Set 2 (binding 2)` `g_AlphaArrays` Integration (f0ed90f)
  - [x] Write failing shader contract & static metrics tests for in-place `Set 0 binding 9 = uMacroMaskWords` + `Set 0 binding 14 = uMacroMaskHeaders` (`SET0_BINDING_COUNT = 18`), `[[vk::binding(2, 2)]] g_AlphaArrays[]`, and `CutoutPolicy` near-range macro-block (`empty` discard / `solid` opaque promote / `mixed` `g_AlphaArrays` sample) vs mid/far-range direct analytic-mip sampling
  - [x] Update `raster_larrabee.slang` (`CutoutPolicy`) and `material_eval.slang` (adding `WaveActiveAllEqual` uniform-warp fast path before `NonUniformResourceIndex` to bypass pre-Turing `GP104` bindless waterfall loops), scale `TierATextureArrayPoolManager` initial layers inversely by resolution (`64/16/4..8`), and remove obsolete fixed 16×16 `CutoutAlphaMask` (64B, including `PixelXRayReport.java` import & `SpecializationConstants` `ID = 1` cleanly via `Track 0` `CONSTANT_IDS[]`) once parity is verified
  - [x] Verify `ShaderStaticMetricsReportTest` (`IMR_SSBO_MINMAX`, `sm_61` / `sm_86`): `0/0` spill, `Local Memory == 0 B`, `RASTER_LARRABEE <= 64` VGPRs
- [x] Task: `voxelc-adapter` Resource-Pack Reload, Non-Blocking Cold HD Pack Tier-B Fallback & Mod API Bridge (c6d97c1)
  - [x] Write failing integration/unit tests for adapter sprite ingestion, non-blocking cold first-load async encoding (displaying immediate raw/Tier-B textures with `0` freeze / `0` missing checkers and swapping atomically to Tier-A `BC7/BC4` at Stage-0 frame boundary), `TextureRegistryApi` mod registration into Tier A (`PackedTextureHandle`), and automatic Tier B `g_Tex2D[]` fallback for unregistered/non-PoT/UV-escaping models
  - [x] Integrate `AsyncTextureCompiler`, `Ktx2TextureCodec` transcoding, `VulkanTierAArrayBackend` (`flushPendingOperations` in `RenderGraph` pre-frame transfer), and `TierATextureArrayPoolManager` into `VoxelCClientRuntime`'s `ClientResourceReloadCoordinator` / `ClientLifecycleParticipant` bus and `DynamicAnimRegistry` sprite animation hooks (established in Tracks A–E)
- [x] Task: Final Quality Gates & Real-GPU High-Res Validation (21437f2)
  - [x] Run full `./gradlew repoAtlas build gpuSmoke` across all 8 Gradle modules (preserving Stage-1 `40-bit VisBuffer64` & `Track 0` PMD complexity gate)
  - [x] Run `npx jscpd voxelc-api voxelc-texture voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent voxelc-debug-core voxelc-debug-fabric --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify `< 3%` duplication
  - [x] Run `:voxelc-adapter:runClientWithAgent` on vanilla 16² and high-res (`128²–1024²`) cutout foliage scenes; capture `/api/shader-isa` + `/api/metrics` (`VulkanTimestampProfiler`) and verify GTX 1070 TMU `BC7/BC4` bandwidth/ms reduction and `0/0` spill health
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) [checkpoint: 21437f2]

## Phase: Review Fixes
- [x] Task: Apply review suggestions bab1eb0
