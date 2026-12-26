# VoxelC Tech Stack & Architecture Boundaries

## 1. 工具链与核心依赖
- **语言与构建**：Java `25`（`--release 25`，`foojay 1.0.0`，`--enable-native-access=ALL-UNNAMED`，兼容 JBR 25 + DCEVM 热重载）+ Gradle `9.8.2` Wrapper（统一经 `node ./scripts/run-gradle.mjs` 跨工作树串行调度）+ Version Catalog（`gradle/libs.versions.toml`）+ Node.js 轻量治理层（`oxlint` / `jscpd` / `check-ledger`）。
- **核心运行库**：
  - 宿主与模组层（仅 `voxelc-adapter`）：Minecraft `26.3`、Fabric Loader `0.20.1`、Fabric Loom `1.19-SNAPSHOT`（`splitEnvironmentSourceSets()`）、Fabric API `0.166.2+26.3`、Renderpearl Vulkan 后端、JiJ `at.yawk.lz4:lz4-java`（注入 `voxelc-lod`）。
  - 图形与计算（仅 `voxelc-core`）：Vulkan `1.2+`（强制 `shaderInt64` + `shaderBufferInt64Atomics`；可选探测 `VK_EXT_descriptor_indexing` / `synchronization2` / `memory_budget` / `DP4A` / `float16_int8` / 厂商 SM 内建 / `minmax`）、LWJGL `3.4.3`（Vulkan/VMA，严禁 OpenCL）、JOML。
  - 离线纹理与着色器编译：`voxelc-texture` 用 `org.lwjgl:lwjgl-ktx:3.4.3`（Basis Universal `UASTC`/`ETC1S`）+ `Gson`；`voxelc-shader-compiler` 用 `io.github.refux:slang-java:0.0.12`（严锁 `dev.voxelc.compiler.backend.refux`，编译至 SPIR-V `1.5` 与 GLSL `460`）。
  - 诊断代理（仅 `voxelc-agent`）：纯 JDK 25 `java.instrument`、`java.lang.classfile`、`ScopedValue`、`java.lang.foreign`（FFM）、`jdk.httpserver`（`127.0.0.1:26300`），零 JFR/SLF4J/LWJGL。
- **非门禁诊断与驱动**：`tools/VoxelCDebugCli.java`（JDK 25 JEP 458 单入口 CLI，经 `node ./scripts/run-java.mjs` 调用）、`tools/scenarios/*.json`、`research/scratch/`（可选 `.venv` 数学演算草稿，与 Gradle/CI 零耦合）；外部裁判门禁命令见 [PROTOCOL.md §5](PROTOCOL.md)。

## 2. 10 模块拓扑与硬边界（Tier-1 宪法）
| 模块 / 层 | 职责 | 允许依赖 | 反模式 |
| :--- | :--- | :--- | :--- |
| `voxelc-api` | 公开 SPI、宿主端口（`HostGraphicsPort`/`HostClientPort`）、不可变值契约（`PackedTextureHandle`）与零分配 `NO_OP` 默认实现；**唯一进 `-Xbootclasspath/a` 模块** | 仅 JDK 25 stdlib | 任何三方库/MC/Fabric/LWJGL/SLF4J/LZ4 或内部模块依赖；裸 `int` 位打包公开构造；0-caller 假端口 |
| `voxelc-schema` | 共享二进制布局、世界标志、网格化、区段视图与可见性原语（`QuadData`/`SectionMetaLayout`/`PackedNodeKey`/`BlockStateDescriptorTable`/`GreedyMesher`） | **零外部及内部模块依赖**（连 `voxelc-api`/SLF4J 都禁） | 放进 `-Xbootclasspath/a`；反向依赖任何外部或内部模块 |
| `voxelc-lod` | 纯 JDK 25 LOD 下采样、1-Slice 嵌套单调驻留控制、`.vclod5` 编解码与磁盘库（2 方法 `BlockCompressor` SPI）、子 JVM 离线 `.mca` 预烘（`HeadlessMcaBakerMain`） | `voxelc-api`, `voxelc-schema`, `slf4j-api` | 依赖 Vulkan/LWJGL/JOML/MC/Fabric/`lz4-java`/`voxelc-core`/`voxelc-adapter`；把 `voxelc-core.jar` 拉进烘焙子进程 `-cp` |
| `voxelc-texture` | 无状态离线 KTX2 + Basis Universal 纹理编码、保覆盖率 Mipmap / `MacroBlockMask` 烘焙与按资源包隔离磁盘缓存 | `voxelc-api`, `lwjgl-ktx`/`lwjgl`, `gson`, `slf4j-api` | 依赖 Vulkan/VMA/JOML/MC/Fabric/`voxelc-core` 或耦合活体 GPU 状态 |
| `voxelc-shader-compiler` | 无 Vulkan Slang 编译适配器、`VirtualShaderOverlay`、SPIR-V 磁盘缓存与离线 SPIR-V 指令/SFU 审查 | 独立模块（`io.github.refux.slang` 严锁 `backend.refux`） | 依赖 Vulkan/LWJGL/JOML/MC/Fabric 或任何其他 VoxelC 模块 |
| `voxelc-core` | 纯 Vulkan + Slang 计算渲染引擎：声明式 `RenderGraph`/`RenderGraphExecutor`/`VulkanSync2`、DOD Arena V3、5 级硅片路由、`shaders/common/*` + `api/voxelc_api.slang`（含 `java-test-fixtures`） | `voxelc-api`, `voxelc-schema`, `voxelc-shader-compiler`, LWJGL Vulkan/VMA, JOML, SLF4J | 导入 MC/Fabric/OpenCL/LZ4/`voxelc-lod`/`adapter`/`texture`/`agent`/Refux；绕过 `VulkanSync2` 调 `vkCmdPipelineBarrier*`；在热路径做 `Files` 磁盘 I/O |
| `voxelc-adapter` | Fabric 入口、单行转发 Mixin（`ClientFrameLifecycleBridge`）、根容器 `VoxelCClientRuntime`、Push-DTO 提取、宿主端口实现（`VulkanHostGraphicsPort`）与 JiJ 注入 `Lz4BlockCompressor` | 宿主端口与核心生产模块（`com.mojang.renderpearl.backend.vulkan.*` 严锁 `adapter.backend.vulkan` 与 `@Mixin`/`@Accessor`） | 散落可变 `static` 字段；依赖 `voxelc-agent`/OpenCL/Refux；多套不一致视口来源；帧中重置维度 |
| `voxelc-agent` | 零入侵旁路 `-javaagent`：Class-File API 探针、`ScopedValue`、FFM GPU 读回、无锁环形采样、`/api/shader-isa`、`/api/agent/hot-reload` 与 Web Inspector | `voxelc-api` + JDK 25 APIs | 依赖 JFR/LWJGL/JOML/SLF4J/`schema`/`lod`/`core`/`adapter`；未挂载时产生任何分配或线程 |
| `voxelc-debug-core` & `voxelc-debug-fabric` | Dev-only 渲染闭环测试台、N+3 冷采集、单帧像素 X 光、`.voxelc-repro` 与 `L1.5` `.vctrace` 重放；**发布 `voxelc.jar` 中 `0 B`** | `debug-core` 零 MC/Fabric；`debug-fabric` 零直接 `renderpearl.backend.vulkan.*` 导入 | 混入发布包；污染热路径生产类；跳过 `StatefulActionMutex` 并发写状态 |

## 3. 应用状态真相源
| 状态域 | 真相源（内存 / 磁盘 / GPU） | 写入口 | 同步视图 | 重启语义 |
| :--- | :--- | :--- | :--- | :--- |
| GPU 几何与视口资源（Arena V3 / `VisBuffer64` / `Set 0..2`） | `VmaRegionArena` + `ViewportResourceSet` + `RenderGraph` `RuntimeResourceStateTracker` | Render Thread Stage 1/2 `RingStagingBelt` 批提交与 `DeferredCloseQueue`（3 帧延迟释放） | `F8` DebugViews、`/api/metrics`、`frame-audit` | 世界切换/退出经 `DeferredCloseQueue` 归零释放，严守 `0` VMA 泄漏 |
| `.vclod5` 多级地形金字塔与 `fine1m` 缓存 | FFM mmap `.vclod5` 磁盘库 + `VclodSuperNodePageCache` + `NestedMonotoneResidencyController` | 后台静默回写与 `VclodFine1mDowngrader`（`LZ4` 压缩在 `voxelc-adapter` 边） | `HorizonArenaPort` / `CutSetDelta` 与 `uSectionVisibleBits` | 磁盘持久化跨重启复用；退出按硬时限丢弃可再生脏尾（`<= 100 ms`） |
| 客户端生命周期与资源包纹理缓存 | `VoxelCClientRuntime` + `ResourcePackAssetContext`（`ClientFrameLifecycleBridge` 唯一 volatile 指针）+ 磁盘 `.ktx2` 缓存 | 冷路径有序 `ClientLifecycleBus`（`onResourceReload` / `onWorldUnload` / `onChunkUnload` / `onConfigChanged`） | `DynamicFrameCaptureSession` FSM、`FrameContext`、F3 HUD | 内存态随世界重建；`.ktx2` 与 SPIR-V 磁盘缓存跨重启复用 |
| 闭域引擎配置与开域方块/纹理规则 | `ConfigTable`（`enum` 索引原语 `int[]` + `long` 掩码）与冷重载编译的扁平 `BlockStateDescriptorTable` | 配置文件 + `Gson` 冷重载边一次性编译并即刻丢弃 JSON 对象 | `FrameUniforms` / `FrameFlagBit` / `/api/config` | 重载时原子重建，热路径零 JSON/String Map 驻留 |
| Kratos 账本、品味锁与 E2A 验真裁决 | `kratos/` 纯文本 Markdown + `build/reports/e2a/*.json`（及 `.work/` 临时证物） | 主线原子提交 / `VoxelCDebugCli` 与 `E2aLiveEvaluator` 机写 | `check-ledger` / `e2a-plan` / `verify-verdict` / `repoAtlas` | 账本随 Git 持久；`.work/` 仅归档前有效 |

## 4. 机器难检的既定架构约定
- **闭域穷举 vs 开域冷编译**：`<= 64` 项编译期有限域（`EngineGraphResource`/`Set2Binding`/`ComputePassId`/`ConfigKey`/`FrameFlagBit`/`BlockStateFlagBit`）一律用 `enum` 序数原语数组 + `long` 位掩码 + 无 `default` 穷举 `switch`；无界外部规则仅在冷重载边由 `Gson` 编译为稠密原语 SoA 后即弃，严禁在热路径留 `Map<String, Object>` 或落盘代码生成（`build/generated`/APT）。
- **JDK 25 冷热路径分流（格式与脏写法交机械门禁）**：版式统一由 `Spotless`（`google-java-format` AOSP）、脏写法由 `javac -Xlint -Werror` 与 `config/pmd/ci-blocking-ruleset.xml` 拦截；冷路径/契约/`voxelc-agent`/`tools/` 优先使用 JDK 25 原生特性（`record`、`sealed` + 无 `default` 穷举 `switch`、`Class-File API`、`ScopedValue`、`FFM`），渲染/LOD 每帧热循环则以零堆分配与原语 SoA 优先，禁为“现代感”引入 `Stream`、装箱或临时对象分配。
- **语言与开源卫生**：代码注释、Javadoc、提交信息与 `README.md` 保持英文，并同步维护中文 `README_zh.md`；MIT 许可（`github.com/nooooocato/VoxelC`），严禁提交本机路径、密钥或 Minecraft 专有资产。
- **硬件与热路径细则按需读卡**：硅片 ISA / `GP104` 边界见 [vulkan-silicon-and-isa.md](knowledge/vulkan-silicon-and-isa.md)，`Set 0` ABI 与保留槽见 [set0-abi-and-rendergraph.md](knowledge/set0-abi-and-rendergraph.md)，Adapter FSM 与主线程配速见 [host-pacing-lod-and-adapter-fsm.md](knowledge/host-pacing-lod-and-adapter-fsm.md)。
