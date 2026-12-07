# Implementation Plan: Priority 0 — AI-Native Closed-Loop Rendering Debug, Cold-Path Pass Inspection & Headless Reproduction Harness

## Phase 1: 极简跨 ClassLoader 自动化 SPI、真·无感后台启动（自动靶场存档 + `instance.json`）、统一 `-Dvoxelc.shaderDir` 热重载与双管线收敛屏障 [checkpoint: c23898f]
*Goal: 建立基于 `java.base` JSON 字符串的零脱离开销 SPI，落地不抢焦点/不锁物理鼠标/内存静音/防最小化死锁的真·后台启动与 `voxelc_autotest` 自动存档、`instance.json` 端口防串台与 VVL 错误捕获、复用 `-Dvoxelc.shaderDir` 并等待真实 PSO swap + ISA 刷新的热重载，以及等待 VoxelC + 原版双区块队列的 `awaitSteadyFrame`。*

- [x] Task: 建立 `voxelc-api` 极简 JSON 过桥 `AutomationHostBridge` SPI 与 `ForeignAutomationHostBridge` 583a8d1
  - [x] 编写失败单测（`AutomationSpiBridgeTest`、`ArchitectureBoundaryGuardTest`）：校验 `voxelc-api` 纯 JDK 25 零第三方依赖、跨隔离 `URLClassLoader` 仅凭 `java.base`（JSON `String` / 基本类型）零反射 DTO 膨胀完成全部自动化调用、以及未挂载时 `AutomationHostBridge.NO_OP` 零分配兜底
  - [x] 在 `dev.voxelc.api.automation` 实现 `AutomationHostBridge` 与紧凑版 `ForeignAutomationHostBridge`（`< 100` 行），并在 `DiagnosticsSpi` 注册入口
- [x] Task: 统一 `-Dvoxelc.shaderDir` 热重载、修复重编计数语义并等到 `GpuRenderSession` PSO swap + ISA 刷新完成 ab9a62a
  - [x] 编写失败单测与契约测试（`LocalSourceOverlaySlangTest`、`ShaderHotReloadAwaitTest`）：验证复用现有 `-Dvoxelc.shaderDir` 与新增 `RefuxSlangBackend.invalidateSourceCaches()` 能即时重编磁盘 `.slang`；断言 `reloadShadersAndAwait` 仅在 `GpuRenderSession` 完成真实 PSO swap 且发布刷新后的 ISA 报告后才完成，编译失败时保持旧管线且不误增成功计数，主菜单或 `0x0` 最小化状态下立即快败返回明确诊断
  - [x] 扩展 `RefuxSlangBackend`（`invalidateSourceCaches()`）、`ShaderPipelineManager` 与 `GpuRenderSession` 轻量回调钩子（不膨胀大文件），并在 `voxelc-adapter/build.gradle` 为 `clientWithAgent` / `clientVvl` 显式注入 `-Dvoxelc.shaderDir`
- [x] Task: 实现真·无感后台客户端、内置 `voxelc_autotest` 自动存档、`instance.json` 防串台、VVL 捕获与双管线 `awaitSteadyFrame` 93db311
  - [x] 编写失败单测（`SteadyFrameBarrierTest`、`AutomationBootConfigTest`、`InstanceDiscoveryAndVvlCaptureTest`）：覆盖 VoxelC `TerrainCoordinator` 队列 + 原版区块编译队列双收敛、`minSteadyFrames` 稳定帧计数、主菜单/弹窗/最小化状态暴露（`currentScreenClass`/`worldLoaded`/`windowIconified`）、`instance.json` 读写与 PID 失效清理、以及 VVL 错误计数与 `javaBuildStamp` 脏检测
  - [x] 在 `voxelc-adapter/build.gradle` 支持 `-Pvoxelc.world=<saveName>`、`-Pvoxelc.autoWorld=true`、`-Dvoxelc.automation=true`、`-Dvoxelc.automationSize=1280x720`；在 `dev.voxelc.adapter.automation` 实现纯内存态无感覆盖（SDL3 不抢焦点但保留任务栏可见与可关闭 `[VoxelC Automation]` 窗口、OS 级 `automation.lock` 单实例独占锁、Mixin 拦截 `MouseHandler.grabMouse()` 禁锁物理鼠标、内存静音不改 `options.txt`、拦截 `pauseIfInactive()`）、`voxelc_autotest` 纯 ASCII 超平坦 Creative 自动建档器、`instance.json` 写入器（含 JVM ShutdownHook 清理）、VVL DebugMessenger/日志错误捕获、`/api/automation/status` & `/api/automation/shutdown` 路由与 `SteadyFrameCoordinator`
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) c23898f
  - [x] 运行 `./gradlew fastTest contractTest` 验证 L0/L1 门禁全绿，核查 `ClientFramePipeline.java`、`GpuRenderSession.java`、`VoxelCClientRuntime.java` 零显著膨胀

## Phase 2: 服务端权威世界操控、全状态无损回滚引擎、确定性帧锁、5 展台靶场与三端书签/单步轨迹 [checkpoint: 8d7168d]
*Goal: 在 `dev.voxelc.adapter.automation` 落地不抖动的确定性相机姿态锁、`IntegratedServer` level-4 权威世界操控（硬禁联机）、覆盖方块/实体/玩家/环境/配置的全状态无损 `UndoSnapshotJournal`、5 展台标准靶场，以及三端互通的书签与单步轨迹回放。*

- [x] Task: 实现确定性 Pose Lock、`WorldPuppetController` 与全状态 `UndoSnapshotJournal` 621bd7a
  - [x] 编写失败单测（`UndoSnapshotJournalTest`、`WorldPuppetAuthorityAndLockTest`）：覆盖方块状态 + BlockEntity NBT（重复修改仅留原始态）、测试实体 UUID、玩家位姿/模式/飞行/快捷栏/视角/FOV、世界时间/天气/tick-freeze 与临时 `VoxelCConfig` 覆写的完整逆序幂等回滚；断言联机环境（`singleplayerServer == null`）硬拒绝世界写入；断言 Pose Lock 冻结 `bobView`、`fovEffectScale`、`partialTick` 残余速度与动画 `elapsedSeconds`
  - [x] 在 `dev.voxelc.adapter.automation` 实现基于 `IntegratedServer` level-4 权限的 `WorldPuppetController`、客户端渲染侧 Pose/时间确定性锁与全状态 `UndoSnapshotJournal`
- [x] Task: 实现确定性 5 展台渲染靶场生成器（`RenderTestbenchBuilder`）与预设书签 6ceefbd
  - [x] 编写失败单测（`RenderTestbenchBlueprintTest`）：校验 5 展台确定性相对坐标蓝图（含 Station 1 封闭暗室顶棚、Station 3 冻结态无邻接更新流体防逃逸、回滚前先清流体顺序）、无越界重叠、目标区块强制加载逻辑、全量纳入 `UndoSnapshotJournal` 与 5 个预设书签
  - [x] 实现数据驱动 `RenderTestbenchBuilder`，支持在 `voxelc_autotest` 或任意单人存档一键生成与一键无损回滚拆除
- [x] Task: 实现场景书签库（`BookmarkStore`）、Tick 级轨迹录制/单步回放（`TickTracePlayer`）及 `/voxelc` 命令 + `F6`/`Shift+F6` 绑定 8d7168d
  - [x] 编写失败单测（`BookmarkStoreJsonTest`、`TickTraceSerializationAndStepTest`）：校验 `bookmarks.json` 与 `<trace>.jsonl`（含完整 Undo 头 + 逐 Tick 姿态/手持物/世界事件）读写往返、回放前自动全状态回滚复位、原速播放与 `stepFrames(n)` 单步停帧状态机
  - [x] 实现 `BookmarkStore`、`TickTraceRecorder` / `TickTracePlayer`，在 `VoxelCKeybinds` 注册 `F6` / `Shift+F6`，并注册 Fabric 客户端命令 `/voxelc bookmark|trace|testbench|rollback`
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) 8d7168d
  - [x] 运行 `./gradlew build` 验证 L0–L2 全绿，确保操控与全状态回滚单元测试覆盖率 > 80%

## Phase 3: `RuntimeResourceStateTracker` 安全冷路径读回、World+Hand 跨阶段抓帧、Phase 1/2 独立采样与双基准多模态 Diff Oracle [checkpoint: 31acd4e]
*Goal: 在 `dev.voxelc.core.capture` 落地常态零分配、零 `.slang` 改动、基于 N+3 异步帧完成同步的冷路径抓帧体系，补齐全部缺失 `TRANSFER_SRC` 位，并实现支持安全深度转存与 `2x2` + `8x` 异常特写图的双基准视觉对比 Oracle。*

- [x] Task: 补齐全部 `TRANSFER_SRC` 标志并实现接入 `RuntimeResourceStateTracker` 的 `FrameCaptureCommandSink` 与 N+3 异步 `CaptureSession` 40a6478
  - [x] 编写失败单测与集成测试（`FrameCaptureCommandSinkTest`、`HotPathZeroAllocIntegrationTest`、`ArchitectureBoundaryGuardTest`）：验证未挂起抓帧时热路径严格 `0 B` 堆分配；验证挂起抓帧时通过 `RuntimeResourceStateTracker` 精确读取原 layout/stage/access 并仅经 `VulkanSync2` 发射屏障与恢复；验证 Phase 1 缓冲在 `phase1_tile_scatter` 后、`phase2_transfer` 清零前独立采样；验证跨 `executeWorldFrame` + `executeHandSubFrame` 共享同一 `CaptureSession` 且在 `frameIndex + 3` 安全完成解码并经 `DeferredCloseQueue` 回收 Staging
  - [x] 补齐 `EngineGraphResource`、`VmaBufferFactory.STORAGE_USAGE_FLAGS`、`VulkanDynamicQuadRing` 的 `VK_BUFFER_USAGE_TRANSFER_SRC_BIT` 以及 `RenderpearlResolveBridge` 直写 `overlayColorTex`/`overlayDepthTex` 的 `GpuTexture.USAGE_COPY_SRC`；扩展 `RenderGraphCommandSink.onPassBoundary`（或冷路径 capture hook）接入 `RuntimeResourceStateTracker`；在 `dev.voxelc.core.capture` 实现 `FrameCaptureCommandSink`、`CaptureSession` 与按需 Host-Cached Staging 池
- [x] Task: 实现三级抓帧产物解码器（`SUMMARY` / `STAGE_STRIP` / `RAW_SLICE`）与 `agent-captures` 环形清理 a98be37
  - [x] 编写失败单测与无头 GPU 测试（`VisBufferAndHiZImageDecoderTest`、`CaptureRingRetentionTest`）：验证 `VisBuffer64` 伪彩图与 `depth==0`/NaN 品红深度图、`Hi-Z` 全 Mip 拼图、Phase 1 & Phase 2 分离的 `INDIRECT_ARGS`/`SETUP_COUNT_BUF`/`TILE_TOTAL_COUNTS` 统计 JSON、以及超上限自动清理最旧临时目录（保留黄金基线）
  - [x] 实现 `PassArtifactDecoder`（JDK `ImageIO`）与 `CaptureDirectoryManager`，并在 `HeadlessVulkanGpuSmokeTest` 增加冷路径抓帧与 N+3 读回 VVL 0 错误验证
- [x] Task: 实现双基准视觉与深度对比 Oracle（`Vanilla` & `Golden`）、安全深度转存与 `2x2` + `8x` 局部特写聚类 31acd4e
  - [x] 编写失败单测（`VisualDiffOracleAndClusteringTest`）：注入人工色差块、1 像素裂缝与深度反转样本，验证左上角 `(0, 0)` 坐标系下的 PSNR/MAE、`2x2` 拼图、`256x256` `8x` 最近邻放大异常特写裁切图（带坐标标注）、Top-K 簇 `(x, y)` 与包围盒、以及 `depthDiffAvailable=false` 降级分支
  - [x] 实现 `VisualDiffOracle`、冷路径 Vanilla 深度采样转存 `R32_SFLOAT` 桥（复用 `RenderpearlResolveOverlayCopier` 屏障契约）与黄金基线存取器，对接 `awaitSteadyFrame` 双区块队列收敛
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) 31acd4e
  - [x] 运行 `./gradlew build`、`ShaderStaticMetricsReportTest`（确认生产 `.slang` 零变更、`0/0` spill）与 `./gradlew gpuSmoke`（确认 VVL 0 错误、VMA 0 泄漏）

## Phase 3.5: Dev-Only 双模块抽离（`voxelc-debug-core` + `voxelc-debug-fabric`）与一等多情景矩阵（Scenario Matrix） [checkpoint: d81bf34]
*Goal: 将全部调试/自动化/抓帧/Diff 套件抽离到两个 dev-only Gradle 子模块，保证正式发布的 `voxelc.jar` 0 字节携带调试代码与 Mixin；`voxelc-debug-fabric` 严格消费 `voxelc-adapter` / `voxelc-api` 现有基础设施；并补齐维度、生物群系、水下/流体浸没、天气瞬时稳态、状态效果与 `dayTime` 完整回滚的多情景系统。*

- [x] Task: 建立纯 Java/Vulkan 模块 `voxelc-debug-core` 并迁移冷路径抓帧、解码器、环形清理、Diff Oracle 与无头抓帧 `gpuSmoke` 5e482d5
  - [x] 编写失败架构守卫与单测（`ArchitectureBoundaryGuardTest` 扩展 8 模块边界、`voxelc-debug-core` 零 Minecraft/Fabric 依赖、`voxelc-core` 不再包含 `dev.voxelc.core.capture.*`）
  - [x] 在 `settings.gradle` 新增 `voxelc-debug-core`，将 `dev.voxelc.core.capture.*` 迁移至 `dev.voxelc.debug.core.capture.*` 并保留 `voxelc-core` 极简零开销 `PassBoundaryCaptureHook` + Sync2 读回辅助，在 `voxelc-debug-core` 运行独立的冷路径抓帧 `gpuSmoke` 验证 VVL 0 错 / VMA 0 泄漏
- [x] Task: 建立开发期伴生 Mod `voxelc-debug-fabric`，在 `voxelc-adapter` 留极简基础设施 SPI 接缝并确保正式发布 JAR 0 携带 50f1c16
  - [x] 编写失败守卫与单测（`ReleaseJarPurityTest` / `ArchitectureBoundaryGuardTest`）：校验 `voxelc-adapter` 产出 JAR 不含 `dev.voxelc.debug.*` 与 4 个自动化 Mixin；校验 `voxelc-debug-fabric` 零 `com.mojang.renderpearl.backend.vulkan.*` 依赖（严格消费 `adapter` 基础设施）；校验未挂载调试模块时 `RenderpearlResolveBridge` 不强加 `USAGE_COPY_SRC` 且热路径 `0 B` 分配
  - [x] 在 `voxelc-adapter` 暴露极简 `VoxelCDebugExtension` + `VoxelCDebugRuntimeContext`（复用 `ShaderPipelineManager`、`VanillaDepthTransferBridge`、`CrosshairRenderInspector`、`ClientFrameLifecycleBridge`），在 `voxelc-debug-fabric` 落地独立 `fabric.mod.json` + `voxelc-debug.mixins.json` 并迁移全部自动化控制器、操控、靶场、书签、轨迹、`/voxelc` 命令与 `F6` 绑定；配置 `runClientWithAgent` / `runClientVvl` 自动加载 `voxelc-debug-fabric` 而正式打包 0 携带
- [x] Task: 落地一等多情景系统（维度、生物群系、水下/流体浸没、天气瞬时稳态、状态效果与 `dayTime` 无损回滚）及 8 套标准情景预设 eced213
  - [x] 编写失败单测（`MultiScenarioAndRollbackTest`、`UndoSnapshotJournalTest`）：验证 `dayTime` 精确捕获与回滚、`/tick freeze` 下 `rainLevel`/`thunderLevel` 立即同步、跨维度（Overworld/Nether/End）传送与切回回滚及 `ReceivingLevelScreen` 等待、`/fillbiome` 生物群系覆写与还原、水下/熔岩/细雪受控流体浸没与 `waterVisionTime` 锁及状态效果（`night_vision`/`darkness` 等）完整回滚、以及 8 套预设情景蓝图
  - [x] 升级 `PoseLockState`、`UndoSnapshotJournal`、`WorldPuppetController`、`MinecraftWorldAuthorityAdapter`、`BookmarkStore`、`ScenarioPresetCatalog` 与 `/voxelc scenario <preset>` + `/api/automation/scenario` 路由
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) d81bf34
  - [x] 运行 `./gradlew repoAtlas build gpuSmoke`、8 模块 `npx jscpd < 3%` 与正式发布 `voxelc.jar` 纯净度核查

## Phase 4: 零侵入任意像素 / Tile 全链路 X 光探针（`/api/inspect/pixel`） [checkpoint: 2c04700]
*Goal: 在 `voxelc-debug-core` 与 `voxelc-debug-fabric`（复用 `voxelc-adapter` `CrosshairRenderInspector` 公共格式化底座）落地统一左上角 `(0, 0)` 坐标的任意屏幕像素 GPU 正向解包（含 GPU 同公式 UV 反算）+ 长距离 CPU `ModelBlockRenderer` 射线对账 + Phase 1/2 逆向追凶器。*

- [x] Task: 实现任意屏幕像素 GPU 正向解包、GPU-CPU UV 数值对齐与长距离 CPU 射线对账 8e3dc8b
  - [x] 编写失败单测（`PixelXRayForwardDecoderTest`、`PixelXRayUvParityTest`）：给定回读 `VIS_BUFFER` `1x1`/`3x3` 窗口、Arena/Dynamic 几何切片（Stream 0 `QuadData`、Stream 1 `StaticGeneralQuad` + Sidecar、Stream 2 `DynamicQuad`）、`MaterialEntry`/`MaterialVariant`、`CutoutAlphaMask` 与 `LightGrid`，验证 `invViewProj` + `(x + 0.5, y + 0.5)` 射线-面片求交反算出的世界坐标、UV 与 `CutoutAlphaMask` 比特位和 GPU 着色器公式严格数值一致，且校验 `expectedViewport` 尺寸匹配
  - [x] 在 `dev.voxelc.debug.core.xray` 与 `dev.voxelc.debug.fabric.xray` 实现 `PixelXRayAnalyzer` 与任意 `(x, y)` 长距离 `ClientLevel` / `ModelBlockRenderer` / 实体射线对账器（复用 `voxelc-adapter` `CrosshairRenderInspector` 公共格式化底座以保持 `jscpd < 3%`）
- [x] Task: 实现 Phase 1/2 感知的“漏像素 / 误剔除”逆向因果追凶器（`MissingGeometryTracer`） 7447d63
  - [x] 编写失败单测（`MissingGeometryTracerTest`）：构造 (a) Section 未驻留 Arena、(b) 落入 `OCCLUDED_LIST` 被 Hi-Z 剔除、(c) Phase 1/2 Setup 未写入目标 `32x32` Tile `TILE_QUAD_INDICES`、(d) 进入半透明桶或因 `CutoutAlphaMask` `bit=0` 丢弃共 4 类故障，断言追凶报告精准命中对应断案结论
  - [x] 实现 `MissingGeometryTracer` 并整合进 `/api/inspect/pixel` 结构化 JSON 与精简因果 Markdown 报告
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) 2c04700
  - [x] 运行 `./gradlew build` 与 8 模块 `npx jscpd` 重复率检查（确保 `< 3%`）

## Phase 5: 智能裁剪/脱敏 `.voxelc-repro` 无头复现包、Web Inspector 路由、开箱即用 `VoxelCDebugCli` 与项目调试 Skill [checkpoint: fb94602]
*Goal: 在 `voxelc-debug-core` + `voxelc-debug-fabric` 打通 2 秒级 `gpuSmoke` 确定性无头复现包导出与回放，挂载放开超时/体积限制的异步 Web Inspector 路由，交付具备 `wait-ready`/`restart`/`shutdown`/`scenario`/VVL 断言/Java 脏检测的一行命令 `tools/VoxelCDebugCli.java` 与 `.agents/skills/voxelc-render-debug/SKILL.md`，完成真机全链路验收。*

- [x] Task: 实现 `.voxelc-repro` 紧凑重映射打包器（`SCRUBBED_CI` 主路径 + 安全 `LOCAL_EXACT` 可选路径）与 `HeadlessReproRunner` bf8a5c6
  - [x] 编写失败单测与 `@Tag("gpu")` 集成测试（`ReproBundlePackagerAndScrubberTest`、`HeadlessReproRunnerGpuTest`）：验证活跃 `ownerSlot` / 材质 / 变体 / 掩码紧凑重映射索引一致性、Hi-Z 初始态确定性（`hiZMode=0` 或 2 帧预热/快照）、`SCRUBBED_CI` 100% 擦除专有纹素并保留 1-bit `CutoutAlphaMask` 与半透明 alpha、禁止对非 `TRANSFER_SRC` Renderpearl 贴图做非法直拷、并在真 GPU + VVL 下 `< 2s` 完成无头回放与断言
  - [x] 在 `dev.voxelc.debug.core.repro` 与 `dev.voxelc.debug.fabric` 实现 `ReproBundleWriter`、`ProprietaryTextureScrubber`、`SafeLocalTextureExporter`（CPU 资产/采样中转）与 `HeadlessReproRunner`
- [x] Task: 模块化挂载异步 `WebInspectorServer` 自动化路由并实现开箱即用 CLI `tools/VoxelCDebugCli.java` ba97f3c
  - [x] 编写失败集成测试（`AutomationHttpEndpointsTest`、`VoxelCDebugCliScriptTest`）：验证全部 `/api/automation/*`、`/api/capture/*`、`/api/inspect/pixel` 路由的 `Host`/`Origin` 守卫、256 KiB 请求体与 30–60s 异步超时策略（不阻塞渲染线程）；测试 `VoxelCDebugCli.java` 自动读取 `instance.json` 端口、`[STALE_JAVA_RUNTIME]` 脏源码警告、增量 VVL 日志断言非零退出、以及 `wait-ready`、`status`、`shutdown`、`restart`、`reload`、`goto`、`scenario`、`testbench`、`compare`、`capture`、`xray`、`trace`、`export-repro`、`--help` 全子命令
  - [x] 在 `dev.voxelc.agent.inspector.automation` 实现模块化路由处理器挂载至 `WebInspectorServer`（同步在 Web 面板补充轻量抓帧/书签/情景操控入口），编写 `tools/VoxelCDebugCli.java`（支持直接 `java` / 缓存 class 秒级运行，避免每次走 Gradle 配置开销）并在根 `build.gradle` 注册便捷包装任务
- [x] Task: 交付项目调试 Skill、更新 `.gitignore` 与极简 `AGENTS.md` 入口，完成全量门禁与真机无人值守闭环验收 bdb8f0f
  - [x] 创建 `.agents/skills/voxelc-render-debug/SKILL.md`（封装完整排障 SOP、多情景矩阵与 CLI 速查），在 `AGENTS.md` 仅增补 ~5 行触发入口与 dev-only 双模块说明，并更新 `.gitignore`（忽略 `build/reports/agent-captures/`、`build/repro-bundles/`、`voxelc-adapter/run/voxelc-automation/`）
  - [x] 运行 `./gradlew repoAtlas`、`./gradlew build`、8 模块 `npx jscpd < 3%`、`./gradlew gpuSmoke`，以及实机无人值守全链路演练（后台拉起 `runClientVvl -Dvoxelc.automation=true` 自动建进 `voxelc_autotest` 且不抢焦点/不锁鼠标/静音 → `VoxelCDebugCli wait-ready` → 生成 5 展台靶场 + 切换水下/群系/雨雪/维度情景 → 改 `.slang` 秒级热重载验证 ISA 刷新 + VVL 0 错 → Vanilla & Golden `2x2` + `8x` 特写 Diff → `STAGE_STRIP` 跨 World+Hand 抓帧 → `xray` 精确 UV 断案 → 导出 `.voxelc-repro` 无头 `< 2s` 回放 → `rollback` 还原 → `shutdown` 优雅退出）
- [x] Task: 实机反馈加固与面向多模态 LLM 的 Agent 友好增强（全阶段零拷贝多样本 `profile-passes`、9 种 `DebugView` 导出、红绿有符号 Diff + 坐标标尺总览 + 三联 `8x` 切片、自动 Top-2 X-Ray、`--roi`/离线 `crop`、`diagnose`、Vanilla `UNCOMPILED` 收敛守卫、FIFO 并发互斥与 SDL3 窗口自动恢复） abbe788
- [x] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`) fb94602

## Phase: Review Fixes
- [x] Task: Apply review suggestions ecea25a
  - [x] `94356e6` — `voxelc-api`, `voxelc-shader-compiler`, `voxelc-core`, `.slang` (World→Hand Sync2 barriers, SlangSessionPool deadlock/leak fix, Hand fast-path bounds, ISA atomic swap)
  - [x] `c6fe496` — `voxelc-debug-core` (per-session timestamp pools, staging retirement, repro ZIP hardening, headless sizing/cleanup, X-ray light decoding & diff/decoder parity)
  - [x] `1bb0c1d` — `voxelc-adapter` + extension wiring (instance-scoped resolve copy-src state, 3-cohort shader hot-reload tracker, safe GPU pipeline swap, Gradle build & release-JAR purity)
  - [x] `2c85577` — `voxelc-agent` (strict automation HTTP router, server executor shutdown, Web Inspector XSS & action-lock hardening)
  - [x] `b0730e1` — `voxelc-debug-fabric` (FIFO mutex timeout/cancellation/trampoline, `OptionsAutomationMixin` protecting `options.txt`, lock-free steady barrier completion, repro path confinement, off-thread MC/server/arena marshaling, lossless rollback, VVL lock separation & virtual-thread I/O)
  - [x] `ecea25a` — `tools/`, `build.gradle`, `.agents/skills/voxelc-render-debug/SKILL.md` (`VoxelCDebugCli` hardening, Gradle quoted CLI arg parser, 8-module RepoAtlas text, portable JDK 25 placeholder)
