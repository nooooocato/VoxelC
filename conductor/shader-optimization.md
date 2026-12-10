# VoxelC Shader Static Analysis, Regression Prevention & Optimization Guide

> Load this guide when writing, refactoring, or profiling `.slang` shaders and Vulkan compute/graphics passes.
> For general Slang language syntax, modules, generics, and cross-compilation, use the `slang-shader-engineer` skill.

## 1. Metric Decision Priority (Authoritative Hierarchy)

Rank shader performance evidence in this order:

`Live Fixed-View GPU Pass ms` > `Nsight / RGP Hardware PMU` > `Live Vulkan Driver ISA (/api/shader-isa & gpuSmoke)` > `Offline ptxas / rga Trends` > `Static SPIR-V Counts`

- Live-GPU verification (Phase E2A Lane 2 `runClientVvl` for visual/VVL correctness, Lane 4 `runClientWithAgent` for real performance, plus Track-end human E2E) is the final authority.
- Never treat offline CUDA `ptxas` occupancy or limiter estimates as ground truth over live Vulkan driver ISA.

## 2. Three-Tier Capture-Free-First Analysis Workflow

1. **Offline Static Baseline (SPIR-V + `ptxas` + Optional `rga`)**:
   After modifying `.slang` files, run the static metrics report to inspect SPIR-V instruction/branch/SFU counts, LDS bytes, `ptxas` VGPR usage & `0/0` spills, optional AMD `rga` (`-Dvoxelc.rga.asic=gfx1100`), and multi-arch occupancy (`sm_61` / `sm_86` / `RDNA3`) in `voxelc-core/build/reports/shader-static-metrics.md`:
   ~~~powershell
   .\gradlew :voxelc-core:contractTest --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --rerun-tasks --info
   ~~~
2. **Live Driver ISA & Warm-Client Evaluation (`hot-eval` / `/api/shader-isa` / `/api/gpu-profile`)**:
   - **Fast single-command warm loop (~3s per edit)**: With a client running (`runClientWithAgent` or `runClientVvl`), run:
     ~~~powershell
     java tools/VoxelCDebugCli.java hot-eval --pass blit_voxel --samples 3
     ~~~
     This reloads `.slang`, optionally jumps to a bookmark (`--bookmark <id>`), measures zero-copy pass timings, pulls driver ISA (`VGPR`/`SGPR`/`spills`/`localMemBytes`), verifies `0` new VVL errors, and optionally appends to a TSV log (`--append-tsv <path> --label <name>`) for hillclimbing.
   - **Full runtime telemetry pull (`.\gradlew liveGpuCheck`)**:
     - `GET http://127.0.0.1:26300/api/shader-isa` (`VK_KHR_pipeline_executable_properties` / `PipelineExecutableInspector`): check driver VGPR/SGPR counts (AMD RDNA soft target `<= 96`, cap `106`), `0/0` spills, NVIDIA `Local Memory Size` low-32-bit baseline (`val & 0xFFFFFFFFL`), LDS bytes, and occupancy cliffs (`64` / `96`).
     - `GET http://127.0.0.1:26300/api/gpu-profile`: check live occupancy what-if, A/B baseline diffs, and dynamic PMU triage risks.
3. **Targeted Frame Capture (Only When Needed)**:
   Pinpoint the hot pass first via GPU pass timestamps, `uDiagCounters`, and `/api/gpu-profile`. Capture in Nsight Graphics / AMD RGP (Warp Stall Reasons, Branch Divergence, LDS Bank Conflicts, L1/L2 Hit Rate, Coalescing) only when static metrics and `/api/shader-isa` look healthy yet frame time is anomalous.

## 3. Core VoxelC Microarchitecture & Slang Patterns

- **Fast/Slow Path Separation (Avoid Uber-Kernels)**: GPUs allocate VGPRs for the heaviest code path in a kernel. Keep lightweight pure-ALU paths (e.g., Stream 0 axis-aligned voxels) decoupled from heavy bindless sampling / LOD paths (e.g., Stream 1 Cutout) rather than merging them into one hot PSO.
- **Avoid Double-Inlining on Resource-Parameter Branches**: For `uBlockAtlas` and `g_Textures[NonUniformResourceIndex(...)]`, branch only inside the smallest sampling helper. Never invoke large shading routines (e.g., `shadeGeneralQuadPixel`) multiple times at the call site with different texture arguments, which doubles SPIR-V footprint and I-Cache pressure.
- **VGPR Occupancy Cliffs & LDS Balance**: Aim for `<= 64` live VGPRs in `/api/shader-isa` where practical, respect offline `ptxas` ceilings in `ShaderStaticMetricsReportTest.STRICT_BUDGETS` (primary hot target `<= 76`, with explicit ceilings for heavier general/cutout/translucent passes), and maintain `0/0` spills across all compute passes. Shorten hot variable/array live ranges (streaming accumulation over full-block caching). Before splitting a pass to save LDS/VGPRs, weigh the extra VRAM bandwidth of round-tripping intermediate data.
- **Compile-Time Specialization**: Prefer Slang `interface` / generics and `[[vk::constant_id]]` (e.g., diagnostic toggles, Hi-Z phase, debug modes) over runtime branches in hot loops or `#if` macro sprawl so the driver folds constants and eliminates dead code during SPIR-V-to-ISA compilation.

## 4. Optimization Sanity Questions (Before Locking a Non-Trivial Change)

- Does this raise the floor (worst-case / `1% low`), push the ceiling, or only help a narrow synthetic case?
- Does it balance ALU, VRAM bandwidth, cache locality, and VGPR pressure without introducing regressions elsewhere?
- Is it general across GPU architectures (desktop + newer/mobile GPUs), and does it preserve Shader Pack authoring freedom?
