# Implementation Plan: Track U4 — Fabric FRAPI / Continuity CTM Mod Ecosystem, Stream 1 Tier A Promotion & `.ktx2` JFA Upgrade

**Track ID:** `frapi_ctm_mod_ecosystem_u4_20261210`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Completed & signed-off `Track L-4` (`lod_clean_closure_and_honest_gates_l4_20261217`) per `[DEC-20261210-02]`  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: `CowSectionSnapshot` COW `BlockEntityRenderData`, Runtime `REQUIRES_FRAPI_EMIT` & Hybrid Stream 0/1 Routing (`FR-1`)

*Goal: Enable native Continuity CTM, `FramedBlocks`, and `Chisels & Bits` rendering atop `U1`'s `CowSectionSnapshot` (observing `AGENTS.md`'s `>= 1,000L` extract-first / net `<= 0` LOC rule) while keeping `Stream 0` `8 B` greedy merging intact.*

- [ ] Task: Upgrade runtime `liveModelSet` `REQUIRES_FRAPI_EMIT` detection, add sparse COW `BlockEntityRenderData` capture to `CowSectionSnapshot` (`AGENTS.md` `>= 1,000L` extract-first / net `<= 0` LOC rule), and build `FrapiBlockModelBridge`
  - [ ] Write failing L0 tests (`FrapiBlockModelBridgeTest`, `CowBlockEntityRenderDataTest`) covering Continuity-wrapped vanilla blocks (`glass`, `oak_planks`, `grass_block`), `RenderDataBlockEntity` COW capture (zero live `BlockEntity` retention), per-worker `MutableMesh` + `SpriteFinder` reuse, `NON_AFFINE` Tier-B fallback, unflipped `[0,1]^2` UV + explicit D4 chirality bits for `Stage 3` POM tangent derivation, non-cardinal `GeneralQuad` winding canonicalization (Post-`U4` `SQ48` readiness), and `EMISSIVE_OVERLAY` isolation
  - [ ] Implement `BlockStateDescriptorBaker.bakeSingleState` runtime probe, `CowSectionSnapshot` COW `BlockEntityRenderData` (extracting helpers first if `>= 1,000L` per `AGENTS.md`), and `FrapiBlockModelBridge` wired into `ResourcePackAssetContext`, verifying `./gradlew :voxelc-adapter:fastTest` passes
- [ ] Task: Wire FRAPI `emitQuads` into Stream 1 extraction and hybrid Stream 0 / Stream 1 solid CTM routing
  - [ ] Write failing L0 tests verifying single-face CTM swaps preserve `Stream 0` `materialId` greedy merging (`oak_planks`, `grass_block` side), multi-quad (`ctm_compact`/`overlay`) voxels fall back cleanly to `Stream 1` with intact `solidOpaque`/`aoSolid` neighbor culling, and emitted quad lists feed `U2`'s dynamic content-hash LRU (`TopologicalQuadClassifier.floodFillExteriorAir` on `Stream1SectionScratch`)
  - [ ] Wire `FrapiBlockModelBridge` into section extraction and `BlockMaterialRegistry.resolveDirectSpriteMaterial(...)`, verifying `./gradlew build` passes
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build`, `npx jscpd`, and attach verification git note)

---

## Phase 2: `SpriteSourceEnumerator`, Single `.ktx2` JFA Upgrade & Stream 1 Bake-Time Tier A Promotion (`FR-2`, `FR-3`)

*Goal: Pre-cache Continuity CTM sprites into `.ktx2` with `albedo.a == 0` JFA RGB dilation (extracting `SpriteSourceEnumerator` under `AGENTS.md`'s `>= 1,000L` extract-first / net `<= 0` LOC rule on `TierATextureCoordinator`), promote baked-ready Stream 1 quads to Tier A, and decouple `raster_larrabee` `MacroMask`.*

- [ ] Task: Implement `getResourceStack` `texture_rules.json` merge, `albedo.a == 0`-only JFA RGB dilation in `voxelc-texture`, and `SpriteSourceEnumerator` (`AGENTS.md` `>= 1,000L` extract-first / net `<= 0` LOC rule on `TierATextureCoordinator`)
  - [ ] Write failing L0 tests covering bottom-to-top `texture_rules.json` merge, `albedo.a == 0`-only JFA dilation (`0` `_n.a`/`_s.a` triggers, decal Castaño-boost bypass, animated `MacroMask` union, linear `UNORM` negotiation), `512x+` cold-compile Tier-B fallback throttling, and `SpriteSourceEnumerator` (`optifine/ctm/**/*.png` skipping `_n/_s/_e.png` & non-PoT, `> 2,048`-layer pool partitioning, `100%` warm `index.txt` hit)
  - [ ] Implement `.ktx2` JFA dilation + `TextureRuleConfig` merge in `voxelc-texture` (`512x+` Tier-B cold throttling) and extract `SpriteSourceEnumerator` from `TierATextureCoordinator` (maintaining net `<= 0` LOC per `AGENTS.md`), verifying `./gradlew :voxelc-texture:fastTest :voxelc-adapter:fastTest` pass
- [ ] Task: Implement Stream 1 bake-time-only Tier A binding (with low-priority late-sprite residency remesh) and `raster_larrabee.slang:174` `MacroMask` decoupling + warp-hoisted `GeneralQuad` load
  - [ ] Write failing L0/L1 shader contract tests verifying bake-time-promoted `materialId > 0` + `[0, 1]^2` UV remap (`0` in-place UV flip, low-priority residency remesh promotion for late-compiled sprites, Tier-B fallback telemetry), `raster_larrabee.slang` 4-mip `MacroMask` + `BC4` evaluation with `g_Batch[q]` warp hoist, and Pascal `sm_61` hot-pass hard cap `<= 64` live VGPRs (`QUAD_SETUP_GENERAL <= 72 sm_61/sm_75 / <= 75 sm_70 ptxas`), `0/0` spills, & `LocalMem == 0 B`
  - [ ] Implement Stream 1 Tier A binding + late-sprite remesh hook and `raster_larrabee` decoupling + warp hoist, verifying `./gradlew contractTest integrationTest gpuSmoke` pass
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, `npx jscpd`, and attach verification git note)

---

## Phase 3: Live Continuity + Compat Mod Verification, A/B Benchmark & Final Sign-Off

*Goal: Verify visual parity, Tier A `xray` bindings, `< 10%` compat-mod perf budget, and full 10-module hygiene.*

- [ ] Task: Live Real-GPU Visual Parity, X-Ray & Warm Reload Verification (`runClientVvl` + `VoxelCDebugCli`)
  - [ ] Run `compare --baseline vanilla` on showcase (`3×3` `minecraft:glass`, `3×3` `oak_planks`, `2×2` `grass_block`, `copper_grate`, `redstone_lamp`, `oak_leaves`, `crafting_table`, `FramedBlocks` `RenderDataBlockEntity`, FreshAnimations)
  - [ ] Run `VoxelCDebugCli xray` confirming active `TIER_A(...)` + `MacroMask` bindings, `100%` warm CTM `.ktx2` reload hit, and `0` VVL errors
- [ ] Task: 4-Lane A/B Performance Benchmark & Full Quality Audit
  - [ ] Run Lane-1 `./gradlew gpuSmoke` (unified Pascal `sm_61` hot-pass hard cap `<= 64` live VGPRs / `>= 50%` occupancy, `0/0` spills, `0 B LocalMem`), Lane-3 `runClientSyncVal` (`0` `SYNC-*`), and Lane-4 `e2a-live` comparing `-Dvoxelc.compatMods=true` vs `false` (`< 10%` regression budget, `0 B` steady-state hot-path heap alloc, `0` VMA/LWJGL leaks)
  - [ ] Refresh `./gradlew repoAtlas` (verifying `AGENTS.md` `>= 1,000L` extract-first / net `<= 0` LOC rule on `CowSectionSnapshot` & `TierATextureCoordinator`), `./gradlew coverageReport`, and 10-module `npx jscpd < 3%`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — present Continuity CTM + mod showcase Track E2E Verification Checklist to user, await explicit sign-off, attach verification git note, and prepare archival ahead of `Stage 2`)
