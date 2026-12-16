# VoxelC Agent & Contributor Rules

## Environment & Toolchain (OS-Agnostic)
- **Host Shell Adaptation**: Detect the active OS/shell at runtime rather than assuming one host:
  - *Linux / macOS (POSIX)*: `./gradlew` and `VAR=val <cmd>`.
  - *Windows (PowerShell)*: `.\gradlew` and `$env:VAR="val"; <cmd>` — never invoke Linux `timeout <sec>` on Windows (it launches interactive `timeout.exe`).
  - Keep machine-local hardware specs, paths, and worker-count preferences in personal agent memory or gitignored `AGENTS.local.md`, never hardcoded in shared repo docs.
- **Toolchain**: **JDK 25** (Gradle foojay auto-provisions JDK 25; CLI tools run directly on local JDK 25). Never commit machine-local paths, secrets, or proprietary Minecraft assets.

## Project Context & Reference Map (Load On Demand)
- **Architecture & Decisions**: Read [conductor/index.md](conductor/index.md), [conductor/architecture-paradigms.md](conductor/architecture-paradigms.md), and [conductor/decisions/ACTIVE.md](conductor/decisions/ACTIVE.md) before architectural or multi-module work.
- **Execution & Verification**: [conductor/workflow.md](conductor/workflow.md) is the single source of truth for outcome-milestone lifecycle, `L0`–`L4` commands, and 4-Lane E2A guardrails.
- **Domain Guides & Skills** *(load only when relevant)*:
  - Java (JDK 25): [conductor/code_styleguides/java.md](conductor/code_styleguides/java.md)
  - Web Inspector JS: [conductor/code_styleguides/javascript.md](conductor/code_styleguides/javascript.md)
  - Slang / GPU Tuning: generic `slang-shader-engineer` skill + [conductor/shader-optimization.md](conductor/shader-optimization.md)
  - Hotfixes & Releases: [conductor/release-checklist.md](conductor/release-checklist.md)
  - Live Render Debug & `hot-eval`: `.agents/skills/voxelc-render-debug/SKILL.md` and `java tools/VoxelCDebugCli.java --help`
  - Autonomous Performance Hillclimbing: `.agents/skills/voxelc-hillclimb/SKILL.md`
  - Ephemeral Math & Numerical Scratchpad *(optional Python `.venv`)*: [research/scratch/README.md](research/scratch/README.md)
  - Multi-Model Decision Council *(user-triggered only)*: `.agents/skills/voxelc-council/SKILL.md`

## Collaboration & Engineering Mindset (Guiding Principles)
- **Align Before Big Moves**: Before non-trivial, ambiguous, or structurally risky changes—or if you spot a flawed premise or a cleaner cross-layer design—pause briefly to share your understanding and trade-offs. Keep small, clear fixes fast and lightweight.
- **Autonomous Depth, Honest Escalation & 2-Fix Circuit-Breaker**: Once aligned, investigate and iterate independently using real evidence (logs, captures, live ISA, headless traces, disposable scripts). If the same state machine, concurrency race, or failure symptom fails to converge after **2** consecutive `fix` attempts, **stop stacking boolean guards/flags**—write a deterministic state-machine or concurrent fuzz judge (`L0`/`L1.5`, e.g., `PyramidPageLifecycleFuzzTest`) or pause to align the state-transition table before a 3rd attempt. Also stop and escalate whenever measured data proves a spec/threshold is physically invalid or dominated by external noise (GC STW, vanilla server, OS jitter). Never game a metric.
- **Outside Judges Over Assumptions**: Treat "compiles" or "mocks pass" as necessary, not sufficient. Prefer fast, repeatable outside judges (`L1.5` headless `.vctrace` replay, `VoxelCDebugCli hot-eval`, `ShaderStaticMetricsReportTest`, real `L3` GPU captures) and inspect actual outputs.
- **Keep Rules Clean & Layered (SSOT)**: Volatile numeric gate thresholds and CLI presets live strictly in the active track's `spec.md` and executable evaluator—reference them rather than copying numbers across global docs.

## Hard Architectural & Contract Guardrails
Mechanically enforced by `ArchitectureBoundaryGuardTest`, `ShaderStructLayoutParityTest`, and `pmdBlocking`:

| Module | Allowed Dependencies & Strict Boundaries |
| :--- | :--- |
| **`voxelc-api`** | JDK 25 stdlib only (`dev.voxelc.api`, `HostGraphicsPort`/`HostClientPort`, immutable contracts; sole module on `-Xbootclasspath/a`). Zero MC, Fabric, LWJGL, JOML, SLF4J, LZ4, or internal module deps. |
| **`voxelc-schema`** | Zero-dependency pure JDK 25 shared binary layout, world-flag, meshing, section-view, and visibility primitives (`dev.voxelc.schema.*`). Strictly **never** placed on `-Xbootclasspath/a`. Zero external or internal module deps (not even `voxelc-api` or SLF4J). |
| **`voxelc-lod`** | Pure JDK 25 LOD downsampling, `.vclod5` codecs/storage (behind 2-method `BlockCompressor` SPI), and `HeadlessMcaBakerMain` (`dev.voxelc.lod.*`). Depends strictly on `voxelc-api`, `voxelc-schema`, and `slf4j-api` ONLY. Zero Vulkan, LWJGL, JOML, MC, Fabric, LZ4, `voxelc-core`, or `voxelc-adapter` deps. |
| **`voxelc-texture`** | `voxelc-api`, `lwjgl-ktx`/`lwjgl-core`, SLF4J only. Zero Vulkan/VMA/JOML/MC/Fabric/schema/lod/core/compiler/adapter/agent deps. |
| **`voxelc-shader-compiler`** | Standalone compiler module. Zero Vulkan/LWJGL/JOML/MC/Fabric/other VoxelC module deps. Confine `io.github.refux.slang` to `dev.voxelc.compiler.backend.refux`. |
| **`voxelc-core`** | `voxelc-api` + `voxelc-schema` + `voxelc-shader-compiler` only. Zero MC/Mojang/Fabric/OpenCL/LZ4/`voxelc-lod`/adapter/texture/agent/Refux imports; all host data crosses ports/DTOs. No direct `vkCmdPipelineBarrier*` outside `VulkanSync2` (and `Sync2BarrierEmitter`). |
| **`voxelc-adapter`** | Thin Mixin & host I/O edge behind `ClientFrameLifecycleBridge` and host ports (injects `Lz4BlockCompressor` into `voxelc-lod`). Confine `com.mojang.renderpearl.backend.vulkan.*` to `dev.voxelc.adapter.backend.vulkan` and `@Mixin`/`@Accessor` in `dev.voxelc.adapter.mixin`. No OpenCL/agent/Refux deps. |
| **`voxelc-agent`** | Standalone `-javaagent`: `voxelc-api` + JDK 25 APIs only (no JFR, LWJGL, JOML, SLF4J, schema, lod, core, or adapter). |
| **`voxelc-debug-core` / `voxelc-debug-fabric`** | Dev-only harness (**`0 B` in release `voxelc.jar`**). `debug-core` has zero MC/Fabric deps; `debug-fabric` has zero direct `com.mojang.renderpearl.backend.vulkan.*` imports. |

- **Frozen GPU Binary Contracts**: Never alter `std430`/`std140` layouts (`shaders/common/v2_types.slang` and Java counterparts) or shared `shaders/common/` helpers without updating matching SPIR-V `ArrayStride` and serialization parity tests. Reuse `shaders/common/` helpers and `voxelc-core` `testFixtures` (`dev.voxelc.testutil.*`).
- **Invariants Over Line Counts (`>= 1,000L` Extract-First & `>= 1,500L` Net `<= 0` LOC Rule)**: Do not impose hard file line caps or split cohesive pure tables/codecs purely to chase LOC metrics. Files `>= 800` lines (`600–799` watchlist) are surfaced as a soft review warning in `build/reports/atlas/large-files.md`; anti-bloat is enforced mechanically by `ArchitectureBoundaryGuardTest`, blocking method-level PMD, and `jscpd < 3%`. Before adding new features or control-plane branches to a **mutable, locked, or lifecycle-owning controller `>= 1,000` lines**, extract a pure stateless solver or explicit state-record object first; for **`>= 1,500`-line stateful core controllers** (`VclodV5Codec`, `VmaRegionArena`, `CutSetMaskSolver`, `VclodPyramidDiskStore`, `ClientFramePipeline`, `VclodRegionDiskCache`), every modifying PR/commit MUST maintain a **net `<= 0` LOC delta** on that file by extracting cohesive single-responsibility stateless helpers (with `L0` unit tests) first.
- **Swarm Anti-Regression — Single-Writer Coupled State Machines**: Directory disjointness is not state-machine orthogonality. Any task touching two or more of `CutSetMaskSolver` (control decisions), `VclodRegionDiskCache` (async I/O & cache lifecycle), and `VmaRegionArena` (`N+3` VRAM residency) MUST run serially under one owner agent paired with `ResidencyFuzzOracle`—never split across parallel worktree agents for blind merge. Restrict parallel swarm workers to pure stateless codecs, offline/debug tools (`tools/`, `voxelc-debug-*`), standalone tables/docs, or fixed-interface independent Slang passes.
- **Swarm Anti-Regression — Full `512c` + Full Overworld Y (`-4..19`) Fuzz Boundary**: Never sign off LOD/streaming/residency changes on short-range (`24c..128c`) or single-slice (`sy=4..4`) fuzz alone. Boundary coverage MUST span `horizonRadiusChunks = 512` and full overworld `minSecY = -4..maxSecY = 19`, anchored by `Full512cSkySliceQuiescenceTest` (`3,217` persisted `LOD 4` pages, empty `ny = +1`, 120 quiescent frames with `0` async loads / `0` evictions / `hasPendingWork() == false`) and `Fine1mLruDowngradePreserves2mTerrainTest` (`fine1m` eviction folds to `2m` in-place preserving 63 `2m` terrain chunks and `PyramidPageRecord` parity).

## Verification Cadence (Summary — Full Commands in `conductor/workflow.md`)
- **Fast inner loops (`< 1s`–`5s`)**: `./gradlew :<module>:fastTest` (`L0`), `./gradlew replayTrace` or direct `@argfile` (`L1.5` headless streaming/arena trace), and `java tools/VoxelCDebugCli.java hot-eval` (warm-client `.slang` loop).
- **Pre-commit GPU-free gate**: `./gradlew build` (`L0 fastTest` + `L1 contractTest` + `L2 integrationTest` + `pmdBlocking`) + 10-module `npx jscpd < 3%`.
- **Real-GPU (`L3`, 4 physically isolated lanes)**: `gpuSmoke` (Lane 1), `runClientVvl` + `e2a-run` / `liveGpuCheck` (Lane 2), `runClientSyncVal` (Lane 3), and VVL-free `runClientWithAgent` + `e2a-live` (Lane 4, **sole valid lane for FPS / host-RT performance**).
- **Atlas & Coverage (`L4`, on-demand)**: `./gradlew repoAtlas` before new tracks, major refactors, or reviews; `./gradlew coverageReport` at phase/review checkpoints (`>80%` radar on Tier-1 pure logic; JaCoCo stays OFF during daily `fastTest`/`integrationTest`).
