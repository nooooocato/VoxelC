# VoxelC

[English](README.md) | [中文](README_zh.md)

**VoxelC** is a Vulkan 1.2+ compute voxel rendering engine mod built on **Minecraft 26.3**'s native **Renderpearl** Vulkan backend (Java 25 + Fabric), powered by a **Dual-Path Compute Software Rasterizer (VisBuffer64 Micro-Quad + 32x32 Tile Binning)**, a multi-level `.vclod5` horizon pyramid, and an extensible Slang **RenderGraph** for shader packs.

## Highlights

- **Dual-Path Compute Software Rasterizer (VisBuffer64 Micro-Quad + 32x32 Tile Binning) & Horizon LOD `[Live]`**: Built directly on Minecraft 26.3's native Renderpearl Vulkan ecosystem with a unified 64-bit `VisBufferSsbo`, in-place micro-quad direct scatter with Read-Before-Atomic Early-Z, 32×32 compute tile binning with automatic **Split Heavy Tiles**, 16×16 **`CutoutAlphaMask`** zero-texture-fetch cutout testing, **Deferred-Shading 4-Layer K-Buffer** translucency with current-frame exact Hi-Z culling, multi-level `.vclod5` horizon LOD pyramid with offline `.mca` pre-baking, and 5-level `default -> tier -> vendor -> arch -> chip` hardware routing via pure-Vulkan `pNext` probing.
- **Shader Pack Extensibility `[Live / Planned]`**: Declarative **RenderGraph** (`RenderGraphExecutor` + `VulkanSync2`) `[Live]` supporting custom pass hooks (`BEFORE` / `REPLACE` / `AFTER`), frozen `api/voxelc_api.slang` (opaque `VisPayload`, zero Set-1 globals) `[Live]`, Vulkan 1.2 Tier-A KTX2 bindless texture arrays (`set=2`, paired with Set 1 push descriptors) `[Live]`, atomic async hot-reload (`F9`) `[Live]`, plus `custom_colortex0..7` & unified `CanvasSurface` LayerStack `[Planned — Stage 2/3]`.
- **Modular 10-Module Architecture**:
  - `voxelc-api` `[Live]` — Public SPI contracts, live host interfaces (`HostGraphicsPort`, `HostClientPort`), immutable value contracts, and zero-allocation no-op defaults (JDK 25 only).
  - `voxelc-schema` `[Live]` — Zero-dependency pure-JDK shared binary layouts, world flags, meshing, section-view, and visibility primitives.
  - `voxelc-lod` `[Live]` — Pure-JDK LOD downsampling, `.vclod5` pyramid codecs/storage, and isolated child-JVM `.mca` pre-baker.
  - `voxelc-texture` `[Live]` — Stateless offline KTX2 + Basis Universal (`lwjgl-ktx`) Tier-A texture encoding, coverage-preserving mipmap/macro-block baking, and persistent pack-scoped disk cache.
  - `voxelc-shader-compiler` `[Live]` — Pure Vulkan-free Slang compilation (`io.github.refux:slang-java`), virtual overlays, disk cache, and offline SPIR-V inspection.
  - `voxelc-core` `[Live]` — Pure Vulkan + Slang compute rendering engine with zero Minecraft or OpenCL dependencies.
  - `voxelc-adapter` `[Live]` — Fabric mod entrypoint, consolidated Mixin adapter behind `ClientFrameLifecycleBridge` and `HostGraphicsPort` / `VulkanHostGraphicsPort`, F7–F10 controls, compact F3 HUD, and vanilla fallback.
  - `voxelc-agent` `[Live]` — Optional standalone `-javaagent` JAR providing Java 25 Class-File API probes, `ScopedValue` sampling, FFM GPU diagnostics, and an embedded Web Inspector (`127.0.0.1:26300`) with zero overhead when detached.
  - `voxelc-debug-core` & `voxelc-debug-fabric` `[Live, Dev-Only]` — Isolated development-only (`0 B` in release JAR) closed-loop Vulkan rendering debug harness (`tools/VoxelCDebugCli.java`, N+3 cold pass capture, arbitrary-pixel X-ray, and headless `.voxelc-repro` replay).

## Requirements

- **Java 25** (automatically provisioned via Gradle toolchain during development builds)
- **Minecraft 26.3** with **Fabric Loader 0.20.1+**, **Fabric API**, and **Renderpearl**
- **Vulkan 1.2+** GPU with `shaderInt64` and `shaderBufferInt64Atomics`

## Running & Non-Dev Launcher Notes

- **Enable Vulkan in Video Settings**: Minecraft 26.3 defaults to **OpenGL**. Switch **Graphics Backend** to **Vulkan** and restart to enable VoxelC. When launched on OpenGL, VoxelC logs a single notice and stays cleanly bypassed (vanilla passthrough).
- **No Extra JVM Flags Needed**: Drop `voxelc-adapter/build/libs/voxelc-<version>.jar` + **Fabric API** into any standard launcher (Prism, PCL2, HMCL, etc.). No `-javaagent` is required, and `--add-modules=jdk.incubator.vector` is optional (Java Vector API SIMD auto-enables if present and silently falls back to scalar otherwise).
- **Platform-Specific Release JAR**: Release builds bundle `lz4-java`, `lwjgl-ktx`, and `slang-java` native libraries for the **build host OS** by default (`windows` x64, `linux` x64, or `macos` arm64; Intel `macos-x86_64` is unsupported). If you build on one OS and share the JAR with another platform, pass `-Pvoxelc.targetOs=windows|linux|macos`.
- **Disable Conflicting Terrain Renderers**: Disable OpenGL/alternative terrain renderers such as **Sodium** while testing VoxelC.

## Building & Testing

```bash
# Build all modules, run GPU-free unit/contract tests, and package the release JAR for the host OS
./gradlew build

# Cross-package a release JAR for a specific target OS (windows | linux | macos)
./gradlew :voxelc-adapter:jar -Pvoxelc.targetOs=windows

# Launch local Minecraft 26.3 Vulkan dev client
./gradlew :voxelc-adapter:runClient
```

## License

MIT License — Copyright (c) 2026 nocato. See [LICENSE](LICENSE).
