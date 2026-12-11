---
name: voxelc-render-debug
description: AI-native closed-loop Vulkan rendering debugging and live E2A verification SOP for VoxelC using tools/VoxelCDebugCli.java, dev-only voxelc-debug-core + voxelc-debug-fabric, 5-station render testbench, multi-scenario matrix, cold-path N+3 pass capture, arbitrary-pixel X-ray, and headless .voxelc-repro replay.
---

# VoxelC Closed-Loop Rendering Debug SOP

Use this skill whenever diagnosing rendering glitches (missing faces, UV/atlas offsets, biome tint, cutout alpha, water/translucent sorting, lighting/AO, fog/sky, Hi-Z false culling, or VVL errors) or profiling/verifying live-GPU changes in VoxelC.

> **Architecture Note**: All debug harness code lives exclusively in dev-only modules `voxelc-debug-core` (pure Java/Vulkan) and `voxelc-debug-fabric` (Fabric companion mod loaded only in `runClientWithAgent` / `runClientVvl` / `runClientSyncVal` via `-Dfabric.addMods`; **0 bytes** in release `voxelc.jar`). All stateful HTTP/CLI actions execute through a strict FIFO `StatefulActionMutex` so overlapping commands never interleave.

## Hard Guardrails vs. Guided Workflow Defaults

- **Hard Guardrails (Non-Negotiable):**
  1. **Execution-Capable Subagent for Live GPU Checks:** Never run live `runClientVvl` / `runClientSyncVal` / `runClientWithAgent` or `gpuSmoke` verification inside a read-only `research` subagent (read-only sandbox without write tools or live GPU/client launch capability); use `self`.
  2. **4-Lane Physical Isolation (Validation Layers vs. Performance):** Never mix Vulkan Synchronization Validation (`validate_sync`) into 60Hz sweeps or perf runs, and **never run FPS or host-RT performance gates under `runClientVvl`** (core VVL + `DebugAllocator` skew host timings). Keep correctness and performance physically separated: `gpuSmoke` (Lane 1, headless SyncVal+VVL+ISA), `runClientVvl` (Lane 2, visual/temporal/semantic & `0` VVL/VMA), `runClientSyncVal` (Lane 3, capture-OFF hazard audit), and `runClientWithAgent` (Lane 4, validation layers & display caps OFF for `e2a-live` performance runs).
  3. **Zero Orphan JVMs (Cross-Platform Teardown):** Always launch background clients in a dedicated `IsDaemon: true` task and unconditionally execute `VoxelCDebugCli shutdown` (plus `manage_task kill` on the daemon wrapper if needed) on pass, failure, or timeout. Never blindly kill unrelated PIDs without matching process identity/start time.
  4. **Evidence-First Escalation:** If live telemetry/JFR shows a gate failure is caused by a flawed test premise or external host/GC/OS floor rather than a VoxelC defect, stop and report the measured data to the user instead of blindly retrying or weakening code quality.
- **Guided Defaults (Keep Interactive Debugging Fast & Proportionate):**
  1. **Interactive Debugging vs. Formal Phase E2A:** For ad-hoc bug hunting and milestone iteration, invoke `VoxelCDebugCli` commands (`diagnose`, `compare`, `xray --pixels ... --gpu-only`, `probe`, `watertight-probe --scene <id>`, `e2a-run --warm-iter`, `e2a-live --quick --reuse-running --keep-running`, `reload`, `hot-eval`) directly against a warm client without rebooting Minecraft. Reserve full cold-teardown `e2a-run` / `e2a-live` + `verify-verdict` (`teardownVerified: true`) for formal `workflow.md` Phase Checkpoints.
  2. **Reuse Warm Clients & Pick Static vs. Temporal Probes by Risk:** Reuse a single booted client across checks and `.slang`-only `reload` iterations. Use static `diagnose`/`compare`/`xray` (on the 5-station testbench: `Y=260` Sky-Deck on default 3D `voxelc_autotest_terrain`, or `Y=-60` on `-Dvoxelc.autotest.preset=flat`) for static texture/lighting/model fixes; run temporal `probe` (no-steady `720p` single-slab burst flicker + continuous yaw sweep on persisted 3D `voxelc_autotest_terrain`, seed `20260326`, bookmarks `terrain_overlook`/`terrain_canopy`/`terrain_cave`/`terrain_aerial_y320`) whenever world streaming, Clipmap LOD, Hi-Z culling, temporal reprojection, or async upload/reload changes.

## Environment Setup

Ensure JDK 25 is active on `PATH` (Gradle toolchains also auto-provision JDK 25 for Gradle tasks; use `./gradlew` on Linux/macOS or `.\gradlew` on Windows PowerShell):

```sh
# POSIX (Linux/macOS): export JAVA_HOME="<path-to-jdk-25>" && export PATH="$JAVA_HOME/bin:$PATH"
# Windows PowerShell:    $env:JAVA_HOME = "<path-to-jdk-25>"; $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
```

## Standard Closed-Loop Debug Workflow

1. **Launch non-intrusive background client (VVL enabled — use a daemon/long-lived shell)**:
   ```sh
   ./gradlew :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true"
   ```
   - On Windows Agent terminals (Job Objects kill child trees when a short command exits), launch `runClientVvl` in a dedicated daemon task (`IsDaemon: true`) rather than spawning it from short-lived `restart` (or use `restart --keep-alive` inside a daemon slot).
   - Writes `voxelc-adapter/run/voxelc-automation/instance.json` for port auto-discovery.

2. **Wait for world load & dual-pipeline convergence (auto-restores minimized SDL3 windows)**:
   ```powershell
   java tools/VoxelCDebugCli.java wait-ready --timeout 180
   ```
   - Automatically calls `/api/automation/window` (`SDL_RestoreWindow`) if `windowIconified: true`; fast-fails with exit code `4` + `[WINDOW_ICONIFIED]` if OS policy prevents un-minimizing.

3. **One-Shot Scene Health Snapshot (`diagnose`)**:
   ```powershell
   java tools/VoxelCDebugCli.java diagnose --label triage
   ```
   - Produces a compact `agent_summary.json` (status, 3-sample zero-copy top-5 slowest World/Hand GPU sub-passes, Phase 1/2/Hand overflow & VVL alerts, center-pixel X-ray summary, and `<= 1280px` coordinate-ruled `preview_ruled.png`).

4. **Build 5-station testbench or switch scenarios / mutate world**:
   ```powershell
   java tools/VoxelCDebugCli.java testbench build
   java tools/VoxelCDebugCli.java scenario underwater_ocean
   java tools/VoxelCDebugCli.java world equip minecraft:diamond_block
   java tools/VoxelCDebugCli.java bookmark save my_view
   ```
   - Built-in presets (`ScenarioPresetCatalog`): `overworld_noon`, `overworld_sunset_rain`, `overworld_midnight_thunder`, `underwater_ocean`, `swamp_tint`, `snowy_taiga`, `nether_fog`, `end_sky` (optional `--x/--y/--z/--yaw/--pitch` overrides).

5. **Run LLM-Friendly Visual Diff (`diff_llm_overview.png` + `diff_signed.png` + Triplet 8x Crops + Auto-XRay)**:
   ```powershell
   java tools/VoxelCDebugCli.java compare --baseline vanilla --label check_vanilla
   java tools/VoxelCDebugCli.java compare --baseline save-golden --label scene_ref
   java tools/VoxelCDebugCli.java compare --baseline golden  --label scene_ref
   ```
   - `vanilla` switches to `OFF`, waits for all short-circuited sections to drain + `setupRender` discovery grace + `SectionRenderDispatcher` idle + `hasRenderedAllSections()`, captures live Vanilla via `Screenshot.takeScreenshot`, restores VoxelC mode, and automatically runs Pixel X-Ray on Top-2 anomaly clusters (inlined as `topClusters[].xraySummary` in `diff_report.json`; pass `--no-auto-xray` to skip).
   - **Recommended Agent inspection order**: (1) Read `diff_report.json` (`psnrDb`, `meanSignedLumaDelta`, `topClusters[].xraySummary`), (2) Inspect `crop_cluster_1.png` (`REF | CAND | SIGNED DIFF` 8x triplet strip), (3) Inspect `diff_llm_overview.png` (`<= 1280px` with 100px coordinate ruler & numbered `#1/#2/#3` boxes).

6. **Inspect GPU Sub-Pass Timings (`profile-passes`), Debug Views (`--view`), ROI & Offline `crop`**:
   ```powershell
   java tools/VoxelCDebugCli.java profile-passes --samples 5
   java tools/VoxelCDebugCli.java capture --view all --label all_views --ruler
   java tools/VoxelCDebugCli.java capture --view wireframe --roi 320,180,64,64 --zoom 4 --label wire_roi
   java tools/VoxelCDebugCli.java capture --tier stage_strip --label stage_check --hand
   java tools/VoxelCDebugCli.java crop path/to/image.png --roi 400,220,48,48 --zoom 8
   ```
   - `profile-passes --samples 5` uses zero-copy `CapturePreset.PROFILE_ONLY` (no readback barriers/copies) and returns `minMs` / `medianMs` / `p90Ms` + `sharePct` relative to `worldTotalMedianMs` (immune to WDDM spikes and GPU clock scaling).
   - `stage_strip` `counters.json` marks `timingsPerturbedByReadback: true` because pass-boundary staging copies are recorded; always use `profile-passes` for performance benchmarking.

7. **Pinpoint pixel root cause via Zero-Intrusion Pixel X-Ray & Live ISA**:
   ```powershell
   java tools/VoxelCDebugCli.java xray center --patch
   java tools/VoxelCDebugCli.java xray 640 360 --viewport 1280x720 --patch
   java tools/VoxelCDebugCli.java xray --pixels 640,420;640,390;640,360 --gpu-only
   java tools/VoxelCDebugCli.java isa --pass blit_voxel
   ```
   - `--patch` also exports a `Shaded | VisPrim` 8x side-by-side 32x32 context patch with coordinate rulers.

8. **Edit `.slang` or `.java` and iterate**:
   - **Fast single-command `.slang` loop (~3s on warm client)**:
     ```powershell
     java tools/VoxelCDebugCli.java hot-eval --pass blit_voxel --samples 3
     ```
     Reloads disk `.slang`, optionally jumps to `--bookmark <id>`, runs zero-copy `profile-passes`, pulls live driver `/api/shader-isa`, asserts `0` new VVL errors & `0` register spills, and optionally appends a row to `--append-tsv <path> --label <name>` (pairs with `.agents/skills/voxelc-hillclimb/SKILL.md`). Pass `--no-reload` to sample without recompiling.
   - **Standalone reload**: `java tools/VoxelCDebugCli.java reload` (recompiles disk `.slang`, awaits PSO swap + ISA refresh, asserts 0 new VVL errors).
   - **After runtime `.java` edits** (`src/main` or `src/client`; `src/test` is ignored): CLI warns `[STALE_JAVA_RUNTIME]`; for `voxelc-core` streaming/arena logic iterate in `< 1s` via `./gradlew replayTrace` (or direct `@voxelc-debug-core/build/trace-classpath.argfile`) first, then `shutdown` and relaunch the daemon client for live GPU confirmation.

9. **Export `< 2s` headless `.voxelc-repro` regression bundle & Guaranteed Anti-Zombie Teardown**:
   ```powershell
   java tools/VoxelCDebugCli.java export-repro --label bug_case --mode SCRUBBED_CI
   java tools/VoxelCDebugCli.java rollback
   java tools/VoxelCDebugCli.java shutdown
   ```
   - **3-Layer Anti-Zombie Teardown Defense:** (1) Always run `VoxelCDebugCli shutdown` in an unconditional final cleanup path (`shutdown` verifies `ProcessHandle` PID + `startInstant` exit and frees `automation.lock` / TCP port, escalating to descendant `destroyForcibly` only on the verified client PID); (2) terminate the `IsDaemon: true` launcher task if still open (critical on Windows Job Objects); (3) during formal `e2a-run` / `e2a-live` (`-Dvoxelc.e2a.nonce`), the in-client `E2aWatchdog` (TTL/idle/parent-PID + `Runtime.halt(2)`) self-terminates if an orchestrator crashes mid-run.

### Temporal Oscilloscope & 4-Lane Verification Quick Guide

Use the 4-lane split (`tools/ProbeCommand.java` + `tools/E2aLiveCommand.java` + `:voxelc-adapter:runClientWithAgent` / `runClientVvl` / `runClientSyncVal`) to isolate correctness hazards from production performance:
- **Lane 1 (`.\gradlew gpuSmoke`, `< 20 s`)**: Always-on SyncVal over an unfenced 3-frame back-to-back World+Hand submission + VMA zero-leak + live ISA.
- **Lane 2 (`runClientVvl`, Core VVL + `DebugAllocator`, SyncVal OFF, `720p` on warm `voxelc_autotest_terrain`)**: Run `java tools/VoxelCDebugCli.java probe --frames 32 --yaw-rate 6 --oracles abaFlicker,rotationalHole,flash` (single pre-allocated `HOST_CACHED` slab, `0` mid-burst `ImageIO`, PNG triplets exported post-burst only on flagged frames), `java tools/VoxelCDebugCli.java semantic-probe --oracles B1,B2,B3` (live ocean/canopy/stained-glass semantic material oracles), or one-shot `e2a-run` (executes yaw sweep + fixed-heading flight + seeded random-heading flight `--flight-seed <seed>` and writes nonce-signed `e2a_verdict.json`). Default automation render distance is `8` in-memory (restored on shutdown without mutating `options.txt`); pass `-Dvoxelc.automation.renderDistance=16` (or `0` to inherit `options.txt`) when stress-testing high-RD streaming / arena pressure.
- **Lane 3 (`:voxelc-adapter:runClientSyncVal`, Capture OFF, `VoxelC::*`-scoped)**: Run when `e2a-plan --base <sha>` flags `VulkanSync2` / `RenderGraph*` / `*ResourceState*` / `ViewportResourceSet` / `RingStagingBelt` / ring changes.
- **Lane 4 (`:voxelc-adapter:runClientWithAgent`, VVL OFF, `DebugAllocator` OFF, in-memory VSync/FPS-cap OFF)**: Run `java tools/VoxelCDebugCli.java e2a-live` (supports `--mode warm|cold`, `--rd`, `--horizon`, `--flight-sec`, `--perf-compat`, and opt-in `--with-semantic`—semantic `B1–B3` checks default OFF on Lane 4 because they belong to Lane 2; active numeric thresholds live in `tools/E2aLiveEvaluator.java` and the track `spec.md`). Pass `--with-vvl` strictly for diagnostic runs (marks `perturbedByVvl: true` and is ineligible for perf sign-off). Verify freshness and integrity with `java tools/VoxelCDebugCli.java verify-verdict <path>`.

## CLI Quick Reference

| Command | Endpoint / Mode | Purpose |
|---|---|---|
| `status` | `GET /api/automation/status` | Readiness, viewport, VVL count, FIFO mutex busy state |
| `wait-ready [--timeout N]` | `POST /api/automation/await-steady` | Wait for world load + steady frames (auto-restores minimized window) |
| `restore-window` | `POST /api/automation/window` | Un-minimize & raise SDL3 client window |
| `diagnose [--samples 3]` | `POST /api/capture/run` (`diagnose`) | Compact `agent_summary.json` + coordinate-ruled preview PNG |
| `profile-passes [--samples 5]` | `POST /api/capture/run` (`PROFILE_ONLY`) | Zero-copy multi-sample `min/median/p90` & `sharePct` GPU timings |
| `compare --baseline vanilla\|golden` | `POST /api/capture/run` (`compare`) | Signed diff + ruled overview + triplet 8x crops + auto Top-2 X-Ray |
| `capture --view <mode\|all>` | `POST /api/capture/run` (`views`) | Export 11 DebugViews + `views_grid.png` (`--roi`, `--zoom`, `--ruler`) |
| `capture --tier stage_strip` | `POST /api/capture/run` (`stage_strip`) | Pre-composite stages, `vis_prim`/`vis_stream`/`hiz`, counters (`--roi`) |
| `crop <png> --roi x,y,w,h` | Local offline (`ImageIO`) | Zero-GPU nearest-neighbor ROI crop + 1px pixel grid + coordinate ruler |
| `xray center \| <x> <y> [--patch]` | `POST /api/inspect/pixel` | Full GPU+CPU pixel X-ray + causal trace + optional `Shaded\|VisPrim` patch |
| `isa [--pass <name>]` | `GET /api/shader-isa` | Live Vulkan driver ISA (VGPR/SGPR/spills/LDS) |
| `reload` | `POST /api/automation/reload` | Recompile disk `.slang`, await PSO swap + ISA refresh |
| `hot-eval [--pass P] [--bookmark B]` | Composite (`reload`+`goto`+`profile`+`isa`) | Single-command ~3s warm `.slang` loop returning compact JSON + optional `--append-tsv` row |
| `world place\|break\|equip\|spawn` | `POST /api/automation/world-action` | Semantic world/entity/hand mutations (rollback-tracked) |
| `bookmark list\|save\|goto\|delete` | `POST /api/automation/bookmarks` | Persistent scene camera bookmarks |
| `goto` / `scenario` / `cmd` / `testbench` | `/api/automation/*` | Pose lock, 8 presets, server commands, 5-station testbench |
| `probe [--spec \| --frames ...]` | `POST /api/capture/probe` | Zero-stall `720p` single-slab temporal burst & yaw sweep (`abaFlicker`, `rotationalHole`, `flash`, `steadyRef`) |
| `e2a-plan --base <sha>` | Local git glob classifier | Deterministically maps changed files to required E2A lanes (`T-A` / `T-B` / `T-C` / `T-P`) |
| `e2a-run [--reuse-running] [--nonce U]` | Orchestrated Lane-2 VVL E2A + teardown | Runs nonce-signed `runClientVvl` visual/temporal checks, writes `e2a_verdict.json`, enforces verified PID teardown |
| `semantic-probe [--oracles B1,B2,B3]` | Live Lane-2 semantic visual oracles | Verifies `B1` ocean cross-ring height/color, `B2` canopy saturation/0-UV-anim/+Y luma, and `B3` stained glass continuity |
| `e2a-live [--mode warm\|cold] [--quick] [--roundtrip] [--perf-compat] [--with-semantic]` | Orchestrated Lane-4 Perf E2A (`runClientWithAgent`) | Runs VVL-free moving-world streaming/GC/RT/I/O/VRAM/ISA perf gates (`--quick` = 10s flight; `--roundtrip` reverses back; obeys `policyMaxActiveLod`) |
| `run-scenario <json\|preset> [--list] [--only ids] [--launch] [--rd N] [--export-repro-on-fail]` | JSON-driven on-demand scenario runner | Reuses existing `bookmarks`, `scenario`, `pose`, roundtrip `flight`, `frame-audit` (LOD policy/stale-LOD0/patchwork/eviction checks), `probe`, & auto `export-repro` on fail (`tools/scenarios/*.json`) |
| `verify-verdict [path] [--nonce U]` | Local mechanical verdict verifier | Auto-detects `e2a_live_verdict.json` / `e2a_verdict.json`; checks `passed`, `gitHead == HEAD`, `dirtyDiffSha`, `teardownVerified`, and Lane-4 integrity (`!perturbedByVvl`, `!enableVsync`, uncapped `maxFps`) |
| `export-repro` / `rollback` / `shutdown` | `/api/capture/repro`, `/api/automation/*` | `.voxelc-repro` archive, undo rollback, verified anti-zombie graceful stop |
