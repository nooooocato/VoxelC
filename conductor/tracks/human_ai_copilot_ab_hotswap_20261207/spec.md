# Specification: Priority 0.5 — Human-AI Co-Pilot Protocol, Tri-Dimensional A/B Experimentation & Guarded JBR DCEVM Hot-Swap

**Track ID:** `human_ai_copilot_ab_hotswap_20261207`  
**Track Type:** Feature (Developer & Agent Co-Pilot Infrastructure, Tri-Dimensional A/B Benchmarking & Safe Runtime Hot-Swap)  
**Priority:** **Priority 0.5** — Executes immediately after `agent_closed_loop_debug_harness_20261206` and ahead of `stage1_tile_dispatch_and_blit_opt_20261206`..`stage3_shader_operator_fusion_20261207`

## 1. Overview
Building directly atop `agent_closed_loop_debug_harness_20261206`, this track upgrades VoxelC's dev-only diagnostics and automation stack into a **shared Human-Developer & AI-Agent Engineering Workbench** tailored for both fully autonomous GPU optimization loops and meticulous human-led graphics debugging:

1. **Three-Tier Human-AI Co-Pilot Protocol (`AUTOPILOT` / `ADVISOR` / `OBSERVER`) & `Pin Case Card`**:
   - Defaults to **`AUTOPILOT`** out of the box for zero-friction autonomous workflows, while allowing any developer to switch at will into **`ADVISOR`** (semi-automated mode where mutating Agent requests land in an **in-game interactive chat proposal queue** with one-click `[Preview/Apply]` and `[Revert]` actions) or **`OBSERVER`** (strict read-only co-pilot lock returning `403 HUMAN_OBSERVER_LOCK` on any world/camera/mode/reload mutation while keeping zero-intrusion telemetry, `profile-passes`, current-view `capture`, and crosshair/pixel `xray` 100% active).
   - Adds one-key / one-command **`/voxelc pin [note]`** (`Pin Case Card`) packaging the developer's live camera context, crosshair GPU+CPU Pixel X-Ray, Top-5 sub-pass timings, active ISA summary, coordinate-ruled screenshot, and `8x` zoomed crosshair patch into a portable Markdown + PNG bundle for zero-friction LLM consultation.
2. **Persistent Tri-Dimensional A/B Experiment Harness (`Perf + Driver ISA + Signed Visual Diff`)**:
   - Unifies multi-sample zero-copy `PROFILE_ONLY` GPU pass timings (`min / median / p90` + relative `shareOfWorldPct`), live Vulkan driver ISA (`/api/shader-isa` VGPR/SGPR/Spill/LocalMem/LDS/Occupancy), and signed visual/depth parity (`PSNR`, `MAE`, signed luminance/RGB delta, triplet `8x` crops) under persistent experiment directories (`build/reports/ab-experiments/<id>/`).
   - Provides CLI subcommands `ab pin <id>`, `ab compare <id>`, and `ab toggle <configKey>` alongside a strictly **read-only Web Inspector A/B Diagnostic Viewer** featuring a Before/After Wipe Slider, signed red/green diff toggle, and ISA/timing delta tables.
3. **Three-Zone Guarded JBR 25 DCEVM Java Hot-Swap (`reload-java`) & Opt-In Slang File Watcher**:
   - Leverages VoxelC's existing JBR 25 `-XX:+AllowEnhancedClassRedefinition` flag and `VoxelCAgent` `Instrumentation` (`Can-Redefine-Classes: true`) to hot-swap incrementally compiled `.class` files (`./gradlew classes ...`, or `--no-compile` after IDE builds) in ~1–3 seconds without full client restarts.
   - Enforces a **JDK 25 Class-File API 3-Zone Pre-Flight Safety Classifier** (**Green**: instant method/helper/lambda swap; **Yellow**: swap + automatic `rebuildSections` / `reloadShaders` soft-reset; **Red**: hard-block on `adapter.mixin.*`, `core.layout.*` `std430` GPU ABIs, `voxelc-api` cross-classloader SPI signatures, and enum ordinal mutations to prevent silent un-woven Mixin divergence or `VK_ERROR_DEVICE_LOST`).

---

## 2. Functional Requirements

### FR-1: Three-Tier Co-Pilot Authority State Machine, In-Game Proposal Queue & `Pin Case Card`
- **Authority Modes (`CopilotAuthorityMode` in `voxelc-debug-fabric`)**:
  - Configurable at boot via `-Dvoxelc.copilot=autopilot|advisor|observer` (default **`AUTOPILOT`**) and switchable live in-game via `/voxelc copilot <autopilot|advisor|observer|status>`.
  - Expose active `copilotMode` and `pendingProposalCount` in `GET /api/automation/status`.
  - **Mode Enforcement Rules**:
    1. **`AUTOPILOT` (Default)**: All automation, world puppet, reload, capture, X-ray, and A/B endpoints execute immediately through the FIFO `StatefulActionMutex`.
    2. **`OBSERVER` (Read-Only Co-Pilot Lock)**:
       - **Permitted (Zero Scene Mutation)**: `status`, `/api/metrics`, `/api/shader-isa`, `/api/gpu-profile`, `/api/inspect/crosshair`, `xray` (`inspectPixel`), zero-copy `profile-passes`, current-mode `capture` (`summary` / `stage_strip` / `raw_slice` without changing `DebugViewMode`), `diagnose`, and `ab pin`.
       - **Hard-Rejected (`errorCode: "HUMAN_OBSERVER_LOCK"`, HTTP `403`)**: `pose` (`goto`), `scenario`, `command`, `worldAction`, `testbench`, `rollback`, `traces` (`play`/`step`), `capture --view` (when switching away from active `DebugViewMode`), `compare --baseline vanilla` (which temporarily switches `DebugViewMode.OFF`), `ab toggle`, `reload`, `reload-java`, `window`, and `shutdown`.
    3. **`ADVISOR` (In-Game Staged Proposal Mode)**:
       - Read-only diagnostics execute immediately as in `OBSERVER`.
       - Mutating requests from HTTP/CLI do **not** mutate live client state directly; instead, they register a numbered `CopilotProposal` (`#1`, `#2`, ...) in `CopilotProposalQueue`, return `{ "ok": true, "staged": true, "proposalId": N, "copilotMode": "ADVISOR", "summary": "..." }` immediately to the caller, and print an interactive chat line in Minecraft with clickable command components:
         - `[▶ Apply #N]` (`/voxelc proposal apply <N>` — snapshots pre-proposal state via `UndoSnapshotJournal` / config backup and executes the staged action),
         - `[⏪ Revert #N]` (`/voxelc proposal revert <N>` — restores pre-proposal state),
         - `[✕ Dismiss #N]` (`/voxelc proposal dismiss <N>`).
       - Web Inspector remains strictly a read-only diagnostic & telemetry viewer (no proposal approval controls in Web UI).
- **Human-to-Agent `Pin Case Card` (`/voxelc pin [label]` & Keybind)**:
  - Captures the human developer's exact current view without moving the player or mutating any setting, writing `build/reports/pinned-cases/<timestamp>_<label>/`:
    1. `case_card.md`: Concise LLM-ready Markdown containing world/dimension/biome/time/weather, exact camera pose & FOV, active `VoxelCConfig` + `DebugViewMode`, crosshair GPU `VisBuffer64` + CPU raycast `PixelXRayReport` reconciliation, multi-sample Top-5 World/Hand GPU sub-pass timings, and active hot-pass VGPR/Spill summary;
    2. `view_ruled.png`: Coordinate-ruled top-left screenshot (`<= 1280px` overview + full-res PNG);
    3. `crosshair_patch_8x.png`: Side-by-side `Shaded | VisPrim` `8x` zoomed `32x32` patch centered on the crosshair;
    4. Optional `--repro` flag on `/voxelc pin` exporting a companion `SCRUBBED_CI` `.voxelc-repro` bundle.

### FR-2: Persistent Tri-Dimensional A/B Experiment Harness (`Perf + Driver ISA + Visual`)
- **Persistent Experiment Layout (`build/reports/ab-experiments/<exp_id>/`, git-ignored)**:
  - **`ab pin <id> [--samples 9] [--no-hand]`**:
    1. Awaits dual-pipeline steady-frame convergence (`SteadyFrameCoordinator`);
    2. Captures `N` (default `9`, range `3..31`) consecutive zero-copy `CapturePreset.PROFILE_ONLY` frames and aggregates per-pass `minMs`, `medianMs`, `p90Ms`, `maxMs`, and `sharePct` (`PassTimingAggregator`);
    3. Snapshots live `/api/shader-isa` (`DriverIsaMetrics`: VGPR, SGPR, explicit spill/scratch bytes, NVIDIA low-32-bit `Local Memory`, LDS bytes, and `GpuOccupancyModel` theoretical occupancy % + limiter);
    4. Captures composited World (+ optional Hand) reference color PNG, `R32_SFLOAT` depth binary, Phase 1/2/Hand `counters.json`, and `context.json` (viewport, pose, scenario/biome, active `VoxelCConfig`, `shaderRecompileCount`, git HEAD SHA if available).
  - **`ab compare <id> [--samples 9]`**:
    1. Loads pinned baseline `<id>`, checks viewport/pose/config compatibility (emitting explicit context-drift warnings if camera or viewport changed), and captures matching `N`-frame candidate Perf + ISA + Visual snapshots;
    2. Computes tri-dimensional deltas (`AbExperimentComparator` in `voxelc-debug-core`):
       - **ISA Delta**: Per-pass `ΔVGPR`, `ΔSGPR`, `ΔSpill`, `ΔLocalMem`, `ΔLDS`, `ΔOccupancy%`, highlighting any 64/96 VGPR occupancy cliff crossings;
       - **Timing Delta**: Per-pass `ΔmedianMs`, `ΔmedianPct`, and `ΔshareOfWorldPct`, automatically tagging `[CLOCK_SCALING_SUSPECTED]` when total frame span shifts `> 8%` while individual pass `sharePct` deltas remain within `±1.5%`;
       - **Visual Delta**: `VisualDiffOracle` PSNR, MAE, `meanSignedLumaDelta`, `meanSignedRgbDelta`, depth inversions, `diff_signed.png`, `diff_llm_overview.png`, and Top-3 triplet `REF | CAND | SIGNED DIFF` `8x` crops.
    3. **CLI Exit Code & Verdict Policy**:
       - **`FAIL` (exit code non-zero)**: Any new VVL error (`newVvlErrors` non-empty), any new register spill (`candidateSpill > baselineSpill` or `spill > 0` on clean passes), any local-memory ceiling breach, any depth inversion (`depthInversionPixels > 0`), or severe visual corruption (`PSNR < 28.0 dB` when comparing under identical rendering config).
       - **`WARN` (exit code `0` with yellow warning tags)**: `[CLOCK_SCALING_SUSPECTED]`, minor sub-pass timing regressions without spill/visual failure, or intentional config-change visual delta.
       - **`PASS` (exit code `0`)**: Zero VVL/spill/visual regressions.
    4. Writes `ab_verdict.json` and human/LLM-scannable `ab_verdict.md` inside `build/reports/ab-experiments/<id>/comparisons/<timestamp>/` (and updates `latest_comparison.json`).
  - **`ab toggle <configKey> [--samples 9]`**:
    - Validates `<configKey>` is a boolean mutable key in `RuntimeConfigSchema` (e.g., `twoPhaseHiZEnabled`, `cutoutLodEnabled`, `suppressVanillaFullBlocks`), pins state `A` (current value), toggles to `!A`, awaits steady frame, runs tri-dimensional comparison `B vs A`, restores original value `A`, and outputs the complete `ab_verdict.md` / JSON report.
- **Read-Only Web Inspector A/B Diagnostic Viewer (`voxelc-agent`)**:
  - Add `GET /api/ab/experiments` and `GET /api/ab/experiment?id=<id>` serving persisted JSON verdicts and PNG artifacts from `build/reports/ab-experiments/`.
  - Add a diagnostic **A/B Experiment Viewer** card in Web Inspector (`index.html` + `ab_viewer.js`):
    1. Interactive **Before / After Wipe Slider** + **Signed Red/Green Diff Toggle**;
    2. Unified **Pass Timing + Driver ISA Delta Table** (`Baseline -> Candidate`, `Δms`, `Δshare%`, `ΔVGPR`, `ΔOccupancy%`).

### FR-3: Three-Zone Guarded JBR 25 DCEVM Java Hot-Swap (`reload-java`) & Slang File Watcher
- **In-Process Class Redefinition Service (`voxelc-agent` + `voxelc-api`)**:
  - Retain `Instrumentation` reference in `AgentRuntime` (already passed to `VoxelCAgent.premain` with `Can-Redefine-Classes: true` and JBR 25 `-XX:+AllowEnhancedClassRedefinition`).
  - Compare compiled `.class` files under module output directories (`build/classes/java/main`, `build/classes/java/client`) against a per-class SHA-256 + structural fingerprint ledger initialized at class load / first scan.
- **JDK 25 Class-File API 3-Zone Safety Classifier (`ClassHotSwapSafetyClassifier` in `voxelc-agent`)**:
  - Inspect modified `.class` bytes via `java.lang.classfile.ClassFile` before invoking `Instrumentation.redefineClasses`:
    1. **Red Zone (Hard Block — Require Full Restart)**:
       - Any class in `dev.voxelc.adapter.mixin.**` or annotated with SpongePowered `@Mixin` / `@Accessor` / `@Invoker` (`HOTSWAP_BLOCKED_MIXIN`);
       - Any GPU binary layout contract class in `dev.voxelc.core.layout.**` or constant-field change affecting `BYTE_SIZE` / `STRIDE` / `OFFSET_*` (`HOTSWAP_BLOCKED_GPU_ABI`);
       - Any `dev.voxelc.api.**` Bootstrap-classloader SPI interface signature change (`HOTSWAP_BLOCKED_BOOTSTRAP_SPI`);
       - Enum constant addition/removal/reordering on already-loaded `enum` types (`HOTSWAP_BLOCKED_ENUM_SCHEMA`);
       - Unsupported JVM class redefinition failure (caught cleanly and reported with exact class + JVM error code).
    2. **Yellow Zone (Redefine + Automatic Subsystem Soft-Reset)**:
       - Classes governing cached section meshes, material baking, or shader compile plans (e.g., `dev.voxelc.adapter.world.**`, `dev.voxelc.adapter.render.ShaderPipelineManager`, `dev.voxelc.core.lod.**`, `dev.voxelc.core.shader.**`) -> after `redefineClasses` succeeds, invoke a registered host callback (`HotSwapPostAction`: `REBUILD_SECTIONS`, `RELOAD_SHADERS`, or `BOTH`) and await steady-frame convergence.
    3. **Green Zone (Instant Redefine, Zero Reset)**:
       - Pure method-body, private helper, lambda, or inner-class edits across HUD, telemetry, culling/sorting helpers, Web Inspector, and `voxelc-debug-*` -> `redefineClasses` completes in `< 1s`, advances active `javaBuildStamp` in `InstanceDiscoveryManager` so `[STALE_JAVA_RUNTIME]` clears immediately, and checks `newVvlErrors`.
- **CLI Integration (`tools/VoxelCDebugCli.java reload-java`)**:
  - `java tools/VoxelCDebugCli.java reload-java [--no-compile]` runs incremental `./gradlew classes :voxelc-adapter:clientClasses :voxelc-debug-fabric:clientClasses` by default (skipped with `--no-compile`), then calls `POST /api/automation/reload-java`, returning `{ ok, zone, redefinedClasses, softResetAction, blockedClasses, blockReason, compileDurationMs, redefineDurationMs, newVvlErrors }` (non-zero exit on Red-zone block, compile failure, or VVL error).
- **Opt-In Slang Disk Watcher (`/voxelc watch shaders <on|off>` & CLI `watch-shaders`)**:
  - Optional background `WatchService` on `-Dvoxelc.shaderDir` (disabled by default; zero overhead when off) debouncing `.slang` edits (`300 ms`) into `ShaderPipelineManager.reloadShadersAndAwait(...)` and posting a concise in-game action-bar/chat notification summarizing compile time + VGPR deltas (or compile error location).

---

## 3. Non-Functional Requirements & Architectural Guardrails
1. **Strict Release JAR Zero-Bloat & Module Isolation**:
   - All Co-Pilot state machines, in-game proposals, `Pin Case Card`, and A/B orchestration remain strictly inside dev-only `voxelc-debug-core` and `voxelc-debug-fabric` (**0 bytes** in release `voxelc.jar`).
   - Bytecode safety classification and `Instrumentation.redefineClasses` live strictly inside `voxelc-agent` using JDK 25 `java.lang.classfile` + `java.instrument` (zero external dependencies), communicating with the client runtime exclusively via pure-`java.base` bridges in `voxelc-api`.
2. **Zero Steady-State Hot-Path Overhead**:
   - `0 B` per-frame heap allocation when no capture, A/B run, or file-watch event is active.
   - Zero modifications to frozen `std430` GPU struct layouts or production `.slang` kernels (`0/0` register spills preserved).
3. **Code Modularity & Cleanliness**:
   - Keep every new and modified source file single-responsibility and cohesive (no hard file line-count cap; `>= 800` lines surfaced as a soft review warning in `build/reports/atlas/large-files.md`); maintain 8-module `npx jscpd < 3%` and `0` intra-module package cycles (`./gradlew repoAtlas`).

---

## 4. Acceptance Criteria
1. **Co-Pilot Modes & In-Game Proposals**:
   - Default boot runs in `AUTOPILOT` with zero regressions to existing `VoxelCDebugCli` automation.
   - Switching to `/voxelc copilot observer` allows `status`, `profile-passes`, `capture`, `xray`, and `ab pin`, while returning `403 HUMAN_OBSERVER_LOCK` on `goto`, `scenario`, `world`, `reload`, and `reload-java`.
   - Switching to `/voxelc copilot advisor` stages mutating requests into `CopilotProposalQueue`, renders clickable in-game `[Apply]` / `[Revert]` / `[Dismiss]` chat controls, and losslessly reverts applied proposals.
   - `/voxelc pin` writes a complete `case_card.md` + coordinate-ruled view + `8x` crosshair patch in `< 2s` without moving the player.
2. **Tri-Dimensional A/B Harness**:
   - `ab pin <id>` and `ab compare <id>` persist and diff `Perf (9-sample zero-copy min/median/p90 + sharePct) + Driver ISA (VGPR/Spill/LocalMem/Occupancy) + Signed Visual Diff`, accurately flagging `[CLOCK_SCALING_SUSPECTED]` on synthetic uniform scaling and exiting non-zero on VVL/spill/visual-corruption failures.
   - `ab toggle twoPhaseHiZEnabled` executes an automated A/B toggle comparison and restores the original config value.
   - Web Inspector renders saved A/B experiments read-only with a working Before/After Wipe Slider and ISA/timing delta table.
3. **3-Zone Guarded Java Hot-Swap**:
   - Modifying a Green-zone method body and running `java tools/VoxelCDebugCli.java reload-java` compiles incrementally, redefines the live class in JBR 25 without restarting Minecraft, clears `[STALE_JAVA_RUNTIME]`, and produces `0` VVL errors.
   - Modifying a Yellow-zone class triggers automatic soft-reset (`rebuildSections` / `reloadShaders`).
   - Modifying a Red-zone class (`adapter.mixin.*` or `core.layout.*`) is deterministically blocked pre-flight by `ClassHotSwapSafetyClassifier` with `HOTSWAP_BLOCKED_*` and non-zero CLI exit.
4. **Full Tiered Quality Gates**:
   - `./gradlew repoAtlas build gpuSmoke`, 8-module `npx jscpd < 3%`, `0` debug entries in release `voxelc.jar`, and live GTX 1070 `runClientVvl` end-to-end verification pass with `0` VVL errors and `0` VMA leaks.

---

## 5. Out of Scope
- Full mod-JAR unloading or runtime SpongePowered Mixin re-weaving (architecturally unsupported by Fabric `KnotClassLoader`; deterministically classified as Red-zone requiring full restart).
- Live hot-swapping of incompatible `std430` GPU buffer binary layouts while VMA device buffers are in flight (deterministically classified as Red-zone).
- Approval/mutation queues inside Web Inspector (Web Inspector remains strictly a diagnostic and visualization tool; semi-auto approvals live in-game).
