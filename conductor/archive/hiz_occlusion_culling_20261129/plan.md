# Implementation Plan — Hi-Z Phase 2 Conditional Optimization & Hybrid Occlusion Culling / Arena Retention (`hiz_occlusion_culling_20261129`)

Follows `conductor/workflow.md` (TDD Red → Green → Refactor, `./gradlew test`, `npx jscpd < 3%`, and Phase Verification Checkpoints).

## Phase 1: GPU Two-Phase Hi-Z Conditional Indirect Rebuild, `PHASE2` Timestamps & 4×4 Precision (`voxelc-core` + Slang) [checkpoint: 918bf90]

- [x] Task: Write failing SPIR-V & Java unit tests for Phase 2 indirect Hi-Z, `PHASE2` timestamps, and 4×4 mip bounds (Red phase) [918bf90]
    - [x] Add/extend tests in `voxelc-core` verifying `tile_prefix_sum.slang` and `quad_setup.slang` compile cleanly to SPIR-V 1.5 with unchanged descriptor bindings and emit Phase 2 indirect Hi-Z dispatch arguments into `uIndirectArgs[4 .. 4 + hiZMipCount - 1]`.
    - [x] Add unit tests in `voxelc-core` verifying `VulkanFrameExecutor` indirect Hi-Z offset calculation (`(4 + m) * 16`) and `Pass.PHASE2` timestamp recording semantics.
    - [x] Add pure-Java contract tests validating conservative ≤4×4 mip selection & texel span `(tx1 - tx0) <= 3 && (ty1 - ty0) <= 3` across odd viewport dimensions (`1920×1009`).
    - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase).
- [x] Task: Upgrade `isScreenRectOccludedByHiZ` to conservative ≤4×4 texel multi-tap (`shaders/common/quad_math.slang`) [918bf90]
    - [x] Compute finest mip level `m` starting from `max(0, ceil(log2(maxDim)) - 2)` with straddle guard (`(tx1 - tx0) > 3 || (ty1 - ty0) > 3` increments `m`) and sample all covered texel centers in `[tx0..tx1] × [ty0..ty1]` (≤16 taps).
    - [x] Keep `Mip 0..N-1` pyramid layout and `DEBUG_MODE_HIZ_PYRAMID` completely unchanged.
- [x] Task: Emit conditional Phase 2 Hi-Z indirect dispatch args in `shaders/passes/tile_prefix_sum.slang` [918bf90]
    - [x] In `binLayer == 0u && frame.hiZParams.x == 2u`, check `uDiagCounters[DIAG_HIZ_RESURRECTED_SECTIONS] > 0u || g_WorkItemCount > 0u`.
    - [x] Write `(max(1, ceil(dstW/8)), max(1, ceil(dstH/8)), 1, 0)` into `uIndirectArgs[4u + m]` (`0 <= m < hiZMipCount`) when resurrected, or `(0, 1, 1, 0)` when zero sections resurrected.
- [x] Task: Record `Pass.PHASE2` timestamps and use indirect Hi-Z rebuild in `VulkanFrameExecutor.java` [918bf90]
    - [x] Wrap `recordPhase2HiZResurrection(...)` with `markTs(timestampSink, Pass.PHASE2, true/false)`.
    - [x] Replace the unconditional direct `recordHiZBuild` at the end of Phase 2 with `recordHiZBuildIndirect` dispatching via `vkCmdDispatchIndirect` at `(4L + m) * 16L`.
    - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [918bf90]

## Phase 2: Pure-Core Frustum Filtering, Compact `SectionSortOrder` & Dual-Distance Grace Eviction (`voxelc-core`) [checkpoint: a5fcc78]

- [x] Task: Write failing unit tests for `SectionFrustumCuller`, compact `SectionSortOrder`, and `VmaRegionArena` grace eviction (Red phase) [a5fcc78]
    - [x] Add unit tests for `SectionFrustumCuller` (6-plane Reversed-Z AABB intersection matching `quad_math.slang:intersectsFrustumAabb`).
    - [x] Add unit tests for `SectionSortOrder` pre-filtered compact slot upload (verifying uploaded slot count, ordering, 16 KiB chunking, and fallback compatibility).
    - [x] Add unit tests for `VmaRegionArena.touchSectionSlots` and `evictOutOfRetentionWithGrace` (immediate eviction past `maxFrustumDistance`, ~1 s grace eviction in `(effectiveRetentionDist, maxFrustumDistance]`, retention within `effectiveRetentionDist`, `minRetentionFloorDist` override for future shadow/RTGI pipelines, and grace refresh on touch).
    - [x] Run `./gradlew :voxelc-core:test` to confirm new tests fail (Red phase).
- [x] Task: Implement `SectionFrustumCuller` and compact filtered upload on `SectionSortOrder` [a5fcc78]
    - [x] Create `SectionFrustumCuller` in `voxelc-core` (pure Java, zero MC dependencies) with helper for `SectionKey(sx, sy, sz)` AABB vs `FrameUniforms.frustumPlanes`.
    - [x] Add compact pre-filtered slot upload method to `SectionSortOrder` reusing its isolated 16 KiB `MemoryStack` chunk uploader.
- [x] Task: Implement `touchSectionSlots` and `evictOutOfRetentionWithGrace` in `VmaRegionArena` [a5fcc78]
    - [x] Refresh `lastUsedFrame` for active/in-frustum sections without mutating GPU buffers.
    - [x] Implement two-tier eviction with `minRetentionFloorDist` (`effectiveRetentionDist = min(maxFrustumDist, max(outOfFrustumRetentionDist, minRetentionFloorDist))`): immediate eviction when `dist > maxFrustumDist`; grace-checked eviction when `effectiveRetentionDist < dist <= maxFrustumDist && !inFrustum && (currentFrame - lastUsedFrame) >= graceFrames`; retain `dist <= effectiveRetentionDist`.
    - [x] Run `./gradlew :voxelc-core:test` to confirm all tests pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [a5fcc78]

## Phase 3: Hybrid Front-End Visibility Bridge, Auto-Recovery & `twoPhaseHiZEnabled` Wiring (`voxelc-adapter`) [checkpoint: 12e8a2b]

- [x] Task: Write failing unit tests for hybrid visibility selection, fallback toggle, missing-section recovery, and `twoPhaseHiZEnabled` gating (Red phase) [12e8a2b]
    - [x] Add unit tests in `voxelc-adapter` for hybrid slot selection (vanilla visible keys within `effectiveRenderDistance` + in-frustum resident keys in `(effectiveRenderDistance, maxFrustumDistance]`, plus pure-GPU fallback when `hybridCpuOcclusionEnabled == false` or `visibleSections` is unavailable).
    - [x] Add unit tests for budgeted missing-section recovery (`maxUploadsPerFrame` cap + in-flight cooldown dedup).
    - [x] Add unit tests for effective `hiZMode` resolution respecting `config.twoPhaseHiZEnabled()` and `hiZPyramidPrimed` reset on toggle off → on.
    - [x] Run `./gradlew test` to confirm new tests fail (Red phase).
- [x] Task: Implement primary-camera-only `VanillaVisibilityBridge` & hybrid visibility / retention coordinator in `voxelc-adapter` [12e8a2b]
    - [x] Extract `LevelRenderer.visibleSections()` coordinates and `effectiveRenderDistance` behind a focused primary-camera adapter helper with a clean runtime `hybridCpuOcclusionEnabled` toggle (keeping `VoxelCGpuBridge.java` clean and cohesive).
    - [x] Map visible sections to resident `VmaRegionArena` slots, append out-of-vanilla-range in-frustum resident slots, and mark missing non-empty visible sections dirty (`setDirty(false)`) up to `config.maxUploadsPerFrame()` with cooldown dedup.
- [x] Task: Wire `twoPhaseHiZEnabled`, real frustum predicate, compact dispatch count, and periodic grace eviction into `VoxelCGpuBridge` [12e8a2b]
    - [x] Pass `hiZMode = (config.twoPhaseHiZEnabled() && hiZPyramidPrimed) ? 1 : 0` and reset `hiZPyramidPrimed = false` when toggling `twoPhaseHiZEnabled` off → on.
    - [x] Replace `_ -> true` in `arena.uploadSection(...)` with `SectionFrustumCuller`, invoke `touchSectionSlots`, and run periodic `evictOutOfRetentionWithGrace` sweeps (passing `minRetentionFloorDist = 0` by default, ready for future Shadow/RTGI hooks).
    - [x] Dispatch `quad_setup` with compact `dispatchedSectionCount` (and write it into `FrameUniforms.activeSectionSlots`) while preserving exact `residentSections` telemetry.
    - [x] Run `./gradlew test` to confirm all tests across all 4 modules pass (Green phase).
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [12e8a2b]

## Phase 4: Quality Gates & Real-GPU Verification [checkpoint: 12e8a2b]

- [x] Task: Run full automated build and duplication gates [12e8a2b]
    - [x] Run `./gradlew build` and verify zero failures across `voxelc-api`, `voxelc-core`, `voxelc-adapter`, and `voxelc-agent`.
    - [x] Run `npx jscpd voxelc-api voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3` and verify duplication `< 3%`.
- [x] Task: Real-GPU performance & visual parity verification on GTX 1070 [12e8a2b]
    - [x] Capture live telemetry from `http://127.0.0.1:26300/api/metrics` & `/api/config` in the same savanna village scene (1920×1009) and compare against baseline (`visibleSections 793`, `QuadSetup 0.83 ms`, `HiZBuild 0.21 ms`, unmeasured Phase 2 gap `~0.31 ms`).
    - [x] Verify `Pass[6] PHASE2` reports real timing (~0 ms on 0-resurrection frames), `twoPhaseHiZEnabled` toggles live, `HIZ_PYRAMID` view works, and `F10` Vanilla Diff shows zero regressions.
    - [x] Lower `outOfFrustumRetentionDistance` in Web Inspector, confirm behind-camera far sections evict cleanly after ~1 s, and turn 180° back to confirm smooth auto-recovery with zero persistent blank holes.
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [12e8a2b]

## Phase: Review Fixes
- [x] Task: Apply review suggestions aec6b51
