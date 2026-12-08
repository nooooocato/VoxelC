# Implementation Plan — P3.5: COW-Snapshot FRAPI 混合流兼容（Continuity / 模组方块 CTM）与 Stream 1 Tier A 晋升

**Track ID:** `frapi_ctm_hybrid_and_stream1_tier_a_20261208`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Executes **after** `p2_stabilization_and_mip_lod_20261208` and `world_streaming_lod_v4_20261203` (`[DEC-20261208-02]`)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1: `SnapshotBlockView` (`18^3` COW Halo) FRAPI Emitter & Hybrid Stream 0 / Stream 1 Routing (`FR-1`)
*Goal: Build `FrapiBlockModelBridge` directly atop `P3`'s immutable `18^3` `VoxelSectionSnapshot` (`SnapshotBlockView implements BlockAndTintGetter`) and `BlockStateDescriptorTable.requiresFrapiEmit` O(1) bit (zero `RenderSectionRegion`), delivering Continuity CTM while preserving Stream 0 8B greedy meshing.*

- [ ] Task: `SnapshotBlockView` & Table-Driven `FrapiBlockModelBridge`
  - [ ] Write failing unit tests in `voxelc-adapter` covering `BlockStateDescriptorTable.requiresFrapiEmit` O(1) fast-path gating, `SnapshotBlockView` `18^3` face/edge/diagonal-corner neighbor & biome/light lookups, per-worker reusable `MutableMesh` emission, `NON_AFFINE` UV rejection to Tier B, and `EMISSIVE_OVERLAY` precedence
  - [ ] Implement `SnapshotBlockView` and `FrapiBlockModelBridge` in `dev.voxelc.adapter.world` wired into `ResourcePackAssetContext` (reload-cleared, zero mutable statics)
- [ ] Task: Stream 1 FRAPI `emitQuads` & Hybrid Stream 0 / Stream 1 Solid Routing
  - [ ] Write failing unit tests verifying Continuity `无缝玻璃 100%`, `无缝 铜格栅`, single-face Stream 0 CTM swaps (`完美 草方块侧面`, `连接 木板` preserving `materialId` greedy merge), and multi-quad (`ctm_compact` / `overlay`) selective Stream 1 fallback with intact `solidOpaque`/`aoSolid` neighbor culling
  - [ ] Wire `FrapiBlockModelBridge` into `P3`'s snapshot extraction & `BlockMaterialRegistry.resolveDirectSpriteMaterial(...)`
- [ ] Task: Phase Verification & Checkpoint
  - [ ] Run `./gradlew :voxelc-adapter:fastTest :voxelc-adapter:pmdBlockingClient` and `./gradlew build`

---

## Phase 2: `SpriteSourceEnumerator` CTM `.ktx2` Pre-Caching & Bake-Time-Safe Stream 1 Tier A Promotion (`FR-2`, `FR-3`)
*Goal: Discover CTM sprites via `SpriteSourceEnumerator` (reusing `P2.1`'s `index.txt`-first async prewarm & `>2,048` multi-pool spill), decouple `raster_larrabee.slang:174` `bakedLight` from `MacroMask`, and promote bake-time-ready Stream 1 `GeneralQuad`s to Tier A `BC7/BC4`.*

- [ ] Task: `SpriteSourceEnumerator` CTM `.ktx2` Discovery & Multi-Pool Partitioning
  - [ ] Write failing unit tests for `SpriteSourceEnumerator` (`optifine/ctm/**/*.png` discovery skipping `_n/_s/_e.png` LabPBR sidecars & non-PoT), 100% warm `index.txt` hit without PNG decode, and `> 2,048`-layer spill partitioning maximizing warp `poolId` uniformity
  - [ ] Extract `SpriteSourceEnumerator` implementations and wire CTM prewarm into `TierATextureCoordinator` (keeping `TierATextureCoordinator` cleanly below the 800-line soft warning)
- [ ] Task: Bake-Time-Promoted Stream 1 Tier A Binding & `raster_larrabee:174` `MacroMask` Decoupling
  - [ ] Write failing unit & L1 shader contract tests verifying: (1) `materialId > 0` + `[0, 1]^2` UV remap occurs **only** when the sprite is already Tier-A promoted at bake time (unpromoted/non-affine sprites stay `materialId = 0` Tier B with zero in-place UV flip; late promotions queue dirty remesh via `ChunkResidencyTable`), (2) `raster_larrabee.slang:174` evaluates `MaterialEntry.macroMaskId` + `g_AlphaArrays[]` even when `META_HAS_BAKED_VERTEX_LIGHT` is set, and (3) `quad_setup_general.slang:172` remains untouched (`0` VGPR increase, `LocalMem == 0 B`, `0/0` spills)
  - [ ] Implement bake-time-promoted Stream 1 Tier A binding in `MinecraftSubchunkQuadCollector` / `SubchunkStream1Baker` and decouple `bakedLight` from `MacroMask` in `raster_larrabee.slang`
- [ ] Task: Phase Verification & Checkpoint
  - [ ] Run `./gradlew contractTest integrationTest` and `ShaderStaticMetricsReportTest`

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
