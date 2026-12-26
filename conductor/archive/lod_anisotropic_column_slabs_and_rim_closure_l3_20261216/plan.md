# Track L-3 Implementation Plan: Anisotropic Column-Slabs (`G2..G5`), 3-Shader Upgrade & Bake-Time Outer-Rim Closure

- **Track ID**: `lod_anisotropic_column_slabs_and_rim_closure_l3_20261216`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Outcome-Milestone execution, 2–3 tight Phases, `<= 6` milestones, strict Phase 0 data-gate, clean-context E2A, sequential 4-Lane Real-GPU discipline)*
- **Activation Gate**: **Phase 0 Evaluated = `NO-GO` (Skipped / Deferred Cleanly per `spec.md` §0 — Advancing Directly to `Track U4`)**. Both standard terrain and Amplified real-world captures failed the `>= 30%` `L3`/`L4` anisotropic eligibility gate (`0.1717` and `0.2000`) and showed `0 px` `L1|L2` & `L2|L3` cracks (`3 px` total `STEEP_SLOPE` on Amplified, `0.21%` projected Stream-0 quad savings).

---

## Phase 0: Data-Gated Entry Verification (Go/No-Go Gate) — **`NO-GO`**

- [x] Task: Phase 0 Go/No-Go Entry Gate & Phase Verification & Checkpoint — **Verdict: `NO-GO`** (Advancing straight to `Track U4` per `spec.md` §0 and `[DEC-20261210-02]`).
  - **Terrain D1 Histogram (`d1_delta_histogram.json`, 234 pages, 51,373 nodes)**: `l3l4AnisoEligibleRatio = 0.1717 < 0.30` threshold, `projectedStream0QuadSavings = 0.21%`, `l3GoNoGo.go = false`.
  - **Amplified D1 Histogram (`d1_delta_histogram_amplified.json`, 11 pages, 986 nodes)**: `l3l4AnisoEligibleRatio = 0.2000 < 0.30` threshold, `l3GoNoGo.go = false`.
  - **Live Isotropic + `(delta_xz, delta_y)` Quality Verification**: Amplified `STEEP_SLOPE` close-up probe measured `3 px` total (`0 px` on `L1|L2` and `0 px` on `L2|L3`), and Terrain Lane-2 `e2a-run` passed 5/5 U1 watertight scenes (`cliffRims`, `submergedSeafloor`, `highAltitudeTurn`, `lodWaterSeam`, `unloadedFrontier`) within existing slot/quad budgets (`48` live GP104 VGPR, `0 B` LocalMem).
  - **Formal Decision**: **`NO-GO`** — Phases 1–2 below are cleanly deferred/skipped (zero anisotropic shader/codec complexity added), unlocking immediate advancement to `Track U4`.

---

## Phase 1: Anisotropic 3-Shader Upgrade, `SectionMeta` Encoding & GPU Skirt Deletion *(Deferred — Phase 0 `NO-GO`)*

- [ ] Task: Re-encode `SectionMeta.lodAndFlags[13:8]` as `(scaleXZShift, scaleYShift)`, delete `FLAG_FINE_1M_CELLS` & GPU `floorSkirtMeters`, fix `quad_setup_general` AABB & `quad_setup` `minEdge`, and update CPU frustum culling.
  - Update L0/L1 layout & shader contract tests (`GeometryLayoutsTest`, `SuperNodeLayoutTest`, `SectionMetaV4ShaderContractTest`, `U1cCoreShaderContractsTest`, `SectionFrustumCuller` / `SectionVisibilityTraverser` tests) for `(scaleXZShift, scaleYShift)` in `lodAndFlags[13:8]` and zero GPU floor-skirt inflation.
  - Implement `(scaleXZShift, scaleYShift)` across `SectionMetaLayout`, `QuadData`, `v2_types.slang`, `quad_setup.slang` (fixing `:80` `minEdge` & per-axis bounds), `quad_setup_general.slang` (anisotropic `(extentXZ, extentY, extentXZ)` AABB: `+4` insts, `0` br, `+0` regs), `blit_voxel.slang` (combined `macroOpticalAux` + Aniso `exp12c`), `debug_blit.slang`, `SectionFrustumCuller`, and `SectionVisibilityTraverser`, physically deleting `FLAG_FINE_1M_CELLS` / `sectionHasFine1mCells` and `evalQuadFloorSkirtMeters` / `FLAG_FLOOR_SKIRT_DOWN` in the same atomic commit.
  - Verify `.\gradlew build` (`ShaderStaticMetricsReportTest`: `QUAD_SETUP <= 3,000` [`~2,973`], `QUAD_SETUP_GENERAL <= 7,000` [`~3,887`], combined `BLIT_VOXEL <= 3,500` [`~3,486`] / `<= 162` br / `68` PTX regs [`+0`], `0/0` spills) and `.\gradlew gpuSmoke` (`<= 48` live GP104 VGPR & `0 B` LocalMem on all 3 passes).

- [ ] Task: Phase 1 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew build`, `repoAtlas`, `coverageReport`, `npx jscpd < 3%`, Lane 1 `gpuSmoke` verifying `<= 48` live VGPR / `0 B` LocalMem / `0/0` spills across `QUAD_SETUP`, `QUAD_SETUP_GENERAL`, and combined `BLIT_VOXEL`, execute clean-context E2A, and record checkpoint `git note`).

---

## Phase 2: Anisotropic `G2..G5` Column-Slab Mesher, Bake-Time Outer-Rim Closure, `.vclod5` v7 & Amplified `512c` Sign-Off *(Deferred — Phase 0 `NO-GO`)*

- [ ] Task: Implement anisotropic `G2(2×1)..G5(16×4)` column-slab mesher (`:voxelc-lod/mesher`) with bake-time outer-rim closure (`K = 4` `G1` top rim + `y_surface - 1` cliff rim faces) and 2D `(tx, tz)` tile `BIOME_PALETTE` sharing.
  - Write failing L0 tests (`:voxelc-lod:fastTest`, `WatertightSeamPropertyTest`) asserting: exact `G0(1×1)/G1(1×1)/G2(2×1)/G3(4×1)/G4(8×2)/G5(16×4)` slab dimensions (retaining `16 m` XZ scale pre-`U3.5`), `0` `45°` steep-slope T-junction cracks (`320 -> 0`) within `+0.62%..+4.92%` quad overhead, and shared 1-slot-per-2D-tile `BIOME_PALETTE` staying strictly `<= 15%` of the `65,536` cap (`<= 9,830` slots).
  - Implement anisotropic column-slab aggregation, rollup, bake-time outer-rim closure, and 2D tile palette sharing across `MacroCellAggregator`, `MacroSectionMesher`, `PorterDuffPyramidRollup`, and `BiomePaletteDedupIndex`.
  - Verify `:voxelc-lod:fastTest`, `:voxelc-core:fastTest`, and `.\gradlew build`.

- [ ] Task: Bump `.vclod5` codec (`VclodV5Codec`) to v7 for anisotropic slabs and apply conditional Arena V3 `VOXEL_QUADS` `192 -> 256 MiB` spare-headroom expansion ONLY if Amplified `512c` soak proves it necessary.
  - Write failing L0 tests for `.vclod5` v7 `(scaleXZShift, scaleYShift)` + shared 2D tile palette round-trip and clean hard-drop of pre-v7 epochs (updating offline reader compatibility cleanly).
  - Implement `.vclod5` v7 in `:voxelc-lod/codec` (`VclodV5Codec`); run Lane-4 Amplified `512c` soak at `VOXEL_QUADS = 192 MiB` first, and ONLY if Stream-0 occupancy pressure requires headroom, expand `VOXEL_QUADS` `192 -> 256 MiB` in `AdaptiveParameterSolver` (+ `U2SidecarRetirementContractTest`) strictly from spare headroom (`1,514 -> 1,578 <= 1,843.2 MiB`, keeping `STATIC_GENERAL_QUAD = 640 MiB` untouched and `U3.5 >= 149.3 MiB` intact).
  - Verify `.\gradlew build` and `npx jscpd < 3%`.

- [ ] Task: Phase 2 Verification, Checkpoint & Final Phase Human E2E Sign-Off (Refer to `conductor/workflow.md` — run `.\gradlew build`, `repoAtlas`, `coverageReport`, `npx jscpd < 3%`, sequential Real-GPU Lane 1 `gpuSmoke` [`<= 48` live VGPR on all 3 passes], Lane 2 `T-1` `45°` steep-slope cross-LOD seam E2A probe [`0` sky-cracks], Lane 3 `runClientSyncVal` [`0` hazards], Lane 4 Amplified `512c` soak [`rtVoxelCP99Ms <= 1.50 ms`, `BIOME_PALETTE <= 15%`], obtain Final Phase Human E2E Sign-Off, and record checkpoint `git note`).
