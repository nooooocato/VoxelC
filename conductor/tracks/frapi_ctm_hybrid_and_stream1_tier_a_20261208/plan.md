# Implementation Plan — P3.5: COW-Snapshot FRAPI 混合流兼容、Stream 1 Tier A 晋升与百倍无损拓扑 Micro-LOD 收口

**Track ID:** `frapi_ctm_hybrid_and_stream1_tier_a_20261208`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Executes **after** `p2_stabilization_and_mip_lod_20261208` and `world_streaming_lod_v4_20261203` (`[DEC-20261208-02]`, `[DEC-20261208-03]`)  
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

## Phase 2: 唯一 `.ktx2` 升级（`albedo.a==0` JFA 外扩 + `texture_rules.json` 栈合并）、CTM 预缓存与 3 文件 `RASTER_MICRO_CUTOUT` 拆分解耦（`FR-2`, `FR-3`）
*Goal: 合并唯一一次 `.ktx2` 版本升级（修复 `texture_rules.json` 多包叠加、落地仅由 `albedo.a==0` 驱动的 Jump-Flood RGB 空洞外扩与贴花/动画防呆），通过 `SpriteSourceEnumerator` 预热 CTM 精灵，解耦 `raster_larrabee:174` `MacroMask`，并通过 3 文件拆出 `RASTER_MICRO_CUTOUT` 将 `QUAD_SETUP_GENERAL` `ptxas` 从 `90` 压至 `<= 64` 同时解锁微面 Tier-A。*

- [ ] Task: `texture_rules.json` 栈合并、`albedo.a==0` JFA 外扩与 `SpriteSourceEnumerator` CTM `.ktx2` 预缓存
  - [ ] Write failing unit tests for `getResourceStack("voxelc:texture_rules.json")` bottom-to-top sparse merge, `albedo.a==0`-only JFA dilation (`0` `_n.a`/`_s.a` false trigger, decal overlay Castaño-boost bypass, animated `MacroMask` frame union, linear `UNORM` negotiation), and `SpriteSourceEnumerator` (`optifine/ctm/**/*.png` discovery skipping `_n/_s/_e.png` & non-PoT, 100% warm `index.txt` hit)
  - [ ] Implement JFA RGB dilation + `TextureRuleConfig.mergeOverlay` in `voxelc-texture` (`512x+` Tier-B cold-compile throttling) and extract `SpriteSourceEnumerator` into `TierATextureCoordinator` (`< 800L`)
- [ ] Task: Stream 1 Tier A 绑定、`raster_larrabee:174` `MacroMask` 解耦与 3 文件 `RASTER_MICRO_CUTOUT` 间接队列拆分
  - [ ] Write failing unit & L1 shader contract tests verifying: (1) bake-time-promoted `materialId > 0` + `[0, 1]^2` UV remap (`0` in-place UV flip), (2) `raster_larrabee.slang` evaluates 4-mip `MacroMask` + `BC4` `g_AlphaArrays[]` with `g_Batch[q]` warp-hoisted `GeneralQuad` load, and (3) `RASTER_MICRO_CUTOUT` 3-file split brings `QUAD_SETUP_GENERAL` `ptxas <= 64`, unlocks Tier-A micro-cutouts, and keeps `LocalMem == 0 B` & `0/0` spills
  - [ ] Implement Stream 1 Tier A binding, `raster_larrabee` `MacroMask` decoupling + warp-hoist, and 3-file `RASTER_MICRO_CUTOUT` indirect queue pass
- [ ] Task: Phase Verification & Checkpoint
  - [ ] Run `./gradlew contractTest integrationTest` and `ShaderStaticMetricsReportTest`

---

## Phase 2.5: 零分配 $O(n)$ `18^3` 漫水拓扑烘焙器、`BLIT_GENERAL` 零 Sidecar 清理与 V3 遗产原地删除（`FR-4`, `Option A + A2`）
*Goal: 在 `P3` `18^3` COW 快照底座上落地 `0 B`/section 零分配 `TopologicalQuadClassifier`（`18^3` SWAR 空气漫水 + `<=2/16m` `zMin` 浅浮雕剥离 + FRAPI 面哈希 LRU + 森林三壳 SWAR Early-Z + `A2` 细丝/火把保活），清空 `BLIT_GENERAL` 全部 LOD/糊孔负担，并原地物理删除 V3 启发式与 `32 MiB` Sidecar。*

- [ ] Task: `Stream1SectionScratch`、`TopologicalQuadClassifier`（`18^3` SWAR 漫水 + `zMin`）与全品类防穿帮规则
  - [ ] Write failing 2s `:voxelc-core:fastTest` fixtures covering stairs, `+`-pipes, hoppers, cauldrons, 45° louvers, open courtyards (`0` `EXTERIOR -> SEALED` holes), sealed Create casings (`0m` cull), 4,096-quad micro-sculpture $O(n)$ perf gate + `0 B` `ThreadMXBean` steady-state alloc, SWAR `Shell >= 3` cull + `packedMeta[15]` `Shell 1` Early-Z (`#voxelc:disable_volumetric_cutout`), `packedLight[8:1]` static `greedySpan`, 2-bit `depthBiasTier` (`FACE_INSET >= 0.005m`), `A2` `<0.35 px` cull (`lightEmission >= 4` min-1px energy clamp & `STRUCTURAL_LATTICE` exempt), and `>64m` static BE proxies
  - [ ] Implement `Stream1SectionScratch`, `TopologicalQuadClassifier`, and FRAPI quad-list content-hash LRU; switch `tuningParams.z` to raw $S_{\text{micro}} = f_y / (\epsilon_{\text{px}} k_{\text{micro}})$
- [ ] Task: `BLIT_GENERAL` 零 LOD 化与 V3 遗产物理删除（Law 5 Zero Bonsai）
  - [ ] Clamp `uv = clamp(uv, 0.0, 0.9999)` before `camRelPos`/`texUv` in `BLIT_GENERAL`; strip all `uStaticGeneralLodSidecars` reads, `evalChain1dLodStretch`, 6-tap `sampleCutoutShellHoleFallbackRgb`, and hardcoded-sky `solidifyPreblend` (`BLIT_GENERAL` / `RASTER_TRANSLUCENT` safely `<= 56` VGPR)
  - [ ] Physically delete `VanillaModelPrototypeScanner.java`, `CutoutSpriteMaskCache.java`, `QuadLodBaker.java`, `MicroLodGsonLoader.java`, `LodSlangTableGenerator.java`, and `32 MiB` `uStaticGeneralLodSidecars` (`Set 0 [7]` bound to `64B fallbackStorageBuffer`)
- [ ] Task: Phase Verification & Checkpoint
  - [ ] Run `./gradlew build contractTest integrationTest` and `ShaderStaticMetricsReportTest`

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
