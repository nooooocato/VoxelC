# Specification: Priority 6 (P6) — Scope-Capped Rendering Research Workbench & On-Demand Secondary-Ray `4×4×4` 64-Tree Brickmap

**Track ID:** `rendering_research_workbench_p6_20261207`  
**Track Type:** Feature (On-Demand AI-Native Rendering Research Referee Infrastructure, Pack-Gated Secondary-Ray `4×4×4` 64-Tree Brickmap & Anti-Bloat Scratchpad Protocol)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-04]`, `[DEC-20261210-02]`, `[DEC-20261217-01]` in [ACTIVE.md](../../decisions/ACTIVE.md) *(with archived foundation contracts `DEC-20261207-03` & `DEC-20261210-01`, decoupled 100% from dropped `P0.5`)*  
**Prerequisite Baseline:** `agent_closed_loop_debug_harness_20261206` (`P0` `VoxelCDebugCli` + `/api/shader-isa` + `/api/metrics`), `Track L-4` & `Track U4` (`LOD 0..4` nested monotone pyramid + `U1` `SectionExtractScratch` `long[64]` `4×4×4` 64-tree IR + Tier-A KTX2 `BC7/BC4` + FRAPI/CTM), `stage2_temporal_substrate_and_light_cache_20261206` (`uTemporal` jitter/salt), `stage3_shader_operator_fusion_20261207` (`CanvasSurface` LayerStack & `SlangOperatorGlueGenerator.mountReferenceOverlay` over `voxelc-shader-compiler`'s `VirtualShaderOverlay`), and `Track U3.5` (`Stream 3` `LOD 5..7` smooth horizon)  
**Priority:** **Deferred On-Demand (Post-`Stage 3` / `U3.5` Gateway)** — Activated after `Stage 3` & `Track U3.5` complete per `[DEC-20261210-02]` when stochastic Cone-Traced / Secondary-Ray GI, contact-hardening shadows, TSR, or multi-scattering breakthrough tracks begin.

---

## 1. Overview & Anti-Bloat Constitution

While `Priority 0` (`VoxelCDebugCli`) equips VoxelC with an engineering-grade deterministic microscope (`xray`, `stage_strip`, live Driver ISA, GPU pass timings, and single-frame `PSNR/MAE` diffing), surpassing state-of-the-art stochastic/temporal rendering papers (Cone-Traced GI, soft shadows, AA/TSR, atmospheric scattering) requires **ground-truth physical references**, **perceptual/spectral/temporal referees**, and **symbolic/numerical math derivation**.

To prevent the research workbench itself from bloating into a high-maintenance framework or "second rendering engine" (Core Law #5: *Zero Architectural Bonsai*), this track enforces a strict **Two-Tier Isolation & Hard Scope Ceiling**:

1. **Pure Disk-Directory Contract Between Java Capture & Offline Python `.venv` Referees**:
   - **Java Side (`voxelc-debug-core` + `voxelc-debug-fabric` + `tools/VoxelCDebugCli.java`)** owns **only deterministic GPU capture and disk persistence** into `build/reports/ab-experiments/<id>/`. Zero FFT, FLIP, or curve-fitting logic is written in Java; zero Python tasks are coupled into Gradle builds.
   - **Python Side (`tools/workbench/` running in project `.venv` with `PYTHONPATH=.`)** is a **stateless offline file-in / JSON+PNG-out CLI** (`python -m tools.workbench evaluate <exp_dir>`) with zero network daemons, zero live client mutations, and a **permanent hard scope cap of 4 universal referees**.
2. **Universal Progressive `RGBA32F` Accumulator + On-Demand Slang Reference Operators**:
   - Instead of building a monolithic path tracer in the workbench, `voxelc-debug-*` provides only a lightweight **scene-freeze + $N$-frame (`64..4096` spp) `RGBA32F` progressive running-mean accumulator** feeding `uTemporal` sub-pixel jitter and sample indices.
   - With zero extra shaders, it yields **64x–256x SSAA geometric/filtering Ground Truth** out of the box; when a future algorithm track (e.g., Voxel GI or Atmosphere) requires an unbiased physical reference, that track temporarily mounts a concise 1-spp Slang Reference Operator via `Stage 3`'s dev-only `SlangOperatorGlueGenerator.mountReferenceOverlay(...)` hook (backed by `voxelc-shader-compiler`'s in-memory `VirtualShaderOverlay`, consuming `FR-4`'s `4×4×4` 64-tree Brickmap for exact near-field voxel hits).
3. **Pack-Gated Secondary-Ray `4×4×4` 64-Tree Brickmap (`FR-4`, Zero-Copy Inheriting `U1`'s `long[64]`)**:
   - Primary visibility remains strictly `VisBuffer64` (`[DEC-20261210-01]` rejects primary 64-tree raytracing). Instead, `P6` exposes an on-demand **secondary-ray `4×4×4` 64-tree Brickmap** (`voxelcTraceVoxelRay` / `voxelcTraceVoxelShadow` in `api/voxelc_api.slang`) inheriting `Track U1` `SectionExtractScratch`'s `long[64]` (`512 B/section`) + `long nonEmpty64, fullSolid64` verbatim (`0 B` VRAM, `0` uploads, and `0` VGPRs when unused by Pack-0 / cone-only packs).
4. **Git-Ignored Ephemeral Math Scratchpad (`research/scratch/`, Already Seeded in Repo) & 1-Page `ablation.md` Graduation Rule**:
   - Symbolic calculus (`SymPy`), minimax/LUT curve fitting (`SciPy`), and FP16/interval boundary proofs (`Z3` / `mpmath`) are **strictly banned from being wrapped into a reusable framework**.
   - They exist solely as `.venv` packages (`research/requirements-math.txt`) + the 3 self-contained starter recipes already landed under `research/scratch/_recipes/`. All working files under `research/scratch/` remain **git-ignored** and **100% exempt** from Gradle, PMD, `jscpd`, and `repoAtlas`.
   - Winning research graduates into VoxelC exclusively as (a) clean production `.slang` operators + standard `contractTest`/`.voxelc-repro` tests, and (b) a 1-page `conductor/tracks/<algo_track>/ablation.md` preserving the 15–30 line reproducible formula/LUT generator snippet, Pareto metrics table, and **Dead-End Ledger** (falsified hypotheses and root causes).

---

## 2. Functional Requirements

### FR-1: Deterministic Progressive `RGBA32F` Ground-Truth Accumulator & Micro-Trajectory Sequence Capture (`voxelc-debug-*` & `VoxelCDebugCli`)
- **Scene Freeze Lock (`DeterministicSceneFreezeController` in `voxelc-debug-fabric`, Self-Contained Zero-`P0.5` Coupling)**:
  - Temporarily freezes client tick progression, day/night celestial angle, weather particles, animated texture phase ticks, and camera jitter drift while preserving deterministic `uTemporal` sample-index stepping (`0..N-1`), restoring captured pre-freeze client state cleanly via self-contained `try/finally` upon completion or abort.
- **Progressive `RGBA32F` Ground-Truth Accumulator (`ProgressiveGroundTruthAccumulator` in `voxelc-debug-core` + `voxelc-debug-fabric`)**:
  - CLI entrypoint: `java tools/VoxelCDebugCli.java accumulate-gt --exp <id> --spp <64..4096> [--jitter halton23|none] [--ref-overlay <path.slang>]`.
  - Allocates a cold-path dev-only `VK_FORMAT_R32G32B32A32_SFLOAT` accumulation image on demand (freed immediately after readback; `0 B` steady-state VRAM overhead).
  - Steps `sampleIndex = 0..spp-1` using low-discrepancy Halton(2,3) sub-pixel offsets in `uTemporal.jitterAndPrevJitter` and increments sample salt in `uTemporal`, blending linear radiance via numerically stable online mean `acc = mix(acc, linearSample, 1.0 / float(sampleIndex + 1))`.
  - Optionally mounts `--ref-overlay <path.slang>` through `Stage 3`'s `SlangOperatorGlueGenerator.mountReferenceOverlay(...)` (`dev.voxelc.compiler.api.VirtualShaderOverlay`) for unbiased 1-spp Monte Carlo / Brickmap raymarching reference evaluation, reverting automatically to the active production pipeline after readback.
  - Writes `ground_truth_linear_rgba32f.bin`, tonemapped/sRGB `ground_truth.png`, and `ground_truth_meta.json` (`spp`, `jitterMode`, `overlayHash`, `pose`, `viewport`) into `build/reports/ab-experiments/<id>/`.
- **Deterministic Micro-Trajectory Temporal Sequence Capture (`TrajectorySequenceCapturer`)**:
  - CLI entrypoint: `java tools/VoxelCDebugCli.java capture-sequence --exp <id> --preset <slow_pan|subpixel_creep|strafe_disocclusion> [--frames 32]`.
  - Steps the frozen scene along a mathematically exact, repeatable 32-frame camera spline (`slow_pan` pure rotation, `subpixel_creep` `0.05` voxel/frame aliasing stress test, `strafe_disocclusion` foreground-edge reveal), exporting consecutive `sequence/frame_000.png..frame_031.png`, per-frame `R32_SFLOAT` depth + `TemporalUniforms` (`176B`) snapshots into `build/reports/ab-experiments/<id>/sequence/`.

### FR-2: Scope-Capped Stateless Python `.venv` Referee CLI (`tools/workbench/`)
- **Environment & Hard Ceiling**:
  - Standard Windows PowerShell 7 `.venv` bootstrap (`tools/workbench/requirements.txt` pinning `numpy`, `scipy`, `sympy`, `mpmath`, `z3-solver`, `flip-evaluator`, `Pillow`), invoked after `.venv\Scripts\Activate.ps1` with `$env:PYTHONPATH = "."` as `python -m tools.workbench evaluate <exp_dir> [--baseline-gt]`.
  - **Hard Functional Scope Cap**: `tools/workbench/` is permanently restricted to the **4 stateless universal referees** below (cohesive, single-purpose Python modules with zero GUI, zero web servers, and zero rendering-topic-specific math).
- **The Four Universal Stateless Referees**:
  1. **Spatial Perceptual & Energy Conservation Referee (`referee_spatial.py`)**:
     - Computes NVIDIA **LDR/HDR-FLIP** (`mean`, `median`, `p95`, `max`) against `ground_truth.png` (or pinned A/B baseline) and writes `flip_heatmap.png`.
     - Computes **Zoned Radiance Energy Drift** (`globalMeanLumaDriftPct` and near/mid/far depth-band energy ratio against `ground_truth_linear_rgba32f.bin`) to catch non-conserving BRDFs, dark-edge AO over-occlusion, or glowing filter leaks.
  2. **2D FFT Spectral Referee (`referee_spectral.py`)**:
     - Computes Hann-windowed 2D FFT log-power spectral density (`fft_spectrum_diff.png`) and radially averaged 1D frequency power curves comparing Candidate vs Ground Truth.
     - Emits quantitative `highFreqAliasingExcessDb` (moiré / undersampling spikes), `gridHarmonicPeakDb` (structured tile/denoiser lattice artifacts), and `highBandAttenuationDb` (over-blurring metric where PSNR falsely looks good).
  3. **Temporal Stability Referee (`referee_temporal.py`)**:
     - Consumes `sequence/` frames + exact `TemporalUniforms` camera matrices and `R32_SFLOAT` depth to warp frame $t-1 \to t$ on static surfaces.
     - Emits `temporalFlickerRms` / `p95` (high-frequency shimmering on valid reprojected pixels) and `disocclusionLagFrames` / `ghostingResidualMean` (trailing artifacts behind moving disocclusion edges) plus `temporal_flicker_heatmap.png`.
  4. **Pareto Dominance & Ablation Verdict Ledger (`referee_pareto.py`)**:
     - Joins `P0` telemetry / experiment metrics (`metrics_summary.json`: `worldTotalMedianMs`, target pass `medianMs`/`sharePct`, `DriverIsaMetrics` VGPRs, `0/0` spills, occupancy %) with the 3 quality referees above into `research_verdict.json` and human/LLM-readable `research_verdict.md`.
     - Classifies candidate against baseline / frontier points in `build/reports/ab-experiments/ablation_log.jsonl` into 4 explicit verdicts:
       - **`HARD_REJECT`**: Any new VVL/SyncVal error, any register spill (`spill > 0`), `Local Memory > 0 B`, or energy conservation drift breaching threshold.
       - **`DOMINATED`**: Valid/safe run that is worse than or equal to baseline across all quality & cost axes with strict regression on at least one axis.
       - **`PARETO_DOMINANT`**: Improves or holds constant all cost (`ms`, `VGPR`) and quality (`FLIP`, `Flicker`, `Spectral`) axes with strict gain on at least one axis.
       - **`PARETO_TRADEOFF`**: Improves quality at nonzero GPU cost (or vice versa), explicitly reporting marginal exchange ratios (e.g., `ΔFLIP per +0.10 ms` and `ΔVGPR`) to prevent low-ROI bloat.

### FR-3: Exempt Math Scratchpad (`research/scratch/` Verification) & Graduation Protocol
- **Git & CI Quarantine Verification**:
  - Verify `.gitignore` (`research/scratch/*`, `!research/scratch/_recipes/`, `!research/scratch/README.md`, `.venv/`) and confirm `build.gradle`, PMD, `npx jscpd`, and `tools/RepoAtlasIndex.java` scan strictly the 10 Java/Slang modules and never traverse `research/scratch/` or `tools/workbench/`.
- **Three Landed Starter Recipes (`research/scratch/_recipes/`, already present alongside `research/requirements-math.txt` & `research/scratch/README.md`)**:
  1. `recipe_sympy_integral_horner.py`: Symbolic normalization check ($\int_{\Omega} f(\omega)\,d\omega \le 1$), analytic PDF/CDF / integral derivation, and Horner-form FMA expression emitter.
  2. `recipe_scipy_minimax_lut.py`: `SciPy` minimax / rational polynomial / small-LUT fitter against exact numerical quadrature, outputting ready-to-paste Slang constants and exact $L_\infty$ / relative error bounds across FP32 and simulated FP16.
  3. `recipe_z3_fp16_bounds.py`: `Z3` / `mpmath` interval & IEEE-754 half/float bit-level verifier proving zero division-by-zero, zero NaN/Inf, and conservative inequality preservation (e.g., zero false-negative culling / raymarch self-intersection).
- **Mandatory Graduation Protocol (`research/scratch/README.md` & `.agents/skills/voxelc-render-debug/SKILL.md` Update)**:
  - Ensure `research/scratch/README.md` and `.agents/skills/voxelc-render-debug/SKILL.md` document the workbench CLI (`accumulate-gt`, `capture-sequence`, `python -m tools.workbench evaluate`) and the binding graduation rule: scratch scripts remain disposable; graduating an algorithm requires only (1) production `.slang` operator + `contractTest` / `.voxelc-repro` parity test, and (2) `conductor/tracks/<track_id>/ablation.md` capturing the minimal reproducible 15–30 line formula/LUT snippet, Pareto table, and **Dead-End Ledger**.

### FR-4: Pack-Gated Secondary-Ray `4×4×4` 64-Tree Brickmap (`[DEC-20261210-02]`, Zero-Copy Inheriting `U1`'s `long[64]`)
- **Zero-Copy Host-to-GPU Extraction & Zero Pack-0 Overhead**:
  - Directly consume `Track U1` `SectionExtractScratch`'s already-computed `long[64]` (`512 B/section` `4×4×4` 64-tree voxel occupancy) + `long nonEmpty64, fullSolid64` (`16 B` 2-level root mask = `528 B` or aligned `512 B + 16 B` header/meta) for near-field live `LOD 0` sections within configurable `R_brickmap` (`<= 8..16c`, `<= 16–32 MiB` VRAM).
  - Strictly gated on `activePack.usesSecondaryBrickmap == true` (or dev `--ref-overlay` GT accumulation) via `[[vk::constant_id]] kEnableSecondaryBrickmap`: **`0 B` VRAM, `0` staging uploads, and `0` VGPRs when disabled in Pack-0 or cone-only packs**. Primary visibility stays `100%` `VisBuffer64` (`0` primary raytracing).
- **Stackless Bitwise `64`-Tree Secondary-Ray SDK (`api/voxelc_api.slang`)**:
  - Expose `voxelcTraceVoxelShadow(camRelOrigin, rayDir, maxDistMeters)` and `voxelcTraceVoxelRay(camRelOrigin, rayDir, maxDistMeters, outHit)` using stackless 64-bit `firstbithigh`/`firstbitlow` (`tzcnt`/`lzcnt`) 2-level `64`-tree traversal (`0 B` `Local Memory`, `0/0` spills) for sub-voxel contact-hardening shadows, sharp specular occlusion, and unbiased 1-spp `--ref-overlay` GI ground-truth references, handing off cleanly beyond `R_brickmap` to `Stage 3`'s `voxelcConeTrace*` (`uClipmapVolume3D`) and `U3.5`'s `voxelcSampleHorizonShadow`.

---

## 3. Non-Functional Requirements & Architectural Guardrails
1. **Zero Release JAR & Hot-Path Footprint**:
   - `0` bytes added to release `voxelc.jar`; `0 B` steady-state VRAM or per-frame heap allocation when progressive accumulation / sequence capture is idle.
   - Zero modifications to frozen `std430` GPU struct layouts (`v2_types.slang`, `FrameUniforms`, `TemporalUniforms`, `SectionMeta`).
2. **Strict Functional Anti-Bloat Cap on `tools/workbench/`**:
   - `tools/workbench/` is bounded strictly by functional responsibility (`__main__.py` + `cli.py` + 4 stateless referee modules, no artificial hard line-count cap; Java/Slang modules observe `AGENTS.md`'s `>= 800`-line soft review radar in `build/reports/atlas/large-files.md`), with self-contained synthetic-image pytest unit tests (`tools/workbench/tests/`) runnable in `< 3s` inside `.venv`.
   - Never add topic-specific shaders, third-party rendering engines, or heavy ML frameworks (PyTorch/CUDA) to `tools/workbench/requirements.txt` (if an individual research track ever experiments with autodiff or neural fitting, it uses Slang `[Differentiable]` or an isolated disposable scratch script).

---

## 4. Acceptance Criteria
1. **Progressive Ground-Truth & Sequence Capture**:
   - Running `VoxelCDebugCli accumulate-gt --exp test_gt --spp 64` freezes the scene, completes 64-frame Halton-jittered `RGBA32F` progressive accumulation with `0` VVL errors and `0` VMA leaks, restores normal live client ticking afterward, and writes `ground_truth_linear_rgba32f.bin` + `ground_truth.png`.
   - Mounting a synthetic 1-spp test Slang reference operator via `--ref-overlay` accumulates cleanly and reverts automatically to Pack 0 afterward.
   - Running `VoxelCDebugCli capture-sequence --exp test_gt --preset subpixel_creep --frames 32` exports 32 deterministic frames + depth/temporal snapshots.
2. **Four Stateless Python Referees**:
   - Inside `.venv` (`PYTHONPATH=.`), `python -m tools.workbench evaluate` accurately distinguishes:
     - Synthetic over-blurred image vs sharp noisy image (where PSNR favors blur, while `FLIP` + `2D FFT highBandAttenuationDb` penalize the blur);
     - Synthetic checkerboard/moiré artifact (`2D FFT highFreqAliasingExcessDb` & `gridHarmonicPeakDb` spike);
     - Synthetic alternating-frame pixel shimmer (`temporalFlickerRms` spike);
     - Synthetic dominated vs Pareto-dominant optimization runs (`HARD_REJECT` / `DOMINATED` vs `PARETO_DOMINANT` in `research_verdict.json` and `ablation_log.jsonl`).
3. **Quarantine & Repo Hygiene**:
   - Creating arbitrary messy Python files in `research/scratch/` produces `0` untracked `git status` entries, `0` Gradle / PMD / `jscpd` / `repoAtlas` side effects (for both `research/scratch/` and `tools/workbench/`), and all 3 landed `research/scratch/_recipes/*.py` templates execute cleanly in `< 2s` under `.venv`.
4. **Pack-Gated Secondary-Ray `4×4×4` 64-Tree Brickmap**:
   - Pack-0 (`usesSecondaryBrickmap == false`) allocates `0 B` Brickmap VRAM and `+0` VGPRs; enabling `usesSecondaryBrickmap` (or mounting a 1-spp Brickmap shadow/AO `--ref-overlay`) uploads `U1`'s `long[64]` zero-copy, resolves exact `1 m` contact shadows with `0/0` spills, `Local Memory == 0 B`, `0` VVL errors (`runClientVvl`), and `0` SyncVal hazards (`runClientSyncVal`), and hands off seamlessly beyond `R_brickmap` to `voxelcConeTraceShadow`.

---

## 5. Out of Scope
- Implementing full-featured production GI, denoised soft shadows, TSR, or atmospheric multi-scattering inside this track (each belongs to its own independent Post-`P6` Rendering Breakthrough Track).
- Primary-ray 64-tree rendering (explicitly rejected by `[DEC-20261210-01]`; primary visibility remains `VisBuffer64`) or building a standalone C++/Python offline path-tracing engine duplicating VoxelC's `BlockStateDescriptorTable`, KTX2 bindless textures, or Unified `LOD 0..7` backbone.
- Wrapping `SymPy`, `SciPy`, or `Z3` into an object-oriented wrapper library.
