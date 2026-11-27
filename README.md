# VoxelC

[English](README.md) | [中文](README_zh.md)

**VoxelC** is a Vulkan 1.2+ compute voxel rendering engine for **Minecraft 26.3** (Java 25 + Fabric + Renderpearl), built around a **Hybrid Nanite + Larrabee** software rasterizer and an extensible Slang **RenderGraph** for shader packs.

## Highlights

- **Hybrid Nanite + Larrabee Software Rasterizer**: Unified 64-bit `visBuffer`, in-place micro-quad direct scatter with Read-Before-Atomic Early-Z, 32×32 compute tile rasterization with automatic **Split Heavy Tiles**, 16×16 **`CutoutAlphaMask`** zero-texture-fetch cutout testing, and **Deferred-Shading 4-Layer K-Buffer** translucency with current-frame exact Hi-Z culling.
- **Shader Pack Extensibility**: Programmable 9-stage **RenderGraph** supporting Path A (V-Buffer Direct), Path B (on-demand G-Buffer Deferred), Path C (Tiled Forward+), custom pass hooks, `custom_colortex0..7`, Vulkan 1.2 bindless textures, and atomic hot-reload (`F9`).
- **Modular 4-Module Architecture**:
  - `voxelc-api` — Public SPI contracts and zero-allocation no-op defaults (JDK 25 only).
  - `voxelc-core` — Pure Vulkan + Slang compute rendering engine with zero Minecraft imports.
  - `voxelc-adapter` — Fabric mod entrypoint, consolidated Mixin adapter ports, F7–F10 controls, compact F3 HUD, and vanilla fallback.
  - `voxelc-agent` — Optional standalone `-javaagent` JAR providing Java 25 Class-File API probes, `ScopedValue` sampling, FFM GPU diagnostics, and an embedded Web Inspector (`127.0.0.1:26300`) with zero overhead when detached.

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
