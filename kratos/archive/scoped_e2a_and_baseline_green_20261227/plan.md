# Plan: Domain-Scoped E2A, Auto-Escalation & Full Live Baseline Green

## Phase 1 — Domain-Scoped E2A, Auto-Escalation, SOP/CLI Hygiene & Testbench Isolation
- [x] **M1.1 [高危独立红锁 / TDD]** 升级 `e2a-plan` 分域分类器、`e2a-run --profile / --full / --auto-escalate`、跨通道结构化 `escalation` 路标与 `verify-verdict` diff-vs-profile 防偷跑核验（覆盖 `OFFLINE` / `SHADER_OPTICS` / `STREAM1_ENTITY` / `LOD_STREAMING` / `SYNC_GRAPH` / `PERF_HOTPATH` / `FULL` 与 fail-closed）。
  - *不变量*：未知顶层路径或跨 `>=3` 域自动回退 `FULL`；`verify-verdict` 对覆盖不全的专项绿签机械拒签；`--full` 始终可强制升满。
  - *验证*：`node ./scripts/run-gradle.mjs :voxelc-debug-core:test` + `npm run e2a:plan` 多路径冒烟（171/171 通过，含独立冷红队 7 项绕过加固回归）。
- [x] **M1.2 [低风险直出]** 清理 SOP/CLI 磨砂与测试台 `z=2512` 孤岛污染：修复 `FreeCamExplorerCommand` `auditPassed` 与 `failureReasons` 矛盾、`xray --pixels` 支持 `:`/`|` 分隔与 PowerShell 引号示例、`ClientCaptureService` `handCaptureReason` 显式诊断、`ClientAutomationController.isolateTestbenchHorizon()` 测试台远景 `.vclod5` 隔离（`rollback` 自动恢复），同步更新 `kratos/PROTOCOL.md §4.3/§5`、`kratos/guides/visual-playtest.md` 与 `.agents/skills/voxelc-render-debug/SKILL.md`。
  - *验证*：`:voxelc-debug-core:test :voxelc-debug-fabric:test pmdBlockingTools :voxelc-debug-fabric:pmdBlockingClient` + `npm run check:ledger` + `npm run radar:dup`（`1.48% <= 1.5%`）+ 独立干净上下文白盒/红队冷测全数收口。

## Phase 2 — Ocean Water Transparency, Midnight Attenuation & Modest Kelp Survival
- [x] **M2.1 [TDD + 实机视觉验证]** 校准 `raster_translucent.slang` 海洋光学透射：近中距（`<= 0.65 * R_live`）贴近原版 `blendSrcOver` 通透度（保留近中距海底、克制海带距离与自然午夜压暗），在 `[0.65 * R_live, 0.96 * R_live]` 平滑收敛至 `blit_voxel.slang` `0.30` 实心宏水模型保 `L0↔L1` 无接缝。
  - *不变量*：`<= 64 VGPR`、`Local Memory == 0 B`、`0` Spill、`0` VVL、`B1` & `lodWaterSeam` 全绿。
  - *验证*：`ShaderStaticMetricsReportTest` + `gpuSmoke` + 新分域 `e2a-run --profile shader_optics --auto-escalate`（`B1 maxDeltaE = 2.38 <= 12.0`、`P33 biome deltaE = 0.00`、`verify-verdict --base` 绿）+ 实机 `terrain_canopy` 昼/夜与 `bench_translucent_layers`（`34.86 dB`）原版对账。

## Phase 3 — Lane-2 `submergedSeafloor` `ringMis=1 / mixed=1` Root-Cause Fix
- [x] **M3.1 [红绿 TDD]** 定位 `slot=7601 (sx=0, sy=4, sz=25, lod=1, cheb=34)` 瞬移后单槽 `mixedLodColumnCount=1, lodRingMismatchSlotCount=1` 根因，先落盘复现单测见红，再串行单写者根治（`CutSetMaskSolver.java` 净 `-2` LOC），并跑通 `ResidencyFuzzOracle`、`Full512cSkySliceQuiescenceTest`、`Fine1mLruDowngradePreserves2mTerrainTest` 与 `L1.5 replayTrace`（5/5 PASS，`pageEncodeMs=2.127 ms`）。
  - *验证*：全量冷启动 Lane-2 `e2a-run --profile full --nonce <uuid>` + `verify-verdict` 100% PASS（5 场景全绿、`0` VVL、`B1 maxDeltaE=2.34`、`P33 deltaE=0.00`、`maxHotVgpr=64`、`localMemBytes=0`、`teardownVerified=true`）；`:voxelc-lod:test` 342/342 + `pmdBlockingMain` + `jscpd 1.48%` 全绿。

## Phase 4 — Lane-4 `90 m/s` `seamMoat` & `rtVoxelCP99Ms <= 1.5 ms` Fix
- [x] **M4.1 [Spike 采样 + 红绿 TDD]** 先用 `e2a-live` JFR 采集锁定 `rtVoxelCP99Ms`（`2.240 ms -> <= 1.5 ms`）前 5% 慢帧根因，同时定位 `90 m/s` 前飞 `e2a_live_fast_fwd` `240 px` `seamMoat`（`unlitLiveColumns=3`）接缝根因；写复现单测/契约测试见红后逐项根治并验证零回归（同步顺手根治 `F3+T` `onResourceReload` 先刷盘防 `.vclod5` 调色板竞态与 `testbench` 写盘隔离）。
  - *不变量*：严禁触碰 `tools/E2aGateThresholds.java`；`CutSetMaskSolver.java` 净 `-2` LOC、`VclodRegionDiskCache.java` 净 `-1` LOC；`0` Spill / `<= 64 VGPR`；`fastFlightAudit` 12 项与 `offlineCacheAudit` 5 项全 `0`。
  - *验证*：全量 `check` + `spotlessCheck` + `pmdBlocking*` + `jscpd 1.48%` + `L1.5 replayTrace`（5/5，`pageEncodeMs=1.780 ms`）+ `gpuSmoke` 全绿；低负载实机 `task-1779` `[RT_SLOW_SUM]` 5,000 帧仅 `22` 帧 `>1.5 ms`（`Leg A/B/C` 19/4,000 = `0.47%`）、`exitFlushMs=11.05 ms`、`fastFlightAudit` 与 `offlineCacheAudit` 全 `0`（干净 `HEAD` 下终局 Lane-4 复验入 Phase 5）。

## Phase 5 — Final Full-Suite Gate, Cold 6-Axis Review & Final Cold `visual-playtest`
- [x] **M5.1 [终局验真]** 全量headless 门禁（`check:ledger`、`oxlint`、`test:scripts`、`spotlessCheck`、全 6 模块 `check`、`pmdBlocking*`、`jscpd 1.48%`、`replayTrace` 5/5、`gpuSmoke` 53/53）、干净 `HEAD` 全量 Lane-2 `e2a-run --profile full` + `verify-verdict --base 4727c896`（100% 绿签）、干净 `HEAD` Lane-4 `e2a-live` 复验、独立 6 轴冷审 + Review Fixes 冷复验，以及独立零源码冷 `playtester` 终局实跑（停在 HITL #4 待人类拍板，不自动归档）。

## Phase: Review Fixes
- [x] **RF1 [先红后绿 TDD]** 修复独立 6 轴冷审（`32ebab3a`）指出的 4 项阻断缺陷与 4 处 Zero Bonsai 0-caller 重载：`VoxelCDebugExtension.NO_OP` 生产零分配修复、`E2aScopeClassifier` 子模块 `*/build.gradle*` 与 `Stage1CruiseInterleavePolicy` 分域补盲 + `CliSupport.runGitWithExit` 无效 `--base` fail-closed + `E2aLiveEvaluator` 顶层 JSON `localMemBytes`、`ClientAutomationController` 测试台隔离失败/异常/切世界原子回滚与 `volatile`/`synchronized` 并发加固、`HandCaptureDiagnostics` 渲染线程快照消除 `IO_EXECUTOR` 跨线程读 MC 状态（`ClientCaptureService` `765L < 800L`）。
  - *红灯记录*：`VoxelCDebugExtensionTest`（`NO_OP` 触发 `AssertionError`）、`DomainScopedE2aPlanAndVerdictTest`（`voxelc-adapter/build.gradle` 误落 `OFFLINE`）、`ClientAutomationControllerTest`（失败后 `CLIPMAP_MAX_LOD` 残留 `0`）三组测试均先实跑见红，实装后全绿；独立 6 轴冷复验转 `PASS_WITH_CONTRACT_MUTATION`（零阻断缺陷）。

---
### Phase Checkpoints & Handoff Log
- **Phase 1 `[checkpoint: e9b3fa85]`**：分域 E2A + 防作弊验签 + CLI/SOP 磨砂清理 + 测试台 `z=2512` 隔离，171/171 单测 + 独立冷红队 7 项绕过加固全绿，`bench_translucent_layers` `34.86 dB`。
- **Phase 2 `[checkpoint: c2023992]`**：`raster_translucent.slang` 海洋近中距通透度贴近原版（`[0.65, 0.96] * R_live` 平滑过渡 `L0↔L1`），`gpuSmoke` + `e2a-run --profile shader_optics --auto-escalate`（`B1 maxDeltaE=2.38`, `P33 deltaE=0.00`）+ `terrain_canopy` 实测近水亮度差 `+0.41` 全绿。
- **Phase 3 `[checkpoint: 48348810]`**：修复 `CutSetTreeQueries`/`CutSetSolverPacingState`/`CutSetCowReplacementPlanner` 脏超节点单层降级裂柱与静置态 COW 刷新后不唤醒 coarsen 漏洞（`CutSetMaskSolver.java` 净 `-2` LOC），342/342 LOD 测试 + `replayTrace` 5/5 + 全量冷启动 Lane-2 `e2a-run --profile full` 5 场景全绿。
- **Phase 4 `[checkpoint: 5e40d0bf]`**：消除 `hasShiftDown()` `5.4 GB` 分配、`Stage1CruiseInterleavePolicy` 12s 误锁、`CutSetSolverPacingState` 紧急换手与 Phase-6 `applyDelta` 叠加、`CutSetTreeQueries` `fine1m`/`rehash` 抖动、`VvlErrorTracker` 20 Hz 误轮询及 `LodPreset`/`VulkanRenderGraphCommandSink`/`ClientFrameVramAuditService` 零分配，同步修复 `F3+T` `.vclod5` 预刷盘竞态与 `testbench` 缓存隔离；89/89 模块测试 + PMD + `replayTrace` 5/5 + `gpuSmoke` 全绿，`fastFlightAudit` / `offlineCacheAudit` 全 `0`。
- **Phase 5 & Review Fixes `[checkpoint: 37d0b601]`**：4 项冷审阻断缺陷先红后绿收口；干净 `HEAD` Lane-2 `e2a-run --profile full` + `verify-verdict --base 4727c896` 100% 绿签；独立 6 轴冷复验 `PASS_WITH_CONTRACT_MUTATION`；独立零源码冷试吃确认初载零花屏、海洋昼夜通透度与克制海带/测试台洁净度/手部诊断全部 PASS（`0` VVL），另暴露 Lane-2 VVL 75 m/s 冷飞急冻 `freecam-explore` `ringMis/staleLod0` 与高负载宿主机下 Lane-4 `rtVoxelCP99Ms` 噪声，均如实上呈 HITL #4 拍板。
- **HITL #4 拍板与终局归档摘要（`HEAD = 5e863b78`，无降级标签）**：
  - 人类已亲核 `[CONTRACT_MUTATION]`（`Band1OpticalConvergenceContractTest.java:342-350` 对齐 Phase 2 海洋光学透射）与 `[PROTOCOL_GATE_CHANGED]`（`kratos/PROTOCOL.md §5` 分域 E2A 门禁），确认保持远景午夜 LOD 1+ 海洋现状并将 Lane-2 VVL `75 m/s` 急冻 `freecam-explore` 记入 `BACKLOG.md`。
  - **RDP 干净 `HEAD` Lane-4 `e2a-live --mode warm` 终局实测**（`rdp-tcp#0`, `CpuLoad=9%`, `gitHead=5e863b78`, `dirtyDiffSha="clean"`, `nonce=d9e4a3b2-8c5f-4d0b-a123-5e863b780402`）：`onePercentLowFps=62.133`（PASS）、`frameSpikesOver50Ms=0`（PASS）、`voxelcAttributedSpikesOver50Ms=0`（PASS）、`droppedFrameCount=0`（PASS）、`gcAllocMBps=64.850`（PASS）、`vclodWriteAmp=0.000`（PASS）、`exitFlushMs=10.768 ms`（PASS）、`vramUsedMiB=1870.375`（PASS）、`maxHotVgpr=64 / localMemBytes=0 / vvlVoxelCErrorCount=0 / teardownVerified=true`（PASS）、`fastFlightAudit` 12/12 = `0`（PASS）、`offlineCacheAudit` 5/5 = `0`（PASS）；唯 `rtVoxelCP99Ms=2.103 ms > 1.5 ms` 未过（`stage1 p99=0.400 ms`，`stage2 p99` 由同码本机低负载 `0.691 ms` / `wall p99=1.017 ms` 升至 RDP `1.873 ms`）。严守 `spec.md §4` 与 `voxelc-render-debug §1.5` 不弱化 `E2aGateThresholds.java`，将该项本机非 RDP 复验与 `e2a-live` 瞬移后相对热身窗记入 `BACKLOG.md` 后归档。
