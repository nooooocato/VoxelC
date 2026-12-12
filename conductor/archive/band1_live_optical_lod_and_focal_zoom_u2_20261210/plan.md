# Implementation Plan: Track U2 — Band-1 Live Optical/Topological `LOD 0` (`BSK-on-80B`), `0 ms` Focal Zoom & Configurable Preset UI

**Track ID:** `band1_live_optical_lod_and_focal_zoom_u2_20261210`  
**Spec:** [spec.md](./spec.md)  
**Prerequisite:** Completed & signed-off `Track U1` (`unified_lod_backbone_and_watertight_floor_u1_20261210`)  
**Workflow Reference:** [conductor/workflow.md](../../workflow.md)

---

## Phase 1 (`U2a` First — Zero-ABI Infrastructure): Per-Pool `TLSF(16, SL=8)`, `LightGrid` Valve, `+0 B` VRAM Rebalance & Stream-1 Audit Counter (`FR-3.3`) [checkpoint: 5b82a87]

*Goal: Relieve `RD = 16..32` `VOXEL_QUADS` / `GENERAL_QUADS` buddy waste and `LIGHT_GRID` pressure at `0` GPU ABI risk before touching Stream-1 shaders, and instrument `leaves_shell_0` residency.*

- [x] Task: Upgrade per-pool quad allocation to `O(1)` `TLSF(16, SL=8)`, add dynamic `LightGrid` valve (`32,768` slots / `182.25 MiB`), rebalance `BIOME_PALETTE 128 -> 64 MiB` (`+0 B` net VRAM, no unified aliased `VkBuffer`), and wire `lodClass × {<109m, >=109m}` Stream-1 audit counter
  - [x] Write failing L0/L2 tests verifying: (a) per-pool `TLSF(16, SL=8)` enforces `<= 12.5%` above-min-block rounding overhead, `<= 16 MiB` combined host metadata, `0 B` steady-state heap alloc, `0` premature OOM below `80%` logical load across `100,000+` mixed-size flight churn cycles, and `100%` full-free boundary-tag coalescing back to `capacity`; (b) `FLAG_UNIFORM_LIGHT` valve activates for non-uniform live sections beyond `16c` or at `>= 85%` `lightGridSlotAllocator` occupancy (`32,768` slots); (c) `BIOME_PALETTE` `64 MiB` resize stays within `1.8 GiB` cap while reserving headroom for `VOXEL_QUADS 192 MiB` + `U3.5 64 MiB`; (d) Stream-1 audit counter accurately splits `leaves_shell_0` `< 109 m` vs `>= 109 m`
  - [x] Implement per-pool `TLSF(16, SL=8)`, dynamic `LightGrid` valve, `BIOME_PALETTE` resize, and Stream-1 `lodClass` audit counter, verifying `./gradlew build gpuSmoke` pass
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, L1.5 `.vctrace` replay / `npx jscpd`, verify `VOXEL_QUADS`/`GENERAL_QUADS` utilization drop, and attach verification git note)

---

## Phase 2 (`U2b` Initial Split — Tightened to `<= 72 sm_61/sm_75 / <= 75 sm_70` in Phase 4b): 3-File `RASTER_MICRO_CUTOUT` Split & `QUAD_SETUP_GENERAL` VGPR Lock (`FR-1`) [checkpoint: 4505c5b]

*Goal: Split micro-cutout rasterization out of `QUAD_SETUP_GENERAL` into an indirect compute pass, cutting setup reads `88 B -> 48 B` via Slang DCE and permanently retiring the `90/96` temporary exemption.*

- [x] Task: Implement `RASTER_MICRO_CUTOUT` pass and lock `QUAD_SETUP_GENERAL` `STRICT_BUDGETS <= 74 ptxas`
  - [x] Write failing L1 shader contract & budget tests (`ShaderStaticMetricsReportTest`, `RenderGraphContractTest`) asserting `QUAD_SETUP_GENERAL <= 74 ptxas` (`<= 48` live), `RASTER_MICRO_CUTOUT` `0/0` spills & `0 B LocalMem`, and `0` Set-0 binding shifts
  - [x] Add `RASTER_MICRO_CUTOUT` across `quad_setup_general.slang`, `ComputePassId`, and `ProductionRenderGraphBuilder`, removing inline cutout scatter from `QUAD_SETUP_GENERAL`, and verify `./gradlew contractTest gpuSmoke` pass
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, `npx jscpd`, Lane-3 `runClientSyncVal`, and attach verification git note)

---

## Phase 3 (`U2b` Pre-4b Baseline — 3-Shell & `A2` Heuristics Superseded by Phase 4b 2-Shell `BSK-on-80B`; `64 MiB` Sidecar & 5 V3 Classes Retired): Zero-Alloc $O(n)$ `TopologicalQuadClassifier`, `K3a` Mip Dilation & `64 MiB` Sidecar Retirement (`FR-2`)

*Goal: Replace $O(n^2)$ `QuadLodBaker` and reflection-based `CutoutSpriteMaskCache` with `2.2 KB` L1 SWAR topological classification, Forest 3-Shell Early-Z, `1.0×` `K3a` Mip RGB dilation, and full category rules while reclaiming `64 MiB` VRAM (`8 B × 8,388,608`) to complete the `+0 B` net pool rebalance (`VOXEL_QUADS 192 MiB` + `64 MiB U3.5` reserve).*

- [x] Task: Implement `Stream1SectionScratch`, `TopologicalQuadClassifier` (`18³` SWAR flood-fill + `zMin`), Forest 3-Shell Early-Z, `K3a` Mip dilation, and `FLUID_TRANSLUCENT`/`CUBE_GLASS`/`A2` rules
  - [x] Write failing L0/L2 tests (`TopologicalQuadClassifierTest`, `ForestThreeShellTest`, `A2CategoryRulesTest`, `CoveragePreservingMipDilationTest`) verifying: (a) stairs, pipes, hoppers, louvers, open courtyards (`0` false `SEALED` holes) vs sealed cavities (`0 m` cull); (b) $O(n)$ timing on 4,096-quad micro-sculpture + `0 B` `ThreadMXBean` alloc; (c) `Shell >= 3` cull, `Shell 0` never blurred, `Shell 1` `packedMeta[15]` Early-Z + `#voxelc:disable_volumetric_cutout`; (d) `K3a` extracts `R8` alpha mip chain first, preserves bit-identical `RGBA8` `alpha` (`TierA=0` parity), dilates `alpha == 0` RGB with 2-pass `1.0×` nearest-opaque RGB (zero `0.62×` baked darkening), and applies `porosityAo` on BOTH `Shell 1` and shader-solidify paths into `CanvasSurface.ao`; (e) `CUBE_GLASS` inner cull, `lightEmission >= 4` min `1.0 px` energy-conserving fire/torch clamp, `< 0.35 px` thin clutter cull with `STRUCTURAL_LATTICE` exemption, and `> 64 m` static BE proxies
  - [x] Implement `Stream1SectionScratch`, `TopologicalQuadClassifier`, and `K3a` Mip dilation across `voxelc-core`/`voxelc-texture`, switch `uFrame.tuningParams.z` to physical focal scale $S_{\text{micro}}$, and verify `./gradlew fastTest integrationTest` pass
- [x] Task: Clean `BLIT_GENERAL` / `RASTER_TRANSLUCENT`, physically delete V3 heuristics & `64 MiB` `uStaticGeneralLodSidecars`, and finalize `VOXEL_QUADS 192 MiB` + `64 MiB U3.5` reserve rebalance
  - [x] Write failing L1 contract tests asserting `BLIT_GENERAL <= 56` live VGPRs, `0` references to `uStaticGeneralLodSidecars` / `CutoutSpriteMaskCache` / `QuadLodBaker` / `VanillaModelPrototypeScanner`, and `Set 0 [7]` cleanly bound to `64 B fallbackStorageBuffer`
  - [x] Migrate `VOLUMETRIC_HIGH_FILL_CUTOUT` to `MacroMaskRegistry`, strip V3 LOD / 6-tap fallback / `solidifyPreblend` code from `BLIT_GENERAL` and `RASTER_TRANSLUCENT`, add `uv = clamp(uv, 0.0, 0.9999)` guard, physically delete the retired V3 classes and `64 MiB` SSBO, and apply the finalized `VOXEL_QUADS 192 MiB` quota, verifying `./gradlew build gpuSmoke` pass
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` — run `./gradlew build gpuSmoke`, `npx jscpd`, verify `64 MiB` sidecar retirement + `+0 B` net VRAM balance in `gpu-smoke-report.md`, and attach verification git note) [checkpoint: 2539d71]

---

## Phase 4a (`U2b` Legacy Baseline — Superseded on Stream-1 LOD by Phase 4b): `<= 0.85 × R_live` Water Convergence, `K3c`, `0 ms` Zoom & Preset UI (`FR-3`, `FR-4`)

*Goal: Deliver same-pixel SyncVal-safe water convergence, `0 ms` Spyglass zoom wiring, `K3c` gating, and 4-preset UI plumbing prior to Phase 4b's `BSK-on-80B` Stream-1 redesign.*

- [x] Task: Clamp Band-1 curves to `<= 0.85 × R_live`, apply `K3c` gating (`LOD 0` `FLAG_FLORA_SPLAT` OFF by default), and implement same-pixel SyncVal-safe water convergence & `0 ms` Spyglass zoom
  - [x] Write failing L0/L1/L2 tests verifying: (a) all `M0..M3` transitions complete before `0.85 * R_live` at `RD = 2, 5, 12, 32`; (b) `lodFocalGain = 10x` restores `M0` buckets & transparency in 1 frame with `0` CPU remesh; (c) `RASTER_TRANSLUCENT` uses strictly same-pixel depth + analytical Beer-Lambert (`<= 64` live VGPRs, `0` off-pixel `RWTexture2D` reads); (d) `blit_voxel:349` `wTop` is gated to `(sectionLod > 0u) & smoothstep(24, 64, dist / lodFocalGain)` and `liveLod0MaxRadius` (`R_live = 16c`) is OFF by default (`PERFORMANCE` preset opt-in only)
  - [x] Implement `0.85 * R_live` clamping, `K3c` `wTop` gate, same-pixel water convergence, and `0 ms` Spyglass zoom wiring, verifying `./gradlew build gpuSmoke` pass
- [x] Task: Implement 4-Preset + 3-Knob UI and cold-reload `lod_policy.json` -> `LodPolicyCompiler` (enforcing `K3b`)
  - [x] Write failing L0 tests (`LodPolicyCompilerTest`, `LodPresetSolverTest`) verifying 4 presets auto-seeded by `AdaptiveParameterSolver` + `LodPresetSolver`, historical pre-4b `K3b` ordering *(superseded in Phase 4b by `holeFill4` `0.72..0.85 × R_live` strictly before Shell-1 `0.88 × R_live`)*, JSON cold-reload parsing, and hard rejection/clamping of any non-monotonic, `LIVE > RD`, Nether-HF, or watertight-disabling override
  - [x] Implement `LodPolicyCompiler` (`voxelc-core`), cold-reload `Gson` loader (`voxelc-adapter`), and 4-preset + 3-knob UI, verifying `./gradlew fastTest` passes

---

## Phase 4b (`[DEC-20261212-01]`): `BSK-on-80B` Unified Optical/Topological LOD, Cross-Band Foundation & Law-5 Deletions (`FR-2`, `FR-3`, `FR-4`, `§3`) [checkpoint: a4147fc]

*Goal: Replace the legacy 4-bucket hard-cut system with continuous 255-level `BSK-on-80B`, fix all optical/preset/glass/vine/emissive defects, wire the zero-reg `U3` cross-band foundation hooks (`0` `.vclod` v4 churn), and physically delete all Law-5 dead bonsai before final 4-lane sign-off.*

- [x] Task: Implement `BSK-on-80B` binary encoding, `O(n + 256)` counting sort, sign-bit zero-reg `QUAD_SETUP_GENERAL`, `solidifyFarM` uniform, cross-band `tileSpan`/translucent shader hooks, `CanvasSurface.ao` decoupling, `auxFlags` guard, and monotonic `kMicro`
  - [x] Write failing L0/L1 tests (`BskSurvivalCodecTest`, `LodParameterSolverTest`, `ShaderStructLayoutParityTest`, `ShaderStaticMetricsReportTest`) verifying: (a) `LodParameterSolver` `S_micro = (f_y * kMicro) / epsPx` (seeded via `AdaptiveParameterSolver` / `LodPresetSolver`) yields strictly monotonic `Perf (0.5625×) < Bal (1.0×) < Epic (1.50×) < Vista (1.875×)` and `VegQ 0/1/2 = 0.75/1.00/1.25×`; (b) `packedColor.A` (non-translucent) and `packedLight[31:24]` (`TRANSLUCENT && dirHint < 6`) round-trip `u8 dSurv`, `uFrame.tuningParams.w[23:16]` packs `solidifyFarM`, `O(n + 256)` descending counting sort incurs `0 B` steady-state heap alloc, and `SectionMeta.reserved.x` packs `alwaysCount[15:0] | (maxFiniteKey[7:0] << 16)`; (c) `QUAD_SETUP_GENERAL` (`secMinDistEff` dead at early-break + sign-bit `g_SecMinDistEff < 0` for `LOD >= 1`) locks `STRICT_BUDGETS <= 72` (`sm_61/sm_75 <= 72, sm_70 <= 75 ptxas`, `<= 48` live), `RASTER_MICRO_CUTOUT` (`<= 92 ptxas` [`78 sm_75 / 89 sm_61 / 92 sm_70`], `u8×u8 tileSpan` + Tier-A `MacroMask` UV fix), `RASTER_LARRABEE_CUTOUT` (`<= 96 ptxas` [`72 sm_61/sm_75 / 96 sm_70`], `u8×u8 tileSpan`), `BLIT_GENERAL` (`<= 64 sm_61 ptxas` [`62 sm_75 / 61 sm_70`], `<= 56` live, `.A` select + `capAniso = !hasTileRepeat` + `CanvasSurface.ao` without `albedo *= 0.50` + `!hasBakedVertexLight` `depthBiasTier` guard), `BLIT_VOXEL` (`<= 76 ptxas` / `<= 56` live), and `RASTER_TRANSLUCENT` (`<= 94 sm_61 ptxas` [`88 sm_75 / 95 sm_70`] / `<= 64` live, `Way A` layer-scoped `packedMeta[15]` solid-alpha skip), all `0/0` spills & `0 B LocalMem`
  - [x] Implement `BSK-on-80B` + cross-band shader hooks across `v2_types.slang`, `chain_lod.slang` (Spyglass unscaled frontier `holeFill4` `0.72..0.85 × R_live` before Shell-1 `0.88 × R_live`), `quad_setup_general.slang` (quad-center XZ hash, `holeFill4 == 15 -> RENDER_LAYER_OPAQUE`, `1.0 × R_live` prominent `rank 0` bridge), `micro_quad_raster.slang`, `raster_larrabee.slang`, `general_shading.slang`, `FrameUniformsLayout` (`tuningParams.w[23:16] = solidifyFarM`), `SectionMetaLayout`, `Stream1QuadEncoder`, and `LodParameterSolver`, verifying `./gradlew build gpuSmoke` pass
- [x] Task: Implement 2-tier data-driven `LodConfigLoader` / `BlockStateDescriptorBaker` (sprite-keyed `K3a` Tier-A + `bakedSpriteArgb` + shallow kelp + 3 new flags), dynamic-model content-hash LRU, 2-shell conservative `18³` SWAR canopy erosion, strict `CUBE_GLASS`, V1/V2 vines, progressive plane ranks, emissive pairing & Law-5 physical deletions
  - [x] Write failing L0/L2 tests (`ConservativeTwoShellCanopyTest`, `StrictCubeGlassTest`, `VineRetractionAndEmissivePairingTest`, `Stream1DataDrivenConfigTest`, `Law5BonsaiCleanupContractTest`) verifying: (a) 2-shell conservative `18³` SWAR erosion yields `FalseS0 == 0`, `VoidHoles == 0`, `~67%` interior cull on `32³` mega-canopy, while dynamic multipart/custom models classify through an emitted-quad content-hash LRU backed by `TopologicalQuadClassifier.floodFillExteriorAir` (`18³` `long[92]`, `SEALED` interior culled at `0 m`, stairs/pipes/hoppers/louvers/courtyards `EXTERIOR` with `0` holes); (b) FM-1a strict full-cube `CUBE_GLASS` never marks slabs/trapdoors/farmland/mud, statically culls same-`BlockState` inner walls at `0 m`, and assigns `~48–52 m` `dSurv` on distinct-color cardinal inner interfaces; (c) V1 bottom-up anchor-retracting vines (`key_k = D_chain * (1 - 0.6 * k / N)` on `d_xz` + shared column hash, with V2 whole-strand retraction retained via config), progressive plane ranks (`2->1->0` cross, `4->2->0` crop, `5->2` fire), and cell-level `firefly_bush`/lantern/torch emissive lifetime pairing decoupled from `!q.shade`/`ALPHA_CUTOFF_0_1`; (d) 2-tier `LodConfigLoader` (`assets/<ns>/voxelc/stream1_lod.json` + `#voxelc:*` tags + `config/voxelc/lod_policy.json`) -> `LodPolicyCompiler` (`K3b`: `holeFill4` `0.72..0.85 × R_live` strictly before Shell-1 `0.88 × R_live`) -> `BlockStateDescriptorBaker` (true alpha-weighted `bakedSpriteArgb`, 2-block tall flora carry, shallow kelp/seagrass/coral `<= 16 m` water optical bake, `BlockStateFlagBit[24..26]`, and sprite-keyed `K3a` Tier-A registration for vanilla & custom resource packs with `holeFill4 = 0` fallback when Tier-A is off); (e) `0` remaining references to deleted Law-5 dead hooks (`kLodProfiles[16]`/`getLodProfile`/`kLodBucketHardMaxDistSq`, `LodProfileGpu`/`LodProfileLayout`, `LodRuleSpec`/`LodRuleCompiler`/`CompiledLodTable`, `FALLBACK_LOD_TABLE`, `p0..p3` bucket APIs, `computeShellDepthField`, `isSolidBackedOverlay`, `inferBlockPrototype`, `SORT_BUCKETS`, `g_SectionElevGain`, `canStretch`, dead 3-shell/A2 `TopologicalQuadClassifier` helpers, plus regression checks keeping Phase-3-deleted `VanillaModelPrototypeScanner`, `CutoutSpriteMaskCache`, `QuadLodBaker`, `MicroLodGsonLoader`, and `LodSlangTableGenerator` absent)
  - [x] Implement the 1-pass zero-alloc SWAR mesher + dynamic content-hash LRU, data-driven config/topology pipeline, V1/V2 vine policy, sprite-keyed `K3a` Tier-A registration, and physical Law-5 deletions across `voxelc-core` and `voxelc-adapter`, verifying `./gradlew build gpuSmoke` pass

---

## Phase 4c (`[DEC-20261212-01]`): CPU Static 1D-Chain Merge-Tiling (`+0 B` VRAM, `+0` VGPRs) (`FR-2`, `§3.3`) [checkpoint: 1c21c31]

*Goal: Supersede Phase 4b's cell-by-cell distant vine shortening and shrink `LOD 0` Stream-1 quad counts (`5×–16×`) by CPU-merging vertical and horizontal `L >= 2` 1D chains (hanging vines, weeping/twisting vines, sugarcane, coplanar bamboo, straight rails/redstone) via `!hasBakedVertexLight + useSmoothLightGrid + u8×u8 tileSpan`.*

- [x] Task: Extend `Stream1AxialGreedyMerger` and diagonal column merging for `L >= 2` 1D chains using `!hasBakedVertexLight + useSmoothLightGrid`
  - [x] Write failing L0/L2 tests (`ChainMergeTilingTest`, `SmoothLightGridCutoutParityTest`) verifying: (a) coplanar vertical `L >= 2` chains (hanging vines, weeping/twisting vines, sugarcane, same-XZ-offset bamboo) and straight horizontal `1D` rails/redstone merge into single `1 × H` / `W × 1` quads with `packedMeta[11]=0`, `packedMeta[6]=1` (`useSmoothLightGrid`), `bakedShadeOrAux = (w & 0xFF) | ((h & 0xFF) << 8)`, preserved `oct16` on `dirHint == 6`, and `getMaterialMacroMaskId(mat)` Tier-A `MacroMask` lookup (`0` `raster_translucent` water-detection collision); (b) `0` cell-by-cell shortening (`100%` full hanging silhouette preserved up to `1.0 × R_live` handoff into `LOD 1` `MacroCard16` `P2`, with optional whole-strand sparse fade on dense inner jungle strands); (c) non-coplanar random-offset plants or non-uniform `BlockState` tips (e.g., `weeping_vines` tip vs `weeping_vines_plant` body) never mis-merge or distort UVs; (d) `0 B` steady-state heap allocation in the zero-alloc `Stream1SoaBuilder` merge pass
  - [x] Implement `L >= 2` axial & diagonal `1D` chain merge-tiling in `Stream1AxialGreedyMerger` / `SubchunkStream1Baker` (`voxelc-adapter`), verifying `./gradlew build gpuSmoke` pass (confirming `+0` VGPRs across `QUAD_SETUP_GENERAL`, `RASTER_MICRO_CUTOUT`, `RASTER_LARRABEE_CUTOUT`, and `BLIT_GENERAL`)

---

## Phase 5 (Final Gate): Full 4-Lane Real-GPU A/B Benchmark, Conditional Escalation & User Visual Sign-Off

- [x] Task: Full 4-Lane Real-GPU A/B Benchmark, `RD = 32` 360°-Strict Re-Audit & Quality Gates
  - [x] Run Lane-1 `./gradlew gpuSmoke` (verifying `QSG <= 48` live, `BG <= 56` live, `BV <= 56` live, `RT <= 64` live, `0/0` spills, `0 B LocalMem`), Lane-2 `runClientVvl` + `e2a-run` (verifying `RD = 2, 5, 12, 32` continuous `BSK-on-80B` transitions, `0 ms` Spyglass zoom with zero hollow trees, and **re-auditing `RD = 32` under 360°-strict Vanilla-only audit to retire `U1d`'s `RD >= 24` frustum waiver**), Lane-3 `runClientSyncVal` (`0` `SYNC-*`), and Lane-4 VVL-free `e2a-live` A/B forest/ocean/plains FPS comparison vs `U1`/`U2a` (`1% low` regression `<= 3%` floor, `rtVoxelCP99Ms <= 1.5 ms`, inspecting `lodClass × {<109m, >=109m}` `leaves_shell_0` telemetry)
  - [x] Refresh `./gradlew repoAtlas`, `./gradlew coverageReport`, and 8-module `npx jscpd < 3%`
- [x] Task: Conditional Post-`U2` Ordered Escalation *(skipped: Lane-4 forest `QUAD_SETUP_GENERAL = 0.232–0.535 ms <= 1.5 ms`)*
  - [x] **Escalation #2 (Primary Forest FPS Lever — skipped per measurement gate)**: Lane-4 forest canopy `QUAD_SETUP_GENERAL` measured `0.232 ms` (`0.272 ms` P1+P2) / overlook `0.535 ms` (`0.633 ms` P1+P2), well below the `> 1.5 ms` trigger threshold
  - [x] *(Explicitly Deferred to Post-`U4` per `[DEC-20261212-01]`)* **Escalation #1 (`SQ48` `80 -> 48 B`, `-256 MiB` VRAM)**: Deferred strictly until after `Track U4` delivers 100% Stream-1 Tier-A sprite-local UVs
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md` Final Phase Step 5 — 4-Lane real-GPU gates, 4-shell canopy & `maxChainSpan=4` follow-up fixes, commit-charge/world-unload memory fixes, and 7-scene live RDP human visual sign-off passed; verification git note attached on `a85acde8` and archived to unlock `Track U3`) [checkpoint: a85acde]

---

## Phase: Review Fixes (`conductor-review` Full-Span Audit)

- [x] Task: Resolve all 7 verified findings from the `conductor-review` full-span audit of Track U2
  - [x] Guard `emitQuadToBin` / `emitHomographyQuadToBin` (`quad_setup_common.slang`) with `maxSetupQuads - min(setupCountBuf[4], maxSetupQuads)` so binned writes cannot clobber `RASTER_MICRO_CUTOUT` tail slots or desync `tileCounts`/`tile_scatter`
  - [x] Route `RenderpearlCameraExtractor.writeWorldFrameUniforms`, `SectionResidencyCoordinator` (retention & visibility dispatch), and `ClientFramePipeline` snapshot pumping through `LodParameterSolver.effectiveHorizonDistanceChunks(config)` so `HORIZON_MAX_DISTANCE` / 4-preset horizon changes propagate end-to-end
  - [x] Fix `Stream1LodClassAudit.classifyPackedMeta` to gate `CUTOUT_LOD_SHELL_0` strictly on `isShell0Canopy(packedMeta)` (preventing non-canopy clutter/vines/Shell-2/3 from inflating `leaves_shell_0` telemetry)
  - [x] Propagate reloaded `activePolicyTable` into `ResourcePackAssetContext` before `reload(...)` in `VoxelCClientRuntime`, and wire `activeStream1LodConfig().solidifyFarMeters()` through `GpuRenderSession` -> `RenderpearlCameraExtractor` -> `ConfigResolver.packCutoutLodParams`
  - [x] Make `decodeLodFocalGainWord` / `decodeLiveLod0RadiusWord` branchless (`select`) in `v2_types.slang` and drop the redundant `select(sectionLod > 0u, ...)` in `blit_voxel.slang`, lowering `BLIT_VOXEL` from `164` -> `159` branches (`<= 162` `[DEC-20261210-01]` ceiling) at `+0` VGPRs
  - [x] Forward probed `HardwareSnapshot` into `VoxelCControlController` so `LodPresetSolver.applyPreset` enforces VRAM/TBDR horizon safety caps
  - [x] Delete 0-caller Law-5 helpers (`PhysicalCutoutLodClassifier.glassFaceDepth`/`isInteriorGlassCell`, `TopologicalQuadClassifier.canopyShellDepth`), document compile-time-locked K3b shader constants on `CompiledLodPolicyTable`/`Stream1LodConfig`, and verify `./gradlew build gpuSmoke repoAtlas` + 8-module `npx jscpd < 3%` pass
