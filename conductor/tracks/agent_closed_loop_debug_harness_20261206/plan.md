# Implementation Plan: Priority 0 — AI-Native Closed-Loop Rendering Debug, Cold-Path Pass Inspection & Headless Reproduction Harness

## Phase 1: 跨模块自动化契约（`voxelc-api`）、源码目录 `.slang` 秒级热重载与免焦点直进底座
*Goal: 建立零脱离开销的跨 ClassLoader 自动化控制 SPI，打通开发态磁盘源码 `.slang` 直连秒级热重载与同步等待，落地免焦点暂停直进存档与 `awaitSteadyFrame` 管线收敛屏障。*

- [ ] Task: 建立 `voxelc-api` 纯 JDK 25 `AutomationHostBridge` SPI、不可变请求/报告 DTO 与 `ForeignAutomationHostBridge`
  - [ ] 编写失败单测（`AutomationSpiBridgeTest`、`ArchitectureBoundaryGuardTest`）：校验纯 JDK 25 零第三方依赖、跨隔离 `URLClassLoader` 反射编解码全部自动化/抓帧/探针 DTO、以及未挂载时 `AutomationHostBridge.NO_OP` 零分配兜底
  - [ ] 在 `dev.voxelc.api.automation` 实现 `AutomationHostBridge`、值对象记录类与 `ForeignAutomationHostBridge`，并在 `DiagnosticsSpi` 注册访问入口
- [ ] Task: 打通 `RefuxSlangBackend` 本地源码目录直连覆盖与 `ShaderPipelineManager` 可等待热重载状态返回
  - [ ] 编写失败单测与契约测试（`LocalSourceOverlaySlangTest`、`ShaderHotReloadAwaitTest`）：验证配置 `shaderSourceRoot` 后修改磁盘临时 `.slang` 文件并触发 `reloadShadersAndAwait` 可直接重编新 SPIR-V（不被旧 `cachedBaseSources` 阻塞），且编译报错时安全回退并精确返回错误文本与最新重编计数
  - [ ] 扩展 `ClasspathSlangFileSystem` / `RefuxSlangBackend` 支持可选 `Path shaderSourceRoot` 实时读取与缓存失效，在 `ShaderPipelineManager` 增加异步 `CompletableFuture` 可等待热重载接口，并在 `voxelc-adapter/build.gradle` 为 `clientWithAgent` / `clientVvl` 注入 `-Dvoxelc.shaderSourceDir`
- [ ] Task: 实现免焦点后台直进存档（`--quickPlaySingleplayer` + `pauseOnLostFocus = false`）与 `awaitSteadyFrame` 收敛屏障
  - [ ] 编写失败单测（`SteadyFrameBarrierTest`、`AutomationBootConfigTest`）：模拟异步区块编译中、上传队列非空、Shader 编译中及连续渲染帧计数不足等状态机分支，断言 `awaitSteadyFrame` 仅在队列清零且连续跑满指定稳定帧后才完成，超时则返回诊断快照
  - [ ] 在 `voxelc-adapter/build.gradle` 支持 `-Pvoxelc.world=<saveName>` 与 `-Dvoxelc.automation=true`，在独立包 `dev.voxelc.adapter.automation` 实现免失焦暂停守卫与 `SteadyFrameCoordinator`（在 `VoxelCClientRuntime` 仅以 1~2 行轻量钩子接入）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew fastTest contractTest` 验证 L0/L1 门禁全绿，确认现有大文件行数零超标膨胀

## Phase 2: 语义化世界操控、无损回滚快照日志、5 展台标准靶场与三端书签/单步轨迹回放
*Goal: 在 `dev.voxelc.adapter.automation` 落地不抢占焦点的语义化世界操控原语、保护真实存档的自动回滚快照日志、一键 5 展台标准渲染靶场，以及命令/快捷键/API 三端互通的书签与单步轨迹回放。*

- [ ] Task: 实现语义化世界操控器（`WorldPuppetController`）与 `UndoSnapshotJournal` 无损回滚引擎
  - [ ] 编写失败单测（`UndoSnapshotJournalTest`、`WorldPuppetCommandValidationTest`）：覆盖方块状态与方块实体 NBT 变更前捕获、重复修改同一坐标仅保留最初原始态、生成测试实体 UUID 追踪、以及逆序幂等回滚还原
  - [ ] 在 `dev.voxelc.adapter.automation` 实现精确相机姿态/视角设置、环境时间天气与 `/tick freeze` 锁定、Integrated Server 指令派发、拆/放方块、手持物品切换、测试实体生成/受击交互及 `UndoSnapshotJournal`
- [ ] Task: 实现确定性 5 展台渲染靶场生成器（`RenderTestbenchBuilder`）与预设书签注册
  - [ ] 编写失败单测（`RenderTestbenchBlueprintTest`）：校验全部 5 个展台（Stream 0 贪婪网格/AO 光照阶梯暗室、Stream 1 Cutout/拉伸锁链/植物染色、4 层重叠染色玻璃与水体半透明、Hi-Z 遮挡墙与窥视孔、Stream 2 动态无 AI 实体与手持物）的确定性相对坐标蓝图、无越界重叠、自动纳入 `UndoSnapshotJournal` 及 5 个预设相机书签参数
  - [ ] 实现纯数据驱动蓝图构建器 `RenderTestbenchBuilder`，支持在任意存档安全空域一键生成与一键无损回滚拆除
- [ ] Task: 实现场景书签库（`BookmarkStore`）、Tick 级轨迹录制/单步回放（`TickTracePlayer`）及 `/voxelc` 命令 + `F6`/`Shift+F6` 绑定
  - [ ] 编写失败单测（`BookmarkStoreJsonTest`、`TickTraceSerializationAndStepTest`）：校验 `bookmarks.json` 与 `<trace>.jsonl`（含 Undo 头信息 + 逐 Tick 姿态/手持物/世界事件）读写往返、回放前自动回滚复位、原速播放与 `stepFrames(n)` 单步停帧状态机
  - [ ] 实现 `BookmarkStore` 与 `TickTraceRecorder` / `TickTracePlayer`，在 `VoxelCKeybinds` 注册 `F6`（快速存书签）与 `Shift+F6`（启停轨迹录制），并注册 Fabric 客户端命令 `/voxelc bookmark|trace|testbench|rollback`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build` 验证 L0–L2 全绿，确保操控与回滚状态机单元测试覆盖率 > 80%

## Phase 3: 冷路径 Pass 边界中间态回读、三级抓帧解码器与双基准视觉对比 Oracle
*Goal: 在 `dev.voxelc.core.capture` 落地常态零分配、零 `.slang` 改动的冷路径 Staging 回读与图像解码体系，并实现 Vanilla 真值与 VoxelC 黄金基线双模式自动误差聚类。*

- [ ] Task: 补齐 `TRANSFER_SRC` 标志并实现基于 `VulkanSync2` 的冷路径 `FrameCaptureCommandSink`
  - [ ] 编写失败单测与集成测试（`FrameCaptureCommandSinkTest`、`HotPathZeroAllocIntegrationTest`、`ArchitectureBoundaryGuardTest`）：验证未挂起抓帧请求时热路径维持 `0 B` 堆分配；挂起抓帧请求时在目标 `onPassBoundary` 精确通过 `VulkanSync2` 发射 `TRANSFER_READ` 屏障、录制拷贝并恢复原资源布局，无任何直接 `vkCmdPipelineBarrier*` 越界调用
  - [ ] 为 `EngineGraphResource` 缓冲区/图像及 `RenderpearlResolveBridge` Overlay 目标补齐 `TRANSFER_SRC` 用途位，在 `dev.voxelc.core.capture` 实现 `FrameCaptureCommandSink` 与按需 Host-Cached VMA Staging 缓冲池
- [ ] Task: 实现三级抓帧产物解码器（`SUMMARY` / `STAGE_STRIP` / `RAW_SLICE`）与 `agent-captures` 环形目录管理
  - [ ] 编写失败单测与无头 GPU 测试（`VisBufferAndHiZImageDecoderTest`、`CaptureRingRetentionTest`）：验证 `VisBuffer64` 伪彩哈希图与 `depth==0`/NaN 品红高亮深度图编码、`Hi-Z` 多级 Mip 拼图、`INDIRECT_ARGS` / `SETUP_COUNT_BUF` / `TILE_TOTAL_COUNTS` 统计 JSON 序列化、以及超出保留上限自动清理最旧临时抓帧目录（不误删黄金基线）
  - [ ] 实现 `PassArtifactDecoder`（基于 JDK `ImageIO`）与 `CaptureDirectoryManager`，并在 `HeadlessVulkanGpuSmokeTest` 增加冷路径抓帧 VVL 零错误验证
- [ ] Task: 实现双基准视觉与深度对比引擎（`VisualDiffOracle`：`Vanilla` & `Golden`）与 Top-K 异常簇连通域聚类
  - [ ] 编写失败单测（`VisualDiffOracleAndClusteringTest`）：注入人工构造的局部色差块、1 像素裂缝与深度反转样本，验证 PSNR/MAE 计算、四联画（`Reference | Candidate | 10x Heatmap | Depth Diff`）拼图尺寸与像素准确性、以及 Top-K 异常簇精确输出中心坐标 `(x, y)` 与包围盒
  - [ ] 实现 `VisualDiffOracle` 与黄金基线存取器，对接客户端同帧原版/VoxelC 双目标采集（含可选临时关闭 `cutoutLodEnabled` 严格对齐开关）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、`ShaderStaticMetricsReportTest`（确认生产 `.slang` 零变更、`0/0` spill）与 `./gradlew gpuSmoke`（确认 VVL 0 错误、VMA 0 泄漏）

## Phase 4: 零侵入任意像素 / Tile 全链路 X 光探针（`/api/inspect/pixel`）
*Goal: 将单点准星检查升级为支持屏幕任意坐标 `(x, y)` 的 GPU 真实落地面片/材质/光照正向解包 + CPU 射线理论值对账 + 缺失面片全阶段逆向追凶器。*

- [ ] Task: 实现任意屏幕像素 GPU 正向解包器与 CPU `ModelBlockRenderer` 精确射线对账
  - [ ] 编写失败单测（`PixelXRayForwardDecoderTest`）：给定模拟/回读的 `VIS_BUFFER` `1x1`/`3x3` 窗口、Arena 几何切片（覆盖 Stream 0 `QuadData`、Stream 1 `StaticGeneralQuad` + Sidecar、Stream 2 动态面片）、`MaterialEntry`、`CutoutAlphaMask` 与 `LightGrid`，校验解包报告准确输出世界坐标、UV、纹素掩码位、三维光照与各阶段 RGBA 演变
  - [ ] 在 `dev.voxelc.core.capture` 与 `dev.voxelc.adapter.debug` 实现 `PixelXRayAnalyzer` 与任意屏幕坐标 `(x, y)` 的 `invViewProj` 精确客户端射线对账器（复用并提炼 `CrosshairRenderInspector` 公共格式化逻辑以保持 `jscpd < 3%`）
- [ ] Task: 实现“漏像素 / 误剔除”逆向因果追凶器（`MissingGeometryTracer`）
  - [ ] 编写失败单测（`MissingGeometryTracerTest`）：分别构造 (a) Section 未驻留 Arena、(b) 落入 `OCCLUDED_LIST` 被 Hi-Z 剔除、(c) Setup 未写入目标 `32x32` Tile `TILE_QUAD_INDICES`、(d) 进入半透明桶或因 `CutoutAlphaMask` `bit=0` 丢弃共 4 类典型故障场景，断言追凶报告精确命中对应断案结论
  - [ ] 实现 `MissingGeometryTracer` 并整合进 `/api/inspect/pixel` 结构化 JSON 与精简因果 Markdown 报告
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build` 与 6 模块 `npx jscpd` 重复率检查（确保 `< 3%`）

## Phase 5: 智能裁剪/双模脱敏 `.voxelc-repro` 无头复现包、Web Inspector 路由与 `VoxelCDebugCli` 终审闭环
*Goal: 打通 2 秒级 `gpuSmoke` 无头复现包导出与回放，挂载全部 Web Inspector 路由，交付一行命令闭环的 `tools/VoxelCDebugCli.java`，并通过实机端到端全流程验收。*

- [ ] Task: 实现 `.voxelc-repro` 智能裁剪重映射打包器（含 `SCRUBBED_CI` 程序化脱敏）与 `HeadlessReproRunner`
  - [ ] 编写失败单测与 `@Tag("gpu")` 集成测试（`ReproBundlePackagerAndScrubberTest`、`HeadlessReproRunnerGpuTest`）：验证活跃 `ownerSlot` 与引用材质槽位的紧凑重映射索引一致性、断言 `SCRUBBED_CI` 模式 100% 擦除原始专有图集纹素但完整保留 `CutoutAlphaMask` 1-bit 轮廓与几何光照、并在真 GPU + VVL 下 `< 2s` 完成无头回放与像素/计数器断言
  - [ ] 在 `dev.voxelc.core.capture.repro` 实现 `ReproBundleWriter`、`ProprietaryTextureScrubber` 与 `HeadlessReproRunner`
- [ ] Task: 模块化挂载 `WebInspectorServer` 自动化路由并实现零依赖单文件 CLI `tools/VoxelCDebugCli.java`
  - [ ] 编写失败集成测试（`AutomationHttpEndpointsTest`、`VoxelCDebugCliScriptTest`）：启动进程内 `WebInspectorServer` 校验全部 `/api/automation/*`、`/api/capture/*`、`/api/inspect/pixel` 路由的 `Host`/`Origin` 安全守卫、错误码与负载校验，并动态编译执行 `tools/VoxelCDebugCli.java` 验证 `reload`、`goto`、`testbench`、`compare`、`capture`、`xray`、`trace`、`export-repro` 子命令退出码与报告输出
  - [ ] 在 `dev.voxelc.agent.inspector.automation` 实现模块化路由处理器挂载至 `WebInspectorServer`（同步在 Web 面板补充轻量抓帧/书签操控入口），编写 `tools/VoxelCDebugCli.java` 并在根 `build.gradle` 注册便捷 Gradle 任务
- [ ] Task: 更新 `.gitignore` 与 `AGENTS.md` 自动化调试规范，完成全量门禁与实机端到端闭环验收
  - [ ] 更新 `.gitignore`（忽略 `build/reports/agent-captures/`、`build/repro-bundles/`、`voxelc-adapter/run/voxelc-automation/`）并在 `AGENTS.md` 增补 AI Agent 闭环调试命令速查规范
  - [ ] 运行 `./gradlew repoAtlas`、`./gradlew build`、6 模块 `npx jscpd < 3%`、`./gradlew gpuSmoke`，以及实机 `./gradlew :voxelc-adapter:runClientVvl` + `VoxelCDebugCli` 全链路演练（直进存档 -> 生成靶场 -> 改 `.slang` 秒级热重载 -> 双基准 Diff -> `STAGE_STRIP` 抓帧 -> `xray` 像素断案 -> 导出 `.voxelc-repro` 无头回放 -> 无损回滚世界）
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
