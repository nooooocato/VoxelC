# Kratos Repo Micro-Kernel (`PROTOCOL.md`)

> 即使未装任何外部插件，遵循本页契约即可无缝接手并保持账本洁净。

## 1. 渐进加载漏斗（L0 -> L1 -> L2）
- **L0（每次必扫）**：本文件 + `tracks.md` + `decisions/ACTIVE.md`（扫标签/标题）+ `knowledge/index.md`（扫标签/标题）。
- **L1（按需点开）**：活跃 `tracks/<id>/{spec,plan}.md`、`BACKLOG.md`（记待办/待验证/开轨/归档时读）、命中知识卡与决策、`product.md`、`tech-stack.md` 及 `AGENTS.md` 挂接的专有 SOP（`kratos/guides/` 或 `.agents/skills/`）。`product-ambitions.md` 仅用于决策防焊死，**禁止当期抢跑**。
- **L2（日常不读）**：`archive/`（含 `archive/index.md`）与 `decisions/archive/`，仅排查旧否决回摆或考古时翻阅。

## 2. 三档任务分流 + 待办蓄水池
1. **Tiny Bypass**：1–2 文件局部小修或零契约机械同步（如跨文件内部重命名，不改对外 API/序列化键/运行时语义），直改、跑测试、提交，免开 Track。
2. **Spike**：目标模糊、物理上限或实测未知 → 在 `.work/spikes/<slug>/` 或独立分支锁定「1 问题 + 最小裁判」，**严禁建正式 Track 或写 `ACTIVE.md`**；实验代码丢弃，证伪路线落档 `decisions/archive/REJECTED-<slug>.md`。
3. **Track（统一正轨）**：明确大任务、重构或需签放弃清单的逻辑诉求互斥 → 落盘 `tracks/<slug>_YYYYMMDD/{spec,plan}.md`（含放弃清单）并登记 `tracks.md`。
   - **按需只读摸底（`recon`）**：边界清晰且已熟悉模块直接落盘；涉及陌生耦合、跨 `>=3` 模块、零命中知识卡或高品味敏感域，先只读摸底（`.work/recon.md`）再落盘与签放弃清单（重型规划后推荐清屏开新窗开工）。
- **待办蓄水池（`BACKLOG.md`，L1 按需）**：暂不开轨且不立即动手的近期缺陷、待开轨草案、待验证项或审查遗留，按 §4 以 1 行 1 项表格行记入 `BACKLOG.md`，不与 `tracks.md` 重叠，不塞纯远期空想。

## 3. 防翻烙饼急刹（命中即停机找人类校准）
- **短命决策 / 账本重刷**：48h 内 `>= 2` 次原生 `git revert` / 作废轨 / 推翻决策，或 `ACTIVE.md` / 同份 `spec.md` 48h 内重写 `>= 3` 次。
- **异常集中重刷**：源码热点 7 天频次远超本仓中位数且高频增删往返（`drift_radar.py` 报 `STAT_OUTLIER`，无脚本则查近 14 天 `git log`）。
- **否决回摆**：语义上重提 `decisions/archive/`（非 `GRADUATED-`）否决过的路线，且无证伪旧前提的新实测。
- **2-Fix 盲改**：同一状态机/并发竞态/渲染异常连修 2 轮未收敛 → 停堆布尔守卫补丁，先造确定性状态机/并发 Fuzz 或最小 `.voxelc-repro` / `.vctrace` 复现探针，或停机对齐状态转移表。

## 4. 执行、沟通与代谢契约

### 4.1 拍板防盲签（Double-Check）
- 请人类确认方案、终局验收、绕圈转向或不可逆回滚前，**顶层先给 10 秒看懂的大白话拍板面**：干完变什么 / 放弃或删什么 / 最大假设或风险。
- 待拍板分叉与规格未写死的 `[未定义 UB]` 须用真实场景讲清前因后果、各选项代价与直率推荐；顺手发现的 `[体验摩擦]` 拆开单列，不藏也不混入 Bug。
- **SHA、退出码、内部指标与详报路径统一下沉到下方附录**；新会话续推先简短回显当前进度与底线后直接开工。

### 4.2 TDD 与断言锁
- **基础纪律**：逻辑与契约走红绿 TDD，按持久模块/领域边界组织测试（禁按临时 Milestone 编号堆大杂烩），测外部行为少打 Mock（Vulkan FFI / Mixin 胶水用真实 `L3` GPU 通道验真，不造脆 Mock）。
- **高危独立红锁**：核心契约、安全、状态机、二进制 ABI 或高危渲染边界 Milestone 先由独立冷上下文（或前置红灯提交）产出**实跑真红灯**，单提纯测试/夹具非 merge commit `<red_sha>` 并在 `plan.md` 记 `[red_lock: <7-char-sha>]`（同会话降级标 `[DEGRADED: same-session red tests]`；**仅本活跃轨生效，不跨轨冻结**；`/swarm` 混合波与外环黑盒放飞细则见插件 `swarm-scheduler.md`）。
- **实现期只读与争议**：实现期对锁测文件只读（内测另建文件，禁改测试配置架空锁测）；疑锁测违背 `spec.md` 走 `[TEST_DISPUTE]` 交测试员或人类裁决（禁写手私改，修订保留旧锚点并追加新 `[red_lock]`）。
- **修 Bug 红绿铁律**：修业务 Bug（含 `Review Fixes` 与手测打回）须先写失败复现/契约测试（或 `.voxelc-repro` / `.vctrace` / `tools/scenarios/*.json` 断言）实跑见红再改码转绿（仅不影响交互可达性、操作语义、渲染契约与输出的纯排版/措辞/注释微调豁免），且不弱化旧断言。
- **合法减法与重构**：`spec.md` 明确退役旧路径（Zero Bonsai）同步删测，或合并为等价表驱动/参数化测试导致字面断言行净减但覆盖不倒退时，附说明（commit/`git notes`）交冷验核对放行——**禁为躲 `ASSERTION_DROP` 留僵尸测试或灌水假断言**。

### 4.3 实机 GPU 验证与绿灯精修
- **验证驱动隔离**：调试与验真代码严锁 dev-only `voxelc-debug-core` + `voxelc-debug-fabric` 及 `tools/`（发布 `voxelc.jar` 严守 `0 B` 泄漏、零全局装包、零生产测试后门）；新裁判落地可跑后立刻回写 §5。
- **实态断言、分域分级路由与四轨物理隔离（禁浅冒烟）**：变更面先跑 `npm run e2a:plan -- --base <sha>`（加 `--full` 可强制全量），按变更域（`OFFLINE` / `SHADER_OPTICS` / `STREAM1_ENTITY` / `LOD_STREAMING` / `SYNC_GRAPH` / `PERF_HOTPATH` / `FULL`）派发对应专项测试，避免非 LOD 改动陪跑全图飞图；专项失败时同通道传 `--auto-escalate` 原地扩跑全 5 场景，跨通道（VVL→`SyncVal`、VGPR/LocalMem→`e2a-live`）按输出 `escalation` 路标由调用方按单 GPU 槽顺序升级。签收时 `verify-verdict --base <sha>` 机械复核所跑 `profile` 是否覆盖实际 diff（无 `--base` 时仅放行 `fullMatrix`），严禁靠分域偷跑刷假绿灯。流式/LOD/驱逐/时序/生命周期改动须覆盖运动/状态迁移（`run-scenario` / `L1.5 replayTrace` / `e2a-run --profile full`）；性能签收严禁在 `runClientVvl` 或开 `VSync`/`maxFps` 下执行，必须走无 VVL `Lane 4`（`e2a-live` + `verify-verdict` 校验 `gitHead`/`dirtyDiffSha`/`nonce`/`teardownVerified`/`!perturbedByVvl`），且严禁 GC 扣除或 45 FPS 糊弄放行；证据落 `.work/` 前须脱敏。
- **绿灯精修（Shape & Fine）**：测试全绿后对照 `product.md` 削废码、清旧路径（Zero Bonsai），复跑门禁（`/swarm` 单轨模式下由写手在分片提交前自清，不另起独立精修波）。

### 4.4 提交、阶段冷验与终局停等
- **原子提交与交接**：Milestone 代码与 `plan.md` 合一提交（摘要附正文或 `git notes`；并行写手禁碰治理文件，由合流员提交代码后主线独立提交 `plan.md`）。每 Phase 末由独立冷上下文验真（涉真 GPU 必须派有执行能力的 `self` 子代理，严禁派只读 `research`），通过后在 `plan.md` 补交接快照、持久证据锚点（`HEAD` SHA、可重跑命令/退出码与 1 行摘要）与 `[checkpoint: <7-char-sha>]`（取已验代码 commit）并单独提交 `plan.md`（**不 `--amend` 已验代码 commit**）。
- **终局审查、零源码视觉试吃与前置手测**：中间 Phase 自动推进；Final Phase 门禁全绿后切入全轨 `<track_base>..HEAD` 冷 6 轴审查（契约与放弃清单 / Zero Bonsai / 边界与结构 / 正确并发与安全 / 品味 / 外部裁判反作弊），合流停等人类签字。
  - **视觉/交互黑盒试吃硬门禁**：涉渲染、着色器、LOD/流式或世界/资源包生命周期改动且未签试吃放弃清单时，须按 [visual-playtest.md](guides/visual-playtest.md) 实跑零源码黑盒视觉试吃（独立冷多模态 `self` 子代理真眼消化截图、仅回传三态纯文本摘要与报告路径，禁污染主会话缓存）；未跑（含 `SKIPPED`）严禁输出裸 `Pass`（判 `Blocked` 待补试吃或人类签免），已签免标 `Pass（未试吃：已签放弃清单）`。
  - 若签了 `L3` 放弃清单或人类要求前置手测，先过 Phase 冷验交人类手测（打回修复后须交还人类复测确认，或经其同意合并至终局签字）再进终局审查。
- **审前收尾与修复重停**：
  - 进终局停等前可先独立提交收净本轨零分叉确定性手尾（禁改契约/品味/分叉/锁测或轨外代码，轨外入 `BACKLOG` 候选），顶层人话交代、附录列明账与 SHA。
  - 收尾与审后修复须守 §4.2 红绿 TDD（先实跑失败复现测试并留红灯摘要再改码，高危契约变动锁 `[red_lock]`）；超出原 `spec.md` 的大改建议另开短轨，属原 `spec.md` 欠账禁正常完结归档（须追加正式 Phase 或标 `Superseded` 结转）；审后累计 `> 2` 轮或改动 `> 10` 文件（`verify_scope.py --review-fix` 报非阻塞 `REFLOW_REQUIRED`，或达重构体量）时提示回流正轨或另开后续轨。
  - 每次修复冷验须按分级口径（`MODE=delta|final-cumulative`）核对累计 `<first_review_HEAD>..HEAD`（防跨提交绕过 `[CONTRACT_MUTATION]`），刷新摘要与 `[checkpoint]` 后**停等签字**。
<!-- Provisional: 过夜/goal多轨[R]分支停泊、.work/morning-digest.md与未签字仅.work/drafts/待>=5条真实轨验真，连续5轨零触发即删 -->
- **过夜多轨停泊（`/goal` 无人值守）**：仅睡前已签 `spec.md` 与放弃清单的 Track 可动生产码；未签字想法只在基线分支跑只读 `recon` 并将草案落入 `.work/drafts/<slug>/`（禁写 `kratos/tracks/` 或 `tracks.md`），汇入 `.work/morning-digest.md`。每条已签轨独跑 `kratos/track/<id>` 分支与 `.work/<track_id>/`（开工先核 `.work/morning-digest.md` 与 `git branch --list "kratos/track/*"` 防重跑）；若签了需前置手测的 `L3` 放弃清单，在 Final Phase 冷验 + `[checkpoint]` 后即停泊晨报；其余过冷 6 轴审后须先提交 `tracks.md` `[R]` 与 `plan.md` 再切回基线，追加状态至 `.work/morning-digest.md`（禁自动归档或覆写共享 `product.md`/`tech-stack.md`；Root 触 `350K` 亦停排下轨并落部分晨报）。依赖链仅当前轨洁净 `Pass` 且零未决分叉/`[CONTRACT_MUTATION]`/`[未定义 UB]` 才从该分支续跑下轨。
- **宿主降级口径**：有独立子代理禁主动降级；确无子代理时终局审优先提示另开冷窗，确无法另开方可同会话代跑，并在报告顶部与 `plan.md` 均标 `[DEGRADED: same-session review]`（同会话红测的 `[DEGRADED: same-session red tests]` 同样须在终局报告顶层置顶）。

### 4.5 归档与代谢（须人类审阅最新终局报告后另轮放行，预授权无效，此前禁归档或清 `.work/`）
- **移档**：完结/废弃/替代轨移出 `tracks.md`、移入 `archive/<id>/` 并在 `archive/index.md` 补 1 行（停泊在 `kratos/track/<id>` 分支的轨先合回基线并合解 `tracks.md`；归档前补齐 `plan.md` 终局摘要与 `[DEGRADED]` 锚点；彻底废弃跳过现状覆写仅补 `REJECTED-`；部分交付接棒标 `Superseded` 保 `[Live]` 结转欠账、不标 `REJECTED-`）。
- **现状与资产沉淀**：产品能力或技术栈有变化时覆写 `product.md` 现状快照（**品味基线仅限人类编辑**）与 `tech-stack.md`（无变化免覆写）；沉淀结论/SOP/脚本至 `knowledge/`（每卡 `<= 80L`，支持 `anchors:`，仅 Touch-on-Use 刷新）、`guides/` 与 `scripts/`/`tools/`（跨项目通用资产提示毕业导出 Skill），清理 `.work/<track_id>/`（无其余停泊轨或草案时再清空 `.work/`）。
- **`ACTIVE.md`（默认 `<= 15`，Code Eats Prose）**：已入 CI 100% 机械拦截且报错自解释的规则移出归档为 `GRADUATED-<slug>.md`，不再抄回 `AGENTS.md`/`tech-stack.md`；自然过期直接删；仅实证死胡同存 `REJECTED-<slug>.md`；超上限先压缩或拆 L1 知识卡，确需扩容经人类拍板直调额度。
- **`BACKLOG.md`（L1 按需，1 行 1 项 Markdown 表格行，顶部标上限 `cap: 30`）**：升轨在建轨提交移出，Tiny Bypass 修完/过期直接删行留 Git 史（不计 `1–2 文件` 上限、禁留墓碑行），纯远期降级入 `product-ambitions.md`（`[Horizon]`）；由 `check-ledger.mjs` / `drift_radar.py` 机械计行，**`>= 80%` 或满额提醒人类清理、代谢或调高上限**（满额新增前先腾位或扩容）；禁并行写手直改或混入业务 Milestone 提交。

## 5. 本项目外部裁判命令（`L0`–`L4`）
<!-- 全套外部裁判已接通；变更面路由用 npm run e2a:plan -- --base <sha> -->
- `L0` 快速单测：`npm run check:ledger && node ./scripts/run-gradle.mjs fastTest && npm run test:scripts`
- `L1` 契约/边界：`node ./scripts/run-gradle.mjs contractTest`
- `L1.5` 无头仿真/外置裁判 *(可选；含 `2.5 ms` CPU 计时门禁，须独立运行，禁与全量并发测试抢核)*：`node ./scripts/run-gradle.mjs replayTrace`（单次构建后可亚秒直跑 `java --add-modules=jdk.incubator.vector @voxelc-debug-core/build/trace-classpath.argfile dev.voxelc.debug.core.trace.StreamingTraceCli`）
- `L2` 集成/静态分析/格式化：`npm run verify`（串联 `check:ledger` + `lint:js`〔`oxlint`〕+ `test:scripts` + `node ./scripts/run-gradle.mjs spotlessCheck check`〔`spotlessCheck` + `javac -Xlint -Werror` + `fastTest` + `contractTest` + `integrationTest` + `pmdBlockingMain`/`pmdBlockingClient`/`pmdBlockingTools`〕+ `radar:dup`〔10 模块+`tools/` 生产源 `jscpd <= 1.5%`〕）
- `L3` 实机/端到端黑盒 *(Lane 1/2/3，与 `L3-perf` 物理隔离；先跑 `npm run e2a:plan -- --base <sha>` 定域，加 `--full` 强制全量)*：`node ./scripts/run-gradle.mjs gpuSmoke`（Lane 1 无头真 GPU SyncVal+VVL+ISA）+ `npm run debug:cli -- e2a-run --profile <domain|full> --auto-escalate --nonce <uuid> && npm run e2a:verify-verdict -- build/reports/e2a/e2a_verdict.json --nonce <uuid> --base <sha>`（Lane 2 `runClientVvl` 视觉/时序/0-VVL；无 `--base` 仅放行 `full`）+ `node ./scripts/run-gradle.mjs :voxelc-adapter:runClientSyncVal "-Dvoxelc.automation=true"`（Lane 3 `VoxelC::*` SyncVal 同步冒险）
- `L3-perf` 纯净性能 *(Lane 4，物理隔离：VVL/DebugAllocator/VSync/FPS 上限全关)*：`npm run debug:cli -- e2a-live --mode warm --nonce <uuid> && npm run e2a:verify-verdict -- build/reports/e2a/e2a_live_verdict.json --nonce <uuid>`（诚实三态裁决 `PASS`/`FAIL`/`INCONCLUSIVE_HOST_NOISE`，阈值受 CI `[GATE-EDIT]` 守卫）
- `L4` 覆盖率/重复度/结构健康：`node ./scripts/run-gradle.mjs coverageReport repoAtlas && npm run radar:dup`（Tier-1 `> 80%` JaCoCo 覆盖率雷达 + `RenderGraph`/GPU 契约/Slang 导入/ArchUnit 环/PMD 热点/`>= 800L` 观察表 + 生产源 `jscpd <= 1.5%`）

**门禁契约**：
- **禁擅改**：未经拍板禁删改、弱化或降级已配 `§5` 为 `N/A`/`[TBD: bootstrap]`。
- **判 `Blocked`**：非纯文档轨 `L0`/`L1` 或未签放弃的涉实机渲染/流式/同步/视觉交互 `L3`（及未签免试吃）若缺失/`<cmd>`/`[TBD: bootstrap]`/裸或过期 `N/A`，判 `Blocked`（先补齐、补签 `L3`/试吃放弃或回滚）。
- **入非阻断盲区**：其余缺口（不含可选 `L1.5`/`L3-perf`）不阻断 `Pass`，须显式呈报并核查 `N/A (<reason>)` 是否过期。
