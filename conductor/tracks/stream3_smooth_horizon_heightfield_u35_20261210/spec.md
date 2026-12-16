# Specification: Track U3.5 — `Stream 3` 2.5D Smooth Horizon Heightfield (`LOD 5..7`, `512–2048c = 32.8 km`), Mountain Relief & Vegetated Canopy Optics

**Track ID:** `stream3_smooth_horizon_heightfield_u35_20261210`  
**Track Type:** Feature (Ultra-Horizon Rendering & Optics)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261217-01]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** Completed & signed-off `Track L-4` (`512c` 3D voxel pyramid + `[DEC-20261217-01]` forward contract), `Track U4`, `Stage 2`, and **`Stage 3`** (`CanvasSurface` narrow waist & `TILE_SURFACE_SHADE` LayerStack).  
**Priority:** **Track U3.5** — Executes **strictly after `Stage 3`** per `[DEC-20261210-02]` (and ahead of `P6`), authoring `BLIT_HORIZON` directly onto Stage 3's `CanvasSurface` + `voxelcSampleHorizonNormal`/`voxelcSampleHorizonShadow`.

---

## 1. Overview
Beyond `512` chunks (`8.2 km` out to `2048` chunks = `32.8 km`, with `[384c..512c]` blue-noise dissolve overlap per `[DEC-20261217-01]`), individual `16 m`/`32 m` cubes have 6 cardinal normals that flatten mountain slopes into stairstep blocks (`1.00–1.61×` sunlit contrast) while individual trees fall below Nyquist (`0.3–0.6 px`). Track `U3.5` activates VoxelC's reserved **`PRIM_STREAM_HORIZON_HF = 3u`** (`VisBuffer64`) to render **`LOD 5..7`** as a **2.5D Smooth Horizon Heightfield** authoring `BLIT_HORIZON` directly onto Stage 3's unified `VisBuffer64` + infinite `revZ24` + **`CanvasSurface`** pipeline (paired with `voxelcSampleHorizonNormal` & `voxelcSampleHorizonShadow`)—delivering `6.46×` sunlit mountain relief, `16–32 km` mountain cast shadows, velvety procedural canopy feel, `32.8 km` night city glow, ocean Fresnel continuity, and Pack-0 aerial perspective at **`~0.10–0.18 ms`** on GTX 1070 while keeping `BLIT_VOXEL <= 64` live VGPRs & `LocalMem == 0 B` and **zero Distant-Horizons-style dual shaders**.

---

## 2. Functional Requirements

### FR-1: `VisBuffer64` `Stream 3`, `TileMeta` / Indirect Dispatch Expansion & `RenderGraph` Pass Placement
1. **Exact `26-bit` Geometry Key, `csgFace3` & Buffer Wiring**:
   - Activate `PRIM_STREAM_HORIZON_HF = 3u` (`v2_types.slang:10`) with exact `26-bit` `VisBuffer64` payload: **`ring:2 | layer:1 | triHalf:1 | cellX:11 (0..2047) | cellZ:11 (0..2047)`**, and bind `3` of the `12` reserved bits `[37:26]` as **`payload[28:26] = csgFace3`** (`TOP_TRI, ARCH_CEILING, UPPER_WALL_X, UPPER_WALL_Z, LOWER_TOP, LOWER_WALL_X, LOWER_WALL_Z`) for stateless single-pixel FP32 CSG re-intersection in `BLIT_HORIZON` (`9` bits `[37:29]` remaining reserved; zero `6-bit` barycentric stair-stepping—`BLIT_HORIZON` re-intersects the winning triangle in full FP32).
   - Assign **`kTileFlagHasHorizon = 0x10000000u` (bit 28)** in `uTileTotalCounts` (shrinking `kTileCountMask = 0x0FFFFFFFu` and updating `debug_blit.slang:155`), assign **`TILE_META_FLAG_HAS_HORIZON` (bit 5)** in `TileMeta.word0`, guard `UNIFORM_VOXEL_PRIM` in `tile_classify.slang:151` with `&& !hasHorizon` (and `:142` with `&& !hasHorizon`), expand `ViewportSizing` & `clear.slang` to `3L * totalTiles8x8 * 16 B` (`uTileMeta`, `+0.90 MiB` @ 1440p) and `(9L + hiZMips) * 16 B` (`uIndirectArgs`, `+16 B`), add explicit `stream == 3u` branches in `debug_blit.slang` (preventing OOB `uSectionMetas` reads), and register `uHorizon*` in `VulkanFrameDescriptorBinder`.
2. **Exact Pass Sequence & `Set 1` Push-Descriptor Isolation (`0` `Set 0` Shifts)**:
   - Bind all `Stream 3` clipmaps strictly via **`Set 1` Push Descriptors** (`0` Set-0 shifts; `RuntimeResourceStateTracker` elides both passes cleanly at `0.00 ms` / `0 B` VRAM when `HORIZON_MAX_DISTANCE <= 512` or in ceiling dimensions like the Nether).
   - **`STREAM3_HORIZON_TRACE`**: Executes strictly **after `phase2_hiz_build` and before `tile_classify`** (never polluting Hi-Z). Traces only `VisBuffer64 == EMPTY` sky pixels (`0` VisBuffer atomics), emits 1 coalesced `InterlockedOr(uTileTotalCounts[tile32], kTileFlagHasHorizon)` per `32×32` tile, treats `rayY(t_enter) <= H(t_enter)` at domain entry as an immediate vertical-skirt hit (preventing `512c` underground tunneling), and masks out active `LOD 0..4` and zoomed Band-2 column tiles (preventing Spyglass ghost-horizon fill behind arches/saddles).
   - **`BLIT_HORIZON`**: Executes directly as a `HorizonDecodePrologue` targeting Stage 3's **`CanvasSurface`** + `TILE_SURFACE_SHADE` LayerStack in `GBUFFER_RESOLVE` **before `env_sky_clouds` and `raster_translucent`**, writing **`uOutColor` and `uOutDepth = revZ`** (so 3D clouds and foreground water/glass occlude/blend accurately) and honoring `FRAME_FLAG_VANILLA_SOLID_FALLBACK`. Keep `BLIT_VOXEL` within **`<= 64` live GP104 VGPRs & `LocalMem == 0 B`** (`0/0` spills, consuming `[384c..512c]` blue-noise dissolve & `[256c..512c]` `voxelcSampleHorizonNormal` blending per `[DEC-20261217-01]`).
   - **Lazy CSG Evaluation & Slope-Safe Ceiling**: Fetch `uHorizonCsg` **ONLY** after a `2 B` `uHorizonMaxMip` Mip-0 hit (zero `MaxMip` pollution). Evaluate ceiling with slope safety: `rawCeil = H_cell - thick`, `effCeil = min(rawCeil, H_tri - 1.0)` with valid-carve guard `effCeil > carveFloorY`, emitting a downward backlit arch-ceiling normal with `0.35×` AO in `CanvasSurface.ao`.

### FR-2: Coalesced `12 B` 4-Plane SoA + 4-Corner Dilated `MaxMip` + Radius-Corrected Toroidal Clipmaps
1. **4 Hardware-Coalesced SoA Planes (`12 B/texel`) + Separate 4-Corner Dilated `MaxMip` + `uHorizonCsg` (`R32_UINT`, `+0 B` Net VRAM)**:
   - `uHorizonHeight` (`R16_UNORM`, `2 B`): `surfaceY16` (`[-64..+960 m]` @ `1/64 m`; `0` strictly `UNPOPULATED`, valid min height mapped `>= 1`).
   - `uHorizonMaxMip` (`R16_UNORM` `Mip 0..11`, `+10.67 MiB / 2048² ring`): **`Mip 0` stores 4-corner dilated cell max `max(H[i,j], H[i+1,j], H[i,j+1], H[i+1,j+1])`** so grazing rays never skip peaks (sole 2 B plane touched by DDA and tilted-sun shadow march -> `6×` L2 hit rate).
   - `uHorizonNormal` (`R8G8_SNORM`, `2 B`, Blit-only): pre-baked smooth `macroNormalOct16` (`6.46×` mountain contrast at 25° sun).
   - `uHorizonAlbedoMeta` (`R32_UINT`, `4 B`, Blit-only): `[23:0]` unbaked `albedoRgb8` | `[26:24]` `pbrClass3` (`ROCK, WATER, FOLIAGE, SNOW_ICE, GLASS_STRUCT, EMISSIVE_LAVA, SAND, GRASS_DIRT`) | `[30:27]` `emissive4` (`0..15` max-pooled night cities/lava) | `[31]` `csgValid` (`1` iff `uHorizonCsg != 0`).
   - `uHorizonReliefShadow` (`R32_UINT`, `4 B`): `[7:0]` `eastHorizon8` | `[15:8]` `westHorizon8` | `[19:16]` `canopyDensity4` (on `WATER`: quadratic `waterDepth4`) | `[23:20]` `macroAo4` (on `WATER`: `seabedLuma4`) | `[27:24]` `canopyThickness4` (on `WATER`: `seabedHue2`) | `[31:28]` `skyLight4`.
   - **`uHorizonCsg` (`R32_UINT`, `+0 B` net VRAM replacing optional `+4 B` `uHorizonDual` in-place — `74.7 MiB @ 1024c` / `149.3 MiB @ 2048c`)**: **`[10:0] carveFloorY11`** (fixed `0.5 m` step covering `1024 m`, `0 = VOID_FLOOR`) | **`[18:11] upperSlabThick8`** (`0.5k + k²/512`) | **`[29:19] floorYCoCg533`** (`32` exact neutral grays at `Co = Cg = 0`, zero LUT) | **`[31:30] floorAo2`** (`CanvasSurface.ao` only, never baked into `baseAlbedo`).
2. **Radius-Corrected Toroidal Clipmaps (`2.01 → 1.00 px/texel` All the Way to `32.8 km`)**:
   - **`Epic 1024c`**: Ring `H0` only (`2048² @ 16 m`, radius `±16.4 km = ±1024c`) = **`58.7 MiB`** (`74.7 MiB` with `uHorizonCsg`).
   - **`Vista 2048c`**: Ring `H0` + Ring `H1` (`2048² @ 32 m`, radius `±32.8 km = ±2048c`, allocated ONLY when `HORIZON_MAX_DISTANCE > 1024`) = **`117.3 MiB`** (`149.3 MiB` with `uHorizonCsg`).

### FR-3: Grand Sunlit Relief, Vegetated Canopy Feel, Pack-0 Aerial Perspective & Zero-DH ShaderPack SPI
- **Compute-Safe Vegetated Feel & Nyquist Dual-Mode Split (`BLIT_HORIZON`)**: Band-limit procedural crown-dome micro-normal perturbation (`±15–25°`), inter-crown cavity micro-AO (`0.65–1.15×`), high canopy roughness (`0.90–0.95`), and foliage wrapped SSS strictly using **analytic `metersPerPixel = length(dPdx)`** from `invCamRelViewProj` (never fragment `fwidth()`) + integer-wrapped `voxelcWrapWorldPos` (zero shimmer or FP32 jitter at `32.8 km`). Apply the **Nyquist dual-mode split**: true carve (`csg != 0`) triggers **ONLY** when vertical gap `>= max(6.0 m, 0.40 * dx_ring)` or for `VOID_FLOOR` islands; sub-Nyquist ordinary forest remains `csg = 0` with `0.38×` lower-35% `FOLIAGE` side-skirt optical groove AO in `CanvasSurface.ao` + `25%` trunk tint via `canopyThickness4`.
- **Pack-0 Aerial Perspective**: Implement analytical Rayleigh/Mie blue-shift and height-stratified atmospheric perspective strictly inside Pack-0's shading operator (never baked into `CanvasSurface.baseAlbedo` so Stage-3 packs keep clean albedo).
- **ShaderPack Horizon Normal & Shadow SPI (`voxelc_api.slang`)**: Never pre-bake `(eastHorizon8, westHorizon8)` into `albedo/ao`. Expose **`voxelcSampleHorizonNormal(camRelPos)`** (blending `CanvasSurface.shadedNormal` for `[256c..512c]` `LOD 3..4` natural terrain toward `2 B uHorizonNormal` while keeping `geoNormal` planar and structure weight `0`) and **`voxelcSampleHorizonShadow(camRelPos, sunDir)`** (`O(1)` 1-tap from `east/westHorizon8` when `abs(sunDir.z) < 0.08`, automatic 8–12 tap 2D march on `2 B` `uHorizonHeight` `~0.05 ms` when packs tilt `sunPathRotation`, shared across `LOD 3..4` and `Stream 3`). Dimension policy automatically disables `Stream 3` in the Nether.

### FR-4: Zero-GC Incremental Column Bake, Toroidal Streaming & Single-Pass `SectionVisualIR` Extraction
- Live `LOD 0` meshers and `:voxelc-lod`'s existing `SectionVisualIR` -> `CanonicalColumnSectionCarrier` pass extract `HorizonHfCellSummary` in a single pass (`2–5 µs/chunk`, `< 1%` worker cost; never building a separate dual `.mca` NBT heightfield baker per `[DEC-20261217-01]`) into Windows-11-safe append-segmented FFM mmap HF tiles (`256²` texels, CRC32 + epoch, `0 B` Java heap; toroidal Elytra streaming `~90 KB/s`). Macro-normals and E-W horizon angles compute at mip/upload time from `3×3` neighborhoods.
- Extend `Track U3`'s pure-JDK headless child-JVM `.mca` baker with a **fast HF-only mode** for `512–2048c` reading only NBT `Heightmaps` + top section palette (`0.3–0.5 ms/chunk` -> `~16–27 min` on 4 threads for existing `2048c` `.mca`; ungenerated regions render clean aerial-perspective fog).
- **Selective `.mca` HF Overhang Scan**: Explicitly reject `WORLD_SURFACE != MOTION_BLOCKING_NO_LEAVES` and `MBNL - OF` triggers. Scan `sections[]` **ONLY** on **(a) bottom-section single-entry `air` palette (`O(1)` End/floating islands) OR (b) `max(MBNL) - min(MBNL) >= 8 m` across chunk + 4-neighbors / overhang biome tags**, unpacking **ONLY** sections overlapping `[minMBNL..maxMBNL]` (`< 7%` Overworld, `0%` flat forest/ocean).

---

## 3. Non-Functional Requirements
- **GP104 Silicon Ceilings (1440p)**: `BLIT_VOXEL` **`<= 64` live GP104 VGPRs** (`50%` occupancy, `LocalMem == 0 B`, `0/0` spills, `<= 162` branches; `<= 48` observational); `STREAM3_HORIZON_TRACE` & `BLIT_HORIZON` register-only stackless DDA (`~34–42` live VGPRs, `0 B LocalMem`, `0/0` spills, combined `~0.10–0.18 ms`); total 8 GB Arena V3 + `ClipmapVolume3D` + `Stream 3` VRAM **`~1,461.1 MiB` @ `Epic 1024c` (`1,362.4 MiB` Arena V3 + `24 MiB` Volume + `74.7 MiB` `H0 + uHorizonCsg`) / `~1,535.7 MiB` @ `Vista 2048c` (`+149.3 MiB` `H0 + H1 + uHorizonCsg`)**, strictly below the `2.45 GiB (2,508.8 MiB)` cap (`[DEC-20261217-01]`); observing `AGENTS.md` `>= 1,000L` extract-first / net `<= 0` LOC rules and `0 B` dev-debug leakage in release `voxelc.jar`.
- **Disk & Host Budgets**: `16 m` `1024c` HF `~27 MB` LZ4 (`+27 MB` for `32 m` `2048c` -> total `~200–400 MB` across entire `2048c` cache); `0 B` Java heap; strict 10-module isolation, `jscpd < 3%`, `pmdBlocking` `0` violations.

---

## 4. Acceptance Criteria
1. **L0 / L1 / L2 Gates**: `./gradlew build`, 10-module `npx jscpd < 3%`, `./gradlew repoAtlas`, and `./gradlew coverageReport` (`> 80%` Tier-1 coverage radar) pass. L0/L1 tests verify `26-bit` Stream-3 payload + `payload[28:26] = csgFace3` round-trip, `uHorizonCsg` (`carveFloorY11 | upperSlabThick8 | floorYCoCg533 | floorAo2`) codec & slope-safe ceiling, selective `.mca` HF overhang scan, `uTileTotalCounts` bit 28 / `TileMeta` bit 5 / `3× uTileMeta` / `9+hiZMips uIndirectArgs`, 4-corner dilated `MaxMip` grazing-ridge hits, `debug_blit` Stream-3 safety, direct `CanvasSurface` + `voxelcSampleHorizonNormal`/`Shadow` integration, and `BLIT_VOXEL <= 64 VGPR` & `LocalMem == 0 B`.
2. **Lane-1 Headless GPU (`./gradlew gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `LocalMem == 0 B`.
3. **Lane-2 Live VVL + `512c` Voxel↔HF Oracles (`runClientVvl` + `e2a-run` + `ProbeCommand`)**: `0` `512c` underground tunneling slivers, `0` Spyglass zoom ghost-horizon artifacts behind carved peaks/arches, `0` ocean specular/color cliffs across `512c`, verified `1024c` & `2048c` smooth sunlit mountain relief, `16–32 km` shadows, vegetated canopy texture, night cities, and Nether auto-fallback.
4. **Lane-3 SyncVal (`runClientSyncVal`)**: `0` `VoxelC::*` `SYNC-*` hazards across `STREAM3_HORIZON_TRACE -> tile_classify -> BLIT_HORIZON -> env_sky_clouds -> raster_translucent`.
5. **Lane-4 VVL-Free Perf (`e2a-live`)**: `STREAM3_HORIZON_TRACE + BLIT_HORIZON <= 0.20 ms` @ 1440p on GTX 1070, total VRAM within budget, zero live-game GC impact.
6. **Mandatory User Visual Sign-Off**: Player signs off on `1024c`/`2048c` majestic sunlit mountains, vegetated canopy feel, `512c` seam & ocean reflection continuity, and Spyglass zoom transition.

---

## 5. Out of Scope (Strictly Deferred)
- Seed-based procedural noise synthesis for ungenerated chunks -> Future optional post-core plugin (ungenerated areas render clean aerial-perspective fog).
- On-demand secondary-ray `4×4×4` 64-tree Brickmap & Python `.venv` research workbench -> **`P6`**.
