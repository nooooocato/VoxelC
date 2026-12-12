# VoxelC Tracks

Development track registry for VoxelC (governed by `[DEC-20261210-01]`, `[DEC-20261210-02]` & `[DEC-20261212-01]` in [ACTIVE.md](./decisions/ACTIVE.md)).

## Active / Queued

| Track ID | Title | Status | Link |
|---|---|---|---|
| `voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210` | **Track U3:** `3D` Voxel Pyramid `LOD 1..4` (`<= 512c`), `LOD 1..2` `MacroCard16` Stream-1 Proxies, `nodeShift[10:8]`, Porter-Duff Anti-Baldness, `<= 4,096`-Slot Zoom Cone + `uSectionVisibleBits`, `.vclod` v5 Mmap Store & Isolated Child-JVM `.mca` Baker (`[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261212-01]`) | [ ] Ready (**Next Active Priority 1** — Unlocked after `U2` sign-off & archival) | [index](./tracks/voxel_lod_pyramid_antibaldness_and_mca_baker_u3_20261210/index.md) |
| `stream3_smooth_horizon_heightfield_u35_20261210` | **Track U3.5:** `Stream 3` 2.5D Smooth Horizon Heightfield (`LOD 5..7`, `512–2048c = 32.8 km`), `uHorizonCsg` / `csgFace3` Overhangs, `BLIT_HORIZON` (`+0` `BLIT_VOXEL` VGPR), Mountain Relief, Canopy Optics & Pack-0 Aerial Perspective (`[DEC-20261207-02]`, `[DEC-20261210-01]`, `[DEC-20261210-02]`) | [ ] New (Queued — Strictly After `U3` Green) | [index](./tracks/stream3_smooth_horizon_heightfield_u35_20261210/index.md) |
| `frapi_ctm_mod_ecosystem_u4_20261210` | **Track U4:** Fabric FRAPI / Continuity CTM Mod Ecosystem, Stream 1 Tier A Promotion, `SpriteSourceEnumerator` & `.ktx2` JFA Upgrade (`[DEC-20261210-01]`, `[DEC-20261210-02]`) | [ ] New (Queued — Strictly After `U3.5`) | [index](./tracks/frapi_ctm_mod_ecosystem_u4_20261210/index.md) |
| `stage2_temporal_substrate_and_light_cache_20261206` | **Stage 2 (P4):** Temporal Reprojection Substrate, `uLightHistory` Cache & Hi-Z Gating | [ ] Frozen (After `U4`) | [index](./tracks/stage2_temporal_substrate_and_light_cache_20261206/index.md) |
| `stage3_shader_operator_fusion_20261207` | **Stage 3 (P5):** Unified `CanvasSurface`, Slang LayerStack, LabPBR & Cone Tracing SDK | [ ] Frozen (After `Stage 2`) | [index](./tracks/stage3_shader_operator_fusion_20261207/index.md) |

## Deferred / On Hold

| Track ID | Title | Status | Link |
|---|---|---|---|
| `rendering_research_workbench_p6_20261207` | **P6:** Rendering Research Workbench & Secondary-Ray `4×4×4` 64-Tree Brickmap (On-Demand After `Stage 3`, inheriting `U1`'s `long[64]` verbatim) | [ ] Deferred | [index](./tracks/rendering_research_workbench_p6_20261207/index.md) |

## Completed (Archived)

| Track ID | Title | Status | Link |
|---|---|---|---|
| `band1_live_optical_lod_and_focal_zoom_u2_20261210` | **Track U2:** Band-1 Live Optical/Topological `LOD 0` (`BSK-on-80B` + Cross-Band Foundation), `RASTER_MICRO_CUTOUT`, `0 ms` Focal Zoom, `64 MiB` Sidecar Retirement & 4-Preset UI (`[DEC-20261210-01]`, `[DEC-20261210-02]`, `[DEC-20261212-01]`) | [x] Completed & Archived (4-Lane + 7-scene sign-off on `a85acde8`; post-review & hotfixes sealed on `31ca319b`) | [archive](./archive/band1_live_optical_lod_and_focal_zoom_u2_20261210/index.md) |
| `unified_lod_backbone_and_watertight_floor_u1_20261210` | **Track U1:** Unified LOD Backbone, Four-SSOT Consolidation (`NodeKey`, Single-Thread Residency + Seqlock `octantFullOpaque8`, `26.8 KB` 64-Tree IR, `PlanarGreedyMergeKernel`, `commitNodeSwap`) & Watertight `LOD 0..1` Floor (`[DEC-20261210-01]`, `[DEC-20261210-02]`) | [x] Completed & Archived (4-Lane + 5-scene human sign-off on `143b2d21`) | [archive](./archive/unified_lod_backbone_and_watertight_floor_u1_20261210/index.md) |

## Superseded (Archived)

| Track ID | Title | Status | Link |
|---|---|---|---|
| `lod_visual_rescue_and_zero_moat_handoff_20261210` | **P3.3:** LOD Visual Rescue & Zero-Moat Handoff *(Phases 1–3 landed; Phase 4 exit gate hit kill-switch and carried forward into `Track U1` per `[DEC-20261210-02]`)* | [-] Superseded -> `U1` | [archive](./archive/lod_visual_rescue_and_zero_moat_handoff_20261210/index.md) |
| `sp_local_mca_prebake_20261210` | **P3.4:** Singleplayer Local `.mca` Offline Pre-Encoding *(Consolidated into `Track U3` isolated child-JVM baker per `[DEC-20261210-02]`)* | [-] Superseded -> `U3` | [archive](./archive/sp_local_mca_prebake_20261210/index.md) |
| `frapi_ctm_hybrid_and_stream1_tier_a_20261208` | **P3.5:** COW-Snapshot FRAPI/CTM & Topological Micro-LOD *(Unbundled cleanly into `Track U2` + `Track U4` per `[DEC-20261210-02]`)* | [-] Superseded -> `U2` + `U4` | [archive](./archive/frapi_ctm_hybrid_and_stream1_tier_a_20261208/index.md) |

## Dropped / Cancelled

| Track ID | Title | Status | Link |
|---|---|---|---|
| `human_ai_copilot_ab_hotswap_20261207` | Human-AI Co-Pilot Protocol, A/B UI & DCEVM Hot-Swap | [x] Dropped | — (Removed) |
