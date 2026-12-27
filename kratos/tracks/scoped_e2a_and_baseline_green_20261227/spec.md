# Spec: Domain-Scoped E2A, Auto-Escalation & Full Live Baseline Green (`scoped_e2a_and_baseline_green_20261227`)

## 1. 目标与现状基线
- **起始基线**：`main @ 4727c896`（headless `npm run verify`、`jscpd 1.49%`、`L1.5 replayTrace`、Lane-1 `gpuSmoke` 全绿；首次实机 GUI 闭环首演暴露 3 类存量基线红灯 + 1 项冷试吃真 Bug + 若干工具/SOP 磨砂）。
- **核心目标**：
  1. **分域 E2A + 异常自动升级 + 防作弊核验**：将 `e2a-plan`、`e2a-run`、`verify-verdict`、`kratos/PROTOCOL.md §4.3/§5` 与 `.agents/skills/voxelc-render-debug/SKILL.md` 升级为变更域分级分类路由（`OFFLINE` / `SHADER_OPTICS` / `STREAM1_ENTITY` / `LOD_STREAMING` / `SYNC_GRAPH` / `PERF_HOTPATH` / `FULL`），支持 `--full` 强升、同通道 `--auto-escalate` 原地扩跑、跨通道结构化 `escalation` 路标与 `verify-verdict` 机械防偷跑核验。
  2. **清理 SOP / CLI 磨砂与测试台背景污染**：修净 `freecam-explore` `auditPassed`/`failureReasons` 矛盾、`xray --pixels` PowerShell `;` 分隔与引号文档、`capture --hand` 明确缺失原因、`visual-playtest.md` `tickFreeze` 下雨提示，以及 `testbench` 南向背景被 `z=2512` 持久化 `.vclod5` 孤岛污染问题。
  3. **海洋水体通透度、午夜衰减与克制海带距离**：LOD 0 海洋水体光学透射贴近原版通透感（保留远处 LOD 1+ 实心宏水并保 `L0↔L1` 接缝平滑），修复午夜海面过饱和偏亮，适度抬高近中距 `SUBMERGED_FLORA`（海带/海草）存活度但不拉高远距剔除成本。
  4. **全量实机门禁清零**：定位并根治 Lane-2 `e2a-run` `submergedSeafloor` 单槽 `ringMis=1 / mixed=1`、Lane-4 `e2a-live` `90 m/s` 前飞 `240 px` `seamMoat`，以及通过 JFR 实测归因削减 `rtVoxelCP99Ms` 至 `<= 1.5 ms`，最终令全量冷启动 `e2a-run`、全量 `e2a-live --mode warm` 与终局零源码冷 `visual-playtest` 全绿。

## 2. 必保契约与不变量
- **4 轨物理隔离 & 诚实门禁不变**：`tools/E2aGateThresholds.java` **严禁修改或弱化**；严禁在 `runClientVvl` 下采集性能，严禁 GC 扣除或 45 FPS 糊弄放行。
- **反作弊分域验签**：`e2a_verdict.json` 刻录 `profile`、`matchedDomains`、`executedSuites`、`skippedSuites`、`escalatedFrom`、`escalation`；`verify-verdict` 在提供 `--base <sha>`（或默认比对非全量 profile）时，重跑确定性 `e2a-plan` 校验所跑 profile 覆盖全部实际改动域，覆盖不全机械拒签。
- **GPU 硅片与 ABI 红线**：`Set 0 [0..19]` 与 `v2_types.slang` 二进制布局不变；生产配置 `kEnableTierATextures=1` 下全热 Pass `<= 64 VGPR`、`Local Memory == 0 B`、`0` Spill；`0` VVL 错误。
- **耦合状态机纪律**：触及 `CutSetMaskSolver`、`VclodRegionDiskCache`、`VmaRegionArena`、`ClientFramePipeline` 等 `>= 1,500L` 核心控制器须串行单写者、守净 `<= 0` LOC，并过 `ResidencyFuzzOracle` + `Full512cSkySliceQuiescenceTest` + `Fine1mLruDowngradePreserves2mTerrainTest`。
- **零发布泄漏与质量门禁**：发布 `voxelc.jar` 严守 `0 B` 调试代码；`npm run verify`（含 `spotlessCheck`、`javac -Xlint -Werror`、14 规则 PMD、`jscpd <= 1.5%`）全绿。

## 3. 受影响旅程与预期态
- **Agent / 人类开发迭代**：改 `.slang` 光影或 Stream 1 提取时，`e2a-plan` 派发 `SHADER_OPTICS` / `STREAM1_ENTITY` 精准测试（跳过全图 LOD 长飞）；专项出现空洞/VVL/VGPR 异常时同通道 `--auto-escalate` 原地升满或输出结构化跨通道 `escalation` 路标；显式 `--full` 随时全跑。
- **海洋与海带视觉**：白天 `terrain_canopy` 俯视海面能清晰看见近中距海底与海带、显著拉近与原版对比 PSNR，同时 `LOD 0 <-> LOD 1` 水面边界（`lodWaterSeam` / `B1`）无断层；午夜海面随天空光自然变暗。
- **5 站测试台原版对账**：户外测试台站位不再被远处持久化 `.vclod5` 孤岛拉低 PSNR 或占满 auto-XRay 槽位。

## 4. 放弃清单（Sacrifice List）与禁抢跑项
- **不做「未烘焙区域 RTS 战争迷雾」**：需新增 `Set 0` 2D 覆盖纹理与着色器采样，冲击 `64 VGPR` 预算，已独立记入 `kratos/BACKLOG.md`。
- **保留现有远景低雾与跨重启 `.vclod5` 宏块回读行为**：不为了迎合 Vanilla `RD=8` 强行拉厚远景雾而损伤 `512c` 远山清晰度，也不强改跨重启未重访区块的 `LOD0` 回读半径。
- **若 JFR 实测证明 `rtVoxelCP99Ms <= 1.5 ms` 在 GTX 1070 / i7-8700 上撞到纯外部原版/驱动物理下限**：按 `voxelc-render-debug §1.5` 停机呈报 JFR 实证数据，**绝不**修改 `tools/E2aGateThresholds.java` 放水。
- **禁抢跑 Track U4（FRAPI / CTM / `.ktx2` JFA）与 Stage 2/3**。

## 5. 唯一数值预算与外部裁判
- **动态指标**：以 [E2aGateThresholds.java](../../../tools/E2aGateThresholds.java) 为唯一事实源（不在此复写易变阈值），`gpuSmoke` 死守 `0` VVL / `0 B` LocalMem / `<= 64 VGPR`，`jscpd <= 1.5%`，`L1.5 replayTrace` `<= 2.5 ms`。
- **外部裁判**：`npm run verify`、`node ./scripts/run-gradle.mjs replayTrace`、`node ./scripts/run-gradle.mjs gpuSmoke`、全量冷启动 `e2a-run` + `verify-verdict`、全量 `e2a-live --mode warm` + `verify-verdict`、新增工具/文档干净上下文冷测（`agentic-core` + `skill-taste`）、终局 6 轴冷审与零源码冷 `visual-playtest`。

## 6. 起始锚点与禁改区
- **主改入口**：`tools/ProbeCommand.java`、`tools/E2aLiveEvaluator.java`、`tools/VoxelCDebugCli.java`、`tools/FreeCamExplorerCommand.java`、`voxelc-debug-fabric/.../{ClientCaptureService,RenderTestbenchBuilder}.java`、`voxelc-core/.../shaders/{passes/raster_translucent.slang,passes/blit_voxel.slang,passes/quad_setup_general.slang}`、`voxelc-adapter/.../{SubchunkStream1Baker,SectionResidencyCoordinator,RetainedLod0HandoffTracker,ClientFramePipeline}.java`、`voxelc-lod/.../CutSetMaskSolver.java`、`kratos/{PROTOCOL.md,guides/visual-playtest.md}`、`.agents/skills/voxelc-render-debug/SKILL.md`。
- **命中知识卡**：`kratos/knowledge/vulkan-silicon-and-isa.md`、`kratos/knowledge/host-pacing-lod-and-adapter-fsm.md`。
- **禁改区**：`tools/E2aGateThresholds.java`、`kratos/product.md §2`（品味基线锁）。
