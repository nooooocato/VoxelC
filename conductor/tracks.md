# VoxelC Tracks

Active and completed development tracks for VoxelC.

| Track ID | Title | Status | Link |
|---|---|---|---|
| `stage1_tile_dispatch_and_blit_opt_20261206` | **Stage 1 (Priority 1):** VisBuffer Ping-Pong & Hand ROI, 8x8 Tile Classification & Indirect Shading, `BLIT_VOXEL` De-Hotspotting & FP16 Unlock | [ ] New (Priority 1) | [stage1_tile_dispatch_and_blit_opt_20261206](./tracks/stage1_tile_dispatch_and_blit_opt_20261206/index.md) |
| `stage2_temporal_substrate_and_light_cache_20261206` | **Stage 2 (Priority 2, after Stage 1):** Universal Temporal Reprojection Substrate, `prev_` Ping-Pong History SDK, `4B/px` Smooth Light Cache & Motion-Aware Hi-Z Gating | [ ] New (Priority 2) | [stage2_temporal_substrate_and_light_cache_20261206](./tracks/stage2_temporal_substrate_and_light_cache_20261206/index.md) |
| `dual_tier_texture_contract_p0_20261204` | **Priority 3 (Resume Phase 3/4, after Stage 2):** Dual-Tier Bindless Texture System, `voxelc-texture` KTX2 (Basis Universal) Pipeline & GPU Binary Contract De-Overloading (P0) | [~] Ready to Resume (Priority 3 — Phase 3/4) | [dual_tier_texture_contract_p0_20261204](./tracks/dual_tier_texture_contract_p0_20261204/index.md) |
| `world_streaming_lod_v4_20261203` | **Priority 4 (after Priority 3):** Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD & 4-Port Cross-Loader Decoupling | [ ] New (Priority 4 — After `dual_tier_texture_contract_p0_20261204`) | [world_streaming_lod_v4_20261203](./tracks/world_streaming_lod_v4_20261203/index.md) |
| `rendergraph_production_unification_20261205` | **Track B (Parallel 1, after Track A):** RenderGraph Production Unification, Dead-Code Purge & Core Runtime Slimming | [x] Complete | [rendergraph_production_unification_20261205](./tracks/rendergraph_production_unification_20261205/index.md) |
| `adapter_hexagonal_lifecycle_refactor_20261205` | **Track C (Parallel 2, after Track A):** Adapter Hexagonal 4-Port Boundary, Root Runtime & Complete Lifecycle FSM | [x] Complete | [adapter_hexagonal_lifecycle_refactor_20261205](./tracks/adapter_hexagonal_lifecycle_refactor_20261205/index.md) |
| `shader_modularization_and_sidecar_cleanup_20261205` | **Track D (Parallel 3, after Track A):** Slang Orthogonal Modularization, On-Demand Sidecar, Zero-Binding Chain Stretch & VGPR Guard | [x] Complete | [shader_modularization_and_sidecar_cleanup_20261205](./tracks/shader_modularization_and_sidecar_cleanup_20261205/index.md) |
| `convergence_cutover_and_deadcode_sweep_20261205` | **Track E (Serial Convergence, after Tracks B/C/D):** Cross-Module DTO Cutover, Shim Deletion, Zero-Orphan Audit & Live VVL Torture Gate | [x] Complete | [convergence_cutover_and_deadcode_sweep_20261205](./tracks/convergence_cutover_and_deadcode_sweep_20261205/index.md) |
