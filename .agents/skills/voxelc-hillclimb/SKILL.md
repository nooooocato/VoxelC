---
name: voxelc-hillclimb
description: >-
  Single-variable scientific optimization loop (autonomous hillclimbing) for VoxelC
  shaders, allocators, eviction policies, and host hot paths backed by a fast outside
  judge (VoxelCDebugCli hot-eval, ShaderStaticMetricsReportTest, or L1.5 .vctrace
  headless replay). Use when optimizing GPU pass time, VGPR/spill counts, arena
  fragmentation/eviction behavior, or CPU Render-Thread latency. In this workspace,
  supersedes generic conductor-hillclimb (do not load both).
---

# VoxelC Single-Variable Hillclimb Loop (`voxelc-hillclimb`)

Use this workflow when pushing a concrete, measurable performance or resource target (GPU pass ms, live VGPR count, arena pressure/eviction behavior, or CPU hot-path throughput) rather than guessing in prose.

## 1. Choose & Freeze One Fast Outside Judge First

Pick the fastest honest judge that directly measures the bottleneck (target `<= 5s` per iteration):

| Optimization Target | Outside Judge Command | Key Metrics & Non-Regression Guards |
| :--- | :--- | :--- |
| **Live `.slang` pass ms + driver VGPRs** *(warm client running)* | `java tools/VoxelCDebugCli.java hot-eval --pass <pass> --samples 3 --append-tsv "<log>" --label <exp>` | `passMedianMs`, `passP90Ms`, `vgprs`, `spillInstructionCount == 0`, `spillOrLmemFail == false`, `newVvlErrors == 0` *(use VVL-free `runClientWithAgent` when optimizing frame/pass ms; add `--isa-pass <name>` if RenderGraph and ISA pass names differ)* |
| **Offline `.slang` VGPR / branch / spill tuning** | `./gradlew :voxelc-core:contractTest --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --rerun-tasks` | `ptxas` VGPRs, `0/0` spills, SPIR-V instructions/branches (`shader-static-metrics.md`) |
| **Streaming / Arena allocator / Eviction policy (`voxelc-core`)** | `./gradlew replayTrace -PtraceArgs="--scenario <name> --append-tsv '<log>' --label <exp>"` *(or sub-second direct `java --add-modules=jdk.incubator.vector @voxelc-debug-core/build/trace-classpath.argfile dev.voxelc.debug.core.trace.StreamingTraceCli ...` after one build; pick dynamic stress traces such as round-trip flight, sharp turns, or saturated pools when tuning schedulers)* | `inFrustumLod0Evictions == 0`, `admissionPauseTicks`, `maxConsecutivePauseTicks`, `peakMaxPoolUtil`, `failedUploads`, `tickMedianMs`, `tickP99Ms`, `steadyAllocBytesPerTick` |

**Anti-Goodhart Counter-Metric Guard (Hard Rule)**: Never let an optimization "win" by doing less useful work or deferring debt. Pair every target metric with at least one completeness, throughput, or quality counter-metric (e.g., pair RT `tickP99Ms` or `peakMaxPoolUtil` with convergence speed, loaded-coverage completeness, and zero starvation/eviction holes; pair GPU pass median ms with `p90`/tail pacing, visual/temporal parity, and `0` spills).

## 2. Out-of-Repo Experiment Ledger & Baseline Index Lock

Keep the experiment log **outside the git working tree** (e.g., OS temp dir or conversation scratch; quote the path inside `-PtraceArgs` if it may contain spaces) so `git status` stays clean. `hot-eval` and `replayTrace` auto-format their `--append-tsv` columns; maintain a simple manual TSV only for `ShaderStaticMetricsReportTest`.

Before running `baseline` (and before first mutating any additional file that already has unstaged edits mid-loop), stage current target files (`git add <target-files>`) so a failed Experiment 1 `git checkout -- <touched-files>` never wipes pre-hillclimb baseline work. Then record `baseline` **twice back-to-back**—`|baseline_1 - baseline_2|` sets the minimum noise floor (any delta within noise counts as `0` gain).

## 3. Single-Variable Iteration Discipline

Repeat for a bounded budget (e.g., 5–12 focused hypotheses):

1. **One Hypothesis at a Time**: State *what* you are changing and *why* it should move the target metric. Avoid bundling unrelated tweaks in one experiment so you know what actually worked.
2. **Measure Against the Frozen Judge**: Run the exact same judge command with `--label <short_hypothesis_id>`.
3. **Strict Keep / Revert Rule**:
   - **Keep**: Clear improvement above the noise floor **and** zero guardrail regressions (`0` VVL errors, `0` spills, `0` in-frustum LOD 0 evictions, passing scoped `fastTest`/`contractTest`). Immediately checkpoint the win into the git index (`git add <touched-files>`) so subsequent reverts never wipe prior kept improvements.
   - **Revert Immediately**: Neutral, noisy, or regressive edits get reverted right away (`git checkout -- <touched-files>`, restoring from the last kept index checkpoint), leaving the experiment row in the TSV so you never re-test a dead end. Never stack complexity that didn't measurably pay for itself.

## 4. Circuit-Breaker (Know When to Stop & Zoom Out)

Stop the loop and step back to higher-level design (or escalate to the user with the TSV table) when:
- 3+ consecutive distinct hypotheses fail to beat the noise floor (you are likely hitting a memory/driver/external ceiling rather than a local tuning issue),
- A hardware invariant or architectural assumption turns out to be the real limiter, or
- You hit the target cleanly — then run the broader verification gate (`.\gradlew build` + relevant `L3` GPU lane) and record the before/after TSV metrics in `git notes` before committing.
