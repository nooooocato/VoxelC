# Implementation Plan — FRAPI 混合流兼容（Continuity / 模组方块 CTM）与 Stream 1 Tier A 晋升

**Track ID:** `frapi_ctm_hybrid_and_stream1_tier_a_20261208`  
**Spec:** [spec.md](./spec.md)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: FRAPI Neighborhood Model Emitter & Hybrid Stream 0 / Stream 1 Routing (`FR-1`)
*Goal: Integrate `FabricBlockStateModel.emitQuads(...)` cleanly inside `voxelc-adapter` with zero overhead on standard vanilla models, making Continuity Stream 1 CTM (`无缝玻璃 100%`, `无缝 铜格栅`) work immediately while keeping single-quad Stream 0 CTM swaps (`完美 草方块侧面`, `连接 木板`, `无缝 红石灯`) on 8B greedy meshing and routing only multi-quad/overlay border voxels to Stream 1.*

- [ ] Task: FRAPI Block Model Bridge & O(1) Vanilla Fast-Path Guard (`FrapiBlockModelBridge`)
  - [ ] Write failing unit tests in `voxelc-adapter` covering O(1) vanilla vs custom FRAPI `BlockStateModel` detection, per-worker reusable `MutableMesh` emission, `QuadView` metadata preservation (UV, normal, tintIndex, chunkLayer, emissive, AO, cullFace), and safe null/headless fallback
  - [ ] Implement `FrapiBlockModelBridge` in `dev.voxelc.adapter.world` wrapping `Renderer.get().mutableMesh()` + `SpriteFinder`, wired into `ResourcePackAssetContext` (reload-cleared, zero mutable statics)
- [ ] Task: Stream 1 FRAPI `emitQuads` Extraction (`MinecraftSubchunkSource` + `MinecraftSubchunkQuadCollector`)
  - [ ] Write failing unit tests verifying Stream 1 FRAPI models emit neighborhood-aware quads with exact per-quad `ChunkSectionLayer`, `lightEmission`, tint, and cullface handling while vanilla models remain on the existing fast path
  - [ ] Wire `FrapiBlockModelBridge` into `MinecraftSubchunkSource.extractStaticModelQuads(...)` so Continuity `无缝玻璃 100%`, `无缝 铜格栅`, and FRAPI mod non-full blocks extract directly through `emitQuads`
- [ ] Task: Hybrid Stream 0 / Stream 1 Routing for FRAPI-Wrapped Solid Blocks
  - [ ] Write failing unit tests for hybrid solid-block classification and `BlockMaterialRegistry` direct-sprite material registration: single unit-face CTM sprite swaps stay on Stream 0 with dynamic `materialId` (preserving greedy merge across matching CTM tiles); multi-quad (`ctm_compact` / `overlay`) or emissive-overlay voxels route selectively to Stream 1 without leaving neighbor face-culling holes
  - [ ] Implement per-voxel FRAPI face inspection & caching in `MinecraftSubchunkSource` / `Custom3DModelCache` + `BlockMaterialRegistry.resolveDirectSpriteMaterial(...)` (with automatic Tier A sprite ingestion for CTM sprites)
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] Run `./gradlew :voxelc-adapter:fastTest :voxelc-adapter:pmdBlockingClient` and `./gradlew build`

---

## Phase 2: CTM `.ktx2` Pre-Caching, Release Toggle & Stream 1 `GeneralQuad` Tier A Promotion (`FR-2`, `FR-3`, `FR-4`)
*Goal: Pre-cache Continuity/CTM sprites into standard `.ktx2` files at resource load (default 3 low-priority threads), expose `enableStreamingTextureCompile` & progress reporting, and promote eligible Stream 1 `GeneralQuad`s (leaves, 3D models, glass) to Tier A `BC7_UNORM` / `BC4_UNORM` + dynamic 2-bit `MacroMaskHeader` with automatic Tier B fallback.*

- [ ] Task: CTM `.ktx2` Pre-Cache Expansion, Progress Reporting & `enableStreamingTextureCompile` Option
  - [ ] Write failing unit tests in `VoxelCOptionsTest` and `TierATextureCoordinatorTest` for `enableStreamingTextureCompile` parsing/upgrade/`-Dvoxelc.texture.streaming` override, `optifine/ctm/**/*.png` discovery (skipping `_n/_s/_e.png` sidecars & non-PoT), warm 100% cache hit persistence, and progress milestone reporting
  - [ ] Extend `VoxelCOptions` + `VoxelCClientRuntime` + `TierATextureCoordinator.prewarmFromResourceManager(...)` to scan CTM sprites into standard `.ktx2` (`<namespace>/<path>_<hash8>.ktx2` + `_alpha.ktx2`), wire `enableStreamingTextureCompile`, and emit structured pre-cache progress logs
- [ ] Task: Stream 1 `GeneralQuad` Tier A Binding, Local UV Remap & Zero-Breakage Tier B Fallback
  - [ ] Write failing unit tests for Stream 1 single-sprite UV containment (`isUvInsideSingleSpriteBounds`), atlas-to-local `[0, 1]^2` UV remapping, per-sprite `MaterialEntry` registration (color + cutout alpha + animSlot + macroMaskId), and automatic Tier B (`materialId = 0`) fallback on UV escape / non-PoT / unpromoted sprites
  - [ ] Implement Stream 1 Tier A material binding in `MinecraftSubchunkQuadCollector` / `SubchunkStream1Baker` / `BlockMaterialRegistry` so eligible static `GeneralQuad`s reference Tier A `MaterialEntry` handles and dynamic 2-bit `MacroMaskHeader`
- [ ] Task: Stream 1 Shader & X-Ray Contract Parity Verification
  - [ ] Write/update contract tests verifying `blit_general.slang`, `raster_larrabee.slang` (`CutoutEnabledPolicy` `testMacroBlockMask` + `g_AlphaArrays[]`), and `quad_setup_general.slang` handle Stream 1 Tier A `GeneralQuad` local UVs, animations, and Tier B fallback seamlessly with `0/0` spills and `LocalMem == 0 B`
  - [ ] Verify `ShaderStaticMetricsReportTest`, `ShaderStructLayoutParityTest`, and `ArchitectureBoundaryGuardTest` pass with zero regressions
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] Run `./gradlew contractTest integrationTest` and `./gradlew :voxelc-adapter:pmdBlockingClient`

---

## Phase 3: Live Real-GPU Validation (Continuity + EMF/ETF), Performance Benchmark & Final Quality Gates (`NFR-1..4`, `AC-1..4`)
*Goal: Validate Continuity CTM + FreshAnimations + Stream 1 Tier A live on GTX 1070 with VVL, measure A/B performance against the `< 10%` regression budget, and pass all 8-module CI & GPU gates.*

- [ ] Task: Live Real-GPU Visual Parity & X-Ray Validation (`runClientVvl` + `VoxelCDebugCli`)
  - [ ] Run live Vanilla Diff (`compare --baseline vanilla`) on showcase containing 3×3 `minecraft:glass` (`无缝玻璃 100%`), 3×3 `minecraft:oak_planks` (`连接 木板`), 2×2 `minecraft:grass_block` step (`完美 草方块侧面`), `copper_grate`, `redstone_lamp`, `oak_leaves` (bushy), `crafting_table` (3D), FreshAnimations villager, and white-spotted horse
  - [ ] Run `VoxelCDebugCli xray` on `oak_leaves`, `crafting_table`, `glass`, and CTM `grass_block` side to verify active `TIER_A(...)` bindings, intact `MacroMask` classification, and `0` VVL errors
  - [ ] Verify warm cache reload (`100%` hits incl. CTM `.ktx2`) and `enableStreamingTextureCompile:false` mode cleanly
- [ ] Task: A/B Performance Benchmark & Live Driver ISA Audit
  - [ ] Run `profile-passes --samples 5` and capture chunk meshing / Stream 0 greedy-merge metrics with `-Dvoxelc.compatMods=true` vs `-Dvoxelc.compatMods=false`; confirm `< 10%` regression budget
  - [ ] Pull `/api/shader-isa` and confirm all 17 compute passes satisfy `LocalMem == 0 B`, `Spill == 0`, `Viol == False`, `VGPR <= 64`
- [ ] Task: Full 8-Module Quality Gates & Clean Teardown
  - [ ] Run `./gradlew repoAtlas build gpuSmoke` and inspect `build/reports/atlas/index.md` (`large-files.md`, `arch-cycles.md`, PMD hotspots)
  - [ ] Run 8-module `npx jscpd ... --threshold 3` and verify `< 3%` duplication
  - [ ] Confirm clean shutdown with `0` VoxelC VMA / LWJGL leaks
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
