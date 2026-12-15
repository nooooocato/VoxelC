# Track L-0 Specification: 10-Module Split (`:voxelc-schema` + `:voxelc-lod`) & Cross-Wave Contract Freeze (`C-0`)

- **Track ID**: `lod_module_split_schema_and_lod_l0_20261216`
- **Track Type**: `Architecture Refactor` *(Pure Mechanical Module Extraction & Compile-Time Contract Freeze)*
- **Governing Decisions**: `[DEC-20261210-02]`, `[DEC-20261216-01]`
- **Prerequisite Baseline**:
  - Current repo baseline: `HEAD = 06d01f44` (8-module workspace: `voxelc-api`, `voxelc-texture`, `voxelc-shader-compiler`, `voxelc-core`, `voxelc-adapter`, `voxelc-agent`, `voxelc-debug-core`, `voxelc-debug-fabric`; `Track D1` observability workbench landed).
  - **Zero Behavior Change Invariant**: Every existing GPU binary ABI (`VisBuffer64`, `8 B QuadData`, `80 B GeneralQuad`, `64 B SectionMeta`, `Set 0[0..19]`, `BakeDictionary.bin` v2, `.vclod5` v5), shader SPIR-V output, runtime LOD behavior, and `L0`–`L3` baseline metric MUST remain bit-for-bit identical across `L-0`.
  - **Unblocks Wave 1 Parallel Swarm**: Completing `L-0` (including Phase 3 Contract Freeze `C-0`) unlocks parallel execution of `T-1` (`lod_e2a_verification_harness_and_oracles_t1_20261216`), `L-1a` (`lod_nested_monotone_control_and_storage_l1a_20261216`), `L-1b` Phase 1 (`lod_arena_tier_isolation_and_adapter_wiring_l1b_20261216`), and `L-2` (`lod_decoration_ir_and_clean_canvas_surface_l2_20261216`) with strictly disjoint file ownership.

---

## 1. Overview

### Problem
Today's 8-module layout mixes three distinct engineering domains inside `voxelc-core` and `voxelc-adapter`:
1. Pure-JDK binary/world/meshing schema primitives (`QuadData`, `SectionMetaLayout`, `PackedNodeKey`, `BlockStateDescriptorTable`, `PlanarGreedyMergeKernel`, `VoxelSectionSnapshot`, etc.) sit inside `voxelc-core` alongside Vulkan FFI, VMA, and Slang shaders.
2. Pure-JDK LOD downsampling, codecs, and pyramid logic (`voxelc-core/src/main/java/dev/voxelc/core/lod/*`, 41 files) cannot be built or tested without LWJGL/Vulkan/JOML classpaths, while `.vclod5` disk storage (`voxelc-adapter/src/client/java/dev/voxelc/adapter/storage/*`, 9 files) and the pure-JDK `HeadlessMcaBakerMain` (`voxelc-adapter/src/main/java/dev/voxelc/adapter/baker/HeadlessMcaBakerMain.java`) sit inside the Fabric Loom module (`voxelc-adapter`), forcing slow Loom recompilation for pure-JDK LOD tests and forcing `BakerClasspathExtractor` to bundle `voxelc.jar` onto the isolated child-JVM baker classpath.
3. Three small cross-domain couplings block clean separation: `HorizonBeaconStream2Emitter -> DynamicQuadRingBuffer`, `ConfigResolver -> LodParameterSolver` + `AdaptiveParameterSolver -> LodPresetSolver`, and `VclodPyramidDiskStore` / `HeadlessMcaBakerMain -> net.jpountz.lz4.*`.

### Target End-State
Mechanically evolve the workspace from **8 -> 10 Gradle modules** per `[DEC-20261216-01]` (`M-B`) with **zero runtime behavior change**, then lock the minimal **Cross-Wave Contract Freeze (`C-0`)**:
- **`:voxelc-schema`**: Zero-dependency pure JDK 25 shared primitive foundation (**strictly NOT placed on `-Xbootclasspath/a`**; `-Xbootclasspath/a` remains exclusively `:voxelc-api`).
- **`:voxelc-lod`**: Pure JDK 25 + `:voxelc-api` + `:voxelc-schema` + `slf4j-api` ONLY (**zero** Vulkan, LWJGL, JOML, Minecraft, Fabric, `voxelc-core`, `voxelc-adapter`, or `net.jpountz.lz4` dependencies), owning `core.lod`, `.vclod5` storage behind a 2-method `BlockCompressor` SPI, and `HeadlessMcaBakerMain`, delivering `< 2 s` Loom-free, GPU-free `:voxelc-lod:fastTest`.
- **Zero bidirectional coupling**: Both `:voxelc-core` and `:voxelc-lod` depend on `:voxelc-schema` + `:voxelc-api`, with strictly **zero** `voxelc-core -> voxelc-lod` or `voxelc-lod -> voxelc-core` edges.
- **Clean Baker Classpath**: `BakerClasspathExtractor` drops `voxelc.jar` (and `voxelc-core.jar`) from the isolated child-JVM baker `-cp`.
- **Frozen `C-0` Contracts**: Minimal bit-field constants, `BlockCompressor` SPI, and `HorizonArenaPort` / `CutSetDelta` DTOs locked at the end of `L-0` so Wave 1 tracks (`T-1`, `L-1a`, `L-1b` Phase 1, `L-2`) compile against identical contracts without merge conflicts.

---

## 2. Functional Requirements

### FR-1: Extract Zero-Dependency Pure-JDK `:voxelc-schema` Module
- Create Gradle subproject `:voxelc-schema` (`java-library`, JDK 25, **zero** external runtime dependencies — not even `:voxelc-api` or `slf4j-api`; compiles with `--add-modules jdk.incubator.vector` solely if needed or keeps `VectorApiSupport` reflection-only with zero compile-time incubator dependency).
- **Boot-Classpath Rule**: `:voxelc-schema` MUST **never** be added to `-Xbootclasspath/a` in `voxelc-adapter/build.gradle` (only `voxelc-api` remains on `-Xbootclasspath/a` for `voxelc-agent`).
- Move the cohesive pure-JDK binary, world, meshing, streaming-view, and visibility primitives shared by `:voxelc-core` and `:voxelc-lod` out of `voxelc-core` into `:voxelc-schema`:
  - **Layout & binary primitives**: `LayoutBuffers`, `QuadData`, `QuadDirection`, `Oct16NormalCodec`, `GeneralQuadCodec`, `GeneralQuadLayout`, `SectionMetaLayout`, `PackedNodeKey`, `SuperNodeCollapse`, plus shared focal-gain constants (`REFERENCE_FOCAL_P11`, `MIN_LOD_FOCAL_GAIN`, `MAX_LOD_FOCAL_GAIN`, re-exported by `FrameUniformsLayout` in `:voxelc-core` to preserve existing references).
  - **World & meshing primitives**: `BlockStateFlagBit`, `BlockStateDescriptorTable`, `VoxelCoords`, `SectionSnapshot`, `SectionExtractScratch`, `PlanarGreedyMergeKernel`, `GreedyMesher`.
  - **Section-view & visibility primitives**: `VoxelSectionView`, `VoxelSectionSnapshot`, `SectionVisibilityBuilder`, `VectorApiSupport`.
- Move the matching pure-JDK unit tests (`QuadDataTest`, `BlockStateDescriptorTableTest`, `PackedNodeKey` / `GeometryLayouts` / `PlanarGreedyMerge` / `SectionVisibilityBuilder` tests) into `voxelc-schema/src/test/java`.
- Wire `api project(':voxelc-schema')` into `:voxelc-core`, `:voxelc-lod`, `:voxelc-adapter` (+ Fabric JiJ `include project(':voxelc-schema')`), `:voxelc-debug-core`, and `:voxelc-debug-fabric` with zero duplicate copies and zero `@Deprecated` forwarding shims (`ArchitectureBoundaryGuardTest.enforceZeroDeprecatedForRemovalInProduction`).

### FR-2: Extract Pure-JDK `:voxelc-lod` Module & Break `core <-> lod` / `lz4` Couplings
- Create Gradle subproject `:voxelc-lod` (`java-library` + `java-test-fixtures`, JDK 25) depending **strictly** on `:voxelc-api`, `:voxelc-schema`, and `libs.slf4j.api` (zero LWJGL, Vulkan, VMA, JOML, Minecraft, Fabric, `voxelc-core`, `voxelc-adapter`, or `net.jpountz.lz4`).
- **Move pure LOD engine**: Move all 41 classes from `voxelc-core/src/main/java/dev/voxelc/core/lod/` into `:voxelc-lod` (`dev.voxelc.lod.*`):
  - Decouple `HorizonBeaconStream2Emitter` from `dev.voxelc.core.arena.DynamicQuadRingBuffer` by introducing a pure 1-method `DynamicQuadSink` functional interface in `:voxelc-lod` (`DynamicQuadRingBuffer::appendQuadRaw` passed by `:voxelc-adapter`).
  - Decouple `LodParameterSolver` from `FrameUniformsLayout` by reading focal-gain constants from `:voxelc-schema`.
  - Sever the two `voxelc-core -> core.lod` call sites so `core -> lod` is strictly `0`:
    1. `ConfigResolver.packCutoutLodParams(...)` takes the pre-resolved `liveLod0RadiusBlocks` integer (computed by `:voxelc-lod`'s `LodParameterSolver` at `:voxelc-adapter` call sites);
    2. Move the 3-line `AdaptiveParameterSolver.seedPresetLayer(...)` helper to `:voxelc-adapter` (or split `HardwareSnapshot` derivation in `voxelc-core` from `LodPresetSolver.applyPreset` in `:voxelc-lod`).
- **Move `.vclod5` Storage Engine behind 2-Method `BlockCompressor` SPI**:
  - Define a minimal 2-method `BlockCompressor` SPI in `:voxelc-lod` (`dev.voxelc.lod.storage.BlockCompressor`: `compress(...)` and `decompress(...)`, supporting live-fast vs offline HC-6 instances without leaking `net.jpountz.lz4` types).
  - Move the 9 pure-JDK storage classes from `voxelc-adapter/src/client/java/dev/voxelc/adapter/storage/` (`VclodAsyncIoWorker`, `VclodEventQueue`, `VclodInboxAdopter`, `VclodPyramidDiskStore`, `VclodPyramidPageDecoder`, `VclodPyramidPageFlusher`, `VclodRegionDiskCache`, `VclodRegionScopeState`, `VclodSuperNodePageCache`) into `:voxelc-lod`.
  - Implement `Lz4BlockCompressor` in `:voxelc-adapter` (backed by classpath-bundled `lz4-java`) and inject it at the adapter runtime edge (`VclodRegionDiskCache`, `VclodPyramidDiskStore`, `ChildJvmMcaBakerLauncher`).
- **Move `HeadlessMcaBakerMain` & Clean `BakerClasspathExtractor`**:
  - Move `HeadlessMcaBakerMain` from `voxelc-adapter/src/main/java/dev/voxelc/adapter/baker/` into `:voxelc-lod` (`dev.voxelc.lod.baker.HeadlessMcaBakerMain`), accepting an injected `BlockCompressor` (and resolving an LZ4 runtime compressor on the child-JVM classpath via `ServiceLoader` / reflective `MethodHandles` discovery with zero compile-time `net.jpountz.lz4.*` imports in `:voxelc-lod`).
  - Update `BakerClasspathExtractor` (`voxelc-adapter/src/client/java/dev/voxelc/adapter/baker/BakerClasspathExtractor.java`) and `ChildJvmBakerHarnessTest` so the extracted child-JVM baker `-cp` contains **only** `voxelc-lod`, `voxelc-schema`, `voxelc-api`, `lz4-java`, and `slf4j` — **explicitly dropping `voxelc.jar` and `voxelc-core.jar`** from the baker classpath!
- Wire `implementation project(':voxelc-lod')` + Fabric JiJ `include project(':voxelc-lod')` in `voxelc-adapter/build.gradle`, and `api project(':voxelc-lod')` in `voxelc-debug-core/build.gradle` / `implementation project(':voxelc-lod')` in `voxelc-debug-fabric/build.gradle`.
- Move pure-JDK LOD & storage unit tests (`voxelc-core/src/test/java/dev/voxelc/core/lod/*` and `voxelc-adapter/src/test/java/dev/voxelc/adapter/storage/*` that need no MC/Vulkan) into `voxelc-lod/src/test/java` using a lightweight test `BlockCompressor` (keeping `ChildJvmBakerHarnessTest` and LZ4 interoperability checks in `voxelc-adapter/src/test/java`).

### FR-3: 10-Module Build, CI Fitness Functions, Atlas, Coverage & Constitution Parity
- Register `include 'voxelc-schema'` and `include 'voxelc-lod'` in `settings.gradle` (10 total modules).
- Update all module lists across build scripts, CI guards, and tooling:
  - `voxelc-adapter/build.gradle`: `computeMaxJavaSourceMtime`, `configureCrossModuleClassInputs`, JiJ `include` list, and `runClient*` dependencies;
  - `voxelc-core/build.gradle`: `exportAtlas` 10-module input list;
  - `voxelc-core/src/test/java/dev/voxelc/core/ArchitectureBoundaryGuardTest.java`: upgrade 8->10 module isolation rules enforcing:
    - `:voxelc-schema`: zero external deps (`net.minecraft.`, `com.mojang.`, `net.fabricmc.`, `org.lwjgl.`, `org.joml.`, `org.slf4j.`, `net.jpountz.`, `dev.voxelc.api.`, `dev.voxelc.core.`, `dev.voxelc.lod.`, `dev.voxelc.adapter.`, `dev.voxelc.texture.`, `dev.voxelc.compiler.`, `dev.voxelc.agent.`, `dev.voxelc.debug.`, `io.github.refux.slang.`) and NOT referenced in `-Xbootclasspath/a`;
    - `:voxelc-lod`: zero Vulkan/LWJGL/JOML/MC/Fabric/LZ4/`core`/`adapter`/`texture`/`compiler`/`agent`/`debug`/`refux` imports;
    - `:voxelc-core`: add `dev.voxelc.lod.` and `net.jpountz.` to forbidden prefixes (hard CI lock against `core -> lod`);
    - `:voxelc-api` / `:voxelc-agent` / `:voxelc-shader-compiler` / `:voxelc-texture`: forbid `dev.voxelc.schema.` and `dev.voxelc.lod.` appropriately;
    - Release `voxelc.jar` retains strictly `0 B` debug classes;
  - `voxelc-adapter/src/test/java/dev/voxelc/adapter/atlas/IntraModuleCycleScanner.java` & `IntraModulePackageCycleGuardTest.java`: expand cycle checks across all 10 modules and update package DAG assertions from `dev.voxelc.core.lod..` / `dev.voxelc.adapter.storage..` to `dev.voxelc.schema..` and `dev.voxelc.lod..`;
  - `tools/RepoAtlasIndex.java` and `tools/CoverageAtlasReport.java`: include `voxelc-schema` and `voxelc-lod` in `MODULES` and classify both under `TIER1_CORE` (`>80%` coverage radar);
  - `build.gradle`: verify `pmdBlockingMain` runs automatically on `:voxelc-schema` and `:voxelc-lod`;
  - Update 10-module `npx jscpd` command and 10-module boundary matrix in `AGENTS.md`, `conductor/architecture-paradigms.md`, and `conductor/workflow.md`.

### FR-4: Cross-Wave Contract Freeze (`C-0`)
Lock the following five tiny, zero-runtime-behavior-change contracts in `:voxelc-schema` and `:voxelc-lod` so Wave 1 tracks (`T-1`, `L-1a`, `L-1b` Phase 1, `L-2`) work in parallel without touching each other's files:
1. **`PackedNodeKey[56:55]` `ResidencyTier` Contract (`:voxelc-schema`)**:
   - Define `ResidencyTier` constants/enum (`L0_LIVE = 0`, `L1_1M = 1`, `L1_2M = 2`, `SUPER = 3`), bit constants `TIER_BIT_OFFSET = 55`, `TIER_MASK = 0x3L`, `TIER_BITS = 0x3L << 55`, `SPATIAL_KEY_MASK = ~TIER_BITS`, and pure helpers `withTier(long key, int tier)`, `tier(long key)`, `stripTier(long key)`.
   - Because `L0_LIVE == 0`, existing `PackedNodeKey.pack(...)` values remain bit-identical (`tier == 0`, zero behavior change).
2. **`SectionMeta.lodAndFlags[13:8]` Reserved `(scaleXZShift, scaleYShift)` Constants (`:voxelc-schema`)**:
   - Define compile-time reservation constants in `SectionMetaLayout`: `ANISO_SCALE_XZ_SHIFT_OFFSET = 8`, `ANISO_SCALE_XZ_SHIFT_MASK = 0x7`, `ANISO_SCALE_Y_SHIFT_OFFSET = 11`, `ANISO_SCALE_Y_SHIFT_MASK = 0x7`, `ANISO_SCALE_BITS_MASK = 0x3F << 8` (bits `[13:8]`), while keeping active `NODE_SHIFT_BIT_OFFSET = 8` and `FLAG_FINE_1M_CELLS = 1 << 11` **100% unchanged at runtime** during `L-0`, `L-1`, and `L-2` (documenting that `L-3` atomically retires `FLAG_FINE_1M_CELLS` and activates `(scaleXZShift, scaleYShift)` across Java + Slang, and blocking `L-1`/`L-2` from claiming bits `12..13`).
3. **`BlockCompressor` 2-Method SPI (`:voxelc-lod`)**:
   - Frozen in FR-2 (`compress(...)`, `decompress(...)`), with `Lz4BlockCompressor` wired in `:voxelc-adapter` and reusable test compressors in `:voxelc-lod` `testFixtures`.
4. **`HorizonArenaPort` & `CutSetDelta` DTOs (`:voxelc-lod`)**:
   - Define the minimal pure-JDK port interface `HorizonArenaPort` (`dev.voxelc.lod.control.HorizonArenaPort`) and immutable `CutSetDelta` / `ArenaPressureSnapshot` / `UploadTicket` value records describing nested monotone hide/unhide/upload/evict operations and dual-watermark `(P_admit, P_evict)` telemetry.
   - Zero production callers yet in `L-0`? Mark `HorizonArenaPort` explicitly as the frozen `C-0` Wave-1 contract allowlisted for `L-1a`/`L-1b`/`T-1` (implemented immediately by `T-1`'s `InMemoryHorizonArenaOracle` and `L-1b`'s `VmaRegionArena` bridge — never a dead permanent bonsai!).
5. **`BakeDictionary v3` `flags64[63:36]` Bit Reservations (`:voxelc-schema` & `:voxelc-lod`)**:
   - Lock `BlockStateFlagBit` ordinal ceiling `< 36` (`0..35` currently occupied; `36..63` reserved for `DecoArchetype` bitfield) via named constants `DECO_ARCHETYPE_RESERVED_SHIFT = 36` and `DECO_ARCHETYPE_RESERVED_MASK = 0xFFFF_FFF0_0000_0000L` (keeping `BakeDictionaryCodec.FORMAT_VERSION = 2` unchanged in `L-0` until `L-2` activates v3).

---

## 3. Non-Functional Invariants & SSOT Numeric Budgets

| Invariant / Gate | SSOT Threshold / Contract |
| :--- | :--- |
| **Zero Runtime Behavior Change** | `0` changes to shader SPIR-V / VGPR / `LocalMem == 0 B`, `0` changes to `.vclod5` v5 / `BakeDictionary` v2 wire bytes, `0` behavioral diff in `replayTrace` or live rendering. |
| **Strict 10-Module DAG** | `:voxelc-schema` has `0` dependencies (NOT on `-Xbootclasspath/a`); `:voxelc-lod` depends ONLY on `:voxelc-api` + `:voxelc-schema` + `slf4j-api` (`0` Vulkan/LWJGL/JOML/MC/Fabric/LZ4/`core`/`adapter`); `core -> lod == 0`. |
| **Fast Pure-JDK Inner Loop** | `.\gradlew :voxelc-schema:fastTest :voxelc-lod:fastTest` runs GPU-free and Loom-free in **`< 2.0 s`** warm incremental wall time. |
| **Baker Classpath Hygiene** | `BakerClasspathExtractor` excludes `voxelc.jar`, `voxelc-core.jar`, `minecraft-*`, `fabric-*`, and `renderpearl*` from child-JVM `-cp`. |
| **Code & Duplication Hygiene** | `.\gradlew build --max-workers=2` (`L0`+`L1`+`L2`+`pmdBlockingMain`/`Client`/`Tools`) 100% green across all 10 modules; 10-module `npx jscpd < 3%`; zero intra-module package cycles across all 10 modules; release `voxelc.jar` carries `0 B` debug classes. |

---

## 4. Acceptance Criteria (`L0`–`L3`)

- **L0 (`fastTest`)**:
  - `:voxelc-schema:fastTest` and `:voxelc-lod:fastTest` pass 100% with zero LWJGL/Vulkan/Fabric/LZ4 on compile classpath;
  - New `C-0` contract tests verify `PackedNodeKey` `[56:55]` `withTier`/`tier`/`stripTier` round-trip and `L0_LIVE == 0` backward identity, `SectionMetaLayout` `[13:8]` bit constants non-collision with `[7:0]`, `BlockStateFlagBit` ordinal `< 36` guard, `BlockCompressor` round-trip, and `CutSetDelta` / `HorizonArenaPort` immutability.
- **L1 (`contractTest`)**:
  - `ArchitectureBoundaryGuardTest` enforces all 10 module isolation rules, zero `core -> lod`, zero `lz4` in `:voxelc-lod`, `:voxelc-schema` NOT on `-Xbootclasspath/a`, zero `@Deprecated` shims, and `0 B` debug leakage in release `voxelc.jar`;
  - `IntraModulePackageCycleGuardTest` passes with `0` cycles across all 10 modules;
  - `ShaderStructLayoutParityTest` and `ShaderStaticMetricsReportTest` pass with zero diff.
- **L1.5 (`replayTrace`)**: `.\gradlew replayTrace` passes all scenarios (`high_rd_flight`, `yaw_oscillation`, `light_grid_pressure`, `mixed_lod_churn`, `Epoch4SidecarReplayJudge`) with identical metrics.
- **L2 (`integrationTest`)**: Zero-alloc `ThreadMXBean` and `DebugAllocator` checks pass; `ChildJvmBakerHarnessTest` verifies standalone baker execution with `voxelc.jar` absent from `-cp`.
- **L3 (Sanity Sign-Off)**:
  - **Lane 1 (`gpuSmoke`)**: `0` VVL/SyncVal errors, `0` VMA leaks, `0/0` spills, `LocalMem == 0 B`;
  - **Lane 2 (`runClientVvl` quick smoke / `quick_smoke.json`)**: verifies Fabric JiJ loads all 10 modules (`voxelc-schema` + `voxelc-lod` bundled inside `voxelc.jar`, `-Xbootclasspath/a` holds only `voxelc-api`) and world renders with `0` VVL errors;
- **L4 (`repoAtlas` & `coverageReport`)**: Both reports enumerate all 10 modules with `:voxelc-schema` and `:voxelc-lod` tracked in Tier 1.

---

## 5. Kill-Switch & Out of Scope

- **Kill-Switch**: Stop and re-evaluate immediately if moving classes into `:voxelc-schema` or `:voxelc-lod` introduces any Fabric JiJ classloader conflict with `-Xbootclasspath/a`, forces `voxelc-schema` onto `-Xbootclasspath/a`, breaks child-JVM baker standalone startup without `voxelc.jar`, or alters any GPU ABI / `replayTrace` output.
- **Out of Scope (Strictly Deferred to Downstream Tracks)**:
  - Zero algorithmic or behavioral changes to LOD residency, cut-set solving, eviction, `.vclod5` disk format/flush behavior, `BakeDictionary` v3 schema activation, `CanvasSurface` shading, or anisotropic `G2..G5` shaders (owned strictly by `L-1a`, `L-1b`, `L-2`, `L-3`).
  - No deleting `RadialHorizonQuadtreeStreamer` or the 7 legacy controllers in `L-0` (deferred to `L-1b` atomic cut-over).
  - No building `T-1` fuzz/soak/live-probe harnesses in `L-0` (owned strictly by `T-1`).
