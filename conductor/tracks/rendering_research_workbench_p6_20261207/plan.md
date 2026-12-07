# Implementation Plan: Priority 6 — Scope-Capped Thin Rendering Research Workbench

## Phase 1: 冻结场景多帧 `RGBA32F` 渐进真值累积器与确定性微动轨迹连续采样（`voxelc-debug-*` & `VoxelCDebugCli`）
*Goal: 在纯开发态模块 `voxelc-debug-core` 与 `voxelc-debug-fabric` 中扩展 `Priority 0.5` 的 `ab-experiments` 目录契约，落地零稳态开销的场景冻结控制器、按需分配的 `RGBA32F` $N$-spp 在线均值渐进累积器（开箱即得 64x–256x SSAA 真值，并支持经 `Stage 3` `VirtualShaderOverlay` 临时挂载 1-spp 参考算子）以及 32 帧确定性相机轨迹连续采样，Java 侧零数学/频谱膨胀，正式版 `voxelc.jar` 保持 0 字节污染。*

- [ ] Task: 在 `voxelc-debug-core` 实现 Halton(2,3) 亚像素抖动序列、确定性微动轨迹生成器与 `RGBA32F` 落盘/元数据契约
  - [ ] 编写失败单测（`HaltonJitterSequenceTest`、`TrajectorySplinePresetTest`、`GroundTruthArtifactIoTest`）：验证 Halton(2,3) 序列在 `[-0.5, +0.5)` 像素域的均匀低差异覆盖与确定性可复现；验证 `slow_pan`（纯旋转零视差）、`subpixel_creep`（`0.05` 体素/帧亚像素蠕动）、`strafe_disocclusion`（前景边缘遮挡暴露）三条 32 帧相机轨迹位姿精确可重入；验证 `ground_truth_linear_rgba32f.bin` + `ground_truth_meta.json` 与 `sequence/` 帧快照读写校验
  - [ ] 在 `dev.voxelc.debug.core.research` 实现 `HaltonJitterGenerator`、`TrajectorySplinePreset` 与 `ResearchCaptureBundleIo`（职责单一的内聚组件）
- [ ] Task: 在 `voxelc-debug-fabric` 实现 `DeterministicSceneFreezeController`、`ProgressiveGroundTruthAccumulator`、`TrajectorySequenceCapturer` 并接入 `VoxelCDebugCli`
  - [ ] 编写失败单测与路由测试（`SceneFreezeRestoreSafetyTest`、`ProgressiveAccumulatorLifecycleTest`、`ResearchCliCommandsTest`）：验证冻结期间世界 Tick/昼夜角/天气/动态纹理相位严格锁定，且正常结束或中途异常均 100% 恢复现场；验证 `OBSERVER` 模式返回 `403 HUMAN_OBSERVER_LOCK`；验证临时 `--ref-overlay <path.slang>` 累积完成后自动卸载还原为当前生产管线且及时释放 `RGBA32F` 临时 `VkImage`（`0` VMA 残留）；验证 `VoxelCDebugCli.java` 新增 `accumulate-gt` 与 `capture-sequence` 参数解析
  - [ ] 在 `voxelc-debug-fabric` 实现冻结控制器、在线运行均值 `acc = mix(acc, sample, 1.0 / (i + 1))` 渐进累积与 32 帧轨迹连续采样端点，并升级 `tools/VoxelCDebugCli.java`
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `./gradlew build gpuSmoke` 与 8 模块 `npx jscpd < 3%`，确认正式发布 `voxelc.jar` 含 `0` 条 `dev/voxelc/debug` 类且无任何新增稳态堆分配

## Phase 2: 永久封顶的四大无状态 Python `.venv` 离线裁判（`tools/workbench/`）
*Goal: 在独立 `.venv`（`PYTHONPATH=.`，与 Gradle 零耦合）下构建职责内聚的无状态离线评估 CLI `python -m tools.workbench evaluate <exp_dir>`，按功能边界一次性交付且永久封顶于“空间感知+能量守恒、2D FFT 频谱、重投影时域闪烁/拖影、帕累托消融账本”四大通用裁判。*

- [ ] Task: 初始化 `.venv` 依赖清单并实现空间感知/能量守恒裁判（`referee_spatial.py`）与 2D FFT 频谱裁判（`referee_spectral.py`）
  - [ ] 激活 `.venv`（`.venv\Scripts\Activate.ps1` + `$env:PYTHONPATH = "."`），先用合成测试图像编写失败 `pytest` 单测（`test_spatial_and_spectral.py`）：构造 (a) 高斯过模糊图 vs 锐利微噪图（验证 PSNR 被模糊欺骗，而 `FLIP` 与 `highBandAttenuationDb` 准确惩罚过模糊）、(b) 能量整体偏暗 `-8%` 的非守恒图（验证 `globalMeanLumaDriftPct` 准确报警）、(c) 周期性棋盘格/摩尔纹伪影图（验证 2D FFT `gridHarmonicPeakDb` 与 `highFreqAliasingExcessDb` 显著检出）
  - [ ] 创建 `tools/workbench/requirements.txt`、`referee_spatial.py`（`flip-evaluator` 热力图 + 分深度带线性辐射度能量漂移）与 `referee_spectral.py`（Hann 窗 2D FFT 对数功率谱图 + 径向频率能量曲线）
- [ ] Task: 实现重投影时域稳定性裁判（`referee_temporal.py`）、帕累托消融账本裁判（`referee_pareto.py`）与统一 CLI 入口
  - [ ] 编写失败 `pytest` 单测（`test_temporal_and_pareto.py`）：构造 16 帧合成相机平移序列，验证静态表面奇偶帧闪烁触发 `temporalFlickerRms` 峰值、遮挡暴露区残留旧帧颜色触发 `ghostingResidualMean` 报警；构造多组 `(ms, VGPR, spill, FLIP, Flicker)` 实验点，验证 `spill > 0` 或 VVL 报错硬判 `HARD_REJECT`、全指标劣于基线判 `DOMINATED`、全指标不劣且至少一项严格提升判 `PARETO_DOMINANT`、耗时换画质判 `PARETO_TRADEOFF` 并输出边际交换比与 `ablation_log.jsonl`
  - [ ] 实现 `referee_temporal.py`、`referee_pareto.py` 与 `tools/workbench/__main__.py`（输出 `research_verdict.json`、`research_verdict.md` 及热力/频谱 PNG），严格坚守四大通用裁判职责边界（零具体渲染算法耦合）
- [ ] Task: Phase Verification & Checkpoint
  - [ ] 在 PowerShell 7 激活 `.venv`（`$env:PYTHONPATH = "."`）运行 `pytest tools/workbench/tests` 确认 `< 3s` 全绿，核查 `tools/workbench/` 各模块职责单一且无任何具体渲染算法耦合

## Phase 3: 免检一次性草稿区隔离（`research/scratch/`）、三套数学推导模板、毕业纪律与实机端到端验收
*Goal: 配置 `.gitignore` 与豁免边界，交付 `SymPy` / `SciPy` / `Z3` 三套即拷即用单文件草稿模板，确立“草稿阅后即焚 + 一页式 `ablation.md` 留火种”的毕业纪律，并在实机 `runClientVvl` 上跑通“真值累积 -> 轨迹采样 -> 四大裁判评估”的完整闭环。*

- [ ] Task: 配置 `research/scratch/` Git/CI 豁免隔离并编写 3 个免检数学参考模板与毕业规范
  - [ ] 更新 `.gitignore`（忽略 `.venv/` 与 `research/scratch/*`，仅保留 `!research/scratch/_recipes/` 与 `!research/scratch/README.md`），并验证在 `research/scratch/` 放入任意临时 `.py`/`.csv` 文件时 `git status`、`./gradlew repoAtlas build` 与 `npx jscpd` 均 100% 零感知
  - [ ] 在 `research/scratch/_recipes/` 编写并验证 3 个独立可运行单文件模板（精炼自包含、零框架封装）：
    1. `recipe_sympy_integral_cdf.py`（符号半球积分能量守恒校验、PDF/CDF 求逆与 Horner FMA 化简输出）
    2. `recipe_scipy_minimax_lut.py`（数值积分真值 -> Minimax 有理多项式 / 小 LUT 拟合 -> 直接打印 `.slang` 代码与 FP32/FP16 最大误差 $L_\infty$）
    3. `recipe_z3_fp16_bounds.py`（`Z3` / 区间算术证明保守包围盒/步进不等式在 FP16/FP32 定义域内零漏判、零除零 NaN）
  - [ ] 编写 `research/scratch/README.md`（明确禁止框架化及“一页式 `conductor/tracks/<track>/ablation.md` 最小复现公式 + 证伪死胡同清单”毕业协议），并在 `.agents/skills/voxelc-render-debug/SKILL.md` 增补科研工作台调用章节
- [ ] Task: Phase Verification & Live GPU End-to-End Sign-Off (Refer to `conductor/workflow.md`)
  - [ ] 在 `.venv` 下逐一运行 `research/scratch/_recipes/*.py` 验证 `< 2s` 正常输出 Slang 片段与误差证明
  - [ ] 运行 `./gradlew repoAtlas build gpuSmoke` 与 8 模块 `npx jscpd < 3%` 全绿，确认 `build/reports/atlas/large-files.md` 零新增告警
  - [ ] 启动实机 `./gradlew :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true"`，在 5-station testbench 执行 `accumulate-gt --spp 64` + `capture-sequence --preset subpixel_creep` + `.venv` `python -m tools.workbench evaluate`，核验 `research_verdict.md`、`flip_heatmap.png`、`fft_spectrum_diff.png`、`temporal_flicker_heatmap.png` 与 `ablation_log.jsonl` 完整产出且全程 `0` VVL 错误、`0` VMA 泄漏
