# Product Definition — VoxelC

## Vision

**VoxelC** (`github.com/nooooocato/VoxelC`, MIT License, mod id `voxelc`, package `dev.voxelc`) is a high-throughput Vulkan 1.2+ pure-compute voxel rendering engine for Minecraft 26.3 (Java 25 + Fabric + Renderpearl), engineered across desktop IMR, mobile TBDR, and compute-centric GPUs with strong worst-case 1% low frame-time stability, hardware silicon specialization, and a unified single-system Slang Shader Pack architecture (`[DEC-20261207-01..06]`).

## Core Capabilities (`[Live]` vs `[Planned]`)

### 1. Unified `VisBuffer64` Hybrid Nanite + Larrabee Compute Software Rasterizer `[Live]`
- **Unified 64-bit Visibility Buffer (`VisBufferSsbo`)** `[Live]`: Coalesced `8×4`-swizzled `uint64_t` SSBO (`256B` warp transactions, zero contention with `24 KB` TEX L1), requiring Vulkan 1.2+ `shaderInt64` and `shaderBufferInt64Atomics` (currently `revZ32 + PrimId32`; `[Planned — Stage 1]` upgrade to `revZ24 + 40-bit VisPayload [22b ownerSlot | 16b localIndex]` with `0ULL` sky sentinel).
- **Nanite Micro-Quad Fast Path** `[Live]`: Sub-threshold opaque and cutout micro-quads rasterize in-place during split setup PSOs (`quad_setup` for Stream 0 voxels, `quad_setup_general` for Stream 1 general/cutout quads, and `quad_setup_dynamic` for dynamic geometry) via Read-Before-Atomic Early-Z + 64-bit `InterlockedMax`, bypassing `RasterQuad` emission and tile binning.
- **Larrabee 32×32 Tile Rasterizer + Split Heavy Tiles** `[Live]`: Medium and large quads use dual-bin tile binning and 128-thread (4×Wave32) on-chip 8 KiB 0-atomic 32-bit SoA shared-memory rasterization. Hotspot tiles exceeding the pre-render dynamically solved `heavyTileChunkQuads` threshold (`64..512`, solved deterministically from viewport resolution, aspect ratio, and native Vulkan CU/SM count) automatically split into parallel `TileWorkItem` chunks across SMs and merge via Read-Before-Atomic 64-bit `InterlockedMax`.
- **Zero-Fetch Cutout & Macro-Mask Acceleration** `[Live / P4 Planned]`: Precomputed 64B `CutoutAlphaMask` dual-bitmasks (`opaqueBits` + `emptyBits` `[Live]`, upgrading in `[Planned — P4 Phase 4]` to 2-bit `MacroBlockMask` + hardware TMU `BC7/BC4` KTX2 textures) resolve vanilla 16×16 cutout alpha tests with zero texture fetches on clear/opaque regions, falling back conservatively to analytic-derivative `SampleGrad` only on partial-alpha HD texels.
- **Deferred-Shading 4-Layer K-Buffer Translucency** `[Live]`: `raster_translucent` stores `(depth, payload)` in on-chip shared memory with zero texture or `LightGrid` fetches during rasterization, shading at most the 4 surviving layers back-to-front at flush time ($O(4)$ cap) with exact current-frame Hi-Z culling and `TLD.LZ` (`Sampler2D.Load`) cloud-layer blending (`[Planned — Stage 1]` unified `HandTileRoi` first-person integration).

### 2. Three-Stream Geometry Pipeline & Multi-Scale Canvas Roadmap
- **Stream 0 (`QuadData`, 8B)** `[Live]`: 2D greedy-meshed full solid opaque terrain quads with 4-corner smooth AO, zero-leak `uLightGridWords` smooth lighting, and `BiomePalette` tinting (`[Planned — P5]` scaling across `Clipmap Voxel LOD 0..5` up to 128–256 chunks + `24 MiB` toroidal `ClipmapVolume3D` + async DMA streaming).
- **Stream 1 (`GeneralQuad`, 80B)** `[Live]`: Static non-full block models, cutouts, and fluids (including 2D greedy-merged flat fluid surfaces + heightfield/triangle slopes) with vanilla-matched `BlockModelLighter` baking and a data-driven **Micro-LOD V3** pipeline (Adapter Gson + vanilla `parent` model scanner → Core rule compiler, `QuadLodBaker`, and `LodSlangTableGenerator` compile-time Slang overlay → zero-block-semantic GPU kernels).
- **Stream 2 (`GeneralQuad`, 80B)** `[Live]`: Triple-buffered dynamic entities, block entities, first-person hand, and particles with Vulkan 1.2 bindless textures (`set=2`, paired with Set 1 push descriptors).

### 3. Single-System Composable Slang Shader Pack Extensibility
- **Declarative RenderGraph & Composable LayerStack** `[Live / Stage 3 Planned]`: Unified `RenderGraph` + `RenderGraphExecutor` + `Sync2BarrierEmitter` infrastructure (`[Live]`) with custom shader pack pass hooks (`BEFORE` / `REPLACE` / `AFTER`) and reserved `custom_colortex0..7` registry, converging in `[Planned — Stage 3]` onto a single canonical `CanvasSurface` + `ITranslucentOperator` narrow waist (`DIRECT_FUSED` vs `SPLIT_GBUFFER` bounded $O(N)$ topologies — Shader Pack authors write strictly one shading system covering 100% of terrain, entities, hand, and fluids).
- **Public Slang Shader Pack SDK** `[Live]`: Frozen `api/voxelc_api.slang` importing canonical Set 0 / Set 2 directly (`0` Set-1 globals) with opaque `struct VisPayload { uint lo32; uint hi8; }` and `voxelcGetFrame()` / `voxelcSampleSmoothLight()` accessors (`[Planned — Stage 2]` `prev_` temporal reprojection SDK; `[Planned — Stage 3]` non-DDA hardware 3D TMU `voxelcConeTrace` SDK).
- **Atomic Async Hot-Reload (`F9`)** `[Live]`: Background Slang compilation and RenderGraph validation with instant fallback to the default shaded pipeline on compile errors so the live frame never breaks.

### 4. Decoupled 8-Module Architecture & Controls
- **`voxelc-api`** `[Live]`: Pure JDK 25 SPI contracts, live host interfaces (`HostGraphicsPort`, `HostClientPort`), immutable value contracts (`PackedTextureHandle`), and zero-allocation no-op defaults.
- **`voxelc-texture`** `[Planned — P4 Staging]`: Stateless offline KTX2 + Basis Universal (`lwjgl-ktx`) texture encoding pipeline, coverage-preserving mipmap/macro-block baking, and persistent pack-scoped disk cache.
- **`voxelc-shader-compiler`** `[Live]`: Pure Vulkan-free Slang compilation (`io.github.refux:slang-java`), virtual overlay sources, persistent SPIR-V disk cache, and offline SPIR-V inspection (including `OpFDiv` / `GLSL Length/Distance/Normalize/Pow` SFU analysis).
- **`voxelc-core`** `[Live]`: Pure Vulkan + Slang compute rendering engine with zero `net.minecraft.*`, `com.mojang.*`, or `org.lwjgl.opencl.*` dependencies, pure-Vulkan `pNext` hardware probing, and 5-level `default -> tier -> vendor -> arch -> chip` specialization routing.
- **`voxelc-adapter`** `[Live]`: Fabric entrypoints, Mixins consolidated behind `ClientFrameLifecycleBridge` (including `renderGroup` + `renderOit` vanilla terrain suppression), `HostGraphicsPort` / `VulkanHostGraphicsPort` & `HostClientPort`, push-DTO world/sprite extraction, title-screen async Slang pre-warm, F7–F10 keybinds (including real-time Vanilla Diff View), compact F3 HUD, and graceful vanilla fallback.
- **`voxelc-agent`** `[Live]`: Optional standalone `-javaagent` JAR providing Java 25 Class-File API probes, `ScopedValue` sampling context, FFM native GPU diagnostic readers, detailed F7 HUD, `VK_KHR_pipeline_executable_properties` shader ISA capture (`/api/shader-isa`), and an embedded HTTP Web Inspector (`127.0.0.1:26300`) with zero overhead when detached.
- **`voxelc-debug-core` & `voxelc-debug-fabric`** `[Live, Dev-Only]`: Isolated development-only (`0 B` in release JAR) closed-loop Vulkan rendering debug harness (`tools/VoxelCDebugCli.java`, 5-station render testbench, N+3 cold pass capture, arbitrary-pixel X-ray, and headless `.voxelc-repro` replay).

## Target Users & Platforms
- Minecraft 26.3 Fabric players and technical users on Vulkan 1.2+ GPUs (desktop IMR, mobile TBDR, and compute GPUs) via Renderpearl.
- Shader pack authors targeting VoxelC's unified Slang `CanvasSurface` & `RenderGraph` SDK.
- Graphics developers profiling and tuning hardware-specialized Vulkan compute rasterization workloads.
