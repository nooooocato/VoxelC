---
name: voxelc-render-debug
description: AI-native closed-loop Vulkan rendering debugging SOP for VoxelC using tools/VoxelCDebugCli.java, dev-only voxelc-debug-core + voxelc-debug-fabric, 5-station render testbench, multi-scenario matrix, cold-path N+3 pass capture, arbitrary-pixel X-ray, and headless .voxelc-repro replay.
---

# VoxelC Closed-Loop Rendering Debug SOP

Use this skill whenever diagnosing rendering glitches (missing faces, UV/atlas offsets, biome tint, cutout alpha, water/translucent sorting, lighting/AO, fog/sky, Hi-Z false culling, or VVL errors) or verifying visual/shader fixes in VoxelC.

> **Architecture Note**: All debug harness code lives exclusively in dev-only modules `voxelc-debug-core` (pure Java/Vulkan) and `voxelc-debug-fabric` (Fabric companion mod loaded only in `runClientWithAgent` / `runClientVvl` via `-Dfabric.addMods`; **0 bytes** in release `voxelc.jar`).

## Environment Setup (Windows PowerShell 7)

```powershell
$env:JAVA_HOME = "H:\Coding Tools\jbrsdk-25.0.5.1-windows-x64-b635.102"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
```

## Standard Closed-Loop Debug Workflow

1. **Launch non-intrusive background client (VVL enabled)**:
   ```powershell
   ./gradlew :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true"
   ```
   - Automatically creates/loads `voxelc_autotest` without stealing window focus, grabbing the physical mouse, or modifying `options.txt` (in-memory muted).
   - Writes `voxelc-adapter/run/voxelc-automation/instance.json` for port auto-discovery.

2. **Wait for world load & dual-pipeline convergence**:
   ```powershell
   java tools/VoxelCDebugCli.java wait-ready --timeout-sec 180
   ```

3. **Build deterministic 5-station testbench (optional, losslessly reversible)**:
   ```powershell
   java tools/VoxelCDebugCli.java testbench build
   ```
   - Stations cover: (1) Enclosed Darkroom / LightGrid, (2) Cutout & Alpha-Test Foliage, (3) Frozen Translucent Fluids & Glass, (4) Biome Tint & Double-Layer Grass Side, (5) Entities / Dynamic Stream 2.

4. **Switch environmental scenarios (Multi-Scenario Matrix)**:
   ```powershell
   java tools/VoxelCDebugCli.java scenario list
   java tools/VoxelCDebugCli.java scenario underwater_ocean
   ```
   - Built-in presets (`ScenarioPresetCatalog`): `overworld_noon`, `overworld_sunset_rain`, `overworld_midnight_thunder`, `underwater_ocean`, `swamp_tint`, `snowy_taiga`, `nether_fog`, `end_sky`.
   - Switching presets automatically cleans up prior fluid immersion pockets & status effects; `rollback` restores every dimension, block, biome, dayTime, weather, and player state losslessly.

5. **Run Dual-Baseline Visual Diff (`2x2` + `8x` zoomed anomaly crops)**:
   ```powershell
   java tools/VoxelCDebugCli.java compare --baseline vanilla --label check_vanilla
   java tools/VoxelCDebugCli.java compare --baseline save-golden --label scene_ref
   java tools/VoxelCDebugCli.java compare --baseline golden  --label scene_ref
   ```
   - `vanilla` automatically captures a live pure-Vanilla reference frame (`DebugViewMode.OFF` + `Screenshot.takeScreenshot`) and restores VoxelC mode; `save-golden` / `golden` save and compare against named golden baselines.
   - Outputs under `build/reports/agent-captures/<timestamp>_<label>/` (`compare_2x2.png`, `crop_0_8x.png`, `diff_report.json`).

6. **Inspect intermediate GPU stages, Debug Views & Full Sub-Pass Timings (Cold-Path N+3 Capture)**:
   ```powershell
   java tools/VoxelCDebugCli.java capture --tier stage_strip --label stage_check --hand
   java tools/VoxelCDebugCli.java capture --view wireframe --label wire_check
   java tools/VoxelCDebugCli.java capture --view all --label all_views
   java tools/VoxelCDebugCli.java profile-passes
   ```
   - Tiers: `summary` (counters only), `stage_strip` (top-left oriented `1_after_seed`..`4_after_translucent` + `5_after_hand` + `vis_prim.png` + `vis_depth.png` + `vis_stream.png` + `hiz_mips.png` + `counters.json` including `phase1`, `phase2`, `hand` counters/activeTiles/indirectArgs, and full `worldSubPassTimingsMs` + `handSubPassTimingsMs`), `raw_slice`.
   - `--view <mode|all|m1,m2,...>` temporarily switches `DebugViewMode` (`shaded`, `wireframe`, `normal_material`, `reversed_z_depth`, `tile_heatmap`, `section_boundary`, `uv_ao`, `hiz_pyramid`, `white_ao`), writes top-left `view_<mode>.png` + labeled `views_grid.png`, and restores the original mode.
   - `profile-passes` captures a lightweight cold-path frame returning exact hardware GPU durations (ms) for every executed World (~26 passes, splitting Opaque vs Cutout raster, Hi-Z Stage A vs B, and all 8 Phase 2 sub-passes) and Hand (10 passes) node.

7. **Pinpoint pixel root cause via Zero-Intrusion Pixel X-Ray**:
   ```powershell
   java tools/VoxelCDebugCli.java xray 640 360 --viewport 1280x720
   ```
   - Returns GPU `VisBuffer64` + exact GPU-formula `(worldX, worldY, worldZ, planeU, planeV, texU, texV)` + `stageColors` + `3x3` neighborhood + long-range CPU `ModelBlockRenderer` raycast + `MissingGeometryTracer` causal verdict (`SECTION_NOT_RESIDENT`, `HIZ_OCCLUDED`, `TILE_BIN_DROPPED`, `TRANSLUCENT_ROUTED`, `CUTOUT_MASK_REJECTED`, `DEPTH_OCCLUDED_BY_NEARER`).

8. **Edit `.slang` or `.java` and iterate**:
   - **After `.slang` edits**: hot-reload in seconds (awaits real `GpuRenderSession` PSO swap + refreshed `/api/shader-isa` + asserts 0 new VVL errors):
     ```powershell
     java tools/VoxelCDebugCli.java reload
     ```
   - **After `.java` edits**: CLI automatically prints `[STALE_JAVA_RUNTIME]` warning; run:
     ```powershell
     java tools/VoxelCDebugCli.java restart
     ```

9. **Export deterministic `< 2s` headless `.voxelc-repro` regression bundle**:
   ```powershell
   java tools/VoxelCDebugCli.java export-repro --label bug_case --mode SCRUBBED_CI
   ```
   - `SCRUBBED_CI` (default) erases 100% of proprietary RGB texels into a deterministic checkerboard while preserving exact alpha & 1-bit `CutoutAlphaMask` (CI-safe).
   - Replay headlessly on Vulkan + VVL via `HeadlessReproRunner.replay(Path)` in `:voxelc-debug-core:gpuSmoke`.

10. **Rollback & Graceful Shutdown**:
    ```powershell
    java tools/VoxelCDebugCli.java rollback
    java tools/VoxelCDebugCli.java shutdown
    ```

## CLI Quick Reference

| Command | Endpoint | Purpose |
|---|---|---|
| `status` | `GET /api/automation/status` | Live readiness, viewport, world, VVL count |
| `wait-ready` | `POST /api/automation/await-steady` | Wait for world load + VoxelC/Vanilla chunk convergence |
| `reload` | `POST /api/automation/reload` | Recompile disk `.slang`, await PSO swap + ISA refresh |
| `goto <id \| x y z [yaw pitch]>` | `POST /api/automation/pose` | Deterministic pose lock (`--unlock` to release) |
| `scenario [list \| <id>]` | `POST /api/automation/scenario` | List/apply 8 environment presets |
| `cmd <mc command>` | `POST /api/automation/command` | Singleplayer level-4 server command |
| `testbench [build\|teardown]` | `POST /api/automation/testbench` | 5-station deterministic render testbench |
| `compare --baseline vanilla\|golden\|save-golden` | `POST /api/capture/run` | Live Vanilla / Golden PSNR/MAE + `2x2` + `8x` crops |
| `capture --tier stage_strip` | `POST /api/capture/run` | Cold-path N+3 pass artifacts (`vis_prim`/`vis_stream`/`hiz`) & counters |
| `capture --view wireframe\|all` | `POST /api/capture/run` | Export single/multi DebugView PNGs + `views_grid.png` (auto-restores mode) |
| `profile-passes [--no-hand]` | `POST /api/capture/run` | Full World (~26) + Hand (10) per-pass GPU millisecond breakdown |
| `xray <x> <y> --viewport WxH` | `POST /api/inspect/pixel` | Full GPU+CPU pixel X-ray & causal trace |
| `trace <list\|start\|stop\|play\|step>` | `POST /api/automation/traces` | Tick-level record/replay/single-step |
| `export-repro --mode SCRUBBED_CI` | `POST /api/capture/repro` | Compact remapped `.voxelc-repro` ZIP archive |
| `rollback` | `POST /api/automation/rollback` | Lossless undo of all world/player/scenario mutations |
| `shutdown` / `restart` | `POST /api/automation/shutdown` | Graceful stop or rebuild-and-relaunch loop |
