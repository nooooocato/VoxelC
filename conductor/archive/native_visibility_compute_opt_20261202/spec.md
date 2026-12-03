# Specification: Native Visibility Graph, Pure-Compute Floor Bandwidth Optimization & Rendering Bug Fixes

## 1. Overview
This track eliminates the architectural "two-masters" conflict between Minecraft's asynchronous CPU `SectionOcclusionGraph` (`VanillaVisibilityBridge`) and VoxelC's GPU-driven Two-Phase Hi-Z pipeline, reduces pure-compute full-screen shading bandwidth when looking at close-up terrain (floor/walls) without introducing any hardware rasterization path, and fixes live-playtest regressions in dual-layer side tinting (grass block sides) and 32-chunk high-water Arena thrashing.

## 2. Functional Requirements

### FR-1: Dual-Layer Face Tint Extraction Fix (`BlockMaterialRegistry`)
- Fix `BlockMaterialRegistry.detectFaceTint(...)` so that for faces containing multiple `BakedQuad`s (e.g., `grass_block` sides), an **untinted** quad is always selected as `primary` and a **tinted** quad as `overlay` (`TINT_GRASS_SIDE`), regardless of quad iteration order.
- Only classify a face as single-layer tinted (`TINT_GRASS`, `overlayMatId = 0`) when **all** quads on that face are tinted (e.g., `grass_block` top, leaves).
- Ensure `findFirstQuad(...)` in weighted/probed variant extraction likewise prefers the untinted primary quad when `tintType == TINT_GRASS_SIDE`, preventing the base dirt texture from being replaced by or multiplied with the biome tint.

### FR-2: High-Water Capacity Protection for 32-Chunk Render Distance (`VmaRegionArena`)
- Preserve the frozen 14-bit `PrimId.MAX_RESIDENT_SECTIONS = 16,384` GPU contract (`v2_types.slang`).
- Add a high-water admission & eviction guard (threshold `> 92%` of `maxResidentSections`):
  - Never allow a farther or out-of-frustum section upload to evict a closer in-frustum resident section.
  - When admission is rejected because all eviction candidates are higher-priority (closer/in-frustum), return a clean non-throwing status instead of throwing `IllegalStateException` and crashing to vanilla fallback.
  - Eliminate the eviction <-> dirty-recovery infinite CPU thrashing loop at 32-chunk render distance.

### FR-3: Pure-Compute Floor / Close-Up Bandwidth Optimization (Option B — Zero Hardware Rasterization)
- **FR-3.1 Conditional `blit_general` Skip**:
  - Track whether any Stream 1 or Stream 2 quads exist in the active frame.
  - When no Stream 1/2 pixels can exist in `visBuffer`, skip dispatching the full-screen `blit_general` compute pass entirely, eliminating a full-screen `visBuffer` read pass.
- **FR-3.2 Wave-Coalesced 3x3 `LightGrid` Sampling in `blit_voxel.slang`**:
  - Inside `blit_voxel.slang`, detect wave-uniform `(primId, localVoxel)` (via `WaveActiveAllEqual`) when an entire subgroup falls on the same voxel face (common on close-up floors/walls).
  - Fetch the 9 `LightGrid` neighbors once on the first active lane (`WaveIsFirstLane`) and broadcast via `WaveReadLaneFirst` to all lanes in the subgroup, keeping per-pixel `localFrac` B-Spline interpolation and `SampleGrad` bit-accurate while cutting `LightGrid` global SSBO reads by up to 32x on close-up surfaces.

### FR-4: Native 15-Bit `SectionVisibilityGraph` & Synchronous CPU BFS (`voxelc-core`)
- **FR-4.1 Multi-Threaded 15-Bit `VisibilitySet` Computation**:
  - Implement a pure `voxelc-core` `SectionVisibilityBuilder` computing the symmetric 15-bit 6-face connectivity mask (`6 choose 2 = 15` face pairs) from `solidOpaque[18^3]` using a `ThreadLocal` scratch flood-fill (zero heap allocation, ~5-15 us per section) on existing background worker threads.
  - Store the 15-bit mask per resident section slot in `VmaRegionArena` (CPU-side primitive `short[MAX_RESIDENT_SECTIONS]`, zero GPU struct layout change).
- **FR-4.2 Synchronous Front-to-Back CPU BFS Traversal (LOD & 1024-Chunk Future-Proof)**:
  - Implement a pure `voxelc-core` `SectionVisibilityTraverser` performing zero-allocation synchronous BFS from the camera's exact current-frame section using `SectionSlotIndex`, `SectionFrustumCuller`, and the 15-bit `VisibilitySet` (preventing backtracking away from the camera, matching standard cave-graph rules).
  - **LOD / Ultra-Far Distance Decoupling**: Scope 15-bit cave-graph BFS strictly to near-field LOD-0 sections within `bfsMaxDistance` (clamped `<= 32` chunks); resident sections or future far-field LOD nodes beyond `bfsMaxDistance` bypass 16^3 cave BFS and merge directly into `sectionOrder` via frustum + GPU Two-Phase Hi-Z.
  - **Unbounded Sparse Addressing**: Index BFS queues and `visited` bitsets strictly by `sectionSlot` (`0..MAX_RESIDENT_SECTIONS-1`) and sparse `SectionSlotIndex`, never allocating fixed 3D arrays proportional to render distance cubed.
  - Because BFS expands strictly by Manhattan distance, its output order is natively front-to-back and directly feeds `sectionOrder` without requiring an extra `SectionSortOrder` sort pass.
  - Always include the camera's own section and immediate `dist <= 1` neighbors unconditionally to guarantee zero near-camera holes/flicker.
- **FR-4.3 Replace `VanillaVisibilityBridge` Hard Allow-List**:
  - Wire `SectionVisibilityTraverser` into `VoxelCGpuBridge` as the primary visibility source, removing dependency on Minecraft's asynchronous `LevelRenderer.visibleSections()` hard allow-list and removing the `collectMissingRecoveryNodes` dirty-requeue loop.

### 2.5 Phase 5: Thread Budget Config (`VoxelCoptions.txt`), Biome Tint Caching, Native Missing-Section Recovery & Cache/SWAR Optimization
- **FR-5.1 `VoxelCoptions.txt` & Conservative Thread Budget**:
  - Introduce `VoxelCoptions.txt` co-located with vanilla `options.txt` (`Minecraft.getInstance().gameDirectory`), auto-generated with defaults if absent.
  - Support `mesherThreads` (default `3`, e.g. `2` background + `1` priority, overridable via `-Dvoxelc.mesher.threads`), eliminating OS CPU starvation and host audio/system stuttering.
  - Bound `CameraSectionPriorityQueue` retention and reduce lock contention so queued `RenderSectionRegion` captures do not exhaust heap / trigger 500ms+ G1GC `EvacuationFailed` pauses.
- **FR-5.2 2D Column Biome Tint Caching**:
  - Cache per-`(x, z)` column biome tints (grass, foliage, water) in `MinecraftSubchunkSource` so dense foliage/ocean columns do not invoke `BlockTintCache -> BiomeManager.getBiome` redundantly across all 16 Y levels (reducing the #1 JFR CPU hotspot of ~21%).
- **FR-5.3 Native Missing-Section Recovery & Y-Margin**:
  - Add a ±1 air-margin to `SectionVisibilityTraverser`'s dynamic resident Y clamp (`[min(camSecY, resMinY - 1), max(camSecY, resMaxY + 1)]`) so over-the-wall air sightlines in Skylands / Nether / Amplified worlds are never clipped.
  - Detect known-non-empty frustum sections that are absent from `VmaRegionArena` (e.g., after eviction or high-water rejection) during native BFS traversal and re-schedule a small per-frame budget (nearest-first) without using vanilla `LevelRenderer.visibleSections()`, eliminating permanent turn-around holes.
- **FR-5.4 Cache-Resident 3D Bitset BFS & SWAR Bit-Parallel Flood-Fill**:
  - Replace `SectionVisibilityTraverser`'s 3 MB open-addressing `airTable` with a camera-centered compact 3D bitset (~34 KB for radius 32) for L1/L2 cache residency and zero hash probing.
  - Upgrade `SectionVisibilityBuilder` from 32 KB `int[4096]` queue flood-fill to 512 B `long[64]` SWAR bit-parallel 64-voxel-wide flood-fill.

## 3. Non-Functional Requirements
- **Module Boundaries**: `SectionVisibilityBuilder` and `SectionVisibilityTraverser` reside strictly in `voxelc-core` with zero `net.minecraft.*` / `com.mojang.*` imports.
- **Binary Contract Stability**: No modifications to frozen `std430` GPU structs in `shaders/common/v2_types.slang`.
- **Zero Per-Frame GC**: BFS queues, visited bitsets, and flood-fill scratch buffers are pre-allocated / `ThreadLocal`-reused with zero per-frame object allocations.
- **Quality Gates**: `./gradlew build` passes all GPU-free tests across all 5 modules; `npx jscpd` duplication remains `< 3%`.
- **Portability**: Pure Compute + standard Vulkan 1.2 subgroup ops (`WaveActiveAllEqual` / `WaveReadLaneFirst`), equally beneficial on desktop IMR and mobile TBDR GPUs.

## 4. Acceptance Criteria
1. Unit tests verify `BlockMaterialRegistry.detectFaceTint` selects untinted `primary` + tinted `overlay` (`TINT_GRASS_SIDE`) regardless of quad ordering.
2. Unit tests verify `VmaRegionArena` at `> 92%` capacity refuses to evict closer in-frustum sections for farther uploads and never throws `IllegalStateException`.
3. Shader contract tests verify `blit_voxel.slang` compiles to valid SPIR-V 1.5 with wave-coalesced `LightGrid` reads, and `VulkanFrameExecutor` skips `blit_general` when no Stream 1/2 quads are active.
4. Unit tests verify `SectionVisibilityBuilder` (solid wall blocks opposite faces; 1-block hole connects all 6 faces; empty section = all 15 bits set) and `SectionVisibilityTraverser` (culls sealed underground caves, outputs front-to-back order, zero allocations, never drops camera-adjacent sections, and bypasses cave BFS cleanly for far/LOD sections beyond `bfsMaxDistance`).
5. Full `./gradlew build` and `npx jscpd` (`< 3%`) pass.

## 5. Out of Scope
- Hardware rasterization hybrid path (explicitly excluded by user decision).
- Expanding `PrimId` beyond 14-bit (`16,384` sections) or modifying frozen `v2_types.slang` GPU struct layouts.
- Skybox / cloud rendering takeover.
