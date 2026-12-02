# Implementation Plan: Data-Driven Physical Cutout LOD & Mip-Level Opaque Promotion

## Phase 1: Binary Contract & Runtime Config Plumbing (`voxelc-api`, `voxelc-core`, `voxelc-agent`) [checkpoint: 37debd1]

- [x] Task: Extend `GeneralQuadLayout` (`packedMeta[15:13]`) and `FrameUniformsLayout` (`tuningParams.zw`) binary contracts 7c89bf7
  - [x] Write failing unit tests in `voxelc-core` for `GeneralQuadLayout` `cutoutLodTag` (`0..7`) pack/unpack round-trips (default `0`, backward compatibility with existing `packMeta` callers) and `FrameUniformsLayout` `tuningParams.zw` distance/area threshold packing while asserting unchanged 80B / 272B sizes.
  - [x] Implement `CUTOUT_LOD_*` constants and `packMeta` overload / `cutoutLodTag(int)` accessor in `GeneralQuadLayout.java`, plus `tuningParams.zw` packing/decoding in `FrameUniformsLayout.java`.
  - [x] Verify all `voxelc-core` layout and SPIR-V `ArrayStride` contract tests pass.
- [x] Task: Expose Cutout LOD runtime controls via `voxelc-api` and `voxelc-agent` Web Inspector (`/api/config`) 37debd1
  - [x] Write failing unit tests in `voxelc-api` and `voxelc-agent` (`MetricsJsonAndConfigSchemaTest`) verifying schema entries, validation bounds, and live updates for Cutout LOD enable flag, shell distances, clutter distance, opaque-promotion pixel threshold, and overlay cull threshold.
  - [x] Add runtime control fields/getters/setters to the `voxelc-api` control bridge and expose them in `voxelc-agent`'s `/api/config` schema and inspector UI.
  - [x] Run `./gradlew :voxelc-api:test :voxelc-agent:test` and confirm green.
- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) 37debd1

## Phase 2: Pure Physical-Property Classification & Canopy Shell Depth (`voxelc-adapter`) [checkpoint: 25cea2d]

- [x] Task: Compute O(1) `opaqueRatio` from `CutoutAlphaMask` f8b395b
  - [x] Write failing unit tests verifying `opaqueRatio` calculation (`popcount(opaqueBits) / 256.0`) for high-fill leaf masks (`>= 0.55`), low-fill glass/bar masks (`< 0.55`), empty masks, and full-opaque masks.
  - [x] Expose `opaqueRatio` lookup on `CutoutAlphaMaskRegistry` / `CutoutSpriteMaskHelper` without altering the 64B GPU `CutoutAlphaMask` layout.
  - [x] Verify unit tests pass.
- [x] Task: Implement pure physical-property Cutout LOD classifier & `18³` 3-step shell-depth solver 25cea2d
  - [x] Write failing unit tests in `voxelc-adapter` covering: (a) Volumetric High-Fill full cubes receiving Shell `0..3` tags and static CPU culling of depth `>= 4`; (b) low-fill glass/bars (`opaqueRatio < 0.55`) staying tag `0` (Protected); (c) non-colliding quads within `0.125` blocks of a `solidOpaque` neighbor receiving tag `7` (Solid-Backed Overlay); (d) non-full, non-colliding, non-emissive foliage receiving tag `5` (Non-Solid Clutter); (e) colliding or emissive cutouts staying tag `0`.
  - [x] Create a dedicated cohesive helper class (e.g., `PhysicalCutoutLodClassifier`) invoked by `SubchunkExtractor` / `MinecraftSubchunkSource` to run the `18³` 3-step Manhattan shell-depth pass and encode `cutoutLodTag` into `GeneralQuad.packedMeta[15:13]`, keeping `SubchunkExtractor` modular and under 600 lines.
  - [x] Run `./gradlew :voxelc-adapter:test` and confirm green.
- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) 25cea2d

## Phase 3: GPU Distance Culling, Mip-Level Opaque Promotion & Hole RGB Fallback (`voxelc-core` Shaders) [checkpoint: 62b5b73]

- [x] Task: Add Slang bitfield decoders and fix `DIAG_CUTOUT_MASK_HITS` global atomic contention 0da440c
  - [x] Write failing Slang contract tests in `voxelc-core` asserting `getGeneralCutoutLodTag` in `v2_types.slang`, `tuningParams.zw` decoders in `quad_setup_common.slang`, `WaveActiveSum` aggregation on `DIAG_CUTOUT_MASK_HITS` in `rasterizeMicroQuadCutout`, and unchanged SPIR-V `ArrayStride` (80B / 272B).
  - [x] Update `v2_types.slang` and `quad_setup_common.slang` to expose the decoders and aggregate `DIAG_CUTOUT_MASK_HITS` per wave before `InterlockedAdd`.
  - [x] Run shader compilation and contract tests to confirm green.
- [x] Task: Implement pre-transform distance culling and small-area opaque promotion in `quad_setup.slang` 8588716
  - [x] Write failing Slang contract tests verifying early distance culling (tags `2..4` with deterministic `localIdx` hash dither, tag `5` stochastic thinning), tag `1` small-area promotion to `RENDER_LAYER_OPAQUE`, and tag `7` sub-pixel culling in `quad_setup.slang`.
  - [x] Implement the early distance-cull check before `preSetupClipQuad` and post-`finalizeClipQuad` opaque promotion / overlay culling in `quad_setup.slang`.
  - [x] Verify Slang compilation and all `voxelc-core` shader contract tests pass.
- [x] Task: Implement alpha-hole RGB fallback in `shading_common.slang` 62b5b73
  - [x] Write failing Slang contract tests verifying `shadeGeneralQuadPixel` applies an alpha-hole RGB fallback for tag `1` quads when `texSample.a < 0.5`.
  - [x] Update `shading_common.slang` so promoted tag `1` pixels hitting a transparent hole sample a higher-mip / valid opaque texel fallback color rather than black `(0,0,0)` (compatible with MC mipmap=0 and arbitrary resource packs).
  - [x] Verify all `voxelc-core` tests pass.
- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) 62b5b73

## Phase 4: Adapter Integration, Quality Gates & Real-GPU Validation

- [x] Task: Wire live Cutout LOD thresholds from runtime config into `FrameUniforms.tuningParams.zw` e9fdea1
  - [x] Write failing unit tests in `voxelc-adapter` verifying `RenderpearlCameraExtractor` / `VoxelCGpuBridge` / `VoxelCLiveRenderer` pack active Cutout LOD config into `FrameUniforms.tuningParams.zw` and respect master disable (`0`).
  - [x] Wire runtime config plumbing end-to-end with zero per-frame heap allocations.
  - [x] Run full `./gradlew test` and confirm all modules pass.
- [x] Task: Quality gates and real-GPU jungle biome benchmark validation e63a165
  - [x] Run `npx jscpd voxelc-api voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify duplication < 3%.
  - [x] Validate in a dense jungle biome via `./gradlew :voxelc-adapter:runClient` and `/api/metrics`, comparing `QUAD_SETUP`, `RASTER_LARRABEE`, `rasterizedQuads`, `microRasterizedQuads`, `cutoutMaskHits`, and `splitHeavyTiles` against the baseline (`5.33 ms` + `7.75 ms`), and visually verifying glass protection and distant leaf color.
- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) [checkpoint: e63a165]

## Phase: Review Fixes

- [x] Task: Apply review suggestions 395102f

## Phase 5: 4-Bit `lodProfileId`, `LodProfileGpu` Binary Contract & JSON Profile Engine (`voxelc-core`) [checkpoint: 3588034]

- [x] Task: Extend `GeneralQuadLayout` to 4-bit `lodProfileId` (`0..15`, reclaiming `packedMeta[11]`) and add `LodProfileLayout` (32B `std430`) 3588034
  - [x] Write failing unit tests in `voxelc-core` verifying `0..15` `lodProfileId` round-trips without disturbing `normalDirHint` (`0..6`) or `isTriangle`, 3-axis `packChain1dLight` (`axis`, `rank`, `remaining`, `strandHash6`), and `LodProfileLayout` 32B serialization/deserialization + default 16-profile table.
  - [x] Implement 4-bit `lodProfileId` in `GeneralQuadLayout.java` and `LodProfileLayout.java` (`voxelc-core`), preserving 80B `GeneralQuad` size.
  - [x] Run `./gradlew :voxelc-core:test` and confirm green.
- [x] Task: Implement pure JSON Micro-LOD profile parser, two-tier merge & blacklist matcher in `voxelc-core` 3588034
  - [x] Write failing unit tests for `MicroLodConfig` / `MicroLodConfigParser` covering built-in defaults, two-tier overlay merging (resource-pack base + user config override), global `disabledBlocks`, per-profile `excludeBlocks`, `blockOverrides`, `#tag` matching, and GPU `LodProfileGpu[16]` compilation.
  - [x] Implement `MicroLodConfig.java`, `MicroLodProfile.java`, and `MicroLodConfigParser.java` in `voxelc-core` (zero Minecraft dependencies, JDK 25 stdlib only).
  - [x] Run `./gradlew :voxelc-core:test` and confirm green.

## Phase 6: Data-Driven GPU Micro-LOD Primitives (`voxelc-core` Shaders) [checkpoint: 3588034]

- [x] Task: Add `LodProfileGpu` (`std430` 32B) and 4-bit `getGeneralLodProfileId` to `v2_types.slang` and generalize `cutout_lod.slang` 3588034
  - [x] Write failing Slang contract tests asserting `LodProfileGpu` `ArrayStride = 32`, `GeneralQuad` `ArrayStride = 80`, 4-bit `getGeneralLodProfileId`, X/Y/Z 3-axis `evalChain1dLodStretch`, `#` crop 4→2→1→0 `evalCropGridCollapse`, and `TRANSLUCENT -> OPAQUE` Bin 1 → Bin 0 promotion support.
  - [x] Implement `LodProfileGpu`, `evalChain1dLodStretch` (X/Y/Z), `evalCropGridCollapse` (4→2→1→0), and profile-table-driven `evalCutoutLodPreClip` / `evalCutoutLodPostClip` in `v2_types.slang` and `cutout_lod.slang` (preserving zero-remesh runtime updates).
  - [x] Run `./gradlew :voxelc-core:test` and confirm all SPIR-V contract tests pass.

## Phase 7: Pure Physical Multi-Type Classification, X/Y/Z Chain Detector & Two-Tier JSON Loader (`voxelc-adapter`) [checkpoint: 3588034]

- [x] Task: Extend `PhysicalCutoutLodClassifier` & `SubchunkExtractor` for Crop `#`, Clear/Stained Glass shells, and X/Y/Z 1D chains 3588034
  - [x] Write failing unit tests in `voxelc-adapter` covering: (a) `#` crop 4-plane geometric detection -> `crop_grid` (`8`); (b) multi-layer clear glass inner shell -> `clear_glass_inner` (`9`) while outer stays `protected` (`0`); (c) stained glass outer/inner -> `stained_glass_outer` (`10`) / `stained_glass_inner` (`11`); (d) X/Y/Z 1D continuous chains with automatic break on normal/UV/color mismatch (straight rails, same-power redstone, vines) and zero `oct16` corruption; (e) global & per-profile block ID/`#tag` blacklists and `blockOverrides`.
  - [x] Implement pure physical detectors, `Chain1dRunDetector` (X/Y/Z), and `MicroLodRuleResolver` integration in `voxelc-adapter` (`PhysicalCutoutLodClassifier`, `SubchunkExtractor`).
  - [x] Run `./gradlew :voxelc-adapter:test` and confirm green.
- [x] Task: Implement two-tier JSON loader (`assets/voxelc/lod_profiles/*.json` + `config/voxelc_micro_lod.json`) and live GPU `LodProfileGpu[16]` upload plumbing 3588034
  - [x] Write failing unit tests verifying two-tier load/merge order, `F3+T` resource-pack reload, user config override precedence, and `rebuildSections()` trigger only when blacklist/override rules change.
  - [x] Wire `MicroLodConfigLoader` into `voxelc-adapter` and live `LodProfileGpu[16]` compilation in `MicroLodConfigLoader`.
  - [x] Run `./gradlew test` across all modules and confirm green.

## Phase 8: Quality Gates, Duplication Check & Verification [checkpoint: 3588034]

- [x] Task: Run full `./gradlew test`, `npx jscpd --threshold 3`, and verify all binary contracts and module boundaries 3588034
- [x] Task: Wire live `LodProfileGpu[16]` SSBO, cross+1D dual LOD, water/fire profiles, state-aware chains, and client reload lifecycle 1f09317
