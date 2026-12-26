# Project Workflow

> Global rules, module boundaries, and collaboration mindset live in [AGENTS.md](../AGENTS.md).
> Load specialized guides only when needed: [shader-optimization.md](shader-optimization.md) (Slang/GPU tuning) and [release-checklist.md](release-checklist.md) (hotfixes & releases).

## Guiding Principles

1. **Plan & Decisions Are the Source of Truth**: Track active work in `plan.md`. Reordering or inserting a track in `conductor/tracks.md` ahead of an active `[DEC-*]` roadmap order requires citing an entry in `conductor/decisions/ACTIVE.md`.
2. **Balanced `spec` + `plan` Granularity (Cognitive Budget)**: Keep `spec.md` as the macro contract (requirements, invariants, kill-switches) and `plan.md` as structured, independently rollbackable phases/tasks. Frame each `plan.md` task around its **observable outcome, invariants, and verification gate** rather than micromanaging internal helper classes or forcing ceremonial micro-commits, while capping each implementation task at **1–2 subsystems and `<= 3–4` core invariants** (never pack 5+ coupled subsystems or unrelated `fix A, B, C, and D` grab-bags into one task/commit).
3. **Proportionate Verification**: Match verification to the change—pure logic, parsers, and binary contracts benefit from red-first unit/contract tests; streaming/allocator changes benefit from `L1.5` headless `.vctrace` replay; GPU, Mixin, and rendering work is proven through real `L3` GPU runs and artifacts rather than brittle mocks.
4. **Deliberate Tech Stack**: Document dependency or toolchain changes in `tech-stack.md` before adopting them.
5. **Layered Coverage Radar (`>80%` Tier-1)**: Review `.\gradlew coverageReport` (`build/reports/atlas/coverage.md`) at phase/review checkpoints, targeting `>80%` line/branch coverage on Tier-1 pure-logic modules and inspecting missed branches in changed files. Keep Tier-2 Vulkan FFI / Mixin glue and dev debug modules observational.
6. **Global Context Before Big Moves**: Refresh `.\gradlew repoAtlas` (incremental) and check `build/reports/atlas/index.md` before starting a new track, major refactor, or `conductor-review`.
7. **Cross-Platform Non-Interactive Execution**: Adapt command syntax to the active host shell (`./gradlew` + `CI=true` on POSIX; `.\gradlew` + `$env:CI="true"` on Windows PowerShell; never invoke Linux `timeout` on Windows).

### Swarm Anti-Regression Rules

1. **Single-Writer Serial Execution for Coupled Stateful Machines**: Never split work touching two or more of `CutSetMaskSolver`, `VclodRegionDiskCache`, and `VmaRegionArena` across parallel worktree agents; execute serially under a single owner agent paired with `ResidencyFuzzOracle`. Keep parallel swarm slices restricted to pure stateless codecs, `tools/` / `voxelc-debug-*`, standalone tables/docs, or fixed-interface independent Slang passes.
2. **Full `512c` + Full Overworld Y (`-4..19`) Fuzz Boundary Gate**: Never sign off LOD/streaming/residency changes on short-range (`24c..128c`) or single-slice (`sy=4..4`) fuzz alone. Require full `512c` horizon and overworld `minSecY = -4..maxSecY = 19` boundary tests, anchored by `Full512cSkySliceQuiescenceTest` and `Fine1mLruDowngradePreserves2mTerrainTest`.
3. **Net `<= 0` LOC Rule on `>= 1,500L` Stateful Core Controllers**: Any commit modifying a `>= 1,500`-line stateful core controller (`VclodV5Codec`, `VmaRegionArena`, `CutSetMaskSolver`, `VclodPyramidDiskStore`, `ClientFramePipeline`, `VclodRegionDiskCache`) MUST keep net line delta `<= 0` on that file by extracting cohesive stateless helpers (with `L0` tests) first.

---

## Milestone Task Lifecycle

1. **Select & Align**:
   - Pick the next pending milestone/task from `plan.md` (consult `build/reports/atlas/index.md` for unfamiliar or cross-module areas) and mark it `[~]`.
   - If requirements are ambiguous, premises look shaky, or a cleaner cross-layer approach exists, pause briefly to align with the user before coding.
2. **Iterate Fast Inside the Milestone**:
   - **New Logic / Contracts / Parsers**: Lock down invariants and data representation first; write failing `L0 fastTest` / `L1 contractTest` cases before implementing, then make them green.
   - **Bug Fixes & Regressions**: Reproduce the failure first (unit test, headless trace, or live probe), fix the root cause rather than patching symptoms, and keep the regression check.
   - **Refactors**: Pin down observable behavior first, remove obsolete paths/dead shims cleanly instead of leaving shadow state, and never split cohesive code purely for line count.
   - **Streaming / Allocator / Shader Tuning**: Measure a clean baseline first, iterate one hypothesis at a time against a fast outside judge (`.\gradlew replayTrace`, `ShaderStaticMetricsReportTest`, or warm-client `VoxelCDebugCli hot-eval`), and revert changes that fail to beat noise (see `.agents/skills/voxelc-hillclimb/SKILL.md` and [shader-optimization.md](shader-optimization.md)).
   - **Escalation Boundary**: Debug autonomously through real evidence. Escalate only when viable approaches are exhausted or measured data invalidates the spec/premise.
3. **Gate & Commit Cleanly (No Ceremonial Double Commits)**:
   - During rapid iteration inside a milestone, use `2–5s` scoped checks (`.\gradlew :<module>:fastTest`, `replayTrace`, `hot-eval`).
   - Once the milestone is complete, run the matching full gate (`.\gradlew build` + 10-module `npx jscpd < 3%`, plus `gpuSmoke` / live lanes if GPU/shader code changed).
   - If implementation must diverge from `tech-stack.md`, update `tech-stack.md` with a dated note before continuing.
   - Mark the task `[x]` in `plan.md` and commit the code + `plan.md` update together in **one** clean Conventional Commit (`<type>(<scope>): <description>` — `feat`, `fix`, `refactor`, `test`, `docs`, `chore`), avoiding noisy per-task `conductor(plan)` micro-commits.
   - Attach a concise audit summary via `git notes` on milestone/phase commits (read by future review agents):
     ~~~sh
     git notes add -m "<Milestone, concise summary of changes, touched files, verification evidence, and rationale>" HEAD
     ~~~

### Corrections, Evidence-Backed Reviews & Reversions

- **In-Flight & Live-Soak Discipline**: Fix minor gaps directly while a milestone is `[~]` and re-verify before committing. If post-E2A live playtesting uncovers an architectural rewrite or **> 4–5 unplanned fixes**, do **not** run dozens of off-plan commits inside an un-checkpointed phase—either append an explicit sub-phase in `plan.md` with an intermediate review checkpoint, or seal the current track and spin up a clean follow-up track.
- **Evidence-First Review (`conductor-review`)**: Refresh `.\gradlew repoAtlas` and inspect `large-files.md` (`>= 800` soft warning), `arch-cycles.md`, PMD hotspots, and recent `git notes`. Back every reported defect with a concrete code path, counterexample, failing test, or measured metric—separate unverified concerns cleanly rather than padding checklists. Track approved fixes as a `Review Fixes` phase in `plan.md`.
- **Logical Reversion (`conductor-revert`)**: Roll back flawed commits and reset affected `plan.md` milestones to `[ ]` for a clean restart.

---

## Phase Completion Verification & Checkpointing Protocol

Runs immediately after completing the final milestone of a phase in `plan.md`.

1. **Scope & Proportionate Test Audit**:
   - Inspect files changed since the previous `[checkpoint: <sha>]` (`git diff --name-only <prev_sha> HEAD`).
   - Confirm changed **Tier-1 pure-logic and contract/ABI code** has meaningful automated tests matching repo style. Do not manufacture brittle mocks for Tier-2 Vulkan FFI / Mixin glue verified by `L3` GPU lanes.
2. **Automated Build, Atlas & Coverage**:
   - Run `.\gradlew build` (plus `.\gradlew repoAtlas`, `.\gradlew coverageReport`, and `.\gradlew gpuSmoke` when GPU/shader code changed).
   - If checks fail, debug autonomously (up to **2** distinct fix cycles; escalate with evidence if still blocked).
3. **Independent Agentic Verification (E2A)**:
   - Delegate verification to a **clean-context subagent** (passing only `spec.md`, `plan.md`, the phase `git diff`, and relevant skills—no implementation commentary).
   - **Hard Invariants (Non-Negotiable)**:
     1. **Capability Match**: Never delegate Headless GPU (`gpuSmoke`) or Live Client (`runClientVvl` / `runClientSyncVal` / `runClientWithAgent`) lanes to a read-only `research` subagent; always use an execution-capable `self` subagent. Reserve `research` strictly for static pure-Java/API/doc audits.
     2. **No Silent Downgrade & Fresh Artifacts Required**: Never silently downgrade runtime rendering, shader, streaming, LOD, lifecycle, or sync-barrier phases to unit-test/static-only checks (waivers require explicit user approval or concrete host-error evidence). Cite fresh artifacts from the current run (`gpu-smoke-report.md`, `agent_summary.json` / `diff_report.json` / `live-gpu-check.md`, and machine-written `e2a_verdict.json` / `e2a_live_verdict.json` echoing `-Dvoxelc.e2a.nonce` with `teardownVerified: true`).
     3. **4-Lane Physical Isolation**: Never combine Synchronization Validation (`validate_sync`) with 60Hz sweeps or perf runs (5–20× CPU overhead), and **never measure FPS or host-RT performance gates under `runClientVvl`**. Validate `0` VVL/VMA/SyncVal errors on Lanes 1–3; measure performance strictly on **Lane 4 (`runClientWithAgent`, VVL/DebugAllocator/VSync/FPS-cap OFF)**.
     4. **Evidence-First Escalation**: If live telemetry/JFR proves a gate failure stems from a broken test premise or external host/GC/OS floor rather than VoxelC, stop and present the evidence instead of blindly grinding.
     5. **Guaranteed Anti-Zombie Teardown**: Every live client launched during E2A (`IsDaemon: true`) must be torn down unconditionally on pass, failure, or timeout (`VoxelCDebugCli shutdown` + daemon task termination; never kill unverified PIDs).
   - **Guided Lane Selection (Proportionate to Change Surface)**:
     - Start with `java tools/VoxelCDebugCli.java e2a-plan --base <sha>` (`T-A` / `T-B` / `T-C` / `T-P`). If a sensitive file only changed comments/Javadoc/tests with zero runtime impact, document that rationale rather than booting a redundant client.
     - **Static / Pure Java / API / Docs**: Verify acceptance criteria, boundaries, and `fastTest` / `contractTest` / `replayTrace` reports (`research` or `self`).
     - **Lane 1 (`T-A`, Headless GPU / Core Vulkan / Shaders)**: `.\gradlew gpuSmoke` via `self` -> verify `0` VVL/SyncVal errors, `0` VMA residual allocations, `0/0` shader spills in `voxelc-core/build/reports/gpu-smoke-report.md`.
     - **Lane 2 (`T-B`, Live Rendering / Streaming / LOD / Lifecycle)**: Run closed-loop checks via `self` per `.agents/skills/voxelc-render-debug/SKILL.md` (`runClientVvl`, SyncVal OFF, reusing one live client): static `diagnose` / `compare --baseline vanilla` / `xray` for static visual edits, and temporal `probe` / `watertight-probe` / `e2a-run` (nonce-signed `e2a_verdict.json`) for streaming, Clipmap LOD, Hi-Z, temporal history, or async upload/reload.
     - **Lane 3 (`T-C`, Sync / Barrier / RenderGraph / Transfer / Ring)**: `.\gradlew :voxelc-adapter:runClientSyncVal` (`640x360`, 8 chunks, capture OFF, `VoxelC::*`-scoped) -> verify `0` `SYNC-*` hazards.
     - **Lane 4 (`T-P`, Host Streaming / Visibility / Scheduler / Arena / `.vclod` Perf)**: `java tools/VoxelCDebugCli.java e2a-live` (VVL-free `runClientWithAgent`) + `java tools/VoxelCDebugCli.java verify-verdict <path>`.
   - If E2A finds defects, fix and re-verify (up to **2** attempts); if still failing or blocked by host environment, stop and report the evidence.
4. **Human E2E Sign-Off (Final Phase Only)**:
   - **Intermediate Phases**: Once E2A passes, proceed directly to Step 5 without pausing.
   - **Final Phase of Track**: Roll up all phases' E2A results and present a concise **Track E2E Verification Checklist** grounded in `product.md`, `product-guidelines.md`, `spec.md`, and `plan.md` (exact commands, in-game flows, and expected visual/VVL/ISA/perf outcomes). Ask the user to confirm (`yes` or requested changes) and **pause** for their reply.
5. **Checkpoint Note & Plan Update**:
   - Do not create an empty commit; attach the verification report (commands, E2A summary with artifact paths/SHA/nonce or scope rationale, plus Final Phase E2E confirmation) to the last functional commit (`$sha`) via `git notes add -m "..." $sha`.
   - Append `[checkpoint: <7-char-sha>]` to the completed phase heading in `plan.md` and commit `plan.md` (`conductor(plan): Checkpoint phase '<PHASE NAME>'`).

---

## Tiered Quality Gates

| Gate | Required Checks |
| :--- | :--- |
| **Per Milestone** | Matching `L0`/`L1`/`L1.5`/`L2` checks pass; `.\gradlew build` + 10-module `jscpd < 3%` clean; public APIs/shaders documented; binary GPU ABI & `ThreadMXBean` `0 B` / `DebugAllocator` invariants intact; committed cleanly with `plan.md` updated and `git notes` attached. |
| **Per Phase** | Tier-1 coverage & changed-file branches reviewed (`coverageReport`); `repoAtlas` reviewed (`>= 800` soft warning, cycles, PMD); independent E2A green across triggered lanes; checkpoint `git note` + `[checkpoint: <sha>]` recorded. |
| **Track End / Release** | Final-phase human E2E checklist approved; for hotfixes or tagging a release, follow [conductor/release-checklist.md](release-checklist.md). |

---

## Canonical Commands (`L0`–`L4` — use `./gradlew` on POSIX or `.\gradlew` on Windows)

~~~sh
# Toolchain sanity
./gradlew --version

# L0: Fast pure-Java unit loop (2-5s scoped; excludes Slang compile & GPU; use StubShaderCompilerBackend)
./gradlew :<affected-module>:fastTest
./gradlew fastTest

# L1: SPIR-V 1.5, Binding/Offset ABI parity, static shader metrics & module guards
# (shared cache: .gradle/voxelc-test-shader-cache; use SharedTestShaderCompiler.backend(); pass -Dvoxelc.test.shaderCache=false for cold compile)
./gradlew contractTest

# L1.5: Headless streaming & VmaRegionArena .vctrace replay benchmark (zero Minecraft boot)
./gradlew replayTrace
./gradlew replayTrace -PtraceArgs="--scenario high_rd_flight --rd 16"
# Sub-second Gradle-free direct replay after running replayTrace or :voxelc-debug-core:writeTraceClasspath once:
java --add-modules=jdk.incubator.vector @voxelc-debug-core/build/trace-classpath.argfile dev.voxelc.debug.core.trace.StreamingTraceCli --scenario high_rd_flight

# L2: Integration tests + ThreadMXBean 0 B alloc audits + LWJGL DebugAllocator
./gradlew integrationTest

# L3 (Lane 1): Headless real-GPU Vulkan smoke (SyncVal + VVL + live driver ISA + VMA zero-leak)
./gradlew gpuSmoke

# L3 (Warm Shader Loop): Single-command reload + pose + profile + ISA + VVL on a running client (~3s)
java tools/VoxelCDebugCli.java hot-eval --pass blit_voxel --samples 3

# L3 (Lane 2): Live visual/temporal/0-VVL check (SyncVal OFF)
./gradlew :voxelc-adapter:runClientVvl
./gradlew liveGpuCheck

# L3 (Lane 3): Live SyncVal barrier/ring hazard check (Capture OFF)
./gradlew :voxelc-adapter:runClientSyncVal

# L3 (Lane 4): Performance sign-off (VVL OFF, DebugAllocator OFF, VSync/FPS-cap OFF)
java tools/VoxelCDebugCli.java e2a-live --mode warm
java tools/VoxelCDebugCli.java verify-verdict build/reports/e2a/e2a_live_verdict.json

# L4: Incremental Repo Atlas & on-demand Tier-1 JaCoCo Coverage Radar
./gradlew repoAtlas
./gradlew coverageReport
./gradlew coverageReport -PcoverageBase=<git-sha>

# Pre-Commit Gate: 10-module duplication (< 3%) + full GPU-free build (L0+L1+L2+pmdBlocking, no double-run)
npx jscpd voxelc-api voxelc-schema voxelc-lod voxelc-texture voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent voxelc-debug-core voxelc-debug-fabric --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3 --reporters console,json --output build/reports/jscpd
./gradlew build
~~~
