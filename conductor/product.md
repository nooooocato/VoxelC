# Product Definition — VoxelC

## Vision

**VoxelC** (`github.com/nooooocato/VoxelC`, MIT License, mod id `voxelc`, package `dev.voxelc`) is a high-throughput Vulkan 1.2+ compute voxel rendering engine for Minecraft 26.3 (Java 25 + Fabric + Renderpearl), engineered for both desktop IMR and mobile TBDR GPUs with strong worst-case 1% low frame-time stability and first-class shader pack extensibility.

## Core Capabilities

### 1. Hybrid Nanite + Larrabee Software Rasterizer
- **Unified 64-bit Visibility Buffer (`visBuffer`)**: Single `uint64_t` per pixel (`[63:32] = asuint(revZ)`, `[31:0] = PrimId`, empty sentinel `0ULL`), requiring Vulkan 1.2+ `shaderInt64` and `shaderBufferInt64Atomics`.
- **Nanite Micro-Quad Fast Path**: Sub-threshold opaque and cutout micro-quads rasterize in-place during split setup PSOs (`quad_setup` for Stream 0 voxels, `quad_setup_general` for Stream 1 general/cutout quads, and `quad_setup_dynamic` for dynamic geometry) via Read-Before-Atomic Early-Z + 64-bit `InterlockedMax`, bypassing `RasterQuad` emission and tile binning.
- **Larrabee 32×32 Tile Rasterizer + Split Heavy Tiles**: Medium and large quads use dual-bin tile binning and 128-thread (4×Wave32) on-chip 8 KiB shared-memory rasterization (supporting optional `shaderSharedInt64Atomics`). Hotspot tiles exceeding the pre-render dynamically solved `heavyTileChunkQuads` threshold (`64..512`, solved deterministically from viewport resolution, aspect ratio, and GPU CU count) automatically split into parallel `TileWorkItem` chunks across SMs and merge via Read-Before-Atomic 64-bit `InterlockedMax`.
- **16×16 `CutoutAlphaMask` Bitmask**: Precomputed 64B dual-bitmasks (`opaqueBits` + `emptyBits`) resolve vanilla 16×16 cutout alpha tests with zero texture fetches, falling back conservatively to `SampleGrad` only for partial-alpha HD texels.
- **Deferred-Shading 4-Layer K-Buffer Translucency**: `raster_translucent` stores `(depth, primId)` in on-chip shared memory with zero texture or `LightGrid` fetches during rasterization, shading at most the 4 surviving layers back-to-front at flush time ($O(4)$ cap) with current-frame exact Hi-Z culling.

### 2. Three-Stream Geometry Pipeline
- **Stream 0 (`QuadData`, 8B)**: 2D greedy-meshed full solid opaque terrain quads with 4-corner smooth AO, `LightGrid` sampling, and `BiomePalette` tinting.
- **Stream 1 (`GeneralQuad`, 80B)**: Static non-full block models, cutouts, and fluids (including 2D greedy-merged flat fluid surfaces + heightfield/triangle slopes) with vanilla-matched `BlockModelLighter` baking and a data-driven **Micro-LOD V3** pipeline (Adapter Gson + vanilla `parent` model scanner → Core rule compiler, `QuadLodBaker`, and `LodSlangTableGenerator` compile-time Slang overlay → zero-block-semantic GPU kernels).
- **Stream 2 (`GeneralQuad`, 80B)**: Triple-buffered dynamic entities, block entities, first-person hand, and particles with Vulkan 1.2 bindless textures (`set=2`, paired with Set 1 push descriptors).

### 3. Shader Pack Extensibility
- **Programmable RenderGraph**: 10 ordered stages (`PREPARE` → `PRESENT_RESOLVE`, including `HIZ_PHASE2`) supporting **Path A** (V-Buffer Direct), **Path B** (on-demand G-Buffer Deferred), **Path C** (Tiled Forward+), and custom shader pack passes via `BEFORE` / `REPLACE` / `AFTER` hooks and 8 pack-overridable `custom_colortex0..7` targets.
- **Public Slang Shader Pack SDK**: Canonical `api/voxelc_api.slang` bindings backed by `g_VisBuffer`, G-Buffer targets, bindless `set=2` textures (with Set 1 push descriptors), and `Sync2BarrierEmitter` automatic barrier planning.
- **Atomic Async Hot-Reload (`F9`)**: Background Slang compilation and RenderGraph validation with instant fallback to Path A on compile errors so the live frame never breaks.

### 4. Decoupled 6-Module Architecture & Controls
- **`voxelc-api`**: Public SPI contracts, internal 4-Port interfaces, immutable value contracts, and zero-allocation no-op defaults (telemetry, profiling hooks, F3 snapshots, runtime control bridge, shader pack hook descriptors).
- **`voxelc-texture`**: Stateless offline KTX2 + Basis Universal (`lwjgl-ktx`) texture encoding pipeline, coverage-preserving mipmap/macro-block baking, and persistent pack-scoped disk cache.
- **`voxelc-shader-compiler`**: Pure Vulkan-free Slang compilation (`io.github.refux:slang-java`), virtual overlay sources, persistent SPIR-V disk cache, and offline SPIR-V inspection.
- **`voxelc-core`**: Pure Vulkan + Slang compute rendering engine with zero `net.minecraft.*` or `com.mojang.*` dependencies.
- **`voxelc-adapter`**: Fabric entrypoints, Mixins consolidated behind `ClientFrameLifecycleBridge` and the 4-Port boundary (`HostWorldPort`, `HostModelPort`, `HostGraphicsPort` / `VulkanHostGraphicsPort`, `HostClientPort`), world/sprite extraction, default `SHADED` pipeline with title-screen async Slang shader pre-warm, F7–F10 keybinds (including real-time Vanilla Diff View), compact F3 HUD, and graceful vanilla fallback.
- **`voxelc-agent`**: Optional standalone `-javaagent` JAR providing Java 25 Class-File API bytecode probes, `ScopedValue` sampling context, FFM native GPU diagnostic readers, detailed F7 HUD (`QuadSetup`/`QsGen`/`QsDyn` pass breakdown), `VK_KHR_pipeline_executable_properties` shader ISA capture (`/api/shader-isa`), and an embedded HTTP Web Inspector (`127.0.0.1:26300`) featuring live 90-frame charts, per-pass GPU breakdown, schema-driven runtime config controls, crosshair render inspector, and JSON snapshot export with zero overhead when detached.

## Target Users & Platforms
- Minecraft 26.3 Fabric players and technical users on Vulkan 1.2+ GPUs (desktop IMR and mobile TBDR) via Renderpearl.
- Shader pack authors targeting VoxelC's Slang RenderGraph SDK.
- Graphics developers profiling and tuning Vulkan compute rasterization workloads.
