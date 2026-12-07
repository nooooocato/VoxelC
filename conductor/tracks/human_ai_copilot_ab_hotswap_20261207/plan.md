# Implementation Plan: Priority 0.5 — Human-AI Co-Pilot Protocol, Tri-Dimensional A/B Experimentation & Guarded JBR DCEVM Hot-Swap

## Phase 1: 三级人机协同状态机（`AUTOPILOT` / `ADVISOR` / `OBSERVER`）、游戏内交互提案队列与一键 `Pin Case Card`
*Goal: 在 `voxelc-debug-fabric` + `voxelc-api` + `voxelc-agent` 落地默认全自动（`AUTOPILOT`）、随时可切纯只读锁（`OBSERVER` HTTP 403 硬拦截）或半自动游戏内点击审批（`ADVISOR`）的权限栅栏，并提供零打扰一键打包现场病历的 `/voxelc pin`（`Pin Case Card`），严格保持正式发布 `voxelc.jar` 0 字节调试污染。*

- [ ] Task: 实现 `CopilotAuthorityMode` 三级权限状态机、`OBSERVER` HTTP 403 硬锁与 `ADVISOR` `CopilotProposalQueue`
  - [ ] 编写失败单测与路由集成测试（`CopilotAuthorityGuardTest`、`CopilotProposalQueueTest`、`AutomationHttpEndpointsTest`）：验证默认启动为 `AUTOPILOT`（兼容 `-Dvoxelc.copilot=autopilot|advisor|observer`）；验证 `OBSERVER` 模式下 `status`、`profile-passes`、当前模式 `capture`、`xray`、`diagnose` 直通，而 `pose`、`scenario`、`command`、`worldAction`、`testbench`、切模式 `capture --view`、`compare --baseline vanilla`、`reload`、`reload-java`、`shutdown` 硬返回 HTTP `403` + `HUMAN_OBSERVER_LOCK`；验证 `ADVISOR` 模式下写请求不直接改状态而是入队返回 `{ staged: true, proposalId }`，且 `apply` -> `revert` 经 `UndoSnapshotJournal` / 配置快照无损还原
  - [ ] 在 `voxelc-debug-fabric` 实现 `CopilotAuthorityMode`、`CopilotProposalQueue`（`< 300` 行内聚组件）并接入 `AutomationActionDispatcher` 与 `AutomationHttpRouter`（透传 `403` 状态码），在 `/api/automation/status` 暴露 `copilotMode` 与 `pendingProposalCount`
- [ ] Task: 实现游戏内聊天栏交互审批控件（`/voxelc copilot` + `/voxelc proposal`）与零打扰一键病历卡（`/voxelc pin` / `PinCaseCardExporter`）
  - [ ] 编写失败单测（`PinCaseCardFormatterTest`、`CopilotChatCommandTest`）：验证 `/voxelc copilot <autopilot|advisor|observer|status>` 与 `/voxelc proposal <list|apply|revert|dismiss> [id]` 命令树无 Brigadier 歧义、生成带点击事件（`[▶ Apply #N]` / `[⏪ Revert #N]` / `[✕ Dismiss #N]`）的聊天组件；验证 `PinCaseCardExporter` 在不移动相机、不改任何配置的前提下组装 `case_card.md`（位姿/维度/群系/活跃配置 + 准星 GPU/CPU `PixelXRayReport` + 多样本 Top-5 子 Pass 耗时 + 核心 Pass VGPR/Spill 摘要）+ 带坐标标尺截图 + 准星 `8x` 双联放大图（`Shaded | VisPrim`）
  - [ ] 在 `voxelc-debug-fabric` 实现 `PinCaseCardExporter`、扩展 `VoxelCClientCommands`（`/voxelc copilot`、`/voxelc proposal`、`/voxelc pin [note] [--repro]`）及快捷键绑定，并在 `.gitignore` 忽略 `build/reports/pinned-cases/`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build` 与 8 模块 `npx jscpd < 3%`，确认所有新增文件 `< 500` 行且正式发布 `voxelc.jar` 含 `0` 条 `dev/voxelc/debug` 类

## Phase 2: 持久化三维一体 A/B 实验台（`Perf + Driver ISA + Signed Visual Diff`）与只读 Web Inspector 分屏审阅面板
*Goal: 在 `voxelc-debug-core` + `voxelc-debug-fabric` + `voxelc-agent` 打通落盘至 `build/reports/ab-experiments/<id>/` 的 `ab pin` / `ab compare` / `ab toggle` 三维基准实验流，自动识别 GPU 动态降频干扰，并在 Web Inspector 提供纯粹只读的 Before/After 分屏滑块与 ISA/耗时对照表。*

- [ ] Task: 在 `voxelc-debug-core` 实现 `AbExperimentStore` 与三维差分判定引擎 `AbExperimentComparator`
  - [ ] 编写失败单测（`AbExperimentComparatorTest`、`AbExperimentStoreTest`）：覆盖 `ab pin` / `ab compare` 序列化往返；构造 (a) 纯 VGPR 下降跨过 64 悬崖 + 耗时改善 -> `PASS`、(b) 全管线耗时同比例放大 1.35× 但各 Pass `sharePct` 漂移 `< 1.5%` -> `WARN` + `[CLOCK_SCALING_SUSPECTED]`（退出码 0）、(c) 新增寄存器 Spill 或 VVL 错误或同配置 `PSNR < 28 dB` / 深度反转 -> `FAIL`（非零退出码）三类核心判据，并生成完整 `ab_verdict.json` 与 `ab_verdict.md`
  - [ ] 在 `dev.voxelc.debug.core.ab` 实现不可变实验快照模型、`AbExperimentStore` 与 `AbExperimentComparator`（复用 `PassTimingAggregator`、`VisualDiffOracle`、`SignedDiffRenderer`，保持 `jscpd < 3%`）
- [ ] Task: 在 `voxelc-debug-fabric` 接入活体 `ClientAbExperimentService`（`ab pin` / `ab compare` / `ab toggle`）与只读 Web Inspector 分屏滑块面板
  - [ ] 编写失败单测与端点测试（`ClientAbToggleRestoreTest`、`AbInspectorEndpointsTest`）：验证 `ab toggle <configKey>` 校验 `RuntimeConfigSchema` 布尔可变键、自动执行 `A` vs `!A` 双态三维采样并在异常或完成时 100% 恢复原配置值；验证 `GET /api/ab/experiments` 与 `GET /api/ab/experiment` 只读接口（零控制/审批副作用、防路径穿越）
  - [ ] 在 `voxelc-debug-fabric` 实现 `ClientAbExperimentService`（联动 `SteadyFrameCoordinator`、9 样本零拷贝 `PROFILE_ONLY`、`/api/shader-isa` 快照与 World+Hand 合成画面对比），在 `voxelc-agent` 新增只读 `/api/ab/*` 路由及 `ab_viewer.js`（Before/After 拖动分屏滑块 + 红绿有符号 Diff 切换 + ISA/子 Pass `Δms`/`Δshare%` 对照表），并在 `.gitignore` 忽略 `build/reports/ab-experiments/`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build gpuSmoke` 与 8 模块 `npx jscpd < 3%` 验证全绿

## Phase 3: JBR 25 DCEVM 绿/黄/红三区安全 Java 热替换（`reload-java`）、可选 Slang 文件监听、CLI 整合与实机 VVL 验收
*Goal: 利用已开启的 JBR 25 `-XX:+AllowEnhancedClassRedefinition` 与 `VoxelCAgent` `Instrumentation`，基于 JDK 25 `java.lang.classfile` 实现绿/黄/红三区预检守护式 `.class` 秒级热替换（硬防 Mixin 假生效与 GPU ABI Device Lost），补齐可选 `.slang` 自动保存热重载监听、`VoxelCDebugCli` 全子命令与 `SKILL.md`，完成 GTX 1070 VVL 实机闭环验收。*

- [ ] Task: 在 `voxelc-agent` 基于 JDK 25 Class-File API 实现 `ClassHotSwapSafetyClassifier` 与 `InProcessClassHotSwapper`
  - [ ] 编写失败单测（`ClassHotSwapSafetyClassifierTest`、`InProcessClassHotSwapperTest`）：用 JDK 25 `ClassFile` 构造字节码变更样本，断言 (a) `dev.voxelc.adapter.mixin.*` 或 `@Mixin`/`@Accessor` 类触发 `RED` (`HOTSWAP_BLOCKED_MIXIN`)、(b) `dev.voxelc.core.layout.*` 或 `BYTE_SIZE`/`STRIDE`/`OFFSET_*` 常量变更触发 `RED` (`HOTSWAP_BLOCKED_GPU_ABI`)、(c) `dev.voxelc.api.*` 接口签名变更或 `enum` 常量增删重排触发 `RED`、(d) `adapter.world.*` / `ShaderPipelineManager` / `core.lod.*` 方法变更触发 `YELLOW` 并返回对应软重置动作（`REBUILD_SECTIONS` / `RELOAD_SHADERS`）、(e) 普通逻辑/内部类/Lambda 修改触发 `GREEN` 并通过真实 `Instrumentation`（或隔离重定义桩）完成替换且同步刷新运行时 `javaBuildStamp`
  - [ ] 在 `voxelc-agent` 保存 `premain` 传入的 `Instrumentation`、实现类字节码指纹账本、`ClassHotSwapSafetyClassifier` 与 `InProcessClassHotSwapper`，并通过 `voxelc-api` 纯 `java.base` 回调联动 `voxelc-debug-fabric` 执行 Yellow 区软重置与 `SteadyFrameCoordinator` 收敛等待，暴露 `POST /api/automation/reload-java`
- [ ] Task: 实现可选 `.slang` 磁盘保存监听（`SlangDirectoryWatcher`）、升级 `tools/VoxelCDebugCli.java` 与 `.agents/skills/voxelc-render-debug/SKILL.md`
  - [ ] 编写失败单测（`SlangDirectoryWatcherDebounceTest`、`VoxelCDebugCliScriptTest`）：验证 `SlangDirectoryWatcher` 默认关闭零开销、开启后对 300ms 内连续 `.slang` 写入去抖合并为单次异步 `reloadShadersAndAwait` 并输出 VGPR 变化摘要；验证 `VoxelCDebugCli.java` 新增子命令 `copilot`、`proposal`、`pin`、`ab <pin|compare|toggle|list>`、`reload-java [--no-compile]`、`watch-shaders <on|off>` 全参数解析、Red 区拦截非零退出码与 `[STALE_JAVA_RUNTIME]` 热更后自动消除
  - [ ] 在 `voxelc-debug-fabric` 实现 `SlangDirectoryWatcher`（`/voxelc watch shaders on|off`），扩展 `tools/VoxelCDebugCli.java`（默认调用增量 `./gradlew classes :voxelc-adapter:clientClasses :voxelc-debug-fabric:clientClasses` 后触发 `/api/automation/reload-java`，支持 `--no-compile`），并更新 `.agents/skills/voxelc-render-debug/SKILL.md` 纳入人机协同、三维 A/B 与分级热替换标准 SOP
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew repoAtlas build gpuSmoke`、8 模块 `npx jscpd < 3%`、核查正式发布 `voxelc.jar` 0 调试字节与 `build/reports/atlas/large-files.md` 无新增大文件告警，并在实机 GTX 1070 `runClientVvl` 完成端到端验证（`AUTOPILOT` / `ADVISOR` 游戏内审批回退 / `OBSERVER` 403 硬锁 / `/voxelc pin` 病历卡 / `ab pin -> reload -> ab compare` + `ab toggle` + Web 分屏滑块 / `reload-java` Green 秒级生效 + Red 硬拦截，`0` VVL 错误、`0` VMA 泄漏）
