# VoxelC

[English](README.md) | [中文](README_zh.md)

**VoxelC** 是一个构建在 **Minecraft 26.3** 原生 **Renderpearl** Vulkan 后端（Java 25 + Fabric）之上的 Vulkan 1.2+ 计算体素渲染引擎模组，采用 **Dual-Path Compute Software Rasterizer (VisBuffer64 Micro-Quad + 32x32 Tile Binning)** 双路径计算软件光栅化架构，结合多级 `.vclod5` 远景金字塔与面向光影包开发者的可扩展 Slang **RenderGraph**。

## 核心特性

- **Dual-Path Compute Software Rasterizer (VisBuffer64 Micro-Quad + 32x32 Tile Binning) 与远景 LOD `[Live]`**：立足 Minecraft 26.3 原生 Renderpearl Vulkan 生态，提供统一 64-bit `VisBufferSsbo`、带 Read-Before-Atomic Early-Z 的微图元直接散射、支持重型 Tile 自动拆分（**Split Heavy Tiles**）的 32×32 计算瓦片分箱光栅化器、零纹理采样的 16×16 **`CutoutAlphaMask`** 透贴测试、结合当帧精确 Hi-Z 剔除的**延迟着色 4 层 K-Buffer** 半透明管线、多级 `.vclod5` 远景金字塔与离线 `.mca` 预烘焙，以及基于纯 Vulkan `pNext` 探测的五级 `default -> tier -> vendor -> arch -> chip` 硬件特化路由。
- **光影包扩展能力 `[Live / Planned]`**：声明式 **RenderGraph**（`RenderGraphExecutor` + `VulkanSync2`）`[Live]`、一次冻结的公开 SDK `api/voxelc_api.slang`（不透明 `VisPayload`、零 Set-1 全局冲突）`[Live]`、Vulkan 1.2 Tier-A KTX2 Bindless 纹理数组（`set=2`，配合 Set 1 Push Descriptors）`[Live]` 与异步原子热重载（`F9`）`[Live]`，以及 `custom_colortex0..7` 与统一 `CanvasSurface` 图层栈 `[Planned — Stage 2/3]`。
- **10 模块解耦架构**：
  - `voxelc-api` `[Live]` — 公共 SPI 契约、在线宿主接口（`HostGraphicsPort`、`HostClientPort`）、不可变值契约与零分配空实现（仅依赖 JDK 25）。
  - `voxelc-schema` `[Live]` — 零依赖纯 JDK 共享二进制布局、世界标志位、网格与区块可见性原语。
  - `voxelc-lod` `[Live]` — 纯 JDK 多级 LOD 降采样、`.vclod5` 金字塔编解码/存储与独立子 JVM `.mca` 预烘焙器。
  - `voxelc-texture` `[Live]` — 无状态离线 KTX2 + Basis Universal（`lwjgl-ktx`）Tier-A 纹理编码管线、保覆盖率 Mipmap / 宏块烘焙与资源包级磁盘缓存。
  - `voxelc-shader-compiler` `[Live]` — 纯无 Vulkan 依赖的 Slang 编译器模块（`io.github.refux:slang-java`）、虚拟源码覆写、磁盘缓存与离线 SPIR-V 检查。
  - `voxelc-core` `[Live]` — 纯 Vulkan + Slang 计算渲染引擎，零 Minecraft 与零 OpenCL 依赖。
  - `voxelc-adapter` `[Live]` — Fabric 客户端入口、收拢于 `ClientFrameLifecycleBridge` 与 `HostGraphicsPort` / `VulkanHostGraphicsPort` 边界后的 Mixin 适配层、F7–F10 快捷键、精简 F3 HUD 与原版回退。
  - `voxelc-agent` `[Live]` — 可选的独立 `-javaagent` 调试代理（基于 Java 25 Class-File API、`ScopedValue`、FFM 原生 GPU 诊断与 `127.0.0.1:26300` 内嵌 Web 检查器），未挂载时零开销。
  - `voxelc-debug-core` & `voxelc-debug-fabric` `[Live, 仅开发期]` — 仅开发期（发布包 `0 B`）闭环 Vulkan 渲染调试套件（`tools/VoxelCDebugCli.java`、N+3 冷抓帧、任意像素 X-Ray 与无头 `.voxelc-repro` 回放）。

## 环境要求

- **Java 25**（开发构建时若本机未安装，Gradle Toolchain 会自动配置）
- **Minecraft 26.3** + **Fabric Loader 0.20.1+** + **Fabric API** + **Renderpearl**
- 支持 `shaderInt64` 与 `shaderBufferInt64Atomics` 的 **Vulkan 1.2+** GPU

## 试飞与非开发环境注意事项

- **务必将图形后端切换为 Vulkan**：Minecraft 26.3 默认使用 **OpenGL**。请在游戏「视频设置」中将图形后端切换为 **Vulkan** 并重启后才会启用 VoxelC；若在 OpenGL 下启动，VoxelC 仅会输出 1 行提示并自动静默透传原版渲染，不会崩溃。
- **无需额外 JVM 启动参数**：将构建产物 `voxelc-adapter/build/libs/voxelc-<version>.jar` 与 **Fabric API** 直接放入常见启动器（PCL2 / HMCL / Prism 等）即可运行。无需挂载 `-javaagent`；`--add-modules=jdk.incubator.vector` 也为可选项（有则自动启用 SIMD 加速，无则静默降级为标量路径）。
- **构建产物分平台打包**：发布 JAR 默认内置 `lz4-java` 与**当前构建机操作系统**对应的 `lwjgl-ktx`、`slang-java` 原生库（`windows` x64 / `linux` x64 / `macos` arm64；不支持 Intel `macos-x86_64`）。如需为其他平台交叉打包，构建时显式传入 `-Pvoxelc.targetOs=windows|linux|macos`。
- **关闭冲突的渲染模组**：试飞时请禁用 **Sodium（钠）** 等其他地形渲染器模组。

## 构建与测试

```bash
# 构建全部模块、运行无 GPU 单测与契约测试，并按当前系统打包发布 JAR
./gradlew build

# 为指定目标平台交叉打包发布 JAR（windows | linux | macos）
./gradlew :voxelc-adapter:jar -Pvoxelc.targetOs=windows

# 启动本地 Minecraft 26.3 Vulkan 开发客户端
./gradlew :voxelc-adapter:runClient
```

## 开源协议

本项目基于 **MIT License** 开源，署名 `nocato`，详见 [LICENSE](LICENSE)。
