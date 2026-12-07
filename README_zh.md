# VoxelC

[English](README.md) | [中文](README_zh.md)

**VoxelC** 是一个面向 **Minecraft 26.3**（Java 25 + Fabric + Renderpearl）的 Vulkan 1.2+ 计算体素渲染引擎，采用 **Hybrid Nanite + Larrabee** 混合软件光栅化架构，并提供面向光影包开发者的可扩展 Slang **RenderGraph**。

## 核心特性

- **Hybrid Nanite + Larrabee 混合软件光栅化 `[Live]`**：统一 64-bit `VisBufferSsbo`、带 Read-Before-Atomic Early-Z 的微图元直接散射、支持重型 Tile 自动拆分（**Split Heavy Tiles**）的 32×32 计算光栅化器、零纹理采样的 16×16 **`CutoutAlphaMask`** 透贴测试、结合当帧精确 Hi-Z 剔除的**延迟着色 4 层 K-Buffer** 半透明管线，以及基于纯 Vulkan `pNext` 探测的五级 `default -> tier -> vendor -> arch -> chip` 硬件特化路由。
- **光影包扩展能力 `[Live / Planned]`**：声明式 **RenderGraph**（`RenderGraphExecutor` + `VulkanSync2`）`[Live]`、一次冻结的公开 SDK `api/voxelc_api.slang`（不透明 `VisPayload`、零 Set-1 全局冲突）`[Live]`、Vulkan 1.2 Bindless 纹理（`set=2`，配合 Set 1 Push Descriptors）`[Live]` 与异步原子热重载（`F9`）`[Live]`，以及 `custom_colortex0..7` 与统一 `CanvasSurface` 图层栈 `[Planned — Stage 2/3]`。
- **8 模块解耦架构**：
  - `voxelc-api` `[Live]` — 公共 SPI 契约、在线宿主接口（`HostGraphicsPort`、`HostClientPort`）、不可变值契约与零分配空实现（仅依赖 JDK 25）。
  - `voxelc-texture` `[Planned — P4]` — 无状态离线 KTX2 + Basis Universal（`lwjgl-ktx`）纹理编码管线、保覆盖率 Mipmap / 宏块烘焙与资源包级磁盘缓存。
  - `voxelc-shader-compiler` `[Live]` — 纯无 Vulkan 依赖的 Slang 编译器模块（`io.github.refux:slang-java`）、虚拟源码覆写、磁盘缓存与离线 SPIR-V 检查。
  - `voxelc-core` `[Live]` — 纯 Vulkan + Slang 计算渲染引擎，零 Minecraft 与零 OpenCL 依赖。
  - `voxelc-adapter` `[Live]` — Fabric 客户端入口、收拢于 `ClientFrameLifecycleBridge` 与 `HostGraphicsPort` / `VulkanHostGraphicsPort` 边界后的 Mixin 适配层、F7–F10 快捷键、精简 F3 HUD 与原版回退。
  - `voxelc-agent` `[Live]` — 可选的独立 `-javaagent` 调试代理（基于 Java 25 Class-File API、`ScopedValue`、FFM 原生 GPU 诊断与 `127.0.0.1:26300` 内嵌 Web 检查器），未挂载时零开销。
  - `voxelc-debug-core` & `voxelc-debug-fabric` `[Live, 仅开发期]` — 仅开发期（发布包 `0 B`）闭环 Vulkan 渲染调试套件（`tools/VoxelCDebugCli.java`、N+3 冷抓帧、任意像素 X-Ray 与无头 `.voxelc-repro` 回放）。

## 环境要求

- **Java 25**（若本机未安装，Gradle Toolchain 会自动配置）
- **Minecraft 26.3** + **Fabric Loader 0.20.1+** + **Renderpearl**
- 支持 `shaderInt64` 与 `shaderBufferInt64Atomics` 的 **Vulkan 1.2+** GPU

## 构建与测试

```bash
# 构建全部模块并运行无 GPU 单元测试与契约测试
./gradlew build

# 启动本地 Minecraft 26.3 Vulkan 客户端
./gradlew :voxelc-adapter:runClient
```

## 开源协议

本项目基于 **MIT License** 开源，署名 `nocato`，详见 [LICENSE](LICENSE)。
