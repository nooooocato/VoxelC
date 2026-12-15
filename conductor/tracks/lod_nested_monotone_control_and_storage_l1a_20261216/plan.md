# Track L-1a Implementation Plan: Pure-JDK Nested Monotone LOD Control Plane & Safe Storage Engine

- **Track ID**: `lod_nested_monotone_control_and_storage_l1a_20261216`
- **Specification**: [spec.md](./spec.md)
- **Workflow Governance**: [conductor/workflow.md](../../workflow.md) *(Outcome-Milestone execution, fast pure-JDK outside judges, clean-context phase verification, zero-overlap Swarm Wave 1-B discipline)*
- **Parallelism Note**: Unblocked immediately after `L-0`; strictly confined to `:voxelc-lod` (`control/**`, `storage/**`, `rollup/**`, `codec/**` excluding `L-2`-owned `CanonicalColumnSectionCarrier`, and `src/test/java/dev/voxelc/lod/{control,storage,rollup,codec}/**`). Zero overlap with `T-1`, `L-1b` Phase 1, or `L-2`.

---

## Phase 1: 1-Slice Nested Monotone Control Plane & Dual-Watermark `N+3` Law

- [ ] Task: Build 1-Slice Nested Monotone Control Plane (`PyramidResidencyCache`, `CutSetMaskSolver`, `LodDesiredField`, Clip-Derived Child) in `:voxelc-lod/control`.
  - Write red-first `:voxelc-lod:fastTest` property & unit suites locking: parent stays resident (`0 B` allocation to coarsen/evict), `L0 > L1f(1m) > L1(2m)` unified section-key ownership (`0` holes / `0` overlap), `DERIVED` Clip-Derived Child keeping parent `cellShift` (`topDrop4` bit-exact, `floorSkirtDown` edge face, strictly never persisted to disk), and `LodDesiredField` baseline-FOV concave-clamped `(delta_xz, delta_y)` SSE (`0%` sprint-FOV churn across `70° <-> 80.5°`) + narrow view-cone zoom (`<= 4,096` slots).
  - Implement `PyramidResidencyCache`, `CutSetMaskSolver`, and `LodDesiredField` cleanly inside `voxelc-lod/src/main/java/dev/voxelc/lod/control/` using pure JDK 25 primitive SoA structures (zero Vulkan/MC/Fabric/core imports).
  - Verify `.\gradlew :voxelc-lod:fastTest` (`< 2 s`) and `.\gradlew contractTest` (`ArchitectureBoundaryGuardTest` + `IntraModulePackageCycleGuardTest`).

- [ ] Task: Implement Dual-Watermark `P_admit`/`P_evict` `N+3` Pressure Controller & `HorizonArenaPort` `CutSetDelta` Emitter in `:voxelc-lod/control`.
  - Write red-first L0 tests locking dual `P_admit`/`P_evict` `N+3` dynamics: net-new-only `inflight` (COW halo re-bakes excluded), `headroom / T_compile` paced readmission, strict pause unlatch iff `P_evict <= 0.75 && P_admit < 0.85`, and deterministic `CutSetDelta` emission to `C-0`'s `HorizonArenaPort`.
  - Implement the unified pressure & delta-scheduling controller inside `dev.voxelc.lod.control`, wiring it into `PyramidResidencyCache` / `CutSetMaskSolver` and running it against the `T-1` 10k-frame `PyramidResidencyFuzzTest` (`0` holes, `0` overlap, `0` OOM, `<= 10%` paused frames, `0` `P_evict` bang-bang cycles).
  - Verify `.\gradlew :voxelc-lod:fastTest` and the 10k-frame `PyramidResidencyFuzzTest` JSON verdict.

- [ ] Task: Phase 1 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew build`, `PyramidResidencyFuzzTest`, 10-module `npx jscpd < 3%`, execute clean-context static/headless E2A, and record checkpoint `git note`).

## Phase 2: Safe `<= 100 ms` Storage, `1m` Disk LRU & Column-Atomic / Fluid / Delta Rollup

- [ ] Task: Harden Safe `<= 100 ms` Storage Engine, Tier-Bit Stripping & Bounded `<= 256 MiB` `1m` Disk LRU in `:voxelc-lod/storage`.
  - Write red-first L0 crash/shutdown/LRU tests proving: `PackedNodeKey.stripTier(long)` clears `[56:55]` before every disk/RAM cache write & lookup; bounded `<= 256 MiB` async disk LRU persists `1m` static `L1` across simulated MP reconnect/`/tp` via injected `BlockCompressor` SPI; `VclodPyramidDiskStore` commits `V5RC` record magic LAST and verifies tail CRC at mount (recovering `100%` of prior committed pages under mid-record truncation); `close()` performs `0` `FileChannel.force(false)` calls and `0` `VclodAsyncIoWorker` thread-interrupt/`100 ms`-join calls (cooperative drop + pre-encoded `memcpy` exit `<= 100 ms`); and `DEFAULT_FLUSH_AGE_NANOS` defaults to `2–5 s`.
  - Implement the storage hardening across `VclodPyramidDiskStore`, `VclodV5SegmentFormat`, `VclodRegionDiskCache`, and `VclodAsyncIoWorker` (extracting pure stateless record-framing/LRU helpers before modifying `>= 1,000 L` `VclodPyramidDiskStore` / `VclodRegionDiskCache`).
  - Verify `.\gradlew :voxelc-lod:fastTest` and `T-1` torn-tail/exit-flush crash soak oracle (`exitFlushMs <= 100 ms`, `0` lost committed pages).

- [ ] Task: Implement Column-Atomic Tombstone Bake, Fluid-Winner Rollup & 2B `(delta_xz, delta_y)` Page Header in `:voxelc-lod/rollup` & `codec`.
  - Write red-first L0 tests reproducing the D1-captured `verticalStrataBreak` and `waterElevationStep` faults plus 2B `(delta_xz, delta_y)` encode/decode round-trip and `CURRENT_GEOMETRY_EPOCH` hard-drop compatibility.
  - Implement column-atomic archival with explicit empty-section tombstones inside `PyramidPageRecord` and `dev.voxelc.lod.{rollup,storage}` (consuming extracted sections read-only without touching `L-2`-owned `CanonicalColumnSectionCarrier`), fix fluid-winner rollup elevation parity (`MacroVoxelDownsampler` / `VclodV5Codec`), and bake quantized 2B `(delta_xz, delta_y)` into `.vclod5` page headers feeding `LodDesiredField` and offline `VclodPackReader`.
  - Verify `.\gradlew :voxelc-lod:fastTest` (`verticalStrataBreak == 0`, `waterElevationStep == 0`) and `.\gradlew contractTest`.

- [ ] Task: Phase 2 Verification & Checkpoint (Refer to `conductor/workflow.md` — run `.\gradlew build`, `T-1` torn-tail & exit-flush soak oracle, 10-module `npx jscpd < 3%`, execute clean-context E2A, and record checkpoint `git note`).

## Phase 3: Integrated Pure-JDK Control+Storage Soak Gate & `L-1b` Handoff

- [ ] Task: Phase 3 Verification & Checkpoint — Integrated Control+Storage+Rollup Headless Soak & `L-1b` Handoff (Refer to `conductor/workflow.md` — run full integrated `PyramidResidencyFuzzTest` + torn-tail/`<= 100 ms` exit-flush soak + `.\gradlew build` + `.\gradlew repoAtlas` + `.\gradlew coverageReport` verifying `> 80%` Tier-1 coverage on `:voxelc-lod` + 10-module `npx jscpd < 3%`, execute clean-context E2A across all `L-1a` acceptance criteria, and record final checkpoint `git note`; user-facing Human E2E Sign-Off is executed upon live integration in `L-1b` Phase 3).
