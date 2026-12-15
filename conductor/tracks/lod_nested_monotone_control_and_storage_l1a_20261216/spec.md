# Track L-1a Specification: Pure-JDK Nested Monotone LOD Control Plane & Safe Storage Engine

- **Track ID**: `lod_nested_monotone_control_and_storage_l1a_20261216`
- **Track Type**: `Architecture Refactor` *(Pure-JDK `:voxelc-lod` Control, Storage & Rollup)*
- **Governing Decisions**: `[DEC-20261210-02]`, `[DEC-20261216-01]`
- **Prerequisite Baseline**:
  - **Hard Prerequisite**: `L-0` (`lod_module_split_schema_and_lod_l0_20261216`) completed — establishing the 10-module Gradle graph (`:voxelc-schema` + pure-JDK `:voxelc-lod` with zero Vulkan/LWJGL/MC/Fabric/LZ4 dependencies) and freezing `C-0` cross-wave contracts (`PackedNodeKey[56:55]` `ResidencyTier` constants + `PackedNodeKey.stripTier(long)`, `BlockCompressor` SPI, and `HorizonArenaPort` / `CutSetDelta` DTOs).
  - **Carried-Forward Honesty**: Legacy `Track U3.1` was superseded by `[DEC-20261216-01]` after live D1 audits exposed `verticalStrataBreak=62`, `waterElevationStep=2`, mutually-exclusive `commitNodeSwap` / `N+3` / TLSF capacity deadlocks, sprint-FOV churn, torn-tail `.vclod5` writes, and `> 100 ms` exit flushes (`FileChannel.force(false)` + worker thread-interrupt `100 ms` join). `L-1a` replaces those pure-JDK control, storage, and rollup engines inside `:voxelc-lod`; live GPU arena isolation and `:voxelc-adapter` cut-over are executed in `L-1b`.
  - **Swarm Parallel Ownership Boundary (Zero Overlap)**:
    - **Owned Write Paths**: `voxelc-lod/src/main/java/dev/voxelc/lod/control/**`, `voxelc-lod/src/main/java/dev/voxelc/lod/storage/**`, `voxelc-lod/src/main/java/dev/voxelc/lod/rollup/**`, `voxelc-lod/src/main/java/dev/voxelc/lod/codec/**` (specifically `VclodV5SegmentFormat`, `VclodV5Codec`, `PyramidPageRecord`, `MacroVoxelDownsampler` post-`L-0`), and `voxelc-lod/src/test/java/dev/voxelc/lod/{control,storage,rollup,codec}/**`.
    - **Strictly Untouched (Owned by Parallel Tracks)**: `voxelc-lod/src/testFixtures/**`, `tools/**`, `voxelc-debug-*/**` (`T-1`); `voxelc-core/**` (`L-1b` Phase 1); `voxelc-lod/src/main/java/dev/voxelc/lod/{ir,deco}/**`, `CanonicalColumnSectionCarrier`, `voxelc-lod/src/test/java/dev/voxelc/lod/{ir,deco}/**`, and `shaders/**` (`L-2`); `voxelc-adapter/**` (`L-1b` Phase 2).

---

## 1. Overview

### Problem
The pre-redesign LOD streaming and storage stack suffers from five structural root causes documented in `[DEC-20261216-01]`:
1. **Mutually-Exclusive Cut-Set Deadlock**: `QuadtreeCutSetSolver` + `RadialHorizonQuadtreeStreamer` require allocating a coarse parent slab *before* retiring children during coarsening, causing `N+3` deferred-free + TLSF capacity deadlocks under high memory pressure (`FAILED_CAPACITY`) and visible holes on sharp turns.
2. **Open-Loop Thrashing & Sprint-FOV Churn**: Multiple uncoordinated thresholds (single-watermark `85%/75%` admission, live FOV projection inputs, ad-hoc `fine1m` pause flags, and separate `FocalZoomConeScheduler` heuristics) oscillate under `N+3` retirement lag and churn ring tiles whenever the player taps sprint (`70° <-> 80.5°`).
3. **Unclean RD-Edge & Tier Overlap**: Missing siblings at live render-distance edges produce holes or mismatched `topDrop4` seams, while `L0`, `L1f(1m)`, and `L1(2m)` lack one authoritative section-key precedence hierarchy.
4. **Unsafe & Slow `.vclod5` Storage Shutdown**: `VclodPyramidDiskStore` writes the `"V5RC"` `RecordPrefix` magic *first* (creating torn-tail corruption if truncated mid-record) and calls `FileChannel.force(false)` (`FlushFileBuffers`) during `closeSegmentResources()`, while `VclodAsyncIoWorker.joinThreadWithin()` falls back to `thread.interrupt()` + `100 ms` join and `VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS` stays at `60 s`, breaching `exitFlushMs <= 100 ms`. Meanwhile, pure-RAM `1m` static `L1` loses visited multiplayer history across reconnects and `/tp`.
5. **Rollup & Column-Bake Integrity Defects**: Partial-column archival drops empty-section tombstones (`verticalStrataBreak=62`), fluid rollup winner ties shift water elevation across LODs (`waterElevationStep=2`), and pages lack baked geometric-error `(delta_xz, delta_y)` metadata for SSE and `L-3` gating.

### Target End-State
Deliver a self-contained, deterministic, pure-JDK `:voxelc-lod` engine (`< 2 s` `:voxelc-lod:fastTest`, zero Vulkan/MC/Fabric/LZ4 imports):
- **1-Slice Nested Monotone Control Plane** (`PyramidResidencyCache`, `CutSetMaskSolver`, `LodDesiredField`) where parents stay resident (`0 B` to coarsen/evict), missing RD-edge siblings synthesize zero-disk `DERIVED` Clip-Derived Children preserving parent `cellShift` and `topDrop4`, and a unified dual-watermark `P_admit`/`P_evict` `N+3` law drives `HorizonArenaPort` via `CutSetDelta`.
- **Safe `<= 100 ms` Storage & Rollup Engine** with `PackedNodeKey[56:55]` tier-bit stripping, bounded `<= 256 MiB` async disk LRU for `1m` static `L1` (via `BlockCompressor` SPI), magic-last/tail-CRC torn-tail safety, `fsync`-free / interrupt-free cooperative shutdown, `2–5 s` quiescent flush age, column-atomic tombstone baking, fluid-winner rollup parity, and 2B `(delta_xz, delta_y)` page headers.

---

## 2. Functional Requirements

### FR-1: 1-Slice Nested Monotone Residency & Clip-Derived Child (`dev.voxelc.lod.control`)
- Implement **`PyramidResidencyCache`** and **`CutSetMaskSolver`** enforcing the **1-Slice Nested Monotone Invariant**:
  - Whenever any child node is resident or active, its coarser ancestor stays resident in the arena (hidden in `ArenaRegionBuckets` by `L-1b`, never deallocated).
  - Coarsening or evicting children is strictly a **`0 B` allocation** metadata visibility transition (unhiding the already-resident parent and retiring children via `N+3`), mathematically eliminating coarsen-time OOM/TLSF deadlocks.
- Enforce unified section-key precedence **`L0 > L1f(1m) > L1(2m)`** across all resident/active cut-set masks so no section coordinate can simultaneously emit active geometry from two tiers (`0` overlap) or leave an uncovered gap when any tier is known (`0` holes).
- Implement **`DERIVED` Clip-Derived Child** synthesis for partial live-RD edges:
  - When a coarse parent tile straddles the `L0` render-distance boundary and one or more non-`L0` siblings lack native `L1` data, synthesize a `DERIVED` child by clipping directly from the RAM-cached `.vclod5` parent `PageNodeEntry`.
  - **Bit-exact `topDrop4` preservation**: the synthesized child MUST retain the parent's **`cellShift`** (never rescaling quantized `topDrop4` nibbles) and emit the **`floorSkirtDown`** edge face along exposed sibling boundaries.
  - **Strict Memory-Only Lifecycle**: `DERIVED` children are marked ephemeral in `PyramidResidencyCache` and MUST **never** be persisted to `.vclod5` disk segments or folded into parent rollups.

### FR-2: Concave-Clamped `(delta_xz, delta_y)` Baseline-FOV SSE & Narrow View-Cone Zoom (`LodDesiredField`)
- Implement **`LodDesiredField`** computing desired LOD per tile/column from:
  - **Baseline (non-sprint) vertical FOV**: decouple ring/SSE distance calculation from transient gameplay FOV modifiers (sprint `70° <-> 80.5°`, speed potions) so sprint transitions cause **`0%` ring-tile churn**.
  - **Concave-clamped `(delta_xz, delta_y)` SSE**: weight screen-space geometric error using per-page/node horizontal and vertical error envelopes `(delta_xz, delta_y)` passed through a concave clamp (`min`/sublinear cap) so extreme outliers (e.g., lone thin spires) cannot trigger runaway global slot blowup while steep cliffs refine appropriately.
  - **Narrow View-Cone Spyglass Zoom**: fold narrow-cone focal zoom directly into `LodDesiredField` (capped at `<= 4,096` extra zoom slots), replacing standalone external zoom heuristics while preserving baseline `360°` rotational invariance outside the zoom cone.

### FR-3: Dual-Watermark `P_admit` / `P_evict` `N+3` Closed-Loop Control Law (`dev.voxelc.lod.control`)
- Implement one authoritative closed-loop pressure controller governing admission, coarsening, and readmission under `N+3` deferred-free latency:
  - Track two distinct pressure signals across arena pools:
    - **`P_admit`**: `(resident + netNewInflight) / capacity` gating new admissions and refinement.
    - **`P_evict`**: `resident / capacity` (reclaimable active/dormant footprint) governing coarsening/eviction and pause recovery.
  - **Net-New-Only `inflight` Accounting**: strictly exclude COW halo re-bakes and in-place replacements (which release an equivalent or matching slot on commit) from `netNewInflight`, preventing lighting/edit bursts from falsely tripping admission pause.
  - **Paced Readmission**: when resuming after pressure relief, pace readmissions by **`headroom / T_compile`** (bounded per frame using observed compile/upload EMA) so queued tiles do not stampede back above `0.85` in a single burst.
  - **Dual-Condition Hysteresis Unlatch**: latch admission pause when `P_admit >= 0.85`; strictly unlatch ONLY when **`P_evict <= 0.75 && P_admit < 0.85`**, eliminating `P_evict` bang-bang cycles under `N+3` retirement delay.
- Emit batched, deterministic **`CutSetDelta`** commands targeting `C-0`'s **`HorizonArenaPort`** (zero Vulkan/LWJGL/arena class imports in `:voxelc-lod`).

### FR-4: Safe `<= 100 ms` Storage Engine, Tier-Bit Stripping & Bounded `<= 256 MiB` `1m` Disk LRU (`dev.voxelc.lod.storage`)
- **Runtime Tier-Bit Stripping**: apply `PackedNodeKey.stripTier(long)` (clearing bits `[56:55]`) at every `.vclod5` encode, decode-key lookup, `PyramidPageRecord` index, and RAM cache boundary so persisted segments and caches are strictly canonical 55-bit node keys.
- **Bounded Async Disk LRU (`<= 256 MiB`) for `1m` Static `L1` + RAM Hot LRU**:
  - Persist static `1m` `L1` pages asynchronously into a bounded disk LRU strictly capped at **`<= 256 MiB`** (evicting oldest-accessed `1m` segments/pages when cap is reached), preserving visited multiplayer horizon detail across reconnects and `/tp`.
  - Pair with a bounded RAM LRU hot cache serving immediate `L1f` / Clip-Derived Child lookups with zero synchronous disk reads on the Render Thread.
  - Route all compression/decompression strictly through `C-0`'s injected **`BlockCompressor`** SPI (zero direct `net.jpountz.lz4` imports in `:voxelc-lod`).
- **Torn-Tail Crash Safety (`VclodPyramidDiskStore` + `VclodV5SegmentFormat`)**:
  - Fix the append-segment torn-tail bug by writing payload + 28B v5 header + `(pageKey, compLen)` first, executing a release fence (`VarHandle.releaseFence()`), and **committing the 4-byte `RECORD_MAGIC` (`"V5RC"`) prefix LAST** — AND verify trailing record CRC32 at `mountExistingSegments()` / `rebuildDirectoryPointers()`, cleanly halting and truncating any partial/corrupt tail without losing any previously committed page.
- **Safe `<= 100 ms` Cooperative Exit Flush (`VclodPyramidDiskStore`, `VclodAsyncIoWorker`, `VclodRegionDiskCache`)**:
  - Remove `seg.channel.force(false)` (`FlushFileBuffers`) from `VclodPyramidDiskStore.closeSegmentResources()` (regenerable `.vclod5` cache relies on OS page-cache writeback + magic-last/tail-CRC crash safety, never blocking exit on synchronous disk `fsync`).
  - Eliminate `thread.interrupt()` + secondary `100 ms` `thread.join(100L)` from `VclodAsyncIoWorker.joinThreadWithin()`; replace with cooperative cancellation (`closed` flag + immediate queue drop for unencoded/read tasks) while flushing only already **pre-encoded** pages via fast FFM `memcpy` within the close deadline (`<= 100 ms`).
  - Lower `VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS` from `60 s` to **`2–5 s`** (default `3 s`, configurable within `[2 s, 5 s]`) so steady-state dirty pages flush continuously off the exit critical path.

### FR-5: Column-Atomic Tombstone Bake, Fluid-Winner Rollup & 2B `(delta_xz, delta_y)` Header (`dev.voxelc.lod.rollup`, `dev.voxelc.lod.codec`)
- **Column-Atomic Bake with Explicit Empty-Section Tombstones**:
  - Implement column-atomic archival inside `PyramidPageRecord` and `dev.voxelc.lod.{rollup,storage}` (consuming extracted sections read-only without mutating `L-2`-owned `CanonicalColumnSectionCarrier`) so every live or offline chunk column commits its full vertical `[minSecY..maxSecY]` span atomically, emitting explicit **empty-section tombstones** for air/void sections beneath or between occupied strata — eliminating `verticalStrataBreak` (`62 -> 0`).
- **Fluid-Winner Rollup Fix**:
  - Fix `MacroVoxelDownsampler` / `VclodV5Codec` parent rollup winner selection so exposed fluid cells preserve authoritative top surface elevation (`topDrop4` / fluid-first surface tie-break without snapping down/up by whole macro-cells) across `L1 -> L2 -> L3 -> L4` — eliminating `waterElevationStep` (`2 -> 0`).
- **2B `(delta_xz, delta_y)` Geometric Error in `.vclod5` Page Header**:
  - Quantize and bake 2 bytes (`uint8 delta_xz`, `uint8 delta_y` in decimeter/sub-meter log-or-linear steps defined as an immutable codec constant) into each `.vclod5` page header / node metadata during rollup (bumping `VclodV5Codec.CURRENT_GEOMETRY_EPOCH` cleanly so legacy caches hard-drop without silent misinterpretation).
  - Expose decoded `(delta_xz, delta_y)` to `LodDesiredField` (SSE weighting) and offline `VclodPackReader` (`T-1` D1 Amplified histogram for `L-3` Go/No-Go).

---

## 3. Non-Functional Invariants & SSOT Numeric Budgets

| Invariant / Gate | SSOT Threshold / Contract |
| :--- | :--- |
| **Module Isolation (`:voxelc-lod`)** | Pure JDK 25 + `:voxelc-api` + `:voxelc-schema` + SLF4J ONLY; **0** Vulkan, LWJGL, JOML, Minecraft, Fabric, `lz4-java`, or `:voxelc-core` imports (`ArchitectureBoundaryGuardTest`). |
| **Fast Inner Loop (`:voxelc-lod:fastTest`)** | Completes in **`< 2.0 s`** with zero GPU and zero Minecraft boot. |
| **10k-Frame Residency Fuzz Oracle (`T-1`)** | **`0`** holes, **`0`** tier overlaps, **`0`** coarsen-time OOM/allocations, **`<= 10%`** paused frames, **`0`** `P_evict` bang-bang cycles over 10,000 simulated frames (`40 m/s` flight, `180°` turns, RD `2..32` sweeps, forced `FAILED_CAPACITY`, `N+3` quarantine). |
| **Dual-Watermark Pause Unlatch** | Pause latches at `P_admit >= 0.85`; strictly unlatches iff **`P_evict <= 0.75 && P_admit < 0.85`**; COW halo re-bakes excluded from `netNewInflight`. |
| **Sprint-FOV Churn** | Baseline-FOV SSE produces **`0`** ring-tile transitions across `70° <-> 80.5°` sprint FOV toggling. |
| **Clip-Derived Child Integrity** | `cellShift` identical to parent (`topDrop4` bit-for-bit identical); `floorSkirtDown` emitted; **`0`** `DERIVED` entries written to `.vclod5` disk segments. |
| **Tier-Bit Disk Hygiene** | **`0`** persisted or RAM-cached keys with non-zero bits `[56:55]` (`(key >>> 55) & 0x3 == 0`). |
| **`1m` Static `L1` Disk LRU Cap** | Strictly **`<= 256 MiB`** on disk; survives simulated MP reconnect/`/tp` with deterministic LRU eviction. |
| **Torn-Tail & Exit Flush Soak (`T-1`)** | **`exitFlushMs <= 100 ms`** (`0` `FileChannel.force(false)` calls on close, `0` worker `Thread.interrupt()` calls); **`0`** lost previously-committed pages under randomized mid-record byte-offset truncation. |
| **Quiescent Flush Age** | `DEFAULT_FLUSH_AGE_NANOS` within **`2–5 s`** (default `3 s`, down from `60 s`). |
| **Column-Atomic & Fluid Rollup Parity** | **`verticalStrataBreak == 0`** (explicit empty-section tombstones) and **`waterElevationStep == 0`** (`<= 0.15 m` delta across `L1..L4`). |
| **Code & Architecture Hygiene** | `pmdBlocking` green, 10-module `npx jscpd < 3%`, Tier-1 pure-logic coverage **`> 80%`** on new/changed `:voxelc-lod` classes. |

---

## 4. Proportionate Acceptance Criteria (`L0`–`L2`)

- **L0 (`./gradlew :voxelc-lod:fastTest`, `< 2 s`)**:
  - Deterministic unit & property tests for `PyramidResidencyCache`, `CutSetMaskSolver` (1-slice nested parent invariant, `0 B` coarsen, `L0 > L1f > L1` precedence, `DERIVED` Clip-Derived Child `cellShift`/`topDrop4`/`floorSkirtDown`/never-persisted), `LodDesiredField` (baseline-FOV `0%` sprint churn, concave-clamped `(delta_xz, delta_y)` SSE, narrow zoom cone `<= 4,096` slots), and dual-watermark `P_admit`/`P_evict` controller (net-new `inflight`, `headroom / T_compile` pacing, `P_evict <= 0.75 && P_admit < 0.85` unlatch).
  - Unit tests for `PackedNodeKey.stripTier(long)` enforcement, `<= 256 MiB` `1m` disk LRU eviction & reconnect recovery, magic-last + tail-CRC recovery, `0` `force(false)` / `0` `interrupt()` close path, `2–5 s` flush age, column-atomic tombstone baking, fluid-winner rollup (`0` elevation step), and 2B `(delta_xz, delta_y)` header round-trip.
- **L1 (`./gradlew contractTest`)**:
  - `ArchitectureBoundaryGuardTest` (pure-JDK `:voxelc-lod`, zero Vulkan/MC/Fabric/LZ4/core imports) & `IntraModulePackageCycleGuardTest` (acyclic `control`, `storage`, `rollup`, `codec` DAG).
- **L1.5 / Outside Judges (`T-1` Headless Oracles)**:
  - **10k-Frame `PyramidResidencyFuzzTest`** (`:voxelc-lod` testFixtures / `T-1` oracle): machine-readable JSON verdict asserting `0` holes, `0` overlaps, `0` OOM, `<= 10%` paused frames, `0` `P_evict` bang-bang cycles.
  - **Torn-Tail & Exit-Flush Crash Soak Oracle** (`T-1` oracle): randomized truncation offsets + `<= 256 MiB` `1m` LRU pressure + `exitFlushMs <= 100 ms` with `0` lost committed pages.
- **L2 (`./gradlew build` + 10-module `npx jscpd < 3%`)**:
  - Full GPU-free build, `pmdBlocking`, `repoAtlas`, and Tier-1 `coverageReport` (`> 80%` on changed `:voxelc-lod` files). *(Live GPU / Minecraft E2A & Human E2E Sign-Off execute in `L-1b` Phase 3 upon adapter wiring.)*

---

## 5. Kill-Switch & Out of Scope (Strictly Deferred)

- **Kill-Switch (Stop & Re-Evaluate Immediately If)**:
  1. `PyramidResidencyFuzzTest` (10k frames) fails to converge to `0` holes / `0` overlap / `<= 10%` paused frames after **2** fix cycles (per 2-Fix Circuit-Breaker — pause and verify state-transition table before a 3rd attempt).
  2. Measured `exitFlushMs > 100 ms` on pre-encoded memcpy exit or torn-tail truncation loses any previously committed page.
  3. Nested parent retention + `1m` static `L1` cache pressure exceeds projected `VOXEL_QUADS = 192 MiB` / `256 MiB` disk LRU envelope in headless `.vctrace` modeling.
- **Out of Scope (Strictly Forbidden in `L-1a`)**:
  - Zero edits to `:voxelc-core` (`VmaRegionArena`, `ArenaRegionBuckets`, `SectionVisibilityTraverser`, `RingStagingBelt` — owned by `L-1b` Phase 1).
  - Zero edits to `:voxelc-adapter` (`SectionResidencyCoordinator`, `RadialHorizonQuadtreeStreamer` deletion, `l0CpuEmptyMask`, `lz4-java` `BlockCompressor` impl — owned by `L-1b` Phase 2).
  - Zero edits to `:voxelc-lod/ir`, `:voxelc-lod/deco`, `BakeDictionary v3`, or Slang shaders (owned by `L-2` / `L-3`).
  - Zero `0`-caller stubs or speculative anisotropic `G2..G5` mesher code (`L-3` is strictly data-gated after `L-1b` + `T-1` D1 histogram).
