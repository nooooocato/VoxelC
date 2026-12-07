# VoxelC

[English](README.md) | [中文](README_zh.md)

**VoxelC** is a Vulkan 1.2+ compute voxel rendering engine for **Minecraft 26.3** (Java 25 + Fabric + Renderpearl), built around a **Hybrid Nanite + Larrabee** software rasterizer and an extensible Slang **RenderGraph** for shader packs.

## Highlights

- **Hybrid Nanite + Larrabee Software Rasterizer**: Unified 64-bit `visBuffer`, in-place micro-quad direct scatter with Read-Before-Atomic Early-Z, 32×32 compute tile rasterization with automatic **Split Heavy Tiles**, 16×16 **`CutoutAlphaMask`** zero-texture-fetch cutout testing, and **Deferred-Shading 4-Layer K-Buffer** translucency with current-frame exact Hi-Z culling.
- **Shader Pack Extensibility**: Declarative **RenderGraph** (`RenderGraphExecutor` + `VulkanSync2`) supporting custom pass hooks (`BEFORE` / `REPLACE` / `AFTER`), `custom_colortex0..7`, `api/voxelc_api.slang`, Vulkan 1.2 bindless textures (`set=2`, paired with Set 1 push descriptors), and atomic async hot-reload (`F9`).
- **Modular 8-Module Architecture**:
  - `voxelc-api` — Public SPI contracts, host interfaces (`HostGraphicsPort`, `HostClientPort`), immutable value contracts, and zero-allocation no-op defaults (JDK 25 only).
  - `voxelc-texture` — Stateless offline KTX2 + Basis Universal (`lwjgl-ktx`) texture encoding, coverage-preserving mipmap/macro-block baking, and persistent pack-scoped disk cache.
  - `voxelc-shader-compiler` — Pure Vulkan-free Slang compilation (`io.github.refux:slang-java`), virtual overlays, disk cache, and offline SPIR-V inspection.
  - `voxelc-core` — Pure Vulkan + Slang compute rendering engine with zero Minecraft imports.
  - `voxelc-adapter` — Fabric mod entrypoint, consolidated Mixin adapter behind `ClientFrameLifecycleBridge` and `HostGraphicsPort` / `VulkanHostGraphicsPort`, F7–F10 controls, compact F3 HUD, and vanilla fallback.
  - `voxelc-agent` — Optional standalone `-javaagent` JAR providing Java 25 Class-File API probes, `ScopedValue` sampling, FFM GPU diagnostics, and an embedded Web Inspector (`127.0.0.1:26300`) with zero overhead when detached.
  - `voxelc-debug-core` & `voxelc-debug-fabric` — Dev-only (`0 B` in release JAR) closed-loop Vulkan rendering debug harness (`tools/VoxelCDebugCli.java`, N+3 cold pass capture, arbitrary-pixel X-ray, and headless `.voxelc-repro` replay).

## Requirements

- **Java 25** (automatically provisioned via Gradle toolchain if not installed)
- **Minecraft 26.3** with **Fabric Loader 0.20.1+** and **Renderpearl**
- **Vulkan 1.2+** GPU with `shaderInt64` and `shaderBufferInt64Atomics`

## Building & Testing

```bash
# Build all modules and run GPU-free unit & contract tests
./gradlew build

# Launch local Minecraft 26.3 Vulkan client
./gradlew :voxelc-adapter:runClient
```

## License

MIT License — Copyright (c) 2026 nocato. See [LICENSE](LICENSE).
