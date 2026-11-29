# Specification — Hi-Z Phase 2 Conditional Optimization & Hybrid Occlusion Culling / Arena Retention (`hiz_occlusion_culling_20261129`)

## 1. Overview
Live GPU telemetry on an NVIDIA GeForce GTX 1070 (1920×1009, 90-frame average) shows VoxelC's section culling and Hi-Z pipeline incurring **~0.52 ms** of Hi-Z overhead (`0.206 ms` Phase-1 `HiZBuild` + `~0.311 ms` unmeasured Phase 2 & redundant second `HiZBuild`) while achieving only a **4.46% Hi-Z cull rate** (37 culled out of 830 in-frustum sections) and dispatching all **2,529** resident sections to `quad_setup` every frame with zero CPU occlusion culling.

This track resolves four coupled visibility, Hi-Z, and residency bottlenecks while **strictly preserving all frozen `std430` GPU struct layouts (`shaders/common/v2_types.slang`, 256B `FrameUniforms`), descriptor bindings (`ComputePassId`), and 4-module architectural boundaries**:
1. **Hybrid CPU+GPU Front-End Visibility Culling**: Inside Minecraft's effective render distance, map `LevelRenderer.visibleSections()` (already cave/hill occlusion-culled by `SectionOcclusionGraph`) into compact resident GPU slot indices for `quad_setup`; beyond vanilla render distance, retain GPU frustum + Hi-Z culling for in-frustum resident sections. Primary-camera culling never evicts behind-camera data needed for future ray tracing/GI.
2. **Decoupled Dual-Distance Arena Residency & Auto-Recovery**: Replace the hardcoded `_ -> true` frustum predicate in `VoxelCGpuBridge`, wire two-tier distance-based `VmaRegionArena` retention (`dist > maxFrustumDistance` evicted immediately; `outOfFrustumRetentionDistance < dist <= maxFrustumDistance` evicted after a ~1 s out-of-frustum grace window to prevent frustum-edge thrashing; hard VRAM safety guaranteed by fixed-size pools + synchronous `allocateWithEviction`), and automatically re-dirty missing visible sections on 180° turns under `maxUploadsPerFrame` budgeting.
3. **Two-Phase Hi-Z Bug Fixes & Conditional Indirect Rebuild**: Wire `config.twoPhaseHiZEnabled()` into `VoxelCGpuBridge`, record `Pass.PHASE2` GPU timestamps, and replace Phase 2's unconditional second 11-mip `HiZBuild` with conditional `vkCmdDispatchIndirect` over the already-reserved `indirectDispatchArgs[4 .. 4 + hiZMipCount - 1]` slots so frames with zero resurrected sections skip the second Hi-Z pyramid completely.
4. **Tighter Conservative 4×4 Hi-Z Sampling**: Upgrade `isScreenRectOccludedByHiZ` (`shaders/common/quad_math.slang`) from coarse single-mip 4-corner sampling to a 100% conservative ≤4×4 texel multi-tap (1–2 mip levels finer) to sharply reduce sky-leak (`revZ = 0.0`) along terrain horizons without changing the `Mip 0..N-1` pyramid or `HIZ_PYRAMID` debug view.

## 2. Baseline Telemetry & Verified Code Issues (GTX 1070 · 1920×1009)
- Resident / Visible / Frustum-Culled / Hi-Z-Culled / Resurrected sections: `2,529` / `793` / `1,490` / `37` (4.46%) / `0`.
- `QuadSetup`: **0.833 ms** avg (launches 2,529 workgroups; 1,490 immediately exit after thread-0 frustum rejection).
- `HiZBuild` (Phase 1): **0.206 ms** avg; unmeasured Phase 2 + redundant 2nd `HiZBuild`: **~0.311 ms** (`FrameSpan 6.356 ms` − measured pass sum `6.045 ms`; `Pass[6] PHASE2` is `null`).
- `VoxelCGpuBridge.java:286` ignores `config.twoPhaseHiZEnabled()` and always passes `hiZPyramidPrimed ? 1 : 0`.
- `VoxelCGpuBridge.java:221` hardcodes `inFrustumFn = _ -> true` and never calls `VmaRegionArena.evictOutOfRetention(...)`.

## 3. Functional Requirements

### FR-1: Hybrid Front-End Primary-Camera Section Filtering (`voxelc-core` & `voxelc-adapter`)
- **`voxelc-core` (pure Java, zero MC imports)**:
  - Add a pure frustum-AABB test helper (`SectionFrustumCuller` or method on `SectionSortOrder`) evaluating 6-plane Reversed-Z frustum intersection for any `SectionKey(sx, sy, sz)` against `FrameUniforms.frustumPlanes`.
  - Extend `SectionSortOrder` to support uploading a pre-filtered compact slot list (ordered front-to-back) and returning the exact dispatched section count (`dispatchedSectionCount <= activeSectionSlotBound`), while keeping the existing full-arena sort API intact for fallback/headless paths and future non-primary views (shadow maps, reflections, RTGI).
- **`voxelc-adapter`**:
  - Scope `VanillaVisibilityBridge` **strictly to the primary camera view** (never shared with secondary shadow/reflection views) and gate it behind a runtime fallback toggle (`hybridCpuOcclusionEnabled`, default `true`) so pure-GPU frustum + Hi-Z culling remains immediately selectable for modded camera/LOD compatibility or debugging.
  - Extract pure `SectionKey` coordinates from Minecraft's `LevelRenderer.visibleSections()` and read `effectiveRenderDistance` (in chunks).
  - Build the frame's primary-camera dispatch slot list as:
    1. All resident Arena slots matching `LevelRenderer.visibleSections()` (preserving front-to-back ordering); plus
    2. Any additional resident Arena slots with Chebyshev XZ distance `> effectiveRenderDistance` and `<= config.maxFrustumDistance()` that intersect the current camera frustum.
  - Dispatch `quad_setup` with `dispatchedSectionCount` workgroups (and write `dispatchedSectionCount` to `FrameUniforms.activeSectionSlots`) while continuing to report true `arena.residentCount()` and `arena.activeSectionSlotBound()` in telemetry.
  - Gracefully fall back to full distance-sorted `SectionSortOrder` when `hybridCpuOcclusionEnabled == false` or `LevelRenderer.visibleSections()` is unavailable (e.g., headless tests or world init frames).

### FR-2: Dual-Distance Arena Residency, Anti-Thrash Grace & Missing-Section Recovery (`voxelc-core` & `voxelc-adapter`)
- **`voxelc-core` (`VmaRegionArena`)**:
  - Add `touchSectionSlots(int[] slots, int count, long frameIndex)` (or `touchSection(SectionKey, long)`) to refresh `lastUsedFrame` for visible/in-frustum sections without mutating GPU buffers.
  - Add `evictOutOfRetentionWithGrace(int maxFrustumDist, int outOfFrustumRetentionDist, int minRetentionFloorDist, long currentFrame, long outOfFrustumGraceFrames, Predicate<SectionKey> inFrustumFn, ToIntFunction<SectionKey> chebyshevDistFn)`:
    - Compute `effectiveRetentionDist = min(maxFrustumDist, max(outOfFrustumRetentionDist, minRetentionFloorDist))` so future Shadow Map, reflection, or RTGI Shader Packs can declaratively raise behind-camera retention without losing shadow casters or GI bounce geometry.
    - Immediately evict any resident section with `chebyshevDist > maxFrustumDist` (zero delay for fast flight, knockback, or teleportation).
    - Evict any resident section with `effectiveRetentionDist < chebyshevDist <= maxFrustumDist` when `!inFrustum` AND `(currentFrame - lastUsedFrame) >= outOfFrustumGraceFrames` (default grace ~`1.0 s`, e.g., wall-clock or frame-equivalent window).
    - Retain all resident sections within `chebyshevDist <= effectiveRetentionDist` (preserving behind-camera geometry/occupancy/light data for future shadows/ray tracing/GI), subject only to hard capacity eviction via `ArenaEvictionHelper.allocateWithEviction`.
- **`voxelc-adapter` (`VoxelCGpuBridge`)**:
  - Replace hardcoded `_ -> true` in `arena.uploadSection(...)` with a real frustum predicate derived from the active camera frustum planes.
  - Run periodic `evictOutOfRetentionWithGrace(...)` sweeps (e.g., every ~0.5 s) using `config.maxFrustumDistance()`, `config.outOfFrustumRetentionDistance()`, and `minRetentionFloorDist` (currently `0`, extensible by active Shader Pack / shadow hooks).
  - During the per-frame `LevelRenderer.visibleSections()` scan, detect non-empty vanilla `RenderSection`s absent from `VmaRegionArena` (e.g., after a 180° turn back toward previously evicted chunks) and request re-extraction via `renderSection.setDirty(false)` capped at `config.maxUploadsPerFrame()` per frame with a short in-flight cooldown to avoid redundant dirtying.

### FR-3: Two-Phase Hi-Z Toggle Fix, `PHASE2` Timestamps & Conditional Indirect Rebuild (`voxelc-core`, `voxelc-adapter`, Slang)
- Wire `config.twoPhaseHiZEnabled()` in `VoxelCGpuBridge.executeFrame`: pass `hiZMode = (config.twoPhaseHiZEnabled() && hiZPyramidPrimed) ? 1 : 0`. Reset `hiZPyramidPrimed = false` when `twoPhaseHiZEnabled` transitions from `false` to `true` or on resize/world switch.
- Wrap `VulkanFrameExecutor.recordPhase2HiZResurrection(...)` with `Pass.PHASE2` start/end GPU timestamps (`markTs(timestampSink, Pass.PHASE2, true/false)`) so Web Inspector reports real Phase 2 timings instead of `null` / unattributed gap.
- In `tile_prefix_sum.slang` (when `binLayer == 0u && frame.hiZParams.x == 2u`):
  - Check whether Phase 2 resurrected any geometry (`uDiagCounters[DIAG_HIZ_RESURRECTED_SECTIONS] > 0u || g_WorkItemCount > 0u`).
  - Populate `uIndirectArgs[4u + m]` (`0 <= m < hiZMipCount`) with `(max(1, ceil(dstW/8)), max(1, ceil(dstH/8)), 1, 0)` when resurrected, or `(0, 1, 1, 0)` when nothing resurrected.
- In `VulkanFrameExecutor.recordPhase2HiZResurrection`:
  - Replace the unconditional direct `recordHiZBuild` at the end of Phase 2 with `recordHiZBuildIndirect` issuing `vkCmdDispatchIndirect` from `indirectDispatchArgs` at offset `(4L + m) * 16L` for each mip `m`.
- Keep Phase 1 projecting with current-frame `camRelViewProj` (no `FrameUniforms` or descriptor layout changes; Phase 2 guarantees zero 1-frame popping).

### FR-4: Tighter Conservative ≤4×4 Hi-Z Sampling (`shaders/common/quad_math.slang`)
- Update `isScreenRectOccludedByHiZ`:
  - Select the finest mip level `m` (starting at `max(0, ceil(log2(maxDim)) - 2)`) whose covered integer texel span `[tx0..tx1] × [ty0..ty1]` at mip `m` satisfies `(tx1 - tx0) <= 3 && (ty1 - ty0) <= 3` (incrementing `m` by 1 if straddling causes span > 4 texels).
  - Sample all texels in `[tx0..tx1] × [ty0..ty1]` (at most 4×4 = 16 taps) at exact mip-level texel centers and compute `minHiZ`.
  - Preserve 100% conservative odd-dimension coverage and keep the `Mip 0..N-1` pyramid and `DEBUG_MODE_HIZ_PYRAMID` view completely unchanged.

## 4. Non-Functional Requirements
- **Frozen Binary & Descriptor Contracts**: Zero changes to `FrameUniforms` (256B), `SectionMeta`, `RasterQuad`, `ViewportSizing` buffer sizes (reuses existing `(4 + hiZMipCount) * 16` `indirectDispatchArgs`), or `ComputePassId` descriptor plans.
- **Module Boundaries**: `voxelc-core` stays free of `net.minecraft.*` and `com.mojang.*`; `voxelc-adapter` does not depend on `voxelc-agent`.
- **OOM Safety**: Fixed-size `VmaRegionArena` + synchronous `allocateWithEviction` guarantees zero VRAM overflow even under modded high-speed flight or teleportation.
- **Quality Gates**: `./gradlew test` passes; `npx jscpd` duplication stays `< 3%`.

## 5. Acceptance Criteria
1. All GPU-free unit and SPIR-V contract tests pass (`./gradlew test`), including new TDD unit tests for:
   - `SectionFrustumCuller` / `SectionSortOrder` hybrid filtered slot upload, count, and pure-GPU fallback when `hybridCpuOcclusionEnabled == false`;
   - `VmaRegionArena.evictOutOfRetentionWithGrace` (immediate eviction past `maxFrustumDistance`, grace-window eviction in `(effectiveRetentionDist, maxFrustumDistance]`, retention within `effectiveRetentionDist`, `minRetentionFloorDist` override for future Shadow/RTGI hooks, and `touchSectionSlots` grace refresh);
   - `VoxelCGpuBridge` respecting `config.twoPhaseHiZEnabled()` toggle;
   - `VulkanFrameExecutor` recording `Pass.PHASE2` timestamps and indirect Phase 2 Hi-Z dispatch offsets `(4 + m) * 16`;
   - `tile_prefix_sum.slang` & `quad_setup.slang` SPIR-V 1.5 compilation contract tests.
2. `npx jscpd` duplication gate passes (`< 3%`).
3. Real-GPU verification on GTX 1070 (same savanna village scene, 1920×1009, via `http://127.0.0.1:26300/api/metrics` and `/api/config`):
   - Visible / dispatched section count drops significantly vs `793` / `2,529` baseline;
   - `Pass[6] PHASE2` reports real non-null timing, and on 0-resurrection frames drops near ~0 ms (eliminating the ~0.31 ms unmeasured second `HiZBuild` gap);
   - Toggling `twoPhaseHiZEnabled` in Web Inspector dynamically disables/enables Phase 2;
   - Hi-Z cull rate on horizon/behind-hill sections improves cleanly without false culling (`F10` Vanilla Diff View shows zero missing chunks/flickering);
   - Lowering `outOfFrustumRetentionDistance` evicts far behind-camera sections after ~1 s and turning 180° back smoothly recovers them with zero persistent blank holes.

## 6. Out of Scope
- `raster_larrabee` shared-atomic removal / CutoutAlphaMask wiring / adaptive batch macros (tracked in `larrabee_raster_opt_20261129`).
- Rewriting `hiz_build.slang` into single-pass multi-mip SPD or 32×32 coarse TileMinDepth pyramid.
- Adding a `PrevCamera` reprojection buffer for Phase 1.
- `QuadSetup` wave-atomic aggregation, `BlitVoxel`/`BlitGeneral` merging, or `Resolve` zero-copy optimization.
