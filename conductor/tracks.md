# VoxelC Tracks

Development track registry for VoxelC (governed by `[DEC-20261210-02]` & `[DEC-20261217-01]` in [ACTIVE.md](./decisions/ACTIVE.md)). Completed and deferred historical tracks (including `U3`, `D1`, `L-0`, `T-1`, `L-1a`, `L-1b`, `L-2`, and Phase-0 `NO-GO` `L-3`) are archived under [conductor/archive/](./archive/).

## Active / Queued

| Track ID | Title | Status | Link |
|---|---|---|---|
| `lod_clean_closure_and_honest_gates_l4_20261217` | **Track L-4:** LOD Clean Closure & Honest Gates — Continuity-First Retention-Gated `L0 -> L1` Handoff (`0` `LevelChunk` RAM retention), Zero-Flash In-Place `L1 -> L4` Reparenting, 33-Ring Radial Star-Burst, `FM-2` Null-Payload Closure, Council Wave 0 (`A1` CI/3-OS Release/macOS-arm64/LZ4 JiJ/decoupled `jscpd <= 1.5%`/`[GATE-EDIT]`, `A2` Honest 3-State Judges without GC subtraction + Cold Unbaked Rift/Flash/Radial Oracles + Fixed Fuzz, `A3` Cross-Vendor Subgroup Guards & `18×3` SPIR-V Lint, `A4` ~33-Method Dead-Code Sweep, `A5-docs` Honest Positioning), Council Wave 1 (`AdapterPyramidArenaFuzzTest` & 3 Bounded Extractions), and Honest One-Shot Acceptance Gate (`[DEC-20261210-02]`, `[DEC-20261217-01]`) | [x] Completed (`bf56d786`) | [index](./tracks/lod_clean_closure_and_honest_gates_l4_20261217/index.md) |
| `frapi_ctm_mod_ecosystem_u4_20261210` | **Track U4:** Fabric FRAPI / Continuity CTM Mod Ecosystem, Stream 1 Tier A Promotion, `SpriteSourceEnumerator` & `.ktx2` JFA Upgrade (`[DEC-20261210-02]`, `[DEC-20261217-01]`) | [ ] New (Queued — Unlocked by `Track L-4` `bf56d786` 7/7 GTX 1070 Sign-Off; optional Post-`L-4` external two-JVM Vanilla-vs-VoxelC bench mod runs cleanly as a separate follow-up track) | [index](./tracks/frapi_ctm_mod_ecosystem_u4_20261210/index.md) |
| `stage2_temporal_substrate_and_light_cache_20261206` | **Stage 2 (P4):** Temporal Reprojection Substrate, `uLightHistory` Cache & Hi-Z Gating | [ ] Frozen (After `U4`) | [index](./tracks/stage2_temporal_substrate_and_light_cache_20261206/index.md) |
| `stage3_shader_operator_fusion_20261207` | **Stage 3 (P5):** Unified `CanvasSurface`, Slang LayerStack, LabPBR & Cone Tracing SDK | [ ] Frozen (After `Stage 2`) | [index](./tracks/stage3_shader_operator_fusion_20261207/index.md) |
| `stream3_smooth_horizon_heightfield_u35_20261210` | **Track U3.5:** `Stream 3` 2.5D Smooth Horizon Heightfield (`LOD 5..7`, `512–2048c = 32.8 km`), `uHorizonCsg` / `csgFace3` Overhangs, `BLIT_HORIZON` Directly on `CanvasSurface` + `voxelcSampleHorizonNormal`, Mountain Relief, Canopy Optics & Pack-0 Aerial Perspective (`[DEC-20261207-02]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`) | [ ] New (Queued — Strictly After `Stage 3`) | [index](./tracks/stream3_smooth_horizon_heightfield_u35_20261210/index.md) |

## Deferred / On Hold

| Track ID | Title | Status | Link |
|---|---|---|---|
| `rendering_research_workbench_p6_20261207` | **P6:** Rendering Research Workbench & Secondary-Ray `4×4×4` 64-Tree Brickmap (On-Demand After `Stage 3` / `U3.5`, inheriting `U1`'s `long[64]` verbatim) | [ ] Deferred | [index](./tracks/rendering_research_workbench_p6_20261207/index.md) |
