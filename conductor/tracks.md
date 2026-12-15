# VoxelC Tracks

Development track registry for VoxelC (governed by `[DEC-20261210-01]`, `[DEC-20261210-02]` & `[DEC-20261215-01]` in [ACTIVE.md](./decisions/ACTIVE.md)).

## Active / Queued

| Track ID | Title | Status | Link |
|---|---|---|---|
| `voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210` | **Track U3:** `3D` Voxel Pyramid `LOD 1..4` (`<= 512c`), `LOD 1..2` `MacroCard16` Stream-1 Proxies, `nodeShift[10:8]`, Porter-Duff Anti-Baldness, `<= 4,096`-Slot Zoom Cone + `uSectionVisibleBits`, `.vclod` v5 Mmap Store & Isolated Child-JVM `.mca` Baker (`[DEC-20261210-01]`, `[DEC-20261210-02]`) | [x] Completed (`4bbf8e65`) | [index](./tracks/voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210/index.md) |
| `lod_observability_freeze_and_offline_workbench_d1_20261215` | **Track D1:** Dev-Only LOD Observability, Streaming Freeze & Detached Inspection FreeCam, Orthogonal `LOD 0..4` / `fine1m` / Stream `RenderDebugFilter`, Live 4-Layer X-Ray / Column / 2D Quadtree Map, Pure-Java Offline `.vclod5` Analyzer (`vclod-inspect`), Dual-Mode Web Inspector `LOD Workbench` (`inspector-server`) & E2A Offline Audit / Close-Up Seam Probes (`0 B` in release `voxelc.jar`) (`[DEC-20261207-01]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261215-01]`) | [ ] New (Active Next — Before `U3.1` Phase 6 Polish) | [index](./tracks/lod_observability_freeze_and_offline_workbench_d1_20261215/index.md) |
| `lod13_architectural_precision_anisotropic_and_spyglass_closure_u31_20261214` | **Track U3.1:** Consolidated `world` Foundation + Epoch-4 Volumetric `LOD 1..4` Pyramid (`64-bit` `BlockStateFlagBit`, `faceMat6`/`modelMask4x4x4`, `CanonicalColumnSectionCarrier`, `128 m` Quadrant `"VCLD"` Storage + `<= 64 B/sec` Sidecar, `PorterDuffPyramidRollup`, `2:1` Skirts, `word1[16]` Water Parity, TLSF-Legal `P0` Glass, `GOAL-1..6` & `REQ-01..44` Zero-Regression, `7.25°` Spyglass/`FM-3` Closure) (`[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261215-01]`) | [~] In Progress (Paused at Phase 6 — Resuming After `D1`) | [index](./tracks/lod13_architectural_precision_anisotropic_and_spyglass_closure_u31_20261214/index.md) |
| `frapi_ctm_mod_ecosystem_u4_20261210` | **Track U4:** Fabric FRAPI / Continuity CTM Mod Ecosystem, Stream 1 Tier A Promotion, `SpriteSourceEnumerator` & `.ktx2` JFA Upgrade (`[DEC-20261210-01]`, `[DEC-20261210-02]`) | [ ] New (Queued — Strictly After `U3.1`) | [index](./tracks/frapi_ctm_mod_ecosystem_u4_20261210/index.md) |
| `stage2_temporal_substrate_and_light_cache_20261206` | **Stage 2 (P4):** Temporal Reprojection Substrate, `uLightHistory` Cache & Hi-Z Gating | [ ] Frozen (After `U4`) | [index](./tracks/stage2_temporal_substrate_and_light_cache_20261206/index.md) |
| `stage3_shader_operator_fusion_20261207` | **Stage 3 (P5):** Unified `CanvasSurface`, Slang LayerStack, LabPBR & Cone Tracing SDK | [ ] Frozen (After `Stage 2`) | [index](./tracks/stage3_shader_operator_fusion_20261207/index.md) |
| `stream3_smooth_horizon_heightfield_u35_20261210` | **Track U3.5:** `Stream 3` 2.5D Smooth Horizon Heightfield (`LOD 5..7`, `512–2048c = 32.8 km`), `uHorizonCsg` / `csgFace3` Overhangs, `BLIT_HORIZON` Directly on `CanvasSurface` + `voxelcSampleHorizonNormal`, Mountain Relief, Canopy Optics & Pack-0 Aerial Perspective (`[DEC-20261207-02]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`) | [ ] New (Queued — Strictly After `Stage 3`) | [index](./tracks/stream3_smooth_horizon_heightfield_u35_20261210/index.md) |

## Deferred / On Hold

| Track ID | Title | Status | Link |
|---|---|---|---|
| `rendering_research_workbench_p6_20261207` | **P6:** Rendering Research Workbench & Secondary-Ray `4×4×4` 64-Tree Brickmap (On-Demand After `Stage 3` / `U3.5`, inheriting `U1`'s `long[64]` verbatim) | [ ] Deferred | [index](./tracks/rendering_research_workbench_p6_20261207/index.md) |

## Superseded

| Track ID | Title | Status | Link |
|---|---|---|---|
| `lod_visual_rescue_and_zero_moat_handoff_20261210` | **P3.3:** LOD Visual Rescue & Zero-Moat Handoff *(Phases 1–3 landed; Phase 4 exit gate hit kill-switch and carried forward into `Track U1` per `[DEC-20261210-02]`)* | [-] Superseded -> `U1` | [archive](./archive/lod_visual_rescue_and_zero_moat_handoff_20261210/index.md) |
| `sp_local_mca_prebake_20261210` | **P3.4:** Singleplayer Local `.mca` Offline Pre-Encoding *(Consolidated into `Track U3` isolated child-JVM baker per `[DEC-20261210-02]`)* | [-] Superseded -> `U3` | [archive](./archive/sp_local_mca_prebake_20261210/index.md) |
| `frapi_ctm_hybrid_and_stream1_tier_a_20261208` | **P3.5:** COW-Snapshot FRAPI/CTM & Topological Micro-LOD *(Unbundled cleanly into `Track U2` + `Track U4` per `[DEC-20261210-02]`)* | [-] Superseded -> `U2` + `U4` | [archive](./archive/frapi_ctm_hybrid_and_stream1_tier_a_20261208/index.md) |
