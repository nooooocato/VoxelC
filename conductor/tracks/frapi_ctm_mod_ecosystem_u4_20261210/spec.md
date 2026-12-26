# Specification: Track U4 — Fabric FRAPI / Continuity CTM Mod Ecosystem, Stream 1 Tier A Promotion & `.ktx2` JFA Upgrade

**Track ID:** `frapi_ctm_mod_ecosystem_u4_20261210`  
**Track Type:** Feature (Mod Ecosystem Compatibility & Texture Pipeline)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261217-01]` in [ACTIVE.md](../../decisions/ACTIVE.md) *(with archived contracts `DEC-20261210-01` & `DEC-20261212-01`)*  
**Prerequisite Baseline:** Completed & signed-off `Track L-4` (`LOD 0..4` nested monotone pyramid + `RASTER_MICRO_CUTOUT`, `BSK-on-80B` + dynamic content-hash LRU `TopologicalQuadClassifier`, and `64 MiB` sidecar retirement).  
**Priority:** **Track U4** — Executes strictly after `Track L-4` per `[DEC-20261210-02]` and immediately ahead of `Stage 2` (`stage2_temporal_substrate_and_light_cache_20261206`) and `Stage 3` (`stage3_shader_operator_fusion_20261207`).

---

## 1. Overview
Landing atop the unified `LOD 0..4` terrain backbone (`L-4`), Track `U4` completes VoxelC's third-party Fabric mod rendering compatibility and Stream 1 Tier-A texture closure without touching the already-completed Band-1 Micro-LOD or Band-2 horizon subsystems:
1. **Fabric Rendering API (`FRAPI`) & Continuity CTM**: Directly reuse `CowSectionSnapshot` (`BlockAndTintGetter`, observing `AGENTS.md` `>= 1,000L` extract-first / net `<= 0` LOC rule) with main-thread COW `BlockEntityRenderData` capture (`RenderDataBlockEntity.getRenderData()`, zero live `BlockEntity` retention) and runtime `liveModelSet.get(state)` `REQUIRES_FRAPI_EMIT` detection so Continuity (`无缝玻璃`, `连接木板`, `完美草方块侧面`, `无缝铜格栅`, emissive overlays), `FramedBlocks`, and `Chisels & Bits` render natively while preserving `Stream 0` `8 B` greedy merging on single-face solid CTM swaps.
2. **Stream 1 `GeneralQuad` Bake-Time-Only Tier A Promotion**: Promote baked-ready Stream 1 sprites (`materialId > 0`, affine single-sprite UV, PoT `4..4096`) to Tier A `BC7/BC4` + 4-mip `MacroMask`, decouple `raster_larrabee.slang:174` `META_HAS_BAKED_VERTEX_LIGHT` from `MacroMask` evaluation, and warp-hoist `resolveRawGeneralQuadForPrim` per `g_Batch[q]`.
3. **Single `.ktx2` Upgrade & `SpriteSourceEnumerator`**: Extract `SpriteSourceEnumerator` (discovering `optifine/ctm/**/*.png` while maintaining `AGENTS.md`'s `>= 1,000L` extract-first / net `<= 0` LOC rule on `TierATextureCoordinator`), upgrade `texture_rules.json` to `getResourceStack` bottom-to-top merge, and land the single `.ktx2` encoder bump (`albedo.a == 0`-only Jump-Flood RGB dilation, decal Castaño-boost bypass, animated `MacroMask` frame union, linear `UNORM` negotiation, and `512x+` cold-compile throttling).

---

## 2. Functional Requirements

### FR-1: `CowSectionSnapshot` COW `BlockEntityRenderData`, Runtime `REQUIRES_FRAPI_EMIT` & Hybrid Stream 0/1 Routing
- Upgrade `BlockStateDescriptorBaker.bakeSingleState` to inspect runtime `liveModelSet.get(state)` at reload and mark `requiresFrapiEmit = true` whenever a block is wrapped by Continuity `CtmBlockStateModel`/`EmissiveBlockStateModel` or custom `FabricBlockStateModel.emitQuads(...)` (including wrapped vanilla blocks like `minecraft:glass`, `oak_planks`, `grass_block`); unmodified vanilla states stay on the `O(1)` fast path.
- Keep `CowSectionSnapshot` clean under `AGENTS.md`'s `>= 1,000L` extract-first / net `<= 0` LOC rule (zero redundant `SnapshotBlockView` wrapper, zero `RenderSectionRegion`), adding sparse main-thread COW `RenderDataBlockEntity.getRenderData()` capture for lock-free worker lookup in `getBlockEntityRenderData(BlockPos)`.
- Reuse per-worker `MutableMesh` and `SpriteFinder` inside `FrapiBlockModelBridge` (`voxelc-adapter`, wired into `ResourcePackAssetContext`, zero mutable statics):
  - Mark non-affine FRAPI quads `NON_AFFINE` and fall back cleanly to Tier B (`materialId = 0`); preserve unflipped `[0,1]^2` UV + explicit D4 chirality bits for `Stage 3` POM tangent derivation; isolate geometric `EMISSIVE_OVERLAY` from `Stage 3` LabPBR texel emission.
  - On `STREAM0_SOLID` blocks with `requiresFrapiEmit == true`, route single standard unit-face swaps back to **Stream 0** via `BlockMaterialRegistry.resolveDirectSpriteMaterial(...)` (preserving `8 B` greedy merging), and fall back strictly multi-quad (`ctm_compact` / `overlay` / custom 3D / emissive overlay) voxels to **Stream 1** with intact `solidOpaque` / `aoSolid` neighbor culling.
  - Feed FRAPI emitted quad lists directly into `Track U2`'s dynamic emitted-quad content-hash LRU (`TopologicalQuadClassifier.floodFillExteriorAir` on `Stream1SectionScratch`, `0` duplicate Micro-LOD work).

### FR-2: Stream 1 Bake-Time-Only Tier A Promotion, Non-Cardinal Winding Canonicalization & `raster_larrabee` `MacroMask` Decoupling
- Bind `GeneralQuad` to `materialId > 0` (`[0, 1]^2` local sprite UV) **only** when PoT `4..4096`, affine, strictly inside single-sprite UV bounds, AND `promotedSprites.get(key) != null` at bake time (zero in-place Tier B ↔ Tier A UV flip; late-compiled sprites promote via low-priority residency remesh).
- **Post-`U4` `SQ48` Readiness (`[DEC-20261212-01]` / `U2` Escalation #1)**: Canonicalize non-cardinal `GeneralQuad` vertex winding at Stream-1 extraction time and report remaining Tier-B fallback rate (`NON_AFFINE` / non-PoT) in diagnostics so Post-`U4` `SQ48` (`80 -> 48 B`) can verify whether eligible static Stream-1 quads reach `100%` Tier-A sprite-local UVs (or isolate `< 0.1%` Tier-B non-affine quads cleanly).
- Decouple `META_HAS_BAKED_VERTEX_LIGHT` from `getMaterialMacroMaskId(mat)` / `maskUsesSpriteUv` in `raster_larrabee.slang:174-184` and hoist `resolveRawGeneralQuadForPrim` per warp on `g_Batch[q]` (`32×` fewer redundant loads).

### FR-3: `SpriteSourceEnumerator` (`AGENTS.md` `>= 1,000L` Extract-First) & Single `.ktx2` JFA Upgrade
- Extract `SpriteSourceEnumerator` (vanilla atlas / Continuity `optifine/ctm/**/*.png` / Mod API, skipping `_n/_s/_e.png` LabPBR companion maps and non-PoT textures), reusing warm `index.txt` pre-hash hits and `> 2,048`-layer pool partitioning under `AGENTS.md`'s `>= 1,000L` extract-first / net `<= 0` LOC rule on `TierATextureCoordinator`.
- Upgrade `ResourcePackSpriteDecoder` / `TextureRuleConfig` to `getResourceStack("voxelc:texture_rules.json")` bottom-to-top sparse merge, add linear `UNORM` negotiation in `GpuTextureFormatNegotiator`, throttle `512x+` cold-compile Tier-B fallbacks against 8 GB OOM, and land `albedo.a == 0`-only Jump-Flood RGB dilation in `voxelc-texture` (never triggering on `_n.a`/`_s.a`, bypassing Castaño alpha boost on decal overlays like `TINT_GRASS_SIDE`, taking full-frame alpha union for animated `MacroMask`).

---

## 3. Non-Functional Requirements
- **Strict 10-Module Boundary**: Fabric Rendering API (`net.fabricmc.fabric.api.client.renderer.v1.*`) confined strictly to `voxelc-adapter`; `voxelc-texture` remains Vulkan/MC-free; `voxelc-core` remains MC/Fabric-free; `CowSectionSnapshot` and `TierATextureCoordinator` follow `AGENTS.md`'s `>= 1,000L` extract-first / `>= 1,500L` net `<= 0` LOC rule (`>= 800L` tracked as soft review radar in `large-files.md`).
- **Silicon & Performance Budgets**: All compute passes keep `LocalMem == 0 B`, `0/0` spills, Pascal `sm_61` hot-pass hard cap `<= 64` live VGPRs (`50%` occupancy; `<= 48` observational telemetry; `QUAD_SETUP_GENERAL <= 72 sm_61/sm_75 / <= 75 sm_70 ptxas`); `-Dvoxelc.compatMods=true` vs `false` regression budget `< 10%`; `0 B` steady-state hot-path heap alloc; `jscpd < 3%`, `pmdBlocking` `0` violations.

---

## 4. Acceptance Criteria
1. **L0 / L1 / L2 Gates**: `./gradlew build`, 10-module `npx jscpd < 3%`, `./gradlew repoAtlas` (verifying `AGENTS.md` `>= 1,000L` extract-first / net `<= 0` LOC rule on `CowSectionSnapshot` & `TierATextureCoordinator`), and `./gradlew coverageReport` (`> 80%` Tier-1 coverage radar) pass.
2. **Lane-1 Headless GPU (`./gradlew gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `LocalMem == 0 B`.
3. **Lane-2 Live VVL (`runClientVvl` + `compare --baseline vanilla` + `xray`)**: Verified Continuity `无缝玻璃 100%`, `连接木板`, `完美草方块侧面`, `copper_grate`, `redstone_lamp`, `oak_leaves`, `crafting_table`, `FramedBlocks` / `RenderDataBlockEntity`, FreshAnimations, active `TIER_A(...)` + `MacroMask` bindings in `xray`, `100%` warm CTM `.ktx2` cache hit, and `0` VVL errors.
4. **Lane-3 SyncVal (`runClientSyncVal`)**: `0` `VoxelC::*` `SYNC-*` hazards.
5. **Lane-4 VVL-Free A/B Benchmark (`e2a-live`)**: `< 10%` compat-mod delta vs baseline, `0` VoxelC VMA/LWJGL leaks on exit.
6. **Mandatory User Visual Sign-Off**: Player signs off on Continuity CTM + mod showcase parity and warm resource-pack reload.

---

## 5. Out of Scope (Strictly Deferred)
- Temporal reprojection (`uLightHistory`, `prev_` SDK) -> **`Stage 2`**.
- LabPBR `_n/_s/_e` lazy loading (`Pack-0 0/0/0`), `CanvasSurface` LayerStack & `voxelcConeTrace*` -> **`Stage 3`**.
- Secondary-ray `4×4×4` 64-tree Brickmap (`voxelcTraceVoxel*`) -> **`P6`**.
