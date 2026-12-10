# Specification: Track U2 — Band-1 Live Optical/Topological `LOD 0` (`M0..M3`), `0 ms` Focal Zoom & Configurable Preset UI

**Track ID:** `band1_live_optical_lod_and_focal_zoom_u2_20261210`  
**Track Type:** Feature & Performance Optimization  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-01]`, `[DEC-20261210-02]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** Completed & signed-off `Track U1` (`unified_lod_backbone_and_watertight_floor_u1_20261210`).  
**Priority:** **Track U2** — Executes strictly after `Track U1` and ahead of `Track U3`.

---

## 1. Overview
With `Track U1` guaranteeing a watertight `1 m` live terrain floor (`[0..RD]`) and seamless `LOD 0 ↔ LOD 1` structural geometry, `Track U2` unlocks the live-range performance and visual-smoothness goals for **Stream-1 foliage, grass, flowers, glass, fire, and ocean/water**:
1. Single-baked live sections inside `[0..RD]` execute a **continuous GPU focal-scaled `M0 → M1 → M2 → M3` optical/topological ramp** driven by `d_eff = dist / lodFocalGain`, delivering large GPU FPS gains in dense forests, oceans, and plains with imperceptible transitions and **`0 ms` instant Spyglass zoom-to-HD** (`0` CPU remesh storms).
2. Unbundles and lands the `RASTER_MICRO_CUTOUT` pass split and $O(n)$ `18³` SWAR `TopologicalQuadClassifier` ahead of mod compatibility (`Track U4`), permanently retiring `QUAD_SETUP_GENERAL`'s `90/96` temporary VGPR exemption, reflection-based `CutoutSpriteMaskCache`, $O(n^2)$ `QuadLodBaker`, and the **`32 MiB` `uStaticGeneralLodSidecars`** SSBO.
3. Clamps all Band-1 transition curves to `<= 0.85 × R_live` so `LOD 0` converges optically into `LOD 1` even at `RD = 2` (`32 m`), protects the `16,384`-slot `LightGrid` pool at `RD = 16..32`, and delivers the clean **4-Preset + 3-Knob UI** + cold-reload `lod_policy.json` compiler.

---

## 2. Functional Requirements

### FR-1: 3-File `RASTER_MICRO_CUTOUT` Split & `QUAD_SETUP_GENERAL` VGPR Rescue
- Split micro-quad cutout scatter out of `quad_setup_general.slang` into a lightweight indirect queue pass `RASTER_MICRO_CUTOUT` (`quad_setup_general.slang`, `ComputePassId`, `ProductionRenderGraphBuilder`, `0` Set-0 ABI shifts).
- Eliminate 31/32 warp stalls and let Slang DCE strip UV/light loads from setup (`88 B -> 48 B`), bringing `QUAD_SETUP_GENERAL` permanently into **`ShaderStaticMetricsReportTest.STRICT_BUDGETS <= 74 ptxas` (`<= 48` live VGPRs)** and permanently retiring the `90/96` temporary exemption.

### FR-2: Zero-Alloc $O(n)$ `18³` SWAR `TopologicalQuadClassifier`, Forest 3-Shell Early-Z & `A2` Rules
1. **Zero-Alloc `Stream1SectionScratch` (`2.2 KB` L1) & `TopologicalQuadClassifier`**:
   - Static `BlockState`s resolve via `BlockStateDescriptorTable` (`O(1)`); dynamic multipart/custom models use an emitted-quad content-hash LRU backed by `18³` (`long[92]`) SWAR exterior-air flood-fill (`SEALED` interior cavities culled at `0 m`; stairs, pipes, hoppers, louvers, open courtyards marked `EXTERIOR` with `0` holes) + `<= 2/16 m` solid-backed `zMin` shallow-relief stripping.
   - Sort surviving quads by geometric error $\epsilon_q$ into `SectionMeta.reserved.xy` (`p0..p3`) and drive `uFrame.tuningParams.z` from physical focal scale $S_{\text{micro}} = f_y / (\epsilon_{\text{px}} k_{\text{micro}})$.
2. **Forest 3-Shell SWAR Early-Z & Full Category Coverage**:
   - **Volumetric Foliage (`#voxelc:disable_volumetric_cutout` exempt)**: SWAR shell erosion culls `Shell >= 3` at build time; `Shell 0` stays sharp Tier-A `BC4` (never blurred); `Shell 1` sets `GeneralQuad.packedMeta[15]` (porosity AO `0.45..0.55`, `<= 2×2` merge) and flips to `RENDER_LAYER_OPAQUE` (preserving `MAT_CLASS_FOLIAGE`) past threshold to act as an Early-Z blocker in Larrabee Subpass 0.
   - **Glass, Fire, Thin Clutter & Water**: Add explicit `FLUID_TRANSLUCENT`, `CUBE_GLASS` (cull inner faces at `M1`, retain outer specular shell), and `A2` rules: thin non-emissive filaments `< 0.35 px` bucket-culled cleanly (never polluting `RASTER_TRANSLUCENT`; `STRUCTURAL_LATTICE` exempt), `lightEmission >= 4` fire/torches/lanterns **never culled** (clamped `>= 1.0 px` with area-ratio energy conservation), and `> 64 m` static `BlockEntity` proxy boxes.
3. **Physical V3 Heuristic & `32 MiB` Sidecar Retirement (`Law 5` Zero Bonsai)**:
   - Migrate `VOLUMETRIC_HIGH_FILL_CUTOUT` off reflection-based `CutoutSpriteMaskCache` onto `MacroMaskRegistry`, strip `StaticGeneralLodSidecarLayout.EMPTY` references, clamp `uv = clamp(uv, 0.0, 0.9999)` in `BLIT_GENERAL`, and strip all `uStaticGeneralLodSidecars` / `evalChain1dLodStretch` / 6-tap `sampleCutoutShellHoleFallbackRgb` / hardcoded-sky `solidifyPreblend` from `BLIT_GENERAL` and `RASTER_TRANSLUCENT`.
   - Physically delete `VanillaModelPrototypeScanner.java`, `CutoutSpriteMaskCache.java`, `QuadLodBaker.java`, `MicroLodGsonLoader.java`, `LodSlangTableGenerator.java`, and the **`32 MiB` `uStaticGeneralLodSidecars`** SSBO (bind `Set 0 [7]` to `64 B fallbackStorageBuffer`, keeping Set 0 `[0..19]` gap-free).

### FR-3: `<= 0.85 × R_live` Optical Convergence, SyncVal-Safe Water Handoff, `0 ms` Zoom & `LightGrid` Valve
1. **Imperceptible `M0 → M1 → M2 → M3` Ramp & `RD = 2..32` Optical Convergence**:
   - Clamp all Band-1 transition curves (survival buckets `p3..p0`, Bayer `holeFill4`, `floraSplat` coverage fade, `liveDetailFactor` for wind/POM) to **`min(profileDist * lodFocalGain, 0.85 * R_live)`** so `M3` converges optically to `LOD 1` even at `RD = 2` (`32 m`).
   - **SyncVal-Safe Water Optical Handoff**: Inside `RASTER_TRANSLUCENT`, ramp `wRefract: 1 -> 0` over `[0.5 * R_live .. R_live]` using **same-pixel** preloaded `tileDepth0/1` + analytical refracted-ray Beer-Lambert matching `LOD 1`'s `MAT_CLASS_WATER` curve (`alpha -> 1.0` at `R_live` eliminating underwater seam walls, **`0` off-pixel `RWTexture2D` reads** -> `0` Lane-3 `SYNC-*` hazards).
2. **`0 ms` Instant Spyglass Zoom-to-HD**:
   - Narrowing camera FOV (`lodFocalGain` up to `16×` via `uFrame.tuningParams.z`) immediately scales `d_eff` on the next GPU frame with `0` CPU remesh and `0 B` PCIe upload, restoring full `M0` buckets, leaf alpha cutouts, `3×3` B-spline lighting, and water transparency.
3. **Dynamic `LightGrid` Protection Valve (`RD = 16..32`) & Fine-Grained `O(1)` Quad Allocator (`TLSF`)**:
   - Building on lossless `LightGrid` skipping for naturally uniform-light `LOD 0` sections, force `FLAG_UNIFORM_LIGHT` (`0` `LightGrid` slots) as a graceful pressure valve for non-uniform live sections beyond `16` chunks (`256 m`) **OR** dynamically whenever `lightGridSlotAllocator` occupancy exceeds `85%`, preventing `LightGrid` exhaustion and live-section eviction in dense mountain/cave worlds at `RD = 16..32`.
   - Upgrade Arena V3 quad allocation (`SizeClassSlabAllocator`) from coarse `2^n` buddy slabs (`MIN_SLAB_QUADS = 64`, `33–50%+` internal fragmentation) to an **`O(1)` Two-Level Segregated Fit (`TLSF`)** allocator (recommended starting parameters: `16..32`-quad minimum block granularity and `4..8` linear second-level bins per power-of-two, tuned against host metadata footprint; with `SL = 8`, rounding overhead above the minimum block is bounded by `<= 12.5%`, significantly reducing waste on mixed Stream-0/1 workloads at `0 B` extra VRAM).
   - **Hard Allocator Constraints**: `0` shader/GPU ABI changes (contiguous `[offset, offset + count)` spans preserved), `O(1)` worst-case `allocate`/`free`, `0 B` steady-state Java heap allocation, strict double-free/OOB guards, bounded host metadata RAM (`<= 16 MiB` combined across voxel & general pools), `100%` boundary-tag coalescing on full free, and sustained churn resilience (no premature OOM below `80%` logical utilization across `100,000+` mixed-size flight churn cycles).

### FR-4: 4-Preset + 3-Knob Player UI & Cold-Reload `lod_policy.json` Compiler
- Wire `LOD_PRESET` (`PERFORMANCE`, `BALANCED_256` [8 GB default], `EPIC_1024`, `VISTA_2048`, `CUSTOM` auto-seeded by `AdaptiveParameterSolver`), `HORIZON_MAX_DISTANCE`, detail-error scalar (`px`), and vegetation quality into a clean 4-preset + 3-knob UI.
- Implement cold-reload `lod_policy.json` parsing (`Gson` in `voxelc-adapter`) -> `LodPolicyCompiler` -> immutable primitive `CompiledLodPolicyTable` (`voxelc-core`), rejecting/clamping any illegal config that breaks monotonic `cellShift/R`, `LIVE_HYBRID <= Vanilla RD`, Nether HF disablement, or watertight/atomic invariants.

---

## 3. Non-Functional Requirements
- **GP104 Silicon Ceilings**: `QUAD_SETUP_GENERAL <= 74 ptxas` (`<= 48` live), `BLIT_GENERAL <= 56` live, `RASTER_TRANSLUCENT <= 64` live (`0` off-pixel `RWTexture2D` reads), `BLIT_VOXEL <= 56` live, `0 B LocalMem` & `0/0` spills across all passes, `32 MiB` VRAM saved from retired sidecar SSBO.
- **Zero-Alloc & Complexity**: `Stream1SectionScratch` `0 B` steady-state heap alloc/section (`ThreadMXBean`), $O(n)$ runtime on 4,096-quad synthetic test sections, `jscpd < 3%`, `pmdBlocking` `0` violations, strict 8-module isolation.

---

## 4. Acceptance Criteria
1. **L0 / L1 / L2 Gates**: `./gradlew build`, 8-module `npx jscpd < 3%`, `./gradlew repoAtlas`, and `./gradlew coverageReport` (`> 80%` Tier-1 coverage radar on changed classes) pass. `ShaderStaticMetricsReportTest` enforces `QUAD_SETUP_GENERAL <= 74` permanently (no exemption).
2. **Lane-1 Headless GPU (`./gradlew gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `LocalMem == 0 B`.
3. **Lane-2 Live VVL (`runClientVvl` + `e2a-run` + `ProbeCommand`)**: `0` holes/seams across `RD = 2, 5, 12, 32`; verified `0 ms` Spyglass zoom restoration inside `[0..RD]`; verified `LOD 0 ↔ LOD 1` water and foliage continuity.
4. **Lane-3 SyncVal (`runClientSyncVal`)**: `0` `VoxelC::*` `SYNC-*` hazards (confirming `RASTER_TRANSLUCENT` same-pixel water handoff).
5. **Lane-4 VVL-Free A/B Benchmark (`e2a-live`)**: Measured GPU/FPS improvement vs `U1` baseline in dense forest, ocean, and plains scenes with `rtVoxelCP99Ms <= 1.5 ms` and zero `LightGrid` thrash at `RD = 16..32`.
6. **Mandatory User Visual Sign-Off**: Player confirms imperceptible `M0..M3` transitions inside `[0..RD]`, crisp Spyglass zoom-to-HD, and seamless `LOD 0 ↔ LOD 1` water/canopy boundary.

---

## 5. Out of Scope (Strictly Deferred)
- `LOD 2..4` `nodeShift >= 1` super-nodes, `.vclod` v5 batched mmap store, Porter-Duff anti-baldness, Band-2 zoom cone, and child-JVM `.mca` baker -> **`Track U3`**.
- `Stream 3` 2.5D smooth heightfield (`512..2048c`) -> **`Track U3.5`**.
- Fabric FRAPI / Continuity CTM, `CowSectionSnapshot` COW `BlockEntityRenderData`, Stream 1 Tier A promotion, and `.ktx2` JFA dilation -> **`Track U4`**.
