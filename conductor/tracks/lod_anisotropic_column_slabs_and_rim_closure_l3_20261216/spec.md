# Track L-3 Specification: Anisotropic Column-Slabs (`G2..G5`), 3-Shader Upgrade & Bake-Time Outer-Rim Closure

- **Track ID**: `lod_anisotropic_column_slabs_and_rim_closure_l3_20261216`
- **Track Type**: `Feature` *(Queued — Strictly Data-Gated After `L-1b` / `L-2`)*
- **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261216-01]`
- **Prerequisite Baseline & Strict Data-Gate (Go/No-Go)**:
  - Requires `L-0`, `T-1`, `L-1a`, `L-1b`, and `L-2` completed and green.
  - **Mandatory Phase 0 Entry Gate**: `L-3` **MUST NOT** begin Phase 1 unless BOTH quantitative & visual entry conditions are proven by `L-1b` + `T-1`:
    1. `T-1` D1 `(delta_xz, delta_y)` Amplified world histogram shows **`>= 30%` of `L3`/`L4` nodes satisfy `delta_y >= 2 * delta_xz`**, AND
    2. Live `runClientVvl` / `e2a-run` captures demonstrate that `L-1b` isotropic nodes + `(delta_xz, delta_y)` SSE still fail overhang/cliff-strata visual quality within existing `SectionMeta` / `VOXEL_QUADS` budgets.
  - **No-Go Path**: If either condition fails, skip Phases 1–2 cleanly, record the No-Go evidence note, archive/defer `L-3`, and advance directly to `Track U4` (`[DEC-20261210-02]`).
  - Existing frozen contracts (`STATIC_GENERAL_QUAD = 640 MiB` untouched, `1,843.2 MiB` 8 GB Arena V3 + `ClipmapVolume3D` ceiling, `U3.5 >= 149.3 MiB` reserve, `Set 0[0..19]`, `kEnableTierATextures=1` `Local Memory == 0 B`) remain strictly enforced.

---

## 1. Overview

### Problem
1. **Vertical Strata Quantization on Steep / Amplified Cliffs**: Isotropic coarse nodes (`4×4×4 m`, `8×8×8 m`, `16×16×16 m`) coarsen Y at the same rate as XZ, flattening horizontal strata, ledges, and overhangs on Amplified cliffs when `delta_y >= 2 * delta_xz`.
2. **Runtime GPU Floor-Skirt Overhead & Cubic AABB Coupling**: `quad_setup.slang`, `blit_voxel.slang`, `debug_blit.slang`, `SectionFrustumCuller`, and `SectionVisibilityTraverser` currently carry `FLAG_FINE_1M_CELLS` (`bit 11`) plus runtime `evalQuadFloorSkirtMeters` (`2.0 * lodScale` vertical stretch) and cubic `(extent, extent, extent)` section AABBs—wasting hot-shader ALU/branch budget while still leaving `45°` diagonal T-junction sky-cracks across steep LOD boundaries.
3. **Biome Palette Multiplication Across Stacked Y-Slabs**: Splitting tall coarse columns into thinner Y-slabs without 2D `(tx, tz)` tile-level `BIOME_PALETTE` sharing would multiply `BIOME_PALETTE` consumption across vertical stacks.

### Target End-State
If Phase 0 Go/No-Go passes, upgrade the LOD geometry pipeline to anisotropic column-slabs with zero GPU skirt logic and empirically verified `<= 48` live VGPR across all 3 hot shaders:
- `SectionMeta.lodAndFlags[13:8]` encodes `(scaleXZShift, scaleYShift)` directly, physically deleting `FLAG_FINE_1M_CELLS` and GPU `floorSkirtMeters`.
- `quad_setup_general.slang` uses exact `(extentXZ, extentY, extentXZ)` AABBs (`+4` insts, `0` br, `+0` regs) and `quad_setup.slang` fixes `minEdge` & per-axis bounds.
- Mesher emits `G0(1×1 live)`, `G1(1×1 static)`, `G2(2×1)`, `G3(4×1)`, `G4(8×2)`, `G5(16×4)` (preserving `16 m` XZ scale pre-`U3.5` for `512c` VRAM), shares 1 `BIOME_PALETTE` slot per 2D `(tx, tz)` tile (`<= 15%` of `65,536` cap), closes `45°` T-junction seams (`320 -> 0` cracks) via bake-time outer-rim closure (`K = 4` `G1` top rim + `y_surface - 1` cliff rim faces), and bumps `.vclod5` to v7.

---

## 2. Functional Requirements

### FR-1: Anisotropic 3-Shader Upgrade, `SectionMeta` Encoding & GPU Skirt Deletion *(Wave 3-A: `SectionMetaLayout`, `QuadData`, `v2_types.slang`, `quad_setup.slang`, `quad_setup_general.slang`, `blit_voxel.slang`, `debug_blit.slang`, `SectionFrustumCuller`, `SectionVisibilityTraverser`)*
- Re-define `SectionMeta.lodAndFlags[13:8]` as two 3-bit shift fields:
  - `lodAndFlags[10:8]` = `scaleXZShift` (`0..4` -> cell XZ `1..16 m`, section `extentXZ = 16 << scaleXZShift`),
  - `lodAndFlags[13:11]` = `scaleYShift` (`0..4` -> cell Y `1..16 m`, section `extentY = 16 << scaleYShift`).
- **Physically delete legacy `FLAG_FINE_1M_CELLS` (`bit 11` / `sectionHasFine1mCells`)** and **physically delete GPU `floorSkirtMeters` (`evalQuadFloorSkirtMeters` / `QuadData.FLAG_FLOOR_SKIRT_DOWN`)** across `SectionMetaLayout`, `QuadData`, `v2_types.slang`, `quad_setup.slang`, `blit_voxel.slang`, `debug_blit.slang` (updating `DEBUG_MODE_GEOMETRY_LOD` `1 m` tint check to `sectionLod == 1u && scaleXZShift == 0u`), `SectionFrustumCuller`, and `SectionVisibilityTraverser`.
- **Fix `quad_setup_general.slang` AABB extent**: Replace cubic `float3(sectionExtent, sectionExtent, sectionExtent)` with exact anisotropic `float3(extentXZ, extentY, extentXZ)` (`+4` SPIR-V insts, `0` branches, `+0` PTX regs).
- **Fix `quad_setup.slang` `loadSectionDirRanges` (`:80` `minEdge`)**: Replace isotropic `minEdge = (lodScale > 1.0) ? 0.0 : lodScale` and `maxEdge = max(0.0, extent - lodScale)` with per-axis `(scaleXZ, scaleY)` and `(extentXZ, extentY)` bounds so anisotropic slabs never self-cull valid side/top/bottom faces, and update `processStream0Quad` / `blit_voxel.slang` (`exp12c` layout) to scale X/Z by `scaleXZ` and Y by `scaleY` (keeping `topDrop4` scaled by `scaleY`).
- Update CPU frustum culling in `SectionFrustumCuller` and `SectionVisibilityTraverser` to test exact `(extentXZ, extentY, extentXZ)` AABBs with `0 m` GPU skirt inflation.

### FR-2: Anisotropic `G2..G5` Column-Slab Mesher & Shared 2D Tile `BIOME_PALETTE` *(Wave 3-B: `:voxelc-lod/mesher`, `MacroSectionMesher`, `MacroCellAggregator`, `PorterDuffPyramidRollup`, `BiomePaletteDedupIndex`)*
- Implement the 6-tier anisotropic column-slab geometry ladder (strictly retaining `16 m` XZ cells at `G5` pre-`U3.5` to prevent `512c` `VOXEL_QUADS` OOM):
  - **`G0`**: `1×1` live (`16×16×16 m`, `scaleXZShift=0, scaleYShift=0`)
  - **`G1`**: `1×1` static (`16×16×16 m`, `scaleXZShift=0, scaleYShift=0`)
  - **`G2`**: `2×1` (`32×16×32 m`, `scaleXZShift=1, scaleYShift=0`)
  - **`G3`**: `4×1` (`64×16×64 m`, `scaleXZShift=2, scaleYShift=0`)
  - **`G4`**: `8×2` (`128×32×128 m`, `scaleXZShift=3, scaleYShift=1`)
  - **`G5`**: `16×4` (`256×64×256 m`, `scaleXZShift=4, scaleYShift=2`)
- **2D Tile `BIOME_PALETTE` Sharing**: Share **1 `BIOME_PALETTE` slot per 2D `(tx, tz)` tile** across all stacked vertical Y-slabs (reusing `BiomePaletteDedupIndex` / tile-keyed refcounting), holding active `BIOME_PALETTE` slot utilization strictly **`<= 15%` of the `65,536` cap** (`<= 9,830` slots) even at Amplified `512c`.

### FR-3: Bake-Time Outer-Rim Closure & `.vclod5` v7 Codec Bump *(Wave 3-B: `:voxelc-lod/mesher`, `:voxelc-lod/codec`, `MacroSectionMesher`, `VclodV5Codec`)*
- Implement **bake-time outer-rim closure** inside `MacroSectionMesher` (retiring legacy `emitCliffAndShoreSkirts` GPU-skirt flag writes):
  - Emit **`K = 4` top outer rim cells on `G1`** along horizontal chunk borders, AND
  - Emit **`y_surface - 1` cliff rim faces** along coarse slab outer boundaries.
  - Empirically closes **`320 -> 0` `45°` steep-slope T-junction sky-cracks** at **`+0.62%..+4.92%`** Stream-0 quad delta with **`0`** runtime GPU skirt logic.
- Bump `.vclod5` page codec (`VclodV5Codec`) to **v7** (storing explicit `(scaleXZShift, scaleYShift)` per node and tile-shared 2D palette index, incrementing `CURRENT_GEOMETRY_EPOCH` so pre-v7 isotropic pages hard-drop cleanly, and updating offline reader compatibility in `VclodPackReader` if active).

### FR-4: Strictly Conditional Arena V3 `VOXEL_QUADS` Headroom Expansion (`192 -> 256 MiB`) *(Wave 3-B: `AdaptiveParameterSolver`, `VmaBufferFactory`, `U2SidecarRetirementContractTest`)*
- Keep `VOXEL_QUADS = 192 MiB` (`25,165,824` slots, total Arena V3 + `ClipmapVolume3D` `= 1,514 MiB`) as the default starting point.
- **ONLY if** Lane-4 Amplified `512c` soak proves anisotropic slabs require extra Stream-0 capacity, expand `VOXEL_QUADS` `192 -> 256 MiB` (`33,554,432` slots) **strictly from Arena V3 spare headroom**:
  - Total 8 GB VRAM footprint `1,514 MiB -> 1,578 MiB <= 1,843.2 MiB` (`1.8 GiB` hard ceiling);
  - **`STATIC_GENERAL_QUAD = 640 MiB` remains 100% untouched**;
  - **`U3.5` reserve remains strictly `>= 149.3 MiB`** (`AdaptiveParameterSolver` + `U2SidecarRetirementContractTest` updated atomically if triggered).

---

## 3. Non-Functional Invariants & SSOT Numeric Budgets

| Invariant / Gate | SSOT Threshold / Contract |
| :--- | :--- |
| **Phase 0 Entry Gate (Amplified D1 Histogram)** | `>= 30%` of `L3`/`L4` nodes with `delta_y >= 2 * delta_xz` AND live captures prove isotropic+`delta` fails overhang/strata quality |
| **`QUAD_SETUP` Static & Live Budget** | `<= 3,000` SPIR-V insts (`~2,973`), `0/0` spills, `0 B` LocalMem, **`<= 48` live GP104 VGPR** (`gpuSmoke`) |
| **`QUAD_SETUP_GENERAL` Static & Live Budget** | `<= 7,000` SPIR-V insts (`~3,887`, `+4` insts / `0` br / `+0` PTX regs for anisotropic AABB), `0/0` spills, `0 B` LocalMem, **`<= 48` live GP104 VGPR** |
| **Combined `BLIT_VOXEL` (`L-2` `macroOpticalAux` + `L-3` Aniso `exp12c`)** | `<= 3,500` SPIR-V insts (`~3,486`, `+14` headroom), `<= 162` branches, **`68` PTX regs (`+0`)**, `0/0` spills, `0 B` LocalMem, **`<= 48` live GP104 VGPR** |
| **Bake-Time Outer-Rim Closure** | **`0` sky-cracks** on `T-1` `45°` steep-slope cross-LOD seam E2A probe (`320 -> 0`); Stream-0 quad delta within `+0.62%..+4.92%`; `0` GPU skirt ALU |
| **`BIOME_PALETTE` Shared-Tile Cap** | `<= 15%` of `65,536` slots (`<= 9,830` active slots) across Amplified `512c` |
| **Arena V3 8 GB VRAM Envelope** | `1,514 MiB` (default) or `1,578 MiB` (conditional `VOXEL_QUADS=256 MiB`) `<= 1,843.2 MiB`; `STATIC_GENERAL_QUAD = 640 MiB` immutable; **`U3.5 >= 149.3 MiB`** |
| **Code & Module Hygiene** | `:voxelc-lod` remains pure JDK (`0` Vulkan/MC/LZ4); `pmdBlocking` green; `npx jscpd < 3%`; `0` references to `FLAG_FINE_1M_CELLS` or `evalQuadFloorSkirtMeters` |

---

## 4. Proportionate Acceptance Criteria (`L0`–`L3` Oracles)

- **Phase 0 (Entry Gate Oracle)**: Archived `T-1` D1 `(delta_xz, delta_y)` Amplified histogram JSON + live isotropic+`delta` overhang/strata capture bundle confirming Go/No-Go before any Phase 1 edits.
- **L0 (`:voxelc-schema:fastTest`, `:voxelc-lod:fastTest`, `:voxelc-core:fastTest`)**:
  - `SectionMetaLayout` `(scaleXZShift, scaleYShift)` bit-packing `[13:8]` tests (`GeometryLayoutsTest`, `SuperNodeLayoutTest`);
  - `SectionFrustumCuller` & `SectionVisibilityTraverser` anisotropic `(extentXZ, extentY, extentXZ)` culling tests;
  - `MacroSectionMesher` anisotropic `G2..G5` slab tests, `K = 4` `G1` top rim & `y_surface - 1` cliff rim closure property tests (`WatertightSeamPropertyTest`: `0` `45°` T-junction cracks, `+0.62%..+4.92%` quad delta);
  - 2D `(tx, tz)` tile `BIOME_PALETTE` sharing tests (`<= 15%` of `65,536` cap);
  - `.vclod5` v7 codec round-trip & epoch hard-drop tests.
- **L1 (`contractTest`)**:
  - `ShaderStaticMetricsReportTest`: `QUAD_SETUP <= 3,000`, `QUAD_SETUP_GENERAL <= 7,000`, combined `BLIT_VOXEL <= 3,500` insts / `<= 162` br / `<= 68` PTX regs, `0/0` spills;
  - `ShaderStructLayoutParityTest`, `SectionMetaV4ShaderContractTest`, `U1cCoreShaderContractsTest` updated for `(scaleXZShift, scaleYShift)` and skirt deletion;
  - `ArchitectureBoundaryGuardTest` & `U2SidecarRetirementContractTest` (`STATIC_GENERAL_QUAD = 640 MiB`, `U3.5 >= 149.3 MiB`, `<= 1,843.2 MiB`).
- **L2 (`integrationTest`)**: `ThreadMXBean` `0 B` hot-path allocation & `DebugAllocator` zero-leak green.
- **L3 (Sequential Real-GPU Lanes)**:
  - **Lane 1 (`gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `0 B` LocalMem, **`<= 48` live GP104 VGPR on all 3 passes (`QUAD_SETUP`, `QUAD_SETUP_GENERAL`, `BLIT_VOXEL`)**.
  - **Lane 2 (`runClientVvl` / `e2a-run`)**: `T-1` `45°` steep-slope cross-LOD seam E2A probe passes with **`0` sky-cracks**, `0` VVL errors, and crisp cliff strata / overhangs across `G1 <-> G5`.
  - **Lane 3 (`runClientSyncVal`)**: `0` `SYNC-*` hazards.
  - **Lane 4 (`e2a-live`)**: Amplified `512c` soak passes with `rtVoxelCP99Ms <= 1.50 ms`, `BIOME_PALETTE <= 15%` (`<= 9,830` slots), zero `VOXEL_QUADS` OOM, and stable `SectionMeta` residency.
- **Final Human E2E**: Fly along Amplified cliffs, overhangs, and `45°` mountain ridges across `G0..G5` (`512c`), confirming `0` sky-cracks, sharp vertical geological strata, and smooth `GEOMETRY_LOD` debug inspection.

---

## 5. Kill-Switch & Out of Scope

- **Kill-Switch (`[DEC-20261216-01]`)**: Stop and revert/re-evaluate immediately if:
  1. Phase 0 Go/No-Go fails (`< 30%` `L3`/`L4` nodes with `delta_y >= 2 * delta_xz` or isotropic+`delta` already meets visual quality), OR
  2. Live `gpuSmoke` exceeds **`48` VGPR** or **`0 B` LocalMem** on any of `QUAD_SETUP`, `QUAD_SETUP_GENERAL`, or combined `BLIT_VOXEL` under `kEnableTierATextures=1`, OR
  3. Amplified `512c` `SectionMeta` slot pressure or `BIOME_PALETTE > 15%` causes residency churn / OOM even with conditional `VOXEL_QUADS = 256 MiB`.
- **Out of Scope (Strictly Deferred)**:
  - **NEVER drop `16 m` (`G5`) cells pre-`U3.5`** (forbidden by `[DEC-20261216-01]`: causes `512c` `VOXEL_QUADS` OOM).
  - **NEVER shrink `STATIC_GENERAL_QUAD` below `640 MiB`** (forbidden: causes jungle foliage stripping).
  - No `Stream 3` 2.5D horizon heightfield (`LOD 5..7`, `U3.5`) or `Stage 3` shader-pack LayerStack compilation.
