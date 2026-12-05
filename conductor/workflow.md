# VoxelC Engineering Workflow & 5-Tier Verification Matrix

## Guiding Principles

1. **Plan & Contract Truth**: Active track work is tracked in `conductor/tracks/<track>/plan.md` alongside architectural invariants in [architecture-paradigms.md](./architecture-paradigms.md).
2. **Dynamic Global Context First**: Before starting a feature, refactor, or review, refresh and inspect `./gradlew repoAtlas` (`build/reports/atlas/index.md`) instead of relying solely on static prose.
3. **Process & Invariants Over Arbitrary Line Caps**: Never artificially split cohesive render/compute passes or domain logic solely to reduce line count. Files `>= 800` lines are surfaced in `build/reports/atlas/large-files.md` as a **soft review warning** for `conductor-review`, not a CI build failure.
4. **Test-Driven Verification Across 5 Tiers (`L0`–`L4`)**: Match test cost to change scope, escalating from millisecond unit checks to real-GPU validation.

---

## 5-Tier Testing & Audit Cadence (`L0`–`L4`)

| Tier | Command | Scope & What It Enforces | When to Run |
| :--- | :--- | :--- | :--- |
| **L0: Fast Unit** | `./gradlew fastTest` | Pure-Java unit tests across all 6 modules (codecs, layouts, RenderGraph planner, arenas, FSM, agent ring). Excludes shader compilation and GPU tests. | Continuously during inner-loop TDD (`red -> green -> refactor`). |
| **L1: Contract & ABI** | `./gradlew contractTest` | Slang → SPIR-V 1.5 compilation (`40+` shader contracts), `ShaderDescriptorBindingParityTest`, field-level `ShaderStructLayoutParityTest` (`OpMemberDecorate Offset`), `ShaderStaticMetricsReportTest` (`0/0` spills + `ptxas` budgets), and `ArchitectureBoundaryGuardTest` (6-module isolation & `VulkanSync2`). | Whenever modifying `.slang` shaders, `core/layout/*`, `DescriptorPlan`, or cross-module boundaries. |
| **L2: Integration & Memory** | `./gradlew integrationTest` | Headless multi-component integration & smoke tests, `ThreadMXBean` steady-state `0 B` heap allocation audits (`RenderGraphExecutor`, `VmaRegionArena`, `FrameTelemetryRing`), and LWJGL `-Dorg.lwjgl.util.DebugAllocator=true` native leak detection. | Before committing a task or opening a PR. |
| **L3: Real-GPU & VVL** | `./gradlew gpuSmoke`<br>`./gradlew :voxelc-adapter:runClientVvl`<br>`./gradlew liveGpuCheck` | `gpuSmoke`: headless Vulkan 1.2+ device creating all 14 compute PSOs with `VK_LAYER_KHRONOS_validation`, live driver ISA capture, and VMA zero-leak check (`voxelc-core/build/reports/gpu-smoke-report.md`).<br>`runClientVvl` + `liveGpuCheck`: full Minecraft 26.3 Vulkan client with validation layers + Web Inspector `/api/metrics` & `/api/shader-isa` audit. | When modifying Vulkan runtime, `VulkanSync2`, shaders/VGPR budgets, Adapter lifecycle, or at Phase Checkpoints. |
| **L4: Dynamic Repo Atlas** | `./gradlew repoAtlas` | Refreshes `build/reports/atlas/index.md` aggregating PMD 7 complexity hotspots, ArchUnit 1.4.1 intra-module package cycle radar, `jscpd` duplication, Git churn/co-change pairs, RenderGraph Mermaid DAG, GPU struct ABI table, Slang import graph, and `>= 800`-line soft review watchlist. | Before starting new work, during large refactors, and during `conductor-review`. |

### Full GPU-Free CI Gate (Before Commit / PR)

```powershell
# 1. Six-module code duplication gate (< 3%, also feeds Repo Atlas)
npx jscpd voxelc-api voxelc-texture voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3 --reporters console,json --output build/reports/jscpd

# 2. Full GPU-free build + L0/L1/L2 test suite + L4 Atlas refresh
./gradlew build repoAtlas
```

---

## Conductor Task & Checkpoint Lifecycle

1. **Select & Mark Task**: Pick the next `[ ]` task in `plan.md`, mark it `[~]`, and check `build/reports/atlas/index.md` for affected coupling/hotspots.
2. **Red → Green → Refactor**:
   - Write failing L0 (`fastTest`), L1 (`contractTest`), or L2 (`integrationTest`) tests first.
   - Implement cleanly respecting module boundaries and zero-allocation hot-path contracts.
   - Run the matching tier (`fastTest` → `contractTest` → `integrationTest`) and `gpuSmoke` if Vulkan/shader runtime paths changed.
3. **Commit & Annotate**:
   - Format commit messages as `<type>(<scope>): <description>` (`feat`, `fix`, `refactor`, `test`, `perf`, `docs`, `chore`).
   - Attach task summary via `git notes add -m "<summary>" <sha>` when working on a tracked Conductor plan, mark `[x] <short-sha>` in `plan.md`, and commit the plan update.
4. **Phase Completion & `conductor-review`**:
   - Run full `./gradlew build repoAtlas` + `npx jscpd ...` (and L3 `gpuSmoke` / `runClientVvl` + `liveGpuCheck` for GPU/adapter phases).
   - Inspect `build/reports/atlas/large-files.md` (`>= 800` lines soft review flag), `arch-cycles.md`, and PMD complexity hotspots during `conductor-review`.
   - Record `[checkpoint: <sha>]` on the phase heading after verification passes.
5. **Reversion (`conductor-revert`)**: If a task or phase must be rolled back, revert associated Git commits safely and reset `[x]`/`[~]` back to `[ ]` in `plan.md`.
