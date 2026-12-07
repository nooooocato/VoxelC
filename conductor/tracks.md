# VoxelC Tracks

Active and completed development tracks for VoxelC.

| Track ID | Title | Status | Link |
|---|---|---|---|
| `agent_closed_loop_debug_harness_20261206` | **Priority 0 (Before Stage 1):** AI-Native Closed-Loop Rendering Debug, Cold-Path Pass Inspection, Pixel X-Ray & Headless Reproduction Harness | [x] Completed (Priority 0) | [agent_closed_loop_debug_harness_20261206](./tracks/agent_closed_loop_debug_harness_20261206/index.md) |
| `human_ai_copilot_ab_hotswap_20261207` | **Priority 0.5 (Before Stage 1):** Human-AI Co-Pilot Protocol (`AUTOPILOT`/`ADVISOR`/`OBSERVER`), `Pin Case Card`, Tri-Dimensional A/B Experimentation & 3-Zone Guarded JBR 25 DCEVM Hot-Swap | [ ] New (Priority 0.5) | [human_ai_copilot_ab_hotswap_20261207](./tracks/human_ai_copilot_ab_hotswap_20261207/index.md) |
| `stage1_tile_dispatch_and_blit_opt_20261206` | **Stage 1 (Priority 1):** VisBuffer Ping-Pong & Hand ROI, 8x8 Tile Classification & Indirect Shading, `BLIT_VOXEL` De-Hotspotting & FP16 Unlock | [ ] New (Priority 1) | [stage1_tile_dispatch_and_blit_opt_20261206](./tracks/stage1_tile_dispatch_and_blit_opt_20261206/index.md) |
| `stage2_temporal_substrate_and_light_cache_20261206` | **Stage 2 (Priority 2, after Stage 1):** Universal Temporal Reprojection Substrate, `prev_` Ping-Pong History SDK, `4B/px` Smooth Light Cache & Motion-Aware Hi-Z Gating | [ ] New (Priority 2) | [stage2_temporal_substrate_and_light_cache_20261206](./tracks/stage2_temporal_substrate_and_light_cache_20261206/index.md) |
| `stage3_shader_operator_fusion_20261207` | **Stage 3 (Priority 3, after Stage 2):** Composable Slang Shader Operators, Deterministic Binary-Cut Pass Fusion & `GpuProfileRegistry` ISA Gating | [ ] New (Priority 3) | [stage3_shader_operator_fusion_20261207](./tracks/stage3_shader_operator_fusion_20261207/index.md) |
| `dual_tier_texture_contract_p0_20261204` | **Priority 4 (Resume Phase 3/4, after Stage 3):** Dual-Tier Bindless Texture System, `voxelc-texture` KTX2 (Basis Universal) Pipeline & GPU Binary Contract De-Overloading (P0) | [~] Ready to Resume (Priority 4 — Phase 3/4) | [dual_tier_texture_contract_p0_20261204](./tracks/dual_tier_texture_contract_p0_20261204/index.md) |
| `world_streaming_lod_v4_20261203` | **Priority 5 (after Priority 4):** Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD & 4-Port Cross-Loader Decoupling | [ ] New (Priority 5 — After `dual_tier_texture_contract_p0_20261204`) | [world_streaming_lod_v4_20261203](./tracks/world_streaming_lod_v4_20261203/index.md) |
| `rendering_research_workbench_p6_20261207` | **Priority 6 (after Priority 5 — Research Era Gateway):** Scope-Capped Thin Rendering Research Workbench (`RGBA32F` Progressive Ground-Truth Accumulator, 4 Stateless `.venv` Referees & Git-Ignored Math Scratchpad Protocol) | [ ] New (Priority 6 — After `world_streaming_lod_v4_20261203`) | [rendering_research_workbench_p6_20261207](./tracks/rendering_research_workbench_p6_20261207/index.md) |

---

## Post-Priority-6 Open Rendering Breakthrough Topic Pool (On-Demand Track Instantiation)

Once `rendering_research_workbench_p6_20261207` completes, VoxelC's core GPU binary contracts (`17b/13b PrimId`, `64B SectionMeta`, `176B TemporalUniforms`), multi-scale `Clipmap Voxel LOD 0..5`, unified `BlockStateDescriptorTable`, and `Stage 3` Composable Slang Operators are all frozen.

To preserve full mathematical freedom and **zero planning/engineering bloat**, breakthrough topics below are **intentionally NOT pre-locked with rigid `spec.md` files ahead of time**. Pick any direction on demand via `/conductor-new-track`:

- **Anti-Bloat Research & Graduation Discipline (Binding for All Research Tracks)**:
  1. **Throwaway Scratchpad**: All `SymPy` derivations, `SciPy` polynomial/LUT fits, `Z3` FP16 bounds proofs, and parameter sweeps run inside git-ignored, CI/PMD/`jscpd`/`repoAtlas`-exempt `research/scratch/`. Never expand `tools/workbench/` beyond its 4 stateless universal referees.
  2. **On-Demand Ground Truth**: Mount a temporary 1-spp unbiased Slang Reference Operator via `Stage 3` `VirtualShaderOverlay` into Priority 6's `RGBA32F` progressive accumulator only when a topic needs physical Monte Carlo / multi-scattering ground truth.
  3. **Clean Graduation**: Commit only the winning `Stage 3` `.slang` operator (+ `contractTest` / `.voxelc-repro` test) and a 1-page `conductor/tracks/<track_id>/ablation.md` recording the minimal 15–30 line reproducible constant/LUT formula snippet, Pareto verdict (`FLIP`, `2D FFT`, `Temporal Flicker`, `Pass ms`, `VGPR`), and **Dead-End Ledger** (falsified approaches & root causes).

### Candidate Breakthrough Directions (Unordered / Pick on Demand)
1. **Voxel-Native Temporal AA, Super-Resolution (TSR) & Disocclusion Frame Extrapolation**: Analytic ray-plane & `VisBuffer64` sub-pixel antialiasing, spectral-preserving temporal upscaling, and low-latency frame extrapolation consuming Stage 2's `uTemporal` and `disoccludedTiles`.
2. **Multi-Scale Clipmap Soft Shadows & Analytic/Cone Voxel AO**: Ultra-low-VGPR (`<= 64`) multi-scale ray/cone occlusion and penumbra estimation traversing `Priority 5` `Clipmap Voxel LOD 0..5` (`1m..32m` macro-voxels) without BVH build overhead.
3. **Real-Time Voxel Global Illumination & Spatio-Temporal Surface/Screen Hybrid Denoising**: Multi-bounce radiance caching and importance-sampled indirect lighting driven by `BlockStateDescriptorTable` (`lightEmission`, `opaqueRatio`, `lodProxyMaterialId`), `Clipmap LOD 0..5`, and Stage 2 `prev_` Ping-Pong history.
4. **Long-Horizon Atmospheric Multi-Scattering, Aerial Perspective & Volumetric Media**: Minimax/LUT-fitted physical sky transmittance, multi-scattering aerial perspective across 64–256 chunk Clipmap horizons, and temporal volumetric clouds/fog.
