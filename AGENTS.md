# VoxelC Agent & Contributor Rules

## ENV
- $env:JAVA_HOME = "H:\Coding Tools\jbrsdk-25.0.5.1-windows-x64-b635.102"
- $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

## Project Context
Read [conductor/index.md](conductor/index.md) and [conductor/architecture-paradigms.md](conductor/architecture-paradigms.md) before making architectural or workflow decisions.

## Module Boundary Guardrails
1. **`voxelc-api`**: JDK 25 stdlib only. Pure platform-independent shared contract foundation (`dev.voxelc.api` external SPIs, `dev.voxelc.api.host` live host interfaces `HostGraphicsPort`/`HostClientPort`, `dev.voxelc.api.contract` immutable value objects). Never depend on Minecraft, Fabric, LWJGL, JOML, SLF4J, `voxelc-core`, `voxelc-shader-compiler`, `voxelc-texture`, or `voxelc-agent`.
2. **`voxelc-texture`**: Stateless offline texture processing pipeline depending only on `voxelc-api`, `lwjgl-ktx`/`lwjgl-core`, and SLF4J. Zero dependency on Vulkan, VMA, JOML, Minecraft, Fabric, `voxelc-core`, `voxelc-shader-compiler`, `voxelc-adapter`, or `voxelc-agent`.
3. **`voxelc-shader-compiler`**: Pure shader compiler module. Zero dependency on Vulkan, LWJGL, JOML, Minecraft, Fabric, `voxelc-api`, `voxelc-core`, `voxelc-texture`, `voxelc-adapter`, or `voxelc-agent`. `io.github.refux.slang` is strictly confined to `dev.voxelc.compiler.backend.refux`.
4. **`voxelc-core`**: Depends on `voxelc-api` and `voxelc-shader-compiler`. Never import `net.minecraft.*`, `com.mojang.*`, Fabric API, `org.lwjgl.opencl.*`, `dev.voxelc.adapter.*`, `dev.voxelc.texture.*`, `voxelc-agent`, or `io.github.refux.slang.*`. All Minecraft data must cross the boundary via `HostGraphicsPort`/`VulkanHostGraphicsPort`, `HostClientPort`, and pure push DTOs. Prohibit direct `vkCmdPipelineBarrier2` / `vkCmdPipelineBarrier2KHR` / legacy `VK10.vkCmdPipelineBarrier` calls anywhere outside `VulkanSync2` (and `Sync2BarrierEmitter` delegating to `VulkanSync2`).
5. **`voxelc-adapter`**: Consolidate Mixins behind `ClientFrameLifecycleBridge` and the live host ports (`HostGraphicsPort` / `VulkanHostGraphicsPort`, `HostClientPort`; zero-caller `HostWorldPort`/`HostModelPort` retired in `Track 0`). Confine `com.mojang.renderpearl.backend.vulkan.*` strictly to `dev.voxelc.adapter.backend.vulkan` (the `HostGraphicsPort` Vulkan implementation package) and `@Mixin`/`@Accessor` declarations in `dev.voxelc.adapter.mixin` (mandated by SpongePowered Mixin). Never depend on `org.lwjgl.opencl.*`, `voxelc-agent`, or `io.github.refux.slang.*`.
6. **`voxelc-agent`**: Standalone `-javaagent` JAR depending on `voxelc-api` and JDK 25 APIs only (Class-File API, `ScopedValue`, FFM, `jdk.httpserver`; no JFR, LWJGL, JOML, SLF4J, `voxelc-core`, or `voxelc-adapter`).
7. **Dev-Only Debug Harness (`voxelc-debug-core` + `voxelc-debug-fabric`)**: Isolated development-only modules (0 bytes in release `voxelc.jar`). `voxelc-debug-core` is pure Java/Vulkan (zero MC/Fabric deps); `voxelc-debug-fabric` consumes `voxelc-adapter`/`voxelc-api` infrastructure with zero direct `com.mojang.renderpearl.backend.vulkan.*` imports. For closed-loop rendering debugging and autonomous Phase E2A subagent verification, follow `.agents/skills/voxelc-render-debug/SKILL.md` and `java tools/VoxelCDebugCli.java --help`.

## Binary Contract & Shared Layer Rules
- Do not modify frozen `std430` GPU struct layouts (`shaders/common/v2_types.slang` and Java counterparts) or `shaders/common/` utilities without updating matching SPIR-V `ArrayStride` and Java serialization tests.
- Avoid duplicating shader helpers, Vulkan compute dispatch boilerplate, or test doubles; place shared shader logic in `shaders/common/` and shared test doubles in `voxelc-core` `testFixtures` (`dev.voxelc.testutil.*`).
- Do **not** enforce a hard CI file line-count limit and do **not** split cohesive single-purpose classes/shaders into companion helper files just to hit a line cap. Files `>= 800` lines (and `600–799` watchlist) are surfaced automatically in `build/reports/atlas/large-files.md` as a **soft review warning** for `conductor-review`.

## Shader & Language Conventions
- Java code follows [conductor/code_styleguides/java.md](conductor/code_styleguides/java.md) (JDK 25).
- Slang shaders (`.slang`) follow the `slang-shader-engineer` skill conventions.
- Web Inspector assets follow [conductor/code_styleguides/javascript.md](conductor/code_styleguides/javascript.md).

## Dynamic Global Context & 5-Tier Verification
- **Dynamic Repo Atlas (`L4`)**: Incremental (`UP-TO-DATE` when unchanged; runs `:voxelc-core:exportAtlas`, `:voxelc-adapter:exportAtlas`, and PMD). Run `./gradlew repoAtlas` and inspect `build/reports/atlas/index.md` **before starting a new track / major refactor and during `conductor-review`** (not required on every minor fix).
- **Change-Scoped Verification & 5-Tier Cadence** (details in [conductor/workflow.md](conductor/workflow.md)):
  - **Daily pure-Java edits**: `./gradlew :<affected-module>:fastTest` (2–5s loop).
  - `L0`: `./gradlew fastTest` — fast pure-Java unit loop across all modules (excludes Slang compile & GPU). Use `StubShaderCompilerBackend` for pure-Java state-machine/telemetry tests.
  - `L1`: `./gradlew contractTest` — SPIR-V 1.5, Binding + field-level `OpMemberDecorate Offset` parity (`ShaderStructLayoutParityTest`), `ShaderStaticMetricsReportTest`, and `ArchitectureBoundaryGuardTest` (run whenever `.slang`, GPU ABI layouts, or module boundaries change). Uses shared two-level test cache under `.gradle/voxelc-test-shader-cache` (pass `-Dvoxelc.test.shaderCache=false` to force cold Slang + `ptxas` compilation).
  - `L2`: `./gradlew integrationTest` — multi-component integration, `ThreadMXBean` zero-alloc audits, and `-Dorg.lwjgl.util.DebugAllocator=true`.
  - `L3`: `./gradlew gpuSmoke` (headless Vulkan + `VK_LAYER_KHRONOS_validation` + live ISA + VMA zero-leak) and `./gradlew :voxelc-adapter:runClientVvl` + `./gradlew liveGpuCheck`.
  - Full GPU-free pre-commit gate: `./gradlew build` (aggregates `fastTest` + `contractTest` + `integrationTest` + blocking method-level PMD `pmdBlockingMain`/`pmdBlockingClient` via `config/pmd/ci-blocking-ruleset.xml` [`methodReportLevel=80`, `classReportLevel=999999`] with zero double-run; `test` is reserved for ad-hoc `--tests` single runs; observational PMD runs via `repoAtlas`) + 8-module `jscpd` `< 3%`:
    ```bash
    npx jscpd voxelc-api voxelc-texture voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent voxelc-debug-core voxelc-debug-fabric --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3 --reporters console,json --output build/reports/jscpd
    ```
- Never commit machine-local paths (such as local `JAVA_HOME`), secrets, or Minecraft proprietary assets.
- Use `DebugViewMode` / real-GPU `./gradlew :voxelc-adapter:runClientWithAgent` (or `runClientVvl`, and Nsight Graphics where available) for local rendering validation.

## Shader Static Analysis, Regression Prevention, and Optimization Principles
- **Three-Tier Analysis & Regression Prevention Workflow (Capture-Free First)**:
  1. **Offline Static Baseline (SPIR-V + PTX/`ptxas` + Optional `rga`)**: After every `.slang` modification, run the static metrics test to output and compare SPIR-V instruction/branch/SFU counts, LDS bytes, `ptxas` VGPR usage & `0/0` spills, optional AMD `rga` VGPR/SGPR/Scratch (`-Dvoxelc.rga.asic=gfx1100`), and multi-arch Occupancy/Limiter (`sm_61` / `sm_86` / `RDNA3`) in `voxelc-core/build/reports/shader-static-metrics.md`:
     ```powershell
     ./gradlew :voxelc-core:contractTest --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --rerun-tasks --info
     ```
  2. **Mandatory Live Check Data Pull (`/api/shader-isa` + `/api/gpu-profile` + `/api/metrics`)**: Every runtime verification (`:voxelc-adapter:runClientWithAgent`) or phase checkpoint MUST pull live data (or run `./gradlew liveGpuCheck`):
     - `GET http://127.0.0.1:26300/api/shader-isa` (`VK_KHR_pipeline_executable_properties` / `PipelineExecutableInspector`) to verify driver VGPR/SGPR usage (AMD RDNA target `<= 96` soft / `106` cap), explicit spills, NVIDIA `Local Memory Size` low-32-bit baseline (`val & 0xFFFFFFFFL`), LDS, and occupancy cliffs (`64` / `96`).
     - `GET http://127.0.0.1:26300/api/gpu-profile` (and Web Inspector GPU Microarchitecture & PMU Triage card) for live occupancy what-if, A/B baseline diffs, and dynamic PMU triage risks.
  3. **Targeted Frame Capture for Dynamic Bottlenecks**: First pinpoint the most expensive passes using GPU Pass Timestamps, `uDiagCounters`, and `/api/gpu-profile`. Only capture frames in Nsight Graphics / AMD RGP using the recommended pass-specific PMU counters (Warp Stall Reasons, Branch Divergence, LDS Bank Conflicts, L1/L2 Cache Hit Rate, Coalescing) when static metrics and `/api/shader-isa` look healthy yet execution time is anomalous.
- **Fast/Slow Path Separation (Avoid Uber-Kernels)**: GPUs allocate VGPRs based on the heaviest code path in a kernel. Avoid tightly coupling lightweight pure-ALU paths (e.g., Stream 0 axis-aligned voxels) with heavy bindless texture sampling / LOD paths (e.g., Stream 1 Cutout) inside the same hot PSO.
- **Prevent Double-Inlining of Heavy Functions from Resource-Parameter Branching**: For `uBlockAtlas` and `g_Textures[NonUniformResourceIndex(...)]`, branch only inside the smallest possible sampling helper. Never invoke large shading functions (e.g., `shadeGeneralQuadPixel`) multiple times at the call site with different texture parameters, to avoid doubling SPIR-V instruction footprint and I-Cache pressure.
- **Watch VGPR Occupancy Cliffs and LDS Balance**: Target `<= 64` VGPRs in live Vulkan driver ISA (`/api/shader-isa`) where practical, enforce offline `ptxas <= 76` registers on hot passes, and maintain `0/0` register spills across all compute passes. Reduce VGPR pressure by shortening the live ranges of hot arrays and local variables (e.g., streaming accumulation instead of full-block caching). If considering splitting a pass to reduce LDS usage or improve occupancy, first evaluate the VRAM bandwidth cost of writing intermediate data out to memory.
- **Metric Decision Priority (Authoritative Hierarchy)**: `Live Fixed-View GPU Pass ms > Nsight/RGP Hardware PMU > Live Vulkan Driver ISA (/api/shader-isa & gpuSmoke) > Offline ptxas/rga Trends > Static SPIR-V Counts`. Live-GPU verification (autonomous Phase E2A via `voxelc-render-debug` + Track-end human E2E checklist sign-off on `./gradlew :voxelc-adapter:runClientVvl` or `runClientWithAgent`) remains the sign-off for visual correctness and real-scene performance; never treat offline CUDA `ptxas` occupancy/limiters as ground truth over live Vulkan driver ISA.
- **Leverage Slang Compile-Time Specialization and Specialization Constants**: Prefer Slang `interface` / generics and `[[vk::constant_id]]` (e.g., diagnostic counter toggles, Hi-Z Phase, Debug Mode) over runtime branches in hot loops or `#if` macro sprawl. This allows the driver to perform constant folding and DCE directly during SPIR-V→ISA compilation, freeing persistent VGPRs in hot loops.

## Optimization Dialectics Protocol

- Will this impact future portability, extensibility, compatibility, or shader pack development freedom?
- What are the trade-offs of this optimization? Could it cause performance regressions in certain scenarios?
- Does this optimization raise the floor (worst-case), push the ceiling (best-case), or improve the average?
- Does it strike a proper balance across ALU compute, memory bandwidth, VRAM footprint, cache efficiency, and VGPR pressure?
- Is the optimization general-purpose, or overly hardware- or platform-specific? Will mobile devices and newer GPU architectures benefit from it as well?