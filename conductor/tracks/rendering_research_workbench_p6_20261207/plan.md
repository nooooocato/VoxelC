# Implementation Plan: Priority 6 (P6) — Scope-Capped Rendering Research Workbench & Secondary-Ray `4×4×4` 64-Tree Brickmap

## Phase 1: 冻结场景多帧 `RGBA32F` 渐进真值累积器与确定性微动轨迹连续采样（`voxelc-debug-*` & `VoxelCDebugCli`，`FR-1`）
*Goal: 在纯开发态模块 `voxelc-debug-core` 与 `voxelc-debug-fabric` 中落地独立自包含的场景冻结控制器、按需分配的 `RGBA32F` $N$-spp 在线均值渐进累积器（开箱即得 64x–256x SSAA 真值，并支持经 `Stage 3` `SlangOperatorGlueGenerator.mountReferenceOverlay` 临时挂载 1-spp 参考算子）以及 32 帧确定性相机轨迹连续采样落盘至 `build/reports/ab-experiments/<id>/`，Java 侧零数学/频谱膨胀，正式版 `voxelc.jar` 保持 0 字节污染。*

- [ ] Task: 在 `voxelc-debug-core` 实现 Halton(2,3) 亚像素抖动序列、确定性微动轨迹生成器与 `RGBA32F` 落盘/元数据契约
  - [ ] 编写失败单测（`HaltonJitterSequenceTest`、`TrajectorySplinePresetTest`、`GroundTruthArtifactIoTest`）：验证 Halton(2,3) 序列在 `[-0.5, +0.5)` 像素域的均匀低差异覆盖与确定性可复现；验证 `slow_pan`（纯旋转零视差）、`subpixel_creep`（`0.05` 体素/帧亚像素蠕动）、`strafe_disocclusion`（前景边缘遮挡暴露）三条 32 帧相机轨迹位姿精确可重入；验证 `ground_truth_linear_rgba32f.bin` + `ground_truth_meta.json` 与 `sequence/` 帧快照读写校验
  - [ ] 在 `dev.voxelc.debug.core.research` 实现 `HaltonJitterGenerator`、`TrajectorySplinePreset` 与 `ResearchCaptureBundleIo`（职责单一的内聚组件）
- [ ] Task: 在 `voxelc-debug-fabric` 实现 `DeterministicSceneFreezeController`、`ProgressiveGroundTruthAccumulator`、`TrajectorySequenceCapturer` 并接入 `VoxelCDebugCli`
  - [ ] 编写失败单测与路由测试（`SceneFreezeRestoreSafetyTest`、`ProgressiveAccumulatorLifecycleTest`、`ResearchCliCommandsTest`）：验证冻结期间世界 Tick/昼夜角/天气/动态纹理相位严格锁定，且正常结束或中途异常均经自包含 `try/finally` 100% 恢复现场；验证临时 `--ref-overlay <path.slang>` 累积完成后自动卸载还原为当前生产管线且及时释放 `RGBA32F` 临时 `VkImage`（`0` VMA 残留）；验证 `VoxelCDebugCli.java` 新增 `accumulate-gt` 与 `capture-sequence` 参数解析
  - [ ] 在 `voxelc-debug-fabric` 实现冻结控制器、在线运行均值 `acc = mix(acc, sample, 1.0 / (i + 1))` 渐进累积与 32 帧轨迹连续采样端点，并升级 `tools/VoxelCDebugCli.java`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build gpuSmoke` 与 10 模块 `npx jscpd < 3%`，确认正式发布 `voxelc.jar` 含 `0` 条 `dev/voxelc/debug` 类且无任何新增稳态堆分配

## Phase 2: 永久封顶的四大无状态 Python `.venv` 离线裁判（`tools/workbench/`）
*Goal: 在独立 `.venv`（`PYTHONPATH=.`，与 Gradle 零耦合）下构建职责内聚的无状态离线评估 CLI `python -m tools.workbench evaluate <exp_dir>`，按功能边界一次性交付且永久封顶于“空间感知+能量守恒、2D FFT 频谱、重投影时域闪烁/拖影、帕累托消融账本”四大通用裁判。*

- [ ] Task: 初始化 `.venv` 依赖清单并实现空间感知/能量守恒裁判（`referee_spatial.py`）与 2D FFT 频谱裁判（`referee_spectral.py`）
  - [ ] 激活 `.venv`（`.venv\Scripts\Activate.ps1` + `$env:PYTHONPATH = "."`），先用合成测试图像编写失败 `pytest` 单测（`test_spatial_and_spectral.py`）：构造 (a) 高斯过模糊图 vs 锐利微噪图（验证 PSNR 被模糊欺骗，而 `FLIP` 与 `highBandAttenuationDb` 准确惩罚过模糊）、(b) 能量整体偏暗 `-8%` 的非守恒图（验证 `globalMeanLumaDriftPct` 准确报警）、(c) 周期性棋盘格/摩尔纹伪影图（验证 2D FFT `gridHarmonicPeakDb` 与 `highFreqAliasingExcessDb` 显著检出）
  - [ ] 创建 `tools/workbench/requirements.txt`、`referee_spatial.py`（`flip-evaluator` 热力图 + 分深度带线性辐射度能量漂移）与 `referee_spectral.py`（Hann 窗 2D FFT 对数功率谱图 + 径向频率能量曲线）
- [ ] Task: 实现重投影时域稳定性裁判（`referee_temporal.py`）、帕累托消融账本裁判（`referee_pareto.py`）与统一 CLI 入口
  - [ ] 编写失败 `pytest` 单测（`test_temporal_and_pareto.py`）：构造 16 帧合成相机平移序列，验证静态表面奇偶帧闪烁触发 `temporalFlickerRms` 峰值、遮挡暴露区残留旧帧颜色触发 `ghostingResidualMean` 报警；构造多组 `(ms, VGPR, spill, FLIP, Flicker)` 实验点，验证 `spill > 0` 或 VVL 报错硬判 `HARD_REJECT`、全指标劣于基线判 `DOMINATED`、全指标不劣且至少一项严格提升判 `PARETO_DOMINANT`、耗时换画质判 `PARETO_TRADEOFF` 并输出边际交换比与 `ablation_log.jsonl`
  - [ ] 实现 `referee_temporal.py`、`referee_pareto.py`、`tools/workbench/cli.py` 与 `tools/workbench/__main__.py`（输出 `research_verdict.json`、`research_verdict.md` 及热力/频谱 PNG），严格坚守四大通用裁判职责边界（零具体渲染算法耦合）
- [ ] Task: Phase Verification & Checkpoint
  - [ ] 在 PowerShell 7 激活 `.venv`（`$env:PYTHONPATH = "."`）运行 `pytest tools/workbench/tests` 确认 `< 3s` 全绿，核查 `tools/workbench/` 各模块职责单一且无任何具体渲染算法耦合

## Phase 3: 按需激活的次级光线 `4×4×4` 64-Tree Brickmap（零拷贝继承 `U1` `long[64]`，`FR-4`）
*Goal: 在绝不动摇 `VisBuffer64` 主光栅（Pack-0 维持 `0 B / 0 VGPR`）的前提下，零拷贝复用 `U1` `SectionExtractScratch` 既有的 `long[64]` + `nonEmpty64/fullSolid64` 64-tree 掩码，于 `api/voxelc_api.slang` 暴露无栈位运算次级光线追踪 `voxelcTraceVoxelShadow` / `voxelcTraceVoxelRay`。*

- [ ] Task: 实现 `usesSecondaryBrickmap` 按需显存池与 `U1` `long[64]` 零拷贝上传管线（`voxelc-core`）
  - [ ] 编写失败 L0/L1/L2 测试（`SecondaryBrickmapPoolContractTest`、`BrickmapZeroCopyUploadTest`）验证：(a) `usesSecondaryBrickmap == false`（Pack-0）时分配 `0 B` 显存、`0` 上传、`+0` VGPR；(b) 开启后直接零拷贝序列化 `SectionExtractScratch` 的 `long[64]` (`512 B`) + `nonEmpty64/fullSolid64` 2 级根掩码，且在区块破坏/卸载时经 `VulkanSync2` 安全更新无残留
  - [ ] 实现按需 Brickmap 池管理、`kEnableSecondaryBrickmap` 特化常量与上传桥接
- [ ] Task: 在 `api/voxelc_api.slang` 实现无栈 2 级 `64`-Tree 次级光线求交（`voxelcTraceVoxelShadow` / `voxelcTraceVoxelRay`）并与 `voxelcConeTraceShadow` 无缝交接
  - [ ] 编写失败 L1 着色器契约与 GPU 冒烟测试（`BrickmapSecondaryRayShaderTest`、`ShaderStaticMetricsReportTest`）断言：无栈 64-bit 位运算遍历保持 `Local Memory == 0 B` 与 `0/0` spill，精确命中 `1 m` 体素接触硬阴影并在超出 `R_brickmap` 后平滑移交 `uClipmapVolume3D` `voxelcConeTraceShadow`
  - [ ] 实现 `common/brickmap_trace.slang` 并导出窄门面 `voxelcTraceVoxelShadow` / `voxelcTraceVoxelRay`，验证 `./gradlew contractTest gpuSmoke` 通过

## Phase 4: 免检草稿区隔离核验（`research/scratch/`）、技能文档接线与 4-Lane 端到端实机签收（`FR-3`）
*Goal: 核验仓库已落地的 `research/scratch/` 3 套数学模板与 `tools/workbench/` 的 Git/CI 豁免边界，将科研工作台接入技能文档，并在实机完成“Brickmap 1-spp 参考真值累积 -> 轨迹采样 -> 四大裁判评估”的 4-Lane 闭环签收。*

- [ ] Task: 核验 `research/scratch/` 与 `tools/workbench/` 豁免隔离并更新毕业规范与技能文档
  - [ ] 核验 `.gitignore`（忽略 `.venv/` 与 `research/scratch/*`，保留 `!research/scratch/_recipes/` 与 `!research/scratch/README.md`），确认向 `research/scratch/` 放入临时文件及新增 `tools/workbench/` 时 `./gradlew repoAtlas build`、PMD 与 10 模块 `npx jscpd` 均 100% 零越界扫描
  - [ ] 在 `.venv` 下逐一运行仓库已落地的 3 个单文件模板（`recipe_sympy_integral_horner.py`、`recipe_scipy_minimax_lut.py`、`recipe_z3_fp16_bounds.py`）验证 `< 2s` 正常输出 Slang 片段与误差证明
  - [ ] 在 `research/scratch/README.md` 与 `.agents/skills/voxelc-render-debug/SKILL.md` 增补 `accumulate-gt` / `capture-sequence` / `python -m tools.workbench evaluate` 与 `voxelcTraceVoxel*` 参考算子闭环调用章节
- [ ] Task: Full 4-Lane Real-GPU End-to-End Verification & Sign-Off (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build`、10 模块 `npx jscpd < 3%`、`./gradlew repoAtlas`、`./gradlew coverageReport`、Lane-1 `./gradlew gpuSmoke` 与 Lane-3 `runClientSyncVal`（`0` `SYNC-*`），确认正式版 `voxelc.jar` `0 B` 调试泄漏且 Pack-0 `0 B` Brickmap 开销
  - [ ] 启动 Lane-2 `./gradlew :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true"`（及 Lane-4 `e2a-live` 稳态开销核验），在 testbench 挂载 1-spp Brickmap 参考算子执行 `accumulate-gt --spp 64 --ref-overlay ...` + `capture-sequence --preset subpixel_creep` + `.venv` `python -m tools.workbench evaluate`，核验 `research_verdict.md`（4 档判定）、`flip_heatmap.png`、`fft_spectrum_diff.png`、`temporal_flicker_heatmap.png` 与 `ablation_log.jsonl` 完整产出且全程 `0` VVL 错误、`0` VMA 泄漏，提交用户签收
