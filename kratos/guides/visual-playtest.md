# VoxelC Zero-Source Visual Playtest Guide

> 涉渲染、着色器、LOD/流式、光影 SDK、世界/维度或资源包生命周期改动，在终局签字前按需由独立冷 `playtester` 执行；**补充而非替代**确定性 `L3`（`gpuSmoke` / `e2a-run` / `runClientSyncVal`）与 `L3-perf`（`e2a-live`）。具体 CLI 细则见 [voxelc-render-debug](../../.agents/skills/voxelc-render-debug/SKILL.md)。

## 1. 隔离与硬红线
- **零源码、零剧透隔离**：须派具备执行与读图能力的独立冷子代理（`invoke_subagent` `self`，按模型档位选 Judge 档 / 多模态高档；**禁派只读代理，禁入编码/审校 `/swarm` 看板**）。仅向其提供 [product.md](../product.md)（特别是 §2 品味基线）、本轨 `spec.md` 的**目标/受影响视觉场景与放弃清单**及本指南——**不传实现源码、内部类设计、`git diff` 或引导性剧透**（如“重点看 X 是否已修好”）。
- **单 GPU 槽与零孤儿**：在独立 `IsDaemon: true` 任务中启动 `Lane 2`（`node ./scripts/run-gradle.mjs :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true"`）独占 `~/.voxelc/gpu-client.lock`，随后执行 `npm run debug:cli -- wait-ready --timeout 180` 等待世界收敛后再跑后续命令（严禁与另一客户端或 `L3-perf` 并发，也不要对已运行的 Lane 2 传 `run-scenario --launch`）。无论通过、失败还是超时，退场必须执行 `npm run debug:cli -- shutdown` 并核验 `teardownVerified: true`。
- **仓库只读与图文隔离**：严禁改动任何源码、测试或账本。`freecam-explore` 可用 `--out-dir` 直写报告目录；`compare` / `capture` / `watch` 默认输出到 `.gitignore` 的 `build/reports/agent-captures/` 并在 stdout JSON 返回路径，试吃员按 JSON 路径读取并将最终入选证据图复制到宿主会话产物目录（`<artifact_dir>/playtest-<track_id>/`）或回退 `.work/playtest/<run>/`（均不入库）。**全部截图须在 `playtester` 子代理内真眼消化**，只向主会话回传纯文本三态摘要与报告路径，防止多图打爆主会话缓存与 TTFT。
- **诚实降级**：桌面会话锁屏、无可用 GPU 或本轨已签视觉 `L3`/试吃放弃清单时，直接返回 `SKIPPED (<具体原因>)`，严禁凭日志脑补画面结论（按 `PROTOCOL.md §4.4`，活跃视觉轨未签试吃放弃清单时严禁输出裸 `Pass`，须判 `Blocked` 待补试吃或人类签免；已签免或只读审查入 HITL-4 盲区）。

## 2. 四类探索轴（按 `e2a-plan` 的 `playtestAxes` 定向裁剪，全量/LOD 轨全踩）
围绕本轨受影响区域组合（`SHADER_OPTICS` / `STREAM1_ENTITY` 优先轴 2+3 `["vanilla_compare","dynamic_transition"]`，`SYNC_GRAPH` 优先轴 3+4 `["dynamic_transition","adversarial_motion"]`，`LOD_STREAMING`/`FULL` 全 4 轴）：
1. **陌生冷飞与多视角剥皮（`freecam-explore`）**：
   ```powershell
   npm run debug:cli -- freecam-explore --seed random --stops 4 --speed-mps 75 --flight-sec 5 --out-dir .work/playtest/<run>/freecam
   ```
   自动飞未缓存冷区块并切 `[Frozen]+[FreeCam]` 拍全景（`panorama`）、低空近景（`closeup`）与地底仰视（`underside`），连带输出审计 `manifest.json`（含逐帧 `failureReasons`）。
2. **原版视觉对账（`compare --baseline vanilla`）**：在 `testbench`（构建时自动隔离远景 `.vclod5` 并在 `rollback` 恢复）、关键书签或问题机位执行 `npm run debug:cli -- compare --baseline vanilla --label pt_vanilla`，核验色偏、光照/AO、生物群系染色、半透明水/玻璃、Cutout 边缘与第一人称手对齐（若 `capture --hand` 返回 `handCaptured: false`，直接读取同响应的 `handCaptureReason` 定位前置条件）。
3. **动态状态迁移与真重启回读**：按需串联 `reload`（Slang 热重载）、`world` + `rollback`（放置/破坏/手持切换与回滚）、`cmd`（昼夜/天气/传送——**注意内置书签默认 `tickFreeze: true`，测雨效/天气过渡前需先解冻 tick**）；如需验证 `.vclod5` / `.ktx2` 跨重启加载无破损或残留鬼影，**不要在普通命令里串联会阻塞的 `restart --keep-alive`**，而是执行 `shutdown` → 在新的 `IsDaemon: true` 任务重起 Lane 2 → `wait-ready --timeout 180` 后回读同一机位。
4. **对抗运动与瞬态抓拍（`run-scenario` / `watch`）**：对流式/时序/LOD 改动补跑 Lane-2 VVL 安全的 `run-scenario seeded_fuzz_explore` 或 `run-scenario lod_visual_seam_oracles`（勿在 Lane 2 直接跑带无 VVL CPU-RT 硬门禁的 `cold_random_amplified_flight` 造成 VVL 误报），并用 `watch arm --preset anomaly` 抓单帧闪屏、转头空洞或延迟拖影。

## 3. 多图预筛漏斗（防 Token 爆炸与先验率谬误）
巡游产出 `> 6` 张截图时，严禁把全部原图一股脑塞进高档多模态推理：
1. **先读确定性清单筛疑帧**：解析 `manifest.json`（优先挑 `auditPassed == false` 及非空 `failureReasons`、`holePx > 0`、`moatPx > 0`、`missingCols > 0`、`blackSections > 0`、`ringMisSlots > 0`、`vvlErrors > 0`）与 `compare` 的 `diff_report.json`。
2. **成对抽帧真眼审视（先观察后判定）**：选出 **Top 3–5 最高嫌疑帧 + 1–2 张正常对照帧**（防只盯异常图产生误判）逐张真眼看图；先客观记录画面现象、审计指标与日志事实再归类三态，命中疑似渲染异常时，仅对问题像素追加 `xray` 或 `capture --view <mode>` 下钻取证，不直接翻源码猜因。

## 4. 三态交付（严禁二元 Pass/Fail 吞掉 UB）
报告正文（Markdown，人话表述；**每张关键截图必须用 `![说明](相对路径)` 语法就地内嵌**，落子目录时写 `![说明](<subdir>/01.png)`，即便主会话对纯文本回传要求列文件名，**报告正文仍须内嵌图片而非只列反引号文件名**）与回传主理人的纯文本摘要严格按三态物理分开：
- **`[真 Bug]`**：违背 [product.md](../product.md) 品味基线、`spec.md` 契约或显性渲染缺陷（空洞、黑块、撕裂、色偏、闪屏、VVL 报错、重启丢盘/崩端），附复现命令/种子/坐标与 `![说明](相对路径)` 内嵌截图。
- **`[未定义 UB]`**（待人类拍板）：规格未写死或观感模棱两可之处（如远处 LOD 混合边界过渡策略、极端俯仰裁切观感），用玩家视角讲清「飞到哪/做了啥 → 看到啥 → 两种处理各啥取舍」。
- **`[体验摩擦]`**：不阻塞签字的视觉/体感微瑕（如冷飞加载节奏、切换瞬时卡顿感），单列进 HITL-4 供人类决定顺手修或记 [BACKLOG.md](../BACKLOG.md)。
