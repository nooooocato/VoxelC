# Spec: `.vclod5` Sentinel Palette Hardening & `75 m/s` FreeCam LOD Defense (`lod_sentinel_and_freecam_defense_20261227`)

## 1. 目标与现状基线
- **起始基线**：`main @ 887120de`（`e2a-live` 瞬移后相对热身窗 Tiny Bypass 已合入；headless `npm run verify`、`jscpd <= 1.5%`、`L1.5 replayTrace`、Lane-1 `gpuSmoke` 全绿；`kratos/tracks.md` 雷达水位已锚定 `887120de` 清零 2026-12-19 旧 `L-4` 历史风暴噪声）。
- **核心目标**：
  1. **`.vclod5` `[SENTINEL]` 调色板写入、RMW 合并与解包/Rollup 防御加固（Phase 1）**：
     - 抽出纯无状态校验器（如 `VclodPaletteIntegrityGuard`），在 `VclodV5Codec`、`VclodPyramidPageFlusher` 与 `VclodPyramidPageDecoder` 全链路**无条件封杀**「非空体素页全员 `[SENTINEL]`（`palCount == 1 && vqCount > 0`）」的写盘、读回 RMW 合并与父级 LOD 2..4 rollup 传染；
     - 在 `VclodRegionDiskCache` 增加显式生产强门禁模式（`requireMaterialPaletteAdapter`，由 `ClientFramePipeline` 与 `HeadlessMcaBakerMain` 强制开启），拦截 `resourcePackHash == 0L` 或仍挂载 `IDENTITY_KEY_LOOKUP` / `IDENTITY_ID_RESOLVER` 的生产刷盘与读盘合并，防止离线脚本或缺失适配器状态污染远景纹理图集；同时不破坏 `voxelc-lod/src/test` 中 14 个独立单测对默认测试构造与多色板页单条未知方块读降级（`VclodV5CodecTest:883-884`）的既有契约。
  2. **`75 m/s` 急冻 `freecam-explore` LOD 裂缝/滞留根治与探针诚实拆分（Phase 2）**：
     - **列原子防裂柱**：根治 `CutSetMaskSolver` Phase 6 上传预算（`WARM_SPRINT_PHASE6_UPLOAD_CAP`）跨帧拦腰劈断同一 `(sx, sz)` 列导致的 `mixedLodColumnCount > 0` 瞬态裂柱；
     - **后飞离 RD 淘汰滞留压低**：收紧 `ArenaResidentTracker` / `SectionResidencyCoordinator` 中后飞离开 `effectiveLiveRd` 后的 `L0_LIVE` 视锥保护（`HOT_SECTION_PROTECTION_FRAMES = 180L`），对已被 LOD 1 接管或远超安全边界的离 RD `L0_LIVE` 及时淘汰，压低无谓 `outsideRdStaleLod0SlotCount` 堆积（保留合法未烘焙交接保护不引入空洞）；
     - **探针诚实拆分「原版未生成区块」与「VRAM 真漏列」**：在 `ClientFrameVramAuditService` 通过单人集成服务端（`mc.getSingleplayerServer()`）查询服务端区块存在/生成态，在 `FrameVramAuditAnalyzer` 与 `FreeCamExplorerCommand` 透明拆分 `vanillaUnloadedOrUngeneratedColumns` 与真 `missingColumns`，避免 `75 m/s` 冲出原版区块生成速率时误算作 VoxelC VRAM 漏列或内部天空洞；
     - **双口径 `freecam-explore` 裁决**：急冻态补传 `activeFlightHandoff: true`（急冻瞬间对 `mixedLodCols`、真 `missingColumns`、黑块、`0` VVL、`insideRdEvicted` 依然严格 `== 0`），并追加解冻 `2.0 s` 静置回读门禁强制断言 `ringMisSlots == 0` 与 `staleLod0Slots == 0`。

## 2. 必保契约与不变量
- **10 模块边界与零发布泄漏**：`voxelc-lod` 严禁引入 MC/Fabric/Vulkan/LZ4 依赖；`voxelc-debug-*` 在发布 `voxelc.jar` 中严守 `0 B`。
- **`>= 1,500L` 核心控制器净 `<= 0` LOC 红线**：凡触及 `VclodV5Codec`（2007L）、`VclodRegionDiskCache`（1843L）、`VclodPyramidDiskStore`（2192L）、`CutSetMaskSolver`（2336L）、`VmaRegionArena`（2084L）、`ClientFramePipeline`（1259L，亦守克制不膨胀）须先拆纯无状态校验/辅助器并保持被列核心控制器**净 `<= 0` LOC**；耦合状态机严格**单写者串行**。
- **全量 `512c` + Full Overworld Y（`-4..19`）与 `fine1m->2m` 不变量**：严守 1-Slice 嵌套单调金字塔与 `VclodFine1mDowngrader` 原地折叠降级，必过 `ResidencyFuzzOracle`、`Full512cSkySliceQuiescenceTest`、`Fine1mLruDowngradePreserves2mTerrainTest` 与 `L1.5 replayTrace`（`<= 2.5 ms`）。
- **门禁与 GPU 硅片红线**：严禁修改或弱化 [E2aGateThresholds.java](../../../tools/E2aGateThresholds.java)；生产 `kEnableTierATextures=1` 下 `<= 64 VGPR`、`Local Memory == 0 B`、`0` Spill、`0` VVL。

## 3. 受影响旅程与预期态
- **资源包重载 / 离线预烘 / 异常中断**：即使在 `MaterialPaletteAdapter` 未就绪或磁盘混入历史 `[SENTINEL]` 坏页时，系统拒绝将全员 `[SENTINEL]` 或生产 `optHash == 0L` 记录刷入 `.vclod5`，且 RMW/rollup 自动丢弃坏页不向上传播，远景无灰白/黑错纹理污染。
- **高空 `75 m/s` 急冻与解冻巡检（`freecam-explore`）**：急冻瞬间零列裂柱（`mixedLodCols == 0`）、零 VRAM 真漏列、零黑块，报告明确区分“原版服务端未生成区块”与“VRAM 真缺列”；解冻 `2.0 s` 后 `ringMisSlots == 0`、`staleLod0Slots == 0`、零空洞。

## 4. 放弃清单（Sacrifice List）与禁抢跑项
- **不做 Lane-2 VVL（~20 FPS）急冻瞬间 `ringMisSlots == 0` 强压**：绝不为喂饱 VVL 降帧急冻而放大 `CutSetSolverPacingState` 生产主线程 `220 µs` 预算或每帧上传上限，避免反噬 Lane-4 `rtVoxelCP99Ms <= 1.5 ms` 与 `1% Low >= 60 FPS`；急冻瞬间的 VVL 环滞留如实记录，`ringMisSlots == 0` 硬门禁锚定在解冻静置回读态及无 VVL 快飞审计。
- **不重构 `voxelc-lod/src/test` 中 14 个独立老单测的默认测试构造**：通过生产强门禁模式（`requireMaterialPaletteAdapter`）在生产边 100% 封死 `optHash == 0L` / `IDENTITY_*`，同时无条件全链路封杀 `palCount == 1 && vqCount > 0`，保留多色板页内单条未知方块读降级（`VclodV5CodecTest:883-884`）。
- **RDP 宿主机诚实口径**：若终局仍在 `rdp-tcp#0`，Lane-4 非 RDP `rtVoxelCP99Ms <= 1.5 ms` 绿签继续留待本机控制台复核（不放宽 `E2aGateThresholds.java`），RDP 下仅核实非受扰项零回归。
- **禁抢跑**：不触碰 `Track U4`（FRAPI/CTM/JFA）、`Stage 2/3`、未烘焙战争迷雾或任何历史否决路线。

## 5. 唯一数值预算与外部裁判
- **动态指标**：以 [E2aGateThresholds.java](../../../tools/E2aGateThresholds.java) 为唯一事实源；`jscpd <= 1.5%`；`L1.5 replayTrace <= 2.5 ms`；`gpuSmoke` `0` VVL / `0 B` LocalMem / `<= 64 VGPR`。
- **外部裁判**：
  - `L0–L2`：`npm run verify`（含 `check:ledger`、`oxlint`、`test:scripts`、`spotlessCheck`、`javac -Xlint -Werror`、全模块 `check`、`pmdBlocking*`、`radar:dup`）+ `ResidencyFuzzOracle` / `Full512cSkySliceQuiescenceTest` / `Fine1mLruDowngradePreserves2mTerrainTest`
  - `L1.5`：`node ./scripts/run-gradle.mjs replayTrace`
  - `L3`：`node ./scripts/run-gradle.mjs gpuSmoke` + `npm run debug:cli -- e2a-run --profile lod_streaming --auto-escalate --nonce <uuid>` + `npm run e2a:verify-verdict -- build/reports/e2a/e2a_verdict.json --nonce <uuid> --base 887120de` + `freecam-explore` 实机双口径验真 + 终局 6 轴冷审 + 零源码冷 `visual-playtest`

## 6. 起始锚点与禁改区
- **主改入口**：
  - Phase 1：`voxelc-lod/src/main/java/dev/voxelc/lod/{VclodV5Codec.java,storage/VclodRegionDiskCache.java,storage/VclodPyramidPageFlusher.java,storage/VclodPyramidPageDecoder.java,bake/HeadlessMcaBakerMain.java}` + 新建纯无状态 `VclodPaletteIntegrityGuard.java` + `voxelc-adapter/.../ClientFramePipeline.java`
  - Phase 2：`voxelc-lod/src/main/java/dev/voxelc/lod/control/{CutSetMaskSolver.java,CutSetTreeQueries.java,CutSetSolverPacingState.java}`、`voxelc-core/.../ArenaResidentTracker.java`、`voxelc-adapter/.../{SectionResidencyCoordinator.java,WorldStreamingStage1Coordinator.java}`、`voxelc-debug-fabric/.../ClientFrameVramAuditService.java`、`voxelc-debug-core/.../FrameVramAuditAnalyzer.java`、`tools/FreeCamExplorerCommand.java`
- **命中知识卡**：[host-pacing-lod-and-adapter-fsm.md](../../knowledge/host-pacing-lod-and-adapter-fsm.md)
- **禁改区**：[E2aGateThresholds.java](../../../tools/E2aGateThresholds.java)、`kratos/product.md §2`（品味基线锁）、`shaders/common/v2_types.slang`（本轨不改 GPU ABI）。
