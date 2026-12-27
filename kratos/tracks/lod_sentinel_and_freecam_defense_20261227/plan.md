# Plan: `.vclod5` Sentinel Palette Hardening & `75 m/s` FreeCam LOD Defense

> 执行编排：耦合状态机严格**单写者串行**（不开并行写手 `/swarm`），走 3 席精简流水线：`red-tester`（`Gemini Neon (High)`）→ 主线单写者实装 → 独立冷验 `e2a-verifier`（`Gemini Neon (XHigh)`）+ 终局 6 轴冷审（`Gemini Neon (XHigh)`）与零源码冷 `visual-playtest`（`Gemini Neon (High)`）。

## Phase 1 — `.vclod5` `[SENTINEL]` Palette RMW Write, Decode & Rollup Defense
- [x] **M1.1 [高危独立红锁 / TDD]** `[red_lock: 7f6c082f]` 由独立冷 `red-tester` 针对 `VclodV5Codec`、`VclodPyramidPageFlusher`、`VclodPyramidPageDecoder`、`VclodRegionDiskCache` 写全链路红灯契约测试：覆盖 (a) `palCount == 1 && vqCount > 0` 编解码/RMW/父级 rollup 拒绝与隔离；(b) 生产强门禁模式（`requireMaterialPaletteAdapter=true`）拦截 `optHash == 0L` 与 `IDENTITY_*` 写盘/读合并；(c) 空页（`vqCount == 0`）、既有 14 个独立默认构造单测及多色板页内单条未知方块读降级（`VclodV5CodecTest:883-884`）保持兼容。
  - *不变量*：红灯测试单提纯测试 commit 锁 `[red_lock]`，实跑确证见红后转实装（11 run: 7 FAIL true red-lock, 4 PASS controls）。
- [x] **M1.2 [单写者实装 + 阶段冷验]** `[checkpoint: e53c52f0]` 提取纯无状态 `VclodPaletteIntegrityGuard` 并接入 `VclodV5Codec` / `VclodPyramidPageFlusher` / `VclodPyramidPageDecoder` / `VclodRegionDiskCache`、`ClientFramePipeline` 与 `HeadlessMcaBakerMain`，严格守住 `VclodV5Codec`、`VclodRegionDiskCache`、`VclodPyramidDiskStore` **净 `<= 0` LOC**；绿灯精修后派独立冷 `e2a-verifier` 验真并落 `[checkpoint]`。
  - *不变量*：`voxelc-lod` 零新增外部/跨模块依赖；`F3+T` 重载与 `fine1m->2m` 降级零回归。
  - *验证*：`node ./scripts/run-gradle.mjs :voxelc-lod:test :voxelc-adapter:test spotlessCheck pmdBlockingMain` + `node ./scripts/run-gradle.mjs replayTrace` + `npm run radar:dup`。

## Phase 2 — `75 m/s` Freeze LOD Root-Cause Fix, Audit Chunk-Existence Split & Final Verification
- [x] **M2.1 [高危独立红锁 / TDD]** `[red_lock: 73c25afc]` 由独立冷 `red-tester` 落盘复现红灯测试：(a) `CutSetMaskSolver` 高速单帧上传配额截断场景下的列原子防裂柱契约（杜绝同列 `minLod != maxLod` 的 `mixedLodCols > 0`）；(b) 后飞离开 RD 场景下 `ArenaResidentTracker` / `SectionResidencyCoordinator` 及时淘汰非未烘焙交接 `L0_LIVE` 防止 `180` 帧硬拖导致 `staleLod0` 堆积；(c) `FrameVramAuditAnalyzer` / `ClientFrameVramAuditService` / `FreeCamExplorerCommand` 拆分 `vanillaUnloadedOrUngeneratedColumns` vs `missingColumns`、急冻传 `activeFlightHandoff=true` 及解冻 `2.0 s` 静置回读 `ringMisSlots == 0 && staleLod0Slots == 0` 契约。
  - *不变量*：锁测独立 commit 实跑见红（12 run: 8 FAIL true red-lock, 4 PASS controls），不弱化任何既有 `FrameAuditJsonContractTest` / `Full512cSkySliceQuiescenceTest` / `Fine1mLruDowngradePreserves2mTerrainTest` 断言。
- [x] **M2.2 [单写者实装 + 耦合状态机 Fuzz]** 单写者串行修复 `CutSetMaskSolver` 列原子替换与后飞 `L0_LIVE` 淘汰策略（严格守住 `CutSetMaskSolver` / `VmaRegionArena` **净 `<= 0` LOC**），实装服务端区块存在态查询与 `FrameVramAuditAnalyzer` / `FreeCamExplorerCommand` 双口径拆分（2-Bounce 单槽收敛合入 `3169c8fc`，`npm run verify` + `replayTrace` 全绿）。
  - *不变量*：严禁放大生产 `CutSetSolverPacingState` `220 µs` 帧预算；`512c` + Full Overworld Y（`-4..19`）全量 Fuzz 零退化；`tools/E2aGateThresholds.java` 零修改。
  - *验证*：`npm run verify` + `ResidencyFuzzOracle` / `Full512cSkySliceQuiescenceTest` / `Fine1mLruDowngradePreserves2mTerrainTest` + `node ./scripts/run-gradle.mjs replayTrace`。
- [~] **M2.3 [实机 GPU 验真 + 终局冷审 + 零源码冷试吃]** 跑通 Lane-1 `gpuSmoke`、Lane-2 冷启动 `e2a-run --profile lod_streaming --auto-escalate --nonce <uuid>` + `verify-verdict --base 887120de` 与实机 `freecam-explore` 双口径回归（确认零孤儿 JVM）；随后切入全轨 `887120de..HEAD` 独立 6 轴冷审（`Gemini Neon (XHigh)`）与零源码黑盒 `visual-playtest`（`Gemini Neon (High)`），合流停在 HITL #4 待人类签字放行归档。
  - *验证*：`gpuSmoke` + `e2a-run` + `verify-verdict` + `freecam-explore` + 6 轴冷审 + 冷 `visual-playtest`（如仍在 `rdp-tcp#0`，按 `spec.md §4` 如实标注非 RDP Lane-4 `rtVoxelCP99Ms` 待本机复核）。

---
### Phase Checkpoints & Handoff Log
- **Track Init (`887120de`)**：HITL #2 双 A 拍板通过，雷达基线水位已写入 `kratos/tracks.md`，待启动 Phase 1 M1.1 独立冷红锁。
- **Phase 1 `[checkpoint: e53c52f0]`**：独立冷 `e2a-verifier`（Gemini Neon XHigh，Round 2）判 **Pass**。
  - 核心变更：新增无状态 `VclodPaletteIntegrityGuard`，全链路拦截 `palCount == 1 && vqCount > 0` 编解码/RMW/父级 LOD 2..4 rollup（含同页混杂象限拒绝元数据隔离与全 `[SENTINEL]` 异步不自旋），并在 `ClientFramePipeline` / `HeadlessMcaBakerMain` 强制开启 `requireMaterialPaletteAdapter=true`。
  - 净 LOC 守卫（`887120de -> e53c52f0`）：`VclodV5Codec` `-22L`、`VclodRegionDiskCache` `-21L`、`VclodPyramidDiskStore` `-5L`、`VclodPyramidPageFlusher` `-24L`（全数严格 `<= 0`）；禁改区与 `[red_lock: 7f6c082f]` 100% 完整。
  - 可重跑证据（`HEAD=e53c52f0`）：`verify_scope.py` exit `0` (`CLEAN`, `+131/-0` assertions)；`:voxelc-lod:test --rerun` exit `0` (`359/359`)；`:voxelc-adapter:test --rerun` + `contractTest` + `pmdBlocking*` + `spotlessCheck` exit `0` (`446/446`)；`replayTrace --rerun` exit `0` (`5/5`, `pageEncodeMs=2.414 <= 2.5 ms`)；`npm run radar:dup` exit `0` (`1.47% <= 1.5%`)；`npm run check:ledger` exit `0`。
  - 下阶段交接提示：`radar:dup` 余量仅 `0.03%`，Phase 2 需避免代码复制膨胀。
