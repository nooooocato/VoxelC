# Track L-2 Specification: Unified `SectionVisualIR`, `D0..D7` Decoration Bakery & Clean `CanvasSurface.baseAlbedo`

- **Track ID**: `lod_decoration_ir_and_clean_canvas_surface_l2_20261216`
- **Track Type**: `Feature`
- **Governing Decisions**: `[DEC-20261207-01]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261216-01]`
- **Prerequisite Baseline**:
  - `L-0` (`lod_module_split_schema_and_lod_l0_20261216`) complete so `:voxelc-schema` (pure JDK, never on `-Xbootclasspath/a`) and `:voxelc-lod` (pure JDK, zero Vulkan/MC/LZ4 via `BlockCompressor` SPI) are physically separated and green.
  - **Parallel Swarm Execution & Disjoint File Ownership**: `L-2` has **zero overlapping write paths** with `T-1` (`lod_e2a_verification_harness_and_oracles_t1_20261216`), `L-1a` (`lod_nested_monotone_control_and_storage_l1a_20261216`), and `L-1b` (`lod_arena_tier_isolation_and_adapter_wiring_l1b_20261216` Wave 1-C / Phase 1):
    - **`L-2` Exclusive Write Scope**: `:voxelc-schema` (`BlockStateFlagBit`, `BakeDictionaryCodec`), `:voxelc-lod` (`ir/`, `deco/`, `MacroStream1ProxyExtractor`, `Stream1BskRules`, `MacroCellAggregator`, `MacroSectionMesher` decoration routing, `CanonicalColumnSectionCarrier`, `McaPureJdkDecoder` IR wiring, retiring `HorizonColumnSample`), `voxelc-adapter` (`BlockStateDescriptorBaker` + extracted `DecoArchetypeClassifier`, `BakeDictionaryExporter`, `CowSectionSnapshot` IR adapter), and `voxelc-core` shaders (`v2_types.slang`, `blit_voxel.slang`, plus matching shader contract tests).
    - **Explicitly Untouched by `L-2`**: `VmaRegionArena`, `ArenaRegionBuckets`, `SectionVisibilityTraverser`, `SectionFrustumCuller`, `quad_setup.slang`, `quad_setup_general.slang`, `PackedNodeKey[56:55]` tier isolation, `.vclod5` disk LRU storage (`L-1a`/`L-1b`), and `voxelc-debug-*` / `tools/` harnesses (`T-1`, consumed read-only as outside judges).
  - Existing `STATIC_GENERAL_QUAD = 640 MiB` (`8,388,608` slots), `VmaRegionArena.LOD12_GENERAL_QUAD_CAP = 1,500,000`, `Set 0[0..19]` bindings, and `kEnableTierATextures=1` `Local Memory == 0 B` invariants remain strictly preserved.

---

## 1. Overview

### Problem
1. **Fragmented Online vs. Offline Section Ingestion & Dead Allocations**: Live streaming (`CowSectionSnapshot`) and offline Anvil baking (`McaPureJdkDecoder`) feed `CanonicalColumnSectionCarrier` through separate adapter shapes while allocating unused `HorizonColumnSample` records on every section extraction.
2. **Broken Props Connection Parity at MP RD Edges**: `BakeDictionaryExporter.extractHorizontalConnMask(BlockState)` only checks `"true"` property values—missing wall `"low"`/`"tall"` and redstone `"side"`/`"up"` states—and `MacroStream1ProxyExtractor` ignores `BakeDictionaryCodec.specConnectionMask(long)` entirely, probing the voxel halo instead. At multiplayer render-distance edges where neighbor chunks are unloaded (air halo), fences, walls, and redstone lose connectivity or diverge between online and offline bakes.
3. **Stream-1 Decoration Budget Pressure**: Emitting `P3` cards for flat surface cover (`crops`, `carpets`, `snow`, `moss`) consumes `STATIC_GENERAL_QUAD` headroom without adding silhouette value, while open-sky linear infrastructure (`rails`, `redstone dust`) lacks bounded 1D chain merging.
4. **Polluted `CanvasSurface.baseAlbedo` Blocking Stage 3**: `blit_voxel.slang` currently bakes `FLAG_FLORA_SPLAT` modulation, macro water seabed Beer-Lambert absorption, and `porosityAo2` darkening directly into `albedo`, breaking Stage-3 LabPBR / RT shader-pack contracts (`[DEC-20261207-04]`) that require 100% unbaked `baseAlbedo = tex * biomeTint` and clean separation of `ao`, `blockLight`, `emissive`, and macro optical metadata.

### Target End-State
Deliver a unified, zero-bloat decoration IR and a clean Stage-3-ready `blit_voxel.slang` surface decode:
- One canonical pure-JDK `SectionVisualIR` shared by `CowSectionSnapshot` and `McaPureJdkDecoder`, with `HorizonColumnSample` physically retired.
- `BakeDictionary.bin` v3 encoding 6 `DecoArchetype`s in free `flags64[63:36]` (`0 B/state` bloat), fixed wall/redstone `connMask` wired end-to-end into `MacroStream1ProxyExtractor`, and budget-safe `D0..D7` routing (`crops/carpets/snow/moss -> Stream 0`, 1D chain-merged rails/redstone on `G1 P1 <= 24/chunk`).
- Clean `CanvasSurface.baseAlbedo = tex * biomeTint` plus post-TMU branchless ARGB8-in-place `macroOpticalAux` (`+0` PTX registers, `<= 48` live GP104 VGPR, `0 B` LocalMem).

---

## 2. Functional Requirements

### FR-1: Unified `SectionVisualIR` & `HorizonColumnSample` Retirement *(Wave 1-D: `:voxelc-lod/ir`, `CowSectionSnapshot`, `McaPureJdkDecoder`, `CanonicalColumnSectionCarrier`)*
- Define canonical pure-JDK `SectionVisualIR` (under `:voxelc-lod/ir`, zero MC/Fabric/Vulkan/LZ4 dependencies) unifying online (`CowSectionSnapshot`) and offline (`McaPureJdkDecoder`) 16×16×16 section + 6-way halo block states, packed sky/block light, resolved biome tints, and bottom-up `ColumnOpticalState` into a single reusable flat primitive representation.
- Route both `CowSectionSnapshot` (via thin adapter view in `voxelc-adapter`) and `McaPureJdkDecoder` through `SectionVisualIR` into `CanonicalColumnSectionCarrier`, guaranteeing bit-identical decoration and optical extraction online and offline.
- Physically retire `HorizonColumnSample`, `HorizonColumnSample.Consumer`, and all dead per-section `HorizonColumnSample` allocations from `CanonicalColumnSectionCarrier` and `McaPureJdkDecoder` in the same atomic milestone (zero 0-caller stubs).

### FR-2: `BakeDictionary.bin` v2 -> v3 (`DecoArchetype` in `flags64[63:36]`) & Props `connMask` Parity Fix *(Wave 1-D: `:voxelc-schema`, `BlockStateDescriptorBaker`, `BakeDictionaryExporter`, `MacroStream1ProxyExtractor`)*
- Extend `BlockStateFlagBit` (currently ordinals `0..35`, leaving `[63:36]` completely free) to encode the 6 `DecoArchetype` classifications directly inside `flags64[63:36]` (`0 B/state` binary size increase in `BakeDictionary.bin`).
- Extract a pure stateless `DecoArchetypeClassifier` helper alongside `BlockStateDescriptorBaker` (`1,056 L`, honoring the `>= 1,000L` extraction rule) so reload-time classification adds zero bloat to `BlockStateDescriptorBaker`.
- Upgrade `BakeDictionaryCodec.FORMAT_VERSION` from `2` to `3` and bump `opticalPolicyHash` (preserving soft-serve `STALE_OPTICAL_POLICY` rebake semantics on existing `.vclod5` caches).
- **Fix props `connMask` parity bug**:
  - Update `BakeDictionaryExporter.extractHorizontalConnMask(BlockState)` to recognize directional connections for boolean fences/panes/bars (`"true"`), walls (`"low"`, `"tall"`), and redstone dust (`"side"`, `"up"`), writing the canonical 6-bit mask into `macroCardSpec` (`specConnectionMask`).
  - Wire `BakeDictionaryCodec.specConnectionMask(long)` (propagated through `BlockStateDescriptorTable` / dictionary lookup) into `MacroStream1ProxyExtractor` so fences, walls, panes/bars, and redstone dust derive connectivity directly from baked block-state properties (eliminating MP RD-edge air-halo disconnects and guaranteeing online/offline parity).

### FR-3: `D0..D7` Budget-Safe Decoration Bakery Routing *(Wave 1-D: `:voxelc-lod/deco`, `MacroStream1ProxyExtractor`, `Stream1BskRules`, `MacroCellAggregator`, `MacroSectionMesher`)*
- Enforce strict tier routing across `D0..D7` while keeping `STATIC_GENERAL_QUAD = 640 MiB` (`8,388,608` slots) unchanged and never approaching `VmaRegionArena.LOD12_GENERAL_QUAD_CAP` (`1,500,000`):
  - **`D0` (Live Detail — Preserved)**: Keep live `LOD 0` 80B `BSK-on-80B` (`Stream1BskRules`) and 4-shell SWAR canopy leaves untouched.
  - **Stream-0 Ground/Cover Routing (`0 B` in `STATIC_GENERAL_QUAD`)**: Route `crops`, `carpets`, `snow layers`, and `moss` strictly into Stream-0 surface representation (`QuadData` face material/optical attributes) with strictly **`0 B`** emitted into `STATIC_GENERAL_QUAD` (`0` `MacroCard16` `P3` cards for these classes).
  - **Open-Sky 1D Chain-Merged Rails & Redstone (`G1` `P1` Only)**: Emit open-sky `rails` and `redstone dust` using deterministic 1D axis chain-merging (`maxSpan = 16` blocks) as `P1` `MacroCard16` proxies strictly on `G1` (`<= 24` cards/chunk hard cap, strictly `0` on `G2..G5`), utilizing the fixed `connMask` for clean runs and corners.
  - **`D3..D7` Zero-Geometry Absorption**: Absorb remaining micro-decorations, small flora specks, thin overlays, submerged flora, non-rail clutter, and beacons strictly into surface optical/emissive attributes and existing sparse Stream-2 `HorizonBeaconStream2Emitter` (`<= 8/page`) with **`0` extra Stream-1 geometry**.

### FR-4: Clean Stage-3 `CanvasSurface.baseAlbedo` & Post-TMU Branchless `macroOpticalAux` *(Wave 1-E: `v2_types.slang`, `blit_voxel.slang`)*
- Refactor `blit_voxel.slang` (and helpers in `v2_types.slang`) to isolate an exact, 100% unbaked Stage-3 `CanvasSurface` surface decode:
  - **`CanvasSurface.baseAlbedo`**: Strictly `tex * biomeTint` (`0%` `FLAG_FLORA_SPLAT` color blending, `0%` macro water seabed Beer-Lambert absorption baking, `0%` `porosityAo2` darkening baked into `baseAlbedo`).
  - **`CanvasSurface.ao`**: Route `porosityAo2` (`unpackQuadMacroPorosityAo2(q)`) strictly into `CanvasSurface.ao` (keeping Pack-0 default lighting appearance coherent downstream of `baseAlbedo`).
  - **`CanvasSurface.blockLight` vs. HDR `emissive`**: Keep macro `blk4` strictly in `CanvasSurface.blockLight`; derive HDR `emissive` strictly from `MaterialEntry.lightEmission` + Stream-2 beacons (never promoting `blk4` into HDR `emissive`).
  - **Post-TMU Branchless `macroOpticalAux` (`uint32`)**: Pack `macroOpticalAux` bit-aligned with `U3.5` `uHorizonReliefShadow` (`[19:16]` canopyDensity4/waterDepth4, `[23:20]` macroAo4/seabedLuma4, `[27:24]` canopyThickness4/seabedHue2, `[31:28]` skyLight4) strictly **post-TMU** (after `sampleTieredColorGradRect` returns) using **branchless ARGB8-in-place alignment + `unpackUnorm4x8ToFloat`** so live register pressure across the TMU fetch does not increase by even 1 register.
- Pack-0 built-in `SHADED` output applies any water/macro optical shading strictly downstream of `baseAlbedo` using `macroOpticalAux` + `ao` + `blockLight`, keeping `L0 <-> L1..4` visual transitions seamless while delivering a clean LabPBR/RT `baseAlbedo` surface for `Stage 3`.

---

## 3. Non-Functional Invariants & SSOT Numeric Budgets

| Invariant / Gate | SSOT Threshold / Contract |
| :--- | :--- |
| **`BLIT_VOXEL` Static SPIR-V Instructions** | `<= 3,500` (empirically verified target: `3,498`; `ShaderStaticMetricsReportTest`) |
| **`BLIT_VOXEL` Static SPIR-V Branches** | `<= 162` (empirically verified target: `162`; `ShaderStaticMetricsReportTest`) |
| **`BLIT_VOXEL` `ptxas sm_61` Registers** | `<= 68` (`+0` delta `68 -> 68`, well under `STRICT_BUDGETS` `76`) |
| **`BLIT_VOXEL` Spills & Local Memory** | `0/0` register spills, **`0 B` LocalMem** under `kEnableTierATextures=1` (`[DEC-20261207-01]`) |
| **`BLIT_VOXEL` Live GP104 VGPR (`gpuSmoke`)** | **`<= 48` live VGPR** (`voxelc-core/build/reports/gpu-smoke-report.md`) |
| **`BakeDictionary.bin` v3 Size Overhead** | **`0 B/state`** increase over v2 (`DecoArchetype` packed in free `flags64[63:36]`) |
| **`STATIC_GENERAL_QUAD` Pool & Cap** | `640 MiB` (`8,388,608` slots) unchanged; never trips `LOD12_GENERAL_QUAD_CAP` (`1,500,000`) |
| **Decoration Stream Routing Ceilings** | `crops/carpets/snow/moss` = `0 B` in `STATIC_GENERAL_QUAD`; `G1` open-sky 1D rails/redstone (`maxSpan=16`) `<= 24` `P1` cards/chunk (`0` on `G2..G5`); `D3..D7` = `0` extra Stream-1 quads |
| **Module Boundary Hygiene** | `:voxelc-lod` remains pure JDK (`0` Vulkan/MC/LZ4 imports); `:voxelc-schema` never on `-Xbootclasspath/a`; `0 B` dev classes in `voxelc.jar`; `pmdBlocking` green; `npx jscpd < 3%` |

---

## 4. Proportionate Acceptance Criteria (`L0`–`L3` Oracles)

- **L0 (`:voxelc-schema:fastTest`, `:voxelc-lod:fastTest`, `:voxelc-adapter:fastTest`)**:
  - Online (`CowSectionSnapshot` adapter) vs. offline (`McaPureJdkDecoder`) `SectionVisualIR` golden-parity tests asserting identical extracted quads, cards, and optical attributes on identical chunk data (including MP RD-edge air-halo boundary with walls `"low"/"tall"`, fences `"true"`, and redstone `"side"/"up"`).
  - `BakeDictionaryCodec` v3 round-trip, `DecoArchetype` bit-packing in `flags64[63:36]` (`0 B/state` bloat), and `opticalPolicyHash` bump tests.
  - `D0..D7` routing tests asserting: `crops/carpets/snow/moss` emit `0` Stream-1 cards (`0 B` in `STATIC_GENERAL_QUAD`); 1D chain-merged open-sky rails/redstone merge up to `maxSpan=16`, obey `<= 24` cards/chunk on `G1`, and emit `0` on `G2..G5`; `D3..D7` emit `0` extra Stream-1 cards; `HorizonColumnSample` has `0` references.
- **L1 (`contractTest`)**:
  - `ShaderStaticMetricsReportTest` passes with `BLIT_VOXEL <= 3,500` insts, `<= 162` branches, `<= 68` PTX regs (`+0`), `0/0` spills.
  - Updated `Band1OpticalConvergenceContractTest` and `ShaderStructLayoutParityTest` enforce clean `baseAlbedo = tex * biomeTint`, `porosityAo2 -> ao`, `blk4 -> blockLight`, and post-TMU branchless `macroOpticalAux` bit-alignment with `U3.5 uHorizonReliefShadow`.
  - `ArchitectureBoundaryGuardTest` & `IntraModulePackageCycleGuardTest` 100% green.
- **L2 (`integrationTest`)**: `ThreadMXBean` `0 B` hot-path allocation & `DebugAllocator` zero-leak green.
- **L3 (Sequential Real-GPU Lanes)**:
  - **Lane 1 (`gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `0 B` LocalMem, **`BLIT_VOXEL <= 48` live VGPR**.
  - **Lane 2 (`runClientVvl` / `e2a-run`)**: `T-1` clean-`baseAlbedo` probe + `L0 <-> L1..4` visual seam E2A probe pass (verifying unbaked albedo purity, continuous `L0 <-> L1` foliage/water/props/rail/crop transitions, and connected fences/walls/redstone at RD edge).
  - **Lane 4 (`e2a-live`)**: Zero performance regression on moving world (`rtVoxelCP99Ms <= 1.50 ms`, `STATIC_GENERAL_QUAD` well below `LOD12_GENERAL_QUAD_CAP`).
- **Final Human E2E**: Inspect village/farmland/rail/forest/water biome scenes across `L0 <-> L1..4` boundaries and `T-1` albedo/seam debug views, confirming clean `baseAlbedo`, connected fences/walls/rails across RD edges, lush crops without `STATIC_GENERAL_QUAD` bloat, and seamless Pack-0 shading.

---

## 5. Kill-Switch & Out of Scope

- **Kill-Switch (`[DEC-20261216-01]`)**: Stop and re-evaluate immediately if `macroOpticalAux` pushes `BLIT_VOXEL` above `3,500` SPIR-V insts, `162` branches, `68` PTX regs, `48` live GP104 VGPR, or `0 B` LocalMem under `kEnableTierATextures=1`, or if `D0..D7` routing trips `LOD12_GENERAL_QUAD_CAP` (`1.50M`).
- **Out of Scope (Strictly Deferred)**:
  - No anisotropic `G2..G5` geometry or `SectionMeta.lodAndFlags[13:8]` changes (strictly `L-3`).
  - No `VmaRegionArena` / `PackedNodeKey[56:55]` tier-isolation or `.vclod5` disk-LRU changes (strictly `L-1a`/`L-1b`).
  - No Stage-3 `TILE_SURFACE_SHADE` LayerStack compiler glue or LabPBR shader-pack loading (strictly `Stage 3`; `L-2` only prepares the clean `CanvasSurface` decode contract in `blit_voxel.slang`).
  - No `U3.5` `uHorizonReliefShadow` runtime texture allocation or `BLIT_HORIZON` pass (strictly `U3.5`; `L-2` only aligns `macroOpticalAux` bit fields for zero-cost future parity).
