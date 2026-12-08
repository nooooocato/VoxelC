---
name: voxelc-render-debug
description: AI-native closed-loop Vulkan rendering debugging and live E2A verification SOP for VoxelC using tools/VoxelCDebugCli.java, dev-only voxelc-debug-core + voxelc-debug-fabric, 5-station render testbench, multi-scenario matrix, cold-path N+3 pass capture, arbitrary-pixel X-ray, and headless .voxelc-repro replay.
---

# VoxelC Closed-Loop Rendering Debug SOP

Use this skill whenever diagnosing rendering glitches (missing faces, UV/atlas offsets, biome tint, cutout alpha, water/translucent sorting, lighting/AO, fog/sky, Hi-Z false culling, or VVL errors) or profiling/verifying live-GPU changes in VoxelC.

> **Architecture Note**: All debug harness code lives exclusively in dev-only modules `voxelc-debug-core` (pure Java/Vulkan) and `voxelc-debug-fabric` (Fabric companion mod loaded only in `runClientWithAgent` / `runClientVvl` via `-Dfabric.addMods`; **0 bytes** in release `voxelc.jar`). All stateful HTTP/CLI actions execute through a strict FIFO `StatefulActionMutex` so overlapping commands never interleave.

## Environment Setup (Windows PowerShell 7)

Ensure JDK 25 is active on `PATH` (Gradle toolchains also auto-provision JDK 25 for `./gradlew` tasks):

```powershell
$env:JAVA_HOME = "<path-to-jdk-25>"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
```

## Standard Closed-Loop Debug Workflow

1. **Launch non-intrusive background client (VVL enabled — ALWAYS use daemon/long-lived shell on Windows)**:
   ```powershell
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
   java tools/VoxelCDebugCli.java isa --pass blit_voxel
   ```
   - `--patch` also exports a `Shaded | VisPrim` 8x side-by-side 32x32 context patch with coordinate rulers.

8. **Edit `.slang` or `.java` and iterate**:
   - **After `.slang` edits**: `java tools/VoxelCDebugCli.java reload` (recompiles disk `.slang`, awaits PSO swap + ISA refresh, asserts 0 new VVL errors).
   - **After runtime `.java` edits** (`src/main` or `src/client`; `src/test` is ignored): CLI warns `[STALE_JAVA_RUNTIME]`; run `shutdown` and relaunch the daemon client.

9. **Export `< 2s` headless `.voxelc-repro` regression bundle & Clean Up**:
   ```powershell
   java tools/VoxelCDebugCli.java export-repro --label bug_case --mode SCRUBBED_CI
   java tools/VoxelCDebugCli.java rollback
   java tools/VoxelCDebugCli.java shutdown
   ```

## CLI Quick Reference

| Command | Endpoint / Mode | Purpose |
|---|---|---|
| `status` | `GET /api/automation/status` | Readiness, viewport, VVL count, FIFO mutex busy state |
| `wait-ready [--timeout N]` | `POST /api/automation/await-steady` | Wait for world load + steady frames (auto-restores minimized window) |
| `restore-window` | `POST /api/automation/window` | Un-minimize & raise SDL3 client window |
| `diagnose [--samples 3]` | `POST /api/capture/run` (`diagnose`) | Compact `agent_summary.json` + coordinate-ruled preview PNG |
| `profile-passes [--samples 5]` | `POST /api/capture/run` (`PROFILE_ONLY`) | Zero-copy multi-sample `min/median/p90` & `sharePct` GPU timings |
| `compare --baseline vanilla\|golden` | `POST /api/capture/run` (`compare`) | Signed diff + ruled overview + triplet 8x crops + auto Top-2 X-Ray |
| `capture --view <mode\|all>` | `POST /api/capture/run` (`views`) | Export 9 DebugViews + `views_grid.png` (`--roi`, `--zoom`, `--ruler`) |
| `capture --tier stage_strip` | `POST /api/capture/run` (`stage_strip`) | Pre-composite stages, `vis_prim`/`vis_stream`/`hiz`, counters (`--roi`) |
| `crop <png> --roi x,y,w,h` | Local offline (`ImageIO`) | Zero-GPU nearest-neighbor ROI crop + 1px pixel grid + coordinate ruler |
| `xray center \| <x> <y> [--patch]` | `POST /api/inspect/pixel` | Full GPU+CPU pixel X-ray + causal trace + optional `Shaded\|VisPrim` patch |
| `isa [--pass <name>]` | `GET /api/shader-isa` | Live Vulkan driver ISA (VGPR/SGPR/spills/LDS) |
| `reload` | `POST /api/automation/reload` | Recompile disk `.slang`, await PSO swap + ISA refresh |
| `world place\|break\|equip\|spawn` | `POST /api/automation/world-action` | Semantic world/entity/hand mutations (rollback-tracked) |
| `bookmark list\|save\|goto\|delete` | `POST /api/automation/bookmarks` | Persistent scene camera bookmarks |
| `goto` / `scenario` / `cmd` / `testbench` | `/api/automation/*` | Pose lock, 8 presets, server commands, 5-station testbench |
| `trace` / `export-repro` / `rollback` / `shutdown` | `/api/automation/*`, `/api/capture/repro` | Tick traces, `.voxelc-repro` archive, undo rollback, graceful stop |
