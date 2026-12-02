# Implementation Plan: Native Visibility Graph, Pure-Compute Floor Bandwidth Optimization & Rendering Bug Fixes

## Phase 1: Dual-Layer Tint Fix & 32-Chunk Arena High-Water Protection (FR-1 & FR-2) [checkpoint: 53351da]

- [x] Task: Fix dual-layer face tint extraction in `BlockMaterialRegistry` (FR-1) ae65811
  - [x] Write failing unit tests covering `detectFaceTint` and `findFirstQuad` when a tinted overlay quad appears before or after the untinted base quad, plus single-layer tinted faces (`grass_block` top / leaves).
  - [x] Update `BlockMaterialRegistry.detectFaceTint` and `findFirstQuad` to always select an untinted quad as `primary` and a tinted quad as `overlay` (`TINT_GRASS_SIDE`), falling back to `TINT_GRASS` only when all quads on the face are tinted.
  - [x] Run `:voxelc-adapter:test` to verify tests pass.

- [x] Task: Add high-water (>92%) capacity protection & non-throwing admission guard to `VmaRegionArena` (FR-2) 60d6969
  - [x] Write failing unit tests in `voxelc-core` verifying that at >92% `maxResidentSections`, farther/out-of-frustum uploads cannot evict closer in-frustum sections and return a clean rejected status instead of throwing `IllegalStateException`.
  - [x] Implement high-water admission check and priority-protected eviction in `VmaRegionArena` + handle rejected uploads gracefully in `VoxelCGpuBridge` (without triggering `FALLBACK_ERROR` or dirty-requeue thrashing).
  - [x] Run `:voxelc-core:test` and `:voxelc-adapter:test` to verify tests pass.

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) 53351da

## Phase 2: Pure-Compute Floor / Close-Up Bandwidth Optimization — Option B (FR-3) [checkpoint: 9eae50e]

- [x] Task: Conditionally skip full-screen `blit_general` when no Stream 1/2 quads are active (FR-3.1) e8e022c
  - [x] Write failing unit tests verifying `VulkanFrameExecutor` skips `BLIT_GENERAL` when both resident static general quads and dynamic quads are zero, and dispatches `BLIT_GENERAL` when either is non-zero.
  - [x] Track active static general quad presence in `VmaRegionArena` and gate `recordBlitGeneral` in `VulkanFrameExecutor` (also skipping `Pass.BLIT_GENERAL` timestamp when skipped).
  - [x] Run `:voxelc-core:test` and `:voxelc-adapter:test` to verify tests pass.

- [x] Task: Add wave-coalesced 3x3 `LightGrid` sampling to `blit_voxel.slang` (FR-3.2) 9eae50e
  - [x] Write failing shader contract test verifying `blit_voxel.slang` uses `WaveActiveAllEqual` on `localVoxel` + `WaveReadLaneFirst` for coalesced 3x3 `LightGrid` fetches and compiles to valid SPIR-V 1.5.
  - [x] Implement wave-uniform `(primId, localVoxel)` fast path in `blit_voxel.slang` (fetching the 9 `LightGrid` neighbors on `WaveIsFirstLane()` and broadcasting via `WaveReadLaneFirst`, keeping per-pixel `localFrac` B-Spline & `SampleGrad` exact).
  - [x] Run `:voxelc-core:test` to verify Slang SPIR-V 1.5 compilation and contract tests pass.

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) 9eae50e

## Phase 3: Native 15-Bit `SectionVisibilityGraph` & Synchronous CPU BFS in `voxelc-core` (FR-4.1 & FR-4.2) [checkpoint: f4c2f4e]

- [x] Task: Implement `SectionVisibilityBuilder` (15-bit 6-face flood-fill) and per-slot storage in `VmaRegionArena` (FR-4.1) d690b3a
  - [x] Write failing unit tests in `voxelc-core` covering empty sections (all 15 bits set), solid divider walls (opposite faces disconnected), 1-voxel tunnel openings (faces connected), and zero-allocation `ThreadLocal` reuse.
  - [x] Implement `SectionVisibilityBuilder` in `voxelc-core` (`dev.voxelc.core.visibility`) and store the `short[MAX_RESIDENT_SECTIONS]` mask array in `VmaRegionArena` (zero GPU struct layout changes).
  - [x] Run `:voxelc-core:test` to verify tests pass.

- [x] Task: Implement `SectionVisibilityTraverser` (zero-alloc synchronous CPU BFS with LOD/ultra-far decoupling) (FR-4.2) f4c2f4e
  - [x] Write failing unit tests in `voxelc-core` verifying sealed underground cave culling, front-to-back Manhattan ordering, unconditional `dist <= 1` near-camera inclusion, bounded `bfsMaxDistance` with far/LOD section bypass into frustum output, and sparse `SectionSlotIndex` addressing across large world coordinates (`+-1024+`).
  - [x] Implement `SectionVisibilityTraverser` in `voxelc-core` (`dev.voxelc.core.visibility`) with pre-allocated primitive queues and slot-indexed `visited` bitset (zero per-frame heap allocation).
  - [x] Run `:voxelc-core:test` to verify tests pass.

- [x] Task: Phase Verification & Checkpoint (Refer to `workflow.md`) f4c2f4e

## Phase 4: Live Pipeline Integration, Legacy Bridge Removal & Final Quality Gates (FR-4.3)

- [x] Task: Wire `SectionVisibilityBuilder` and `SectionVisibilityTraverser` into `voxelc-adapter` and retire `VanillaVisibilityBridge` hard allow-list (FR-4.3) 3071e49
  - [x] Write/update adapter unit tests verifying `BackgroundSectionPacker` computes & carries the 15-bit visibility mask, `VoxelCGpuBridge` dispatches using `SectionVisibilityTraverser` without calling `LevelRenderer.visibleSections()` or `collectMissingRecoveryNodes`, and camera-adjacent sections are never dropped.
  - [x] Wire `SectionVisibilityBuilder` into background section extraction/packing, switch `VoxelCGpuBridge` primary dispatch to `SectionVisibilityTraverser`, and remove the obsolete `VanillaVisibilityBridge` hard allow-list & dirty-recovery loop.
  - [x] Run full `./gradlew build` and `npx jscpd` (`--threshold 3`) across all 5 modules to verify 100% green tests and `< 3%` duplication.

- [~] Task: Phase Verification & Checkpoint (Refer to `workflow.md`)
