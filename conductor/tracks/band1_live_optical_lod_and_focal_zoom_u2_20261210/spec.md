# Specification: Track U2 — Band-1 Live Optical/Topological `LOD 0` (`BSK-on-80B`), `0 ms` Focal Zoom & Configurable Preset UI

**Track ID:** `band1_live_optical_lod_and_focal_zoom_u2_20261210`  
**Track Type:** Feature & Performance Optimization  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261212-01]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** Completed & signed-off `Track U1` (`unified_lod_backbone_and_watertight_floor_u1_20261210`).  
**Priority:** **Track U2** — Executes strictly after `Track U1` and ahead of `Track U3`.

---

## 1. Overview
With `Track U1` guaranteeing a watertight `1 m` live terrain floor (`[0..RD]`) and seamless `LOD 0 ↔ LOD 1` structural geometry, `Track U2` unlocks the live-range performance and visual-smoothness goals for **Stream-1 foliage, grass, flowers, vines, glass, fire, and ocean/water**:
1. Single-baked live sections inside `[0..RD]` execute a **continuous GPU focal-scaled `BSK-on-80B` (`u8 dSurv`) optical/topological ramp** driven by `d_eff = dist / lodFocalGain`, delivering large GPU FPS gains in dense forests, oceans, and plains with imperceptible transitions and **`0 ms` instant Spyglass zoom-to-HD** (`0` CPU remesh storms).
2. Unbundles and lands **`U2a` (zero-ABI allocator/VRAM rebalance/valve infrastructure) first**, followed by **`U2b` + Phase 4b (`BSK-on-80B` on existing `80 B GeneralQuad`)** (`RASTER_MICRO_CUTOUT` pass split, $O(n)$ `18³` SWAR 2-shell canopy erosion, and `O(n+256)` counting sort ahead of mod compatibility in `Track U4`), permanently retiring `QUAD_SETUP_GENERAL`'s `90/96` temporary VGPR exemption, reflection-based `CutoutSpriteMaskCache`, $O(n^2)$ `QuadLodBaker`, legacy 4-bucket `p0..p3` / `kLodProfiles[16]` tables, and the **`64 MiB` (`8 B × 8,388,608`) `uStaticGeneralLodSidecars`** SSBO (Set 0 `[7]` bound to 64 B fallback).
3. Clamps all Band-1 transition curves to `<= 0.85 × R_live` (`holeFill4` `0.72..0.85 * R_live` strictly before Shell-1 `0.88 * R_live`) so `LOD 0` converges optically into `LOD 1` even at `RD = 2` (`32 m`), protects the **`32,768`-slot (`182.25 MiB`)** `LightGrid` pool at `RD = 16..32` via `+0 B` net VRAM pool rebalance + per-pool `TLSF(16, SL=8)`, and delivers the clean **4-Preset + 3-Knob UI** + data-driven `LodConfigLoader` / `LodPolicyCompiler`.

---

## 2. Functional Requirements

### FR-1: 3-File `RASTER_MICRO_CUTOUT` Split & `QUAD_SETUP_GENERAL` VGPR Rescue
- Split micro-quad cutout scatter out of `quad_setup_general.slang` into a lightweight indirect queue pass `RASTER_MICRO_CUTOUT` (`quad_setup_general.slang`, `ComputePassId`, `ProductionRenderGraphBuilder`, `0` Set-0 ABI shifts).
- Eliminate 31/32 warp stalls and let Slang DCE strip UV/light loads from setup (`88 B -> 48 B`), bringing `QUAD_SETUP_GENERAL` permanently into **`ShaderStaticMetricsReportTest.STRICT_BUDGETS <= 72 sm_75 / <= 75 sm_70 ptxas` (`<= 48` live VGPRs)** and permanently retiring the `90/96` temporary exemption.

### FR-2: Zero-Alloc $O(n+256)$ `BSK-on-80B`, `18³` SWAR 2-Shell Canopy Erosion & Full-Category Rules
1. **Zero-Alloc `Stream1SectionScratch` (`2.2 KB` L1) & `BSK-on-80B` Counting Sort**:
   - Static `BlockState`s resolve via `BlockStateDescriptorBaker` (`BakedQuad` topology + `MacroMaskRegistry` `opaqueRatio` -> `4b TopologyClass` + `u8 baseSurvivalCode`, true alpha-weighted `bakedSpriteArgb` replacing `= 0` coarse MapColor/grey splats, 2-block tall flora carry, shallow kelp/seagrass/coral `<= 16 m` `seabedRgb/effDepth` optical baking into Stream-0 water, plus 3 new `BlockStateFlagBit`s: `[24] SUBMERGED_FLORA`, `[25] MACRO_VERTICAL_RIBBON`, `[26] PERFORATED_SOLID`); dynamic multipart/custom models use an emitted-quad content-hash LRU backed by `18³` (`long[92]`) SWAR exterior-air flood-fill (`SEALED` interior cavities culled at `0 m`; stairs, pipes, hoppers, louvers, open courtyards marked `EXTERIOR` with `0` holes).
   - Sort surviving quads in descending `u8 dSurv` order via an `O(n + 256)` zero-allocation counting sort (`0 B` steady-state heap) packing `SectionMeta.reserved.x = alwaysCount[15:0] | (maxFiniteKey[7:0] << 16)` for monotonic early-break, and drive `uFrame.tuningParams.z` from the monotonic physical focal scale $S_{\text{micro}} = (f_y \cdot k_{\text{micro}}) / \epsilon_{\text{px}}$.
2. **Forest 2-Shell Conservative SWAR Canopy Erosion & Full Category Coverage**:
   - **Volumetric Foliage (`#voxelc:disable_volumetric_cutout` exempt) & `K3a` / `K3b`**: 2-shell conservative `18³` SWAR canopy erosion (`rim` seeds Shell 1 only -> `0` false Shell 0, `0` void holes, `67%` interior cull); `Shell 0` stays sharp Tier-A `BC4` (never blurred); `Shell 1` sets `GeneralQuad.packedMeta[15]` (layer-scoped: `OPAQUE` Shell-1 backplate vs `CUTOUT` Shell-0 canopy `holeFill4`), darkening holes via `CanvasSurface.ao` (strictly zero `albedo.rgb *= 0.50` darkening). On `RENDER_LAYER_TRANSLUCENT`, `packedMeta[15]` is CPU-set (`Way A`, from `MaterialEntry.hasNoZeroAlpha`) in `v2_types:585` so `LOD 1..2` solid-alpha stained glass/ice/portals skip Stage-2 texture taps (`RT 88/95 +0`).
     - **`K3a` (Sprite-Keyed Tier-A Registration)**: Register static cutout sprites (covering both vanilla and custom resource packs) into `K3a` Tier-A textures keyed by `quad` sprite (`CoveragePreservingMipGenerator` extracts `R8` alpha mip chain first, keeps `RGBA8` `alpha` bit-identical for `TierA=0` parity, and dilates `alpha == 0` RGB with 2-pass `1.0×` nearest-opaque RGB); fall back to `holeFill4 = 0` when Tier-A is off.
     - **`K3b` (`LodPolicyCompiler` Invariant)**: Enforce `holeFill4` (`0.72..0.85 × R_live`) strictly before Shell-1 `solidify` (`0.88 × R_live`) in `LodPolicyCompiler`.
   - **Glass, Vines, Plants, Fire & Water**:
     - **`CUBE_GLASS` (FM-1a)**: Strict full-cube same-class glass/ice/slime/honey performs `0 m` static culling on same-`BlockState` inner walls, and `~48–52 m` cardinal inner-wall culling between distinct-color blocks.
     - **Vines (V1 Default / V2 Config)**: Rainforest vines default to anchor-retracting V1 from bottom to top (`key_k = D_chain * (1 - 0.6 * k / N)` on `d_xz` + shared column hash); V2 whole-strand retraction remains available via config.
     - **Progressive Plane Ranks & Cell-Level Emissive Pairing**: Cross planes (`2 -> 1 -> 0`), crops (`4 -> 2 -> 0`), and fire (`5 -> 2`). Cell-level emissive lifetime pairing (`firefly_bush` / lantern / torch) is decoupled from `!q.shade` and `ALPHA_CUTOFF_0_1` so emissive silhouettes never vanish prematurely.
     - **`FLUID_TRANSLUCENT` & `STRUCTURAL_LATTICE`**: `FLUID_TRANSLUCENT` (cardinal `dirHint < 6` encodes `u8 dSurv` in `packedLight[31:24]`), `STRUCTURAL_LATTICE` exempt from micro-culling.
3. **Physical V3 Heuristic & `64 MiB` Sidecar Retirement (`Law 5` Zero Bonsai)**:
   - Migrate `VOLUMETRIC_HIGH_FILL_CUTOUT` off reflection-based `CutoutSpriteMaskCache` onto `MacroMaskRegistry`, clamp `uv = clamp(uv, 0.0, 0.9999)` in `BLIT_GENERAL`, and strip all legacy bucket / sidecar / preblend paths from `BLIT_GENERAL` and `RASTER_TRANSLUCENT`.
   - Physically delete `kLodProfiles[16]` / `getLodProfile` / `kLodBucketHardMaxDistSq`, `LodProfileGpu` / `Layout`, `LodRuleSpec` / `Compiler`, `FALLBACK_LOD_TABLE`, `p0..p3` bucket APIs, `computeShellDepthField`, `isSolidBackedOverlay`, `inferBlockPrototype`, `SORT_BUCKETS`, `g_SectionElevGain`, `canStretch`, dead `TopologicalQuadClassifier` helpers, `VanillaModelPrototypeScanner.java`, `CutoutSpriteMaskCache.java`, `QuadLodBaker.java`, `MicroLodGsonLoader.java`, `LodSlangTableGenerator.java`, and the **`64 MiB` (`8 B × 8,388,608`) `uStaticGeneralLodSidecars`** SSBO (bind `Set 0 [7]` to `64 B fallbackStorageBuffer`, keeping Set 0 `[0..19]` gap-free).

### FR-3: `<= 0.85 × R_live` Optical Convergence, SyncVal-Safe Water Handoff, `0 ms` Zoom & `LightGrid` Valve
1. **Imperceptible Continuous `BSK-on-80B` Ramp, `K3c` Disposition & `RD = 2..32` Optical Convergence**:
   - **Cross-Band `1.0 × R_live` Prominent Flora Bridge & `K3c` Disposition**: Clamp non-prominent Band-1 transition curves (continuous `u8 dSurv` survival, Bayer `holeFill4`, `floraSplat` coverage fade, `liveDetailFactor` for wind/POM) to **`min(profileDist * lodFocalGain, 0.85 * R_live)`** (with Spyglass unscaled frontier clamping `holeFill4` to `0.72..0.85 * R_live` strictly before Shell-1 `0.88 * R_live` per `K3b`) so `LOD 0` converges optically to `LOD 1` even at `RD = 2` (`32 m`); extend prominent `rank 0` flora `s(R_live)` to `1.0 × R_live` density-matched to `LOD 1` `2 m` ribbons, eliminating the `41–74 m` bald moat. Keep `LOD 0` `FLAG_FLORA_SPLAT` **OFF by default** (rely on `cross_plant <= 0.85 * R_live` / `1.0 × R_live` prominent `rank 0` bridge scaled by `lodFocalGain`, and gate `blit_voxel:349` `wTop` by `(sectionLod > 0u) & smoothstep(24, 64, dist / lodFocalGain)`; `4×4`-patch `LOD 0` `floraSplat` is strictly a post-sign-off fallback). Keep `liveLod0MaxRadius` (`R_live = 16c`) opt-in in the `PERFORMANCE` preset **ONLY** (OFF by default).
   - **SyncVal-Safe Water Optical Handoff**: Inside `RASTER_TRANSLUCENT`, ramp `wRefract: 1 -> 0` over `[0.5 * R_live .. R_live]` using **same-pixel** preloaded `tileDepth0/1` + analytical refracted-ray Beer-Lambert matching `LOD 1`'s `MAT_CLASS_WATER` curve (`alpha -> 1.0` at `R_live` eliminating underwater seam walls, **`0` off-pixel `RWTexture2D` reads** -> `0` Lane-3 `SYNC-*` hazards).
2. **`0 ms` Instant Spyglass Zoom-to-HD**:
   - Narrowing camera FOV (`lodFocalGain` up to `16×` via `uFrame.tuningParams.z`) immediately scales `d_eff` on the next GPU frame with `0` CPU remesh and `0 B` PCIe upload, restoring full `dSurv` survival, leaf alpha cutouts, `3×3` B-spline lighting, and water transparency.
3. **`U2a` First (Zero-ABI Infrastructure): `LightGrid` Valve (`RD = 16..32`), Per-Pool `TLSF(16, SL=8)`, `+0 B` VRAM Rebalance & Stream-1 Audit Counter**:
   - Sequence `U2a` (zero-ABI allocator, VRAM rebalance, and valve work) ahead of `U2b` / Phase 4b shader/pass work.
   - Building on lossless `LightGrid` skipping for naturally uniform-light `LOD 0` sections, force `FLAG_UNIFORM_LIGHT` (`0` `LightGrid` slots) as a graceful pressure valve for non-uniform live sections beyond `16` chunks (`256 m`) **OR** dynamically whenever `lightGridSlotAllocator` occupancy exceeds `85%`, preventing `LightGrid` (`32,768` slots / `182.25 MiB`) exhaustion and live-section eviction in dense mountain/cave worlds at `RD = 16..32`.
   - Execute a **`+0 B` net VRAM pool rebalance**: `BIOME_PALETTE 128 -> 64 MiB` + actual `64 MiB` retired `uStaticGeneralLodSidecars` -> `VOXEL_QUADS 192 MiB` + `64 MiB` `U3.5` reserve (`1.101 GiB` total `< 1.80 GiB` cap); **explicitly reject a unified aliased `VkBuffer`**.
   - Upgrade Arena V3 quad allocation (`SizeClassSlabAllocator`) per-pool from coarse `2^n` buddy slabs (`MIN_SLAB_QUADS = 64`, `33–50%+` internal fragmentation) to an **`O(1)` per-pool `TLSF(16, SL=8)`** allocator (`16`-quad minimum block granularity, `8` linear second-level bins per power-of-two -> `<= 12.5%` rounding overhead above minimum block at `0 B` extra VRAM).
   - Add a `lodClass × {<109m, >=109m}` Stream-1 audit counter to measure `leaves_shell_0` post-`U2`.
   - **Hard Allocator Constraints**: `0` shader/GPU ABI changes (contiguous `[offset, offset + count)` spans preserved), `O(1)` worst-case `allocate`/`free`, `0 B` steady-state Java heap allocation, strict double-free/OOB guards, bounded host metadata RAM (`<= 16 MiB` combined across voxel & general pools), `100%` boundary-tag coalescing on full free, and sustained churn resilience (no premature OOM below `80%` logical utilization across `100,000+` mixed-size flight churn cycles).
4. **Post-`U2` Ordered Escalation Policy (Triggered Strictly by Lane-4 / Post-U4 Measurements)**:
   - **Escalation #2 (Primary Forest FPS Lever — measurement-gated if Lane-4 forest `QUAD_SETUP_GENERAL > 1.5 ms`)**: Section-granular dual residency for `leaves_shell_0` via a sibling `SectionMeta` slot flagged `lodAndFlags[11] = FAR_LEAF_SLICE` (never reusing `bit 7 CONTINUATION_SLICE`), using a `~6`-inst `gtid == 0` distance gate matching the continuous `dSurv` survival frontier (`+0` `QUAD_SETUP` live VGPRs, preserves `0 ms` Spyglass zoom; subject to `109 m` / `9.4 px` shading & Stage-3 ShaderPack parity check; `Provisional` `-1.0 to -2.5 ms` forest gain).
   - **Escalation #1 (`SQ48` — Deferred Strictly to Post-U4)**: Compact `GeneralQuadLayout` `80 -> 48 B` (`-256 MiB` VRAM, splitting Stream-1 static vs Stream-2 dynamic decode). **3 Mandatory Prerequisites before starting `SQ48`**: (1) 100% Stream-1 Tier-A sprite-local UVs (eliminating 8192px Tier-B `unorm16` UV bleed), (2) non-cardinal winding canonicalization, and (3) live `gpuSmoke` + codec round-trip gate.

### FR-4: 4-Preset + 3-Knob Player UI & 2-Tier Data-Driven Config Pipeline
- Wire `LOD_PRESET` (`PERFORMANCE`, `BALANCED_256` [8 GB default], `EPIC_1024`, `VISTA_2048`, `CUSTOM` auto-seeded by `AdaptiveParameterSolver`), `HORIZON_MAX_DISTANCE`, detail-error scalar (`px`), and vegetation quality into a clean 4-preset + 3-knob UI.
- Implement a 2-tier data-driven config pipeline: `voxelc-adapter` `LodConfigLoader` (`Gson`: `assets/<ns>/voxelc/stream1_lod.json` + `#voxelc:*` tags + `config/voxelc/lod_policy.json`) -> `voxelc-core` `LodPolicyCompiler` (enforcing `K3b`, monotonic `cellShift/R`, `LIVE_HYBRID <= Vanilla RD`, Nether HF disablement, and watertight/atomic invariants) -> immutable primitive `CompiledLodPolicyTable` -> `BlockStateDescriptorBaker`.

---

## 3. Phase 4b: `BSK-on-80B` Unified Stream-1 Optical/Topological LOD Redesign
1. **Binary Encoding (`+0 B` VRAM on `80 B GeneralQuad`, Zero ShaderPack ABI Break)**:
   - **Survival Key (`u8 dSurv`, 255-level logarithmic)**: Non-translucent static quads store `u8 dSurv` in `packedColor.A` (`0xFF` = infinite / always-keep); cardinal translucent quads (`TRANSLUCENT && dirHint < 6`) store `u8 dSurv` in `packedLight[31:24]`.
   - **Layer-Scoped Flag (`packedMeta[15]`)**: Isolated by render layer — `RENDER_LAYER_OPAQUE` interprets bit 15 as Shell-1 backplate; `RENDER_LAYER_CUTOUT` interprets bit 15 as Shell-0 canopy `holeFill4`; `RENDER_LAYER_TRANSLUCENT` (`Way A`, CPU-set from `MaterialEntry.hasNoZeroAlpha` in `v2_types:585`) marks solid-alpha stained glass/ice/portals to skip Stage-2 texture taps (`RT 88/95 +0`).
   - **Cross-Band Tile Repeat & Aniso Hooks (`RMC` / `RLC` / `general_shading`)**: `RASTER_MICRO_CUTOUT` (`78/92`) and `RASTER_LARRABEE_CUTOUT` (`72/96`) read `u8 × u8 tileSpan` from `bakedShadeOrAux` (replacing dead `rasterFlags` `chainTileSpan`), paired with Tier-A `MacroMask` UV transform fix in `micro_quad_raster` and `general_shading` `capAniso = !hasTileRepeat` (`BG 62/61 +0`). Zero `n=0` `.vclod` v4 churn.
   - **Section Monotonic Early-Break (`SectionMeta.reserved.x`)**: `alwaysCount[15:0] | (maxFiniteKey[7:0] << 16)`. Quads are sorted descending by `u8 dSurv` so `QUAD_SETUP_GENERAL` exits early once `d_eff` exceeds `maxFiniteKey`.
   - **Uniforms & Shading**: `uFrame.tuningParams.w[23:16] = solidifyFarM`. `general_shading` selects `.A` survival/alpha cleanly and writes canopy hole darkening strictly into `CanvasSurface.ao` (never `albedo.rgb *= 0.50`). `v2_types.slang:581` `getGeneralDepthBiasTier` enforces `!hasBakedVertexLight` guard for `blit_general:139`.
2. **Shader Invariants & Register-Lifetime Guardrails**:
   - **Register-Lifetime & Sign-Bit Zero-Reg Gate**: Keep `secMinDistEff` dead at the `QUAD_SETUP_GENERAL` early-break (avoiding the `+5` register lifetime trap) and encode `LOD >= 1` in the sign bit (`g_SecMinDistEff < 0`, `abs()` = effDist) gating both `gtid == 0` and per-quad clamp -> verified `72 sm_75 (+0) / 75 sm_70 (-2 vs HEAD)` in 4-pass `spirv-val + ptxas`, with `+0` registers across all other 3 passes.
   - **Smooth Fade & Layer Flip**: Quad-center XZ hash (`origin + 0.5 * (eU + eV)`) drives dithered fade-out; `holeFill4 == 15 -> effectiveLayer = RENDER_LAYER_OPAQUE`.
   - **Spyglass & Monotonic `kMicro`**: Unscaled Spyglass frontier clamps `holeFill4` to `0.72..0.85 × R_live` strictly before Shell-1 (`0.88 × R_live`); `S_micro = (f_y * kMicro) / epsPx` preserves strict monotonicity.
3. **Provisional Performance Baselines (`Lane-4` 1440p GTX 1070)**:
   - `[PROVISIONAL]` `QUAD_SETUP_GENERAL <= 48` live VGPRs (`<= 72 sm_75 / <= 75 sm_70`), `RASTER_TRANSLUCENT <= 64` live VGPRs, `0 B LocalMem`, `0/0` spills; forest/plains `1% low` within `<= 3%` regression floor vs `U2a` (target positive FPS gain), `rtVoxelCP99Ms <= 1.5 ms`, `0 B` steady-state heap allocation in `Stream1SectionScratch` + counting sort.

---

## 4. Non-Functional Requirements
- **GP104 Silicon Ceilings**: `QUAD_SETUP_GENERAL <= 72 sm_75 / <= 75 sm_70` (`<= 48` live), `BLIT_GENERAL <= 56` live, `RASTER_TRANSLUCENT <= 64` live (`0` off-pixel `RWTexture2D` reads), `BLIT_VOXEL <= 56` live, `0 B LocalMem` & `0/0` spills across all passes, **`64 MiB` (`8 B × 8,388,608`)** VRAM saved from retired sidecar SSBO (rebalanced `+0 B` net across `VOXEL_QUADS` `192 MiB` + `U3.5` `>= 64 MiB` reserve alongside `BIOME_PALETTE 128 -> 64 MiB`, `1.101 GiB` total `< 1.80 GiB` cap).
- **Zero-Alloc & Complexity**: `Stream1SectionScratch` + `O(n + 256)` counting sort `0 B` steady-state heap alloc/section (`ThreadMXBean`), $O(n)$ runtime on 4,096-quad synthetic test sections, `jscpd < 3%`, `pmdBlocking` `0` violations, strict 8-module isolation.

---

## 5. Acceptance Criteria
1. **L0 / L1 / L2 Gates**: `./gradlew build`, 8-module `npx jscpd < 3%`, `./gradlew repoAtlas`, and `./gradlew coverageReport` (`> 80%` Tier-1 coverage radar on changed classes) pass. `ShaderStaticMetricsReportTest` enforces `QUAD_SETUP_GENERAL` (`<= 72 sm_75 / <= 75 sm_70`) permanently (no exemption).
2. **Lane-1 Headless GPU (`./gradlew gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `LocalMem == 0 B`, `QSG <= 48` & `RT <= 64` live VGPRs.
3. **Lane-2 Live VVL (`runClientVvl` + `e2a-run` + `ProbeCommand`)**: `0` holes/seams across `RD = 2, 5, 12, 32` (**re-auditing `RD = 32` under the 360°-strict Vanilla-only audit and retiring `U1d`'s temporary `RD >= 24` frustum-scoped waiver once behind-camera `LOD 0` eviction is eliminated**); verified `0 ms` Spyglass zoom restoration inside `[0..RD]`; verified `LOD 0 ↔ LOD 1` water and foliage continuity.
4. **Lane-3 SyncVal (`runClientSyncVal`)**: `0` `VoxelC::*` `SYNC-*` hazards (confirming `RASTER_TRANSLUCENT` same-pixel water handoff).
5. **Lane-4 VVL-Free A/B Benchmark (`e2a-live`)**: Measured GPU/FPS improvement vs `U1`/`U2a` baseline in dense forest, ocean, and plains scenes (`1% low` regression `<= 3%` vs `U2a`) with `rtVoxelCP99Ms <= 1.5 ms` and zero `LightGrid` thrash at `RD = 16..32`.
6. **Mandatory User Visual Sign-Off**: Player confirms imperceptible `BSK-on-80B` transitions inside `[0..RD]` (zero hard-cut rings, zero hollow telescope trees, zero resource-pack black holes), crisp Spyglass zoom-to-HD, and seamless `LOD 0 ↔ LOD 1` water/canopy boundary.

---

## 6. Out of Scope (Strictly Deferred)
- `LOD 2..4` `nodeShift >= 1` super-nodes, `.vclod` v5 batched mmap store, Porter-Duff anti-baldness, Band-2 zoom cone, and child-JVM `.mca` baker -> **`Track U3`**.
- `Stream 3` 2.5D smooth heightfield (`512..2048c`) -> **`Track U3.5`**.
- Fabric FRAPI / Continuity CTM, `CowSectionSnapshot` COW `BlockEntityRenderData`, Stream 1 Tier A promotion, and `.ktx2` JFA dilation -> **`Track U4`**.
