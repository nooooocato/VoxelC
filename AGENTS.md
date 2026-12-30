# VoxelC Agent Rules

> 本仓库由 `kratos/` 微内核驱动——未装插件时直接按 [kratos/PROTOCOL.md](kratos/PROTOCOL.md) 执行。

## 1. 环境与本机隔离
- **跨 OS 适配**：POSIX 用 `./` 与 `VAR=val <cmd>`；Windows PowerShell 用 `.\` 与 `$env:VAR="val"; <cmd>`（禁在 Windows 调用交互式 `timeout`）。Gradle 统一优先走 `node ./scripts/run-gradle.mjs <tasks...>`（跨 OS + 跨工作树排他锁 + 自动读取 `AGENTS.local.md` JDK 25）；单文件 `tools/*.java` CLI 优先走 `node ./scripts/run-java.mjs tools/VoxelCDebugCli.java <args...>`。
- **工具链**：**JDK 25**（`--release 25`，JBR 25 + DCEVM 热重载兼容）+ Gradle `9.8.2`（`foojay`）+ Minecraft `26.3` Fabric（Renderpearl Vulkan 1.2+）+ Slang（`slang-java`）+ LWJGL `3.4.3` / KTX2 + Node.js 轻量治理层（`oxlint` / `jscpd`）。本机 `JAVA_HOME`、GPU/线程配额与临时产物只放 `.gitignore` 的 `AGENTS.local.md` 与 `.work/`，严禁写入共享文档。

## 2. 渐进加载入口（规则见 `PROTOCOL.md §1`）
- **L0**：[PROTOCOL.md](kratos/PROTOCOL.md) → [tracks.md](kratos/tracks.md) + [ACTIVE.md](kratos/decisions/ACTIVE.md) + [knowledge/index.md](kratos/knowledge/index.md)
- **L1**：[BACKLOG.md](kratos/BACKLOG.md)（待办与待验证项，按需读）、[product.md](kratos/product.md)（现状与品味基线）、[tech-stack.md](kratos/tech-stack.md)（10 模块边界与真相源）、[product-ambitions.md](kratos/product-ambitions.md)（远期路线，仅防焊死、禁抢跑）
- **专有 SOP 挂载槽**：
  - [shader-optimization.md](kratos/guides/shader-optimization.md) — 触发时机：编写/重构/调优 `.slang` 着色器，或使用 `kratos-hillclimb` 跑 `hot-eval` / `ShaderStaticMetricsReportTest` / `replayTrace` 单变量爬山时加载。
  - [visual-playtest.md](kratos/guides/visual-playtest.md) — 触发时机：涉渲染/着色器/LOD/流式/世界或资源包生命周期的 Track 进入终局审查前，由独立冷 `playtester` 执行零源码黑盒视觉试吃时加载。
  - [release-checklist.md](kratos/guides/release-checklist.md) — 触发时机：处理 `main` 紧急热修、配置发布 CI 或打包 3-OS 发行 JAR 时加载。
  - [voxelc-render-debug](.agents/skills/voxelc-render-debug/SKILL.md) — 触发时机：执行 Vulkan 闭环渲染排障、像素 X 光、热重载、`VoxelCDebugCli` 场景测试或 `L3` / `L3-perf` 四轨真机 GPU 验真时加载。

## 3. 工程底线（完整 10 模块拓扑见 `kratos/tech-stack.md`）
- **10 模块硬边界与零发布泄漏**：由 `ArchitectureBoundaryGuardTest`、`IntraModulePackageCycleGuardTest`、`ReleaseJarPurityTest` 与 `pmdBlocking` 机械拦截：`voxelc-api` 独进 `-Xbootclasspath/a`（`voxelc-schema` 永不进），`voxelc-core` 零 MC/Fabric/OpenCL/LZ4/`voxelc-lod`/Refux，`voxelc-debug-*` 在发布 `voxelc.jar` 中严守 `0 B`，`VulkanSync2`（及 `Sync2BarrierEmitter`）外严禁裸调 `vkCmdPipelineBarrier*`。
- **冻结 GPU 二进制契约**：修改 `shaders/common/v2_types.slang` 或 `std430`/`std140` 布局须同步更新 SPIR-V `ArrayStride` 与序列化契约测试（`L1 contractTest`）。
- **Zero Bonsai 与拆分纪律**：新抽象在同一 Track 端到端接通并清理旧路径，不留 `0`-caller 空壳；`>= 800L`（`600–799L` 观察）由 `repoAtlas` 软提示。触及 `>= 1,000L` 可变有状态控制器前先拆纯无状态求解器；对 **`>= 1,500L` 核心控制器**（`VclodV5Codec`、`VmaRegionArena`、`CutSetMaskSolver`、`VclodPyramidDiskStore`、`ClientFramePipeline`、`VclodRegionDiskCache`），每次修改须保持**净 `<= 0` LOC**。
- **全量 `512c` + Full Overworld Y（`-4..19`）Fuzz 边界**：LOD / 流式 / 驻留改动严禁仅凭短距单层 Fuzz 放行，须经 `Full512cSkySliceQuiescenceTest` 与 `Fine1mLruDowngradePreserves2mTerrainTest` 锚定。
- **动态指标 SSOT**：易变数值门槛仅驻留活跃 Track `spec.md` 与 `tools/E2aGateThresholds.java`（CI `[GATE-EDIT]` 守卫），严禁跨文档复读。

## 4. Swarm 与多工作树并发纪律
- **准入与波次粒度**：仅当本 Phase 含 **`>= 2` 个文件正交分片**时启用 `/swarm`，走 Phase 级单波混合红绿（`>= 5` 按 DAG 拆子波或先流式 `preflight` 再压合；禁按子 Milestone 碎拆同步波，也禁另起独立精修波）；单分片、`< 600` LOC 或耦合任务走串行委派 / 3 席精简流水线（1 冷红测 → 1 `inherit` 实装 → 1 独立冷验）。
- **三类资源槽隔离**：
  - **`LLM-IO` 槽**（`coder` / `red-tester` / 只读 `recon` / 纯静态审）：写手独占 `workspace: "share"`，守**一文件一写手**、**提交前单分片自清**与**薄验证禁令**（仅跑无锁快检如 `npm run check:ledger` / `npm run lint:js` / `npm run test:scripts`，禁跑全量 Gradle 构建、`verify`、`coverageReport` 或实机 GPU 客户端；门禁 `lint_cmds`/`test_cmds` 保持 check-only）。
  - **`CPU-Build` 槽**（单轨 `integrator` / 动态 `e2a-verifier` / 本机自测 `toolsmith`）：**硬 1 槽独占 `workspace: "inherit"`** 与共享 Gradle 缓存，统一经 `node ./scripts/run-gradle.mjs` 串行压合与验绿；**同 Phase 活跃席位（含 `integrator`）空闲 `< 4m` 可跨子波复用热缓存，Phase 末、跨 Phase、空闲 `>= 4m` 或 2-Bounce 停乒乓后全员 `kill`**，严禁替代独立冷 `e2a-verifier`；长耗时后台命令（`> 120s`）必设 `NotificationTimeoutSeconds`（替代已退役的 LLM `monitor` 轮询）。
  - **`GPU-Env` 槽**（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / `runClientWithAgent` / `VoxelCDebugCli`）：**硬 1 槽跨工作树互斥**（`~/.voxelc/gpu-client.lock`），每轮结束必执行 `VoxelCDebugCli shutdown` 验证零孤儿 JVM。
- **耦合状态机单写者红线**：目录互斥不等于状态机正交——凡同时触及 `CutSetMaskSolver`、`VclodRegionDiskCache`、`VmaRegionArena` 中两处及以上的任务**必须单写者串行 + `ResidencyFuzzOracle`**，严禁拆给并行 worktree 盲合；并行写手仅限纯无状态编解码器、`tools/`/`voxelc-debug-*`、独立表/文档或接口冻结的独立 Slang Pass。
- **单写者账本、锁测与退场**：并行写手禁改 `kratos/{PROTOCOL,tracks,BACKLOG,product,tech-stack}.md`、`kratos/decisions/ACTIVE.md`、`kratos/knowledge/index.md`、`tracks/<id>/plan.md`、根 `settings.gradle`/`build.gradle`/`package.json` 及本轨 `[red_lock]` 锁测文件；薄主控将大片源码与原始日志留给执行席（Root 高上下文仅作成本提示，不停排在途波次或 `/goal`，触压缩靠盘面锚点冷恢复）；因插件 Hook 不在 `/swarm` worker 内触发，须在合入或持久化为 `refs/kratos/staged/<phase>-<slug>` 后，于 **Phase 末、跨 Phase、空闲 `>= 4m` 或 2-Bounce 停乒乓时全员 `kill`**（含 `coder`/`red-tester`/`integrator`，合入或持久化前禁 `kill`）。
