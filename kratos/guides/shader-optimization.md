# VoxelC Shader Optimization & Hillclimb Judges Guide

> 编写、重构、调优 `.slang` 着色器或配合全局 `kratos-hillclimb` 跑单变量爬山时加载。通用 Slang 语法见 `slang-shader-engineer` 技能；硅片微架构与 ISA 边界见 [vulkan-silicon-and-isa.md](../knowledge/vulkan-silicon-and-isa.md)。

## 1. 三档捕获免抓帧剖析链路
1. **离线静态基线（SPIR-V + `ptxas` + 可选 `rga`）**：
   ```powershell
   node ./scripts/run-gradle.mjs :voxelc-core:contractTest --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --rerun-tasks --info
   ```
   核对 `voxelc-core/build/reports/shader-static-metrics.md` 中的 SPIR-V 指令/分支/SFU、LDS、`ptxas` VGPR 与 `0/0` Spill（可选 `-Dvoxelc.rga.asic=gfx1100`）。
2. **热客户端活体驱动 ISA 闭环（~3s/轮）**：
   ```powershell
   npm run debug:cli -- hot-eval --pass blit_voxel --samples 3
   # 完整遥测抓取（/api/shader-isa + /api/gpu-profile）：
   node ./scripts/run-gradle.mjs liveGpuCheck
   ```
   - 核对 `/api/shader-isa`：`VGPR <= 64`（`GP104`）/ `<= 96`（Ampere+/RDNA2+）、AMD `SGPR <= 106`、`0/0` Spill、NVIDIA `Local Memory Size`（`val & 0xFFFFFFFFL == 0`）。
3. **硬件抓帧（仅前两档正常但帧耗仍异常时）**：先按 GPU Pass 耗时与 `/api/gpu-profile` 定位热点 Pass，再进 Nsight Graphics / AMD RGP 查 Warp Stall、分支发散、LDS Bank 冲突与 L1/L2 命中率。

## 2. `kratos-hillclimb` 专属快裁判表（单轮目标 `<= 5s`）

| 优化目标 | 冻结外置裁判命令 | 核心指标与反 Goodhart 对偶护栏 |
| :--- | :--- | :--- |
| **活体 `.slang` 耗时 + 驱动 VGPR** *(热客户端运行中)* | `npm run debug:cli -- hot-eval --pass <pass> --samples 3 --append-tsv "<out-of-repo.tsv>" --label <exp>` | 主：`passMedianMs`、`vgprs`；护栏：`passP90Ms`、`spillInstructionCount == 0`、`spillOrLmemFail == false`、`newVvlErrors == 0`（调耗时须在无 VVL `runClientWithAgent` 跑；RenderGraph 与 ISA 名称不同加 `--isa-pass`） |
| **离线 `.slang` VGPR / 分支 / Spill** | `node ./scripts/run-gradle.mjs :voxelc-core:contractTest --tests dev.voxelc.core.shader.ShaderStaticMetricsReportTest --rerun-tasks` | 主：`ptxas` VGPR、SPIR-V 指令/分支；护栏：`0/0` Spill、契约测试全绿 |
| **流式 / Arena 分配器 / 驱逐策略** | `node ./scripts/run-gradle.mjs replayTrace -PtraceArgs="--scenario high_rd_flight --rd 16 --append-tsv '<out-of-repo.tsv>' --label <exp>"` *(单次构建后可亚秒直跑 `@voxelc-debug-core/build/trace-classpath.argfile`)* | 主：`tickMedianMs`、`tickP99Ms`、`peakMaxPoolUtil`；护栏：`inFrustumLod0Evictions == 0`、`admissionPauseTicks`、`failedUploads == 0`、收敛速度与 `steadyAllocBytesPerTick` |

- **反 Goodhart 硬红线**：严禁靠“少干活/延迟欠债/降画质”赢下主指标；TSV 账本放仓外或 `.work/`（不污染 `git status`）；先背靠背跑 2 次 `baseline` 定噪底，未越噪底或破护栏立即回退。

## 3. 锁案前 3 个自问
- 是抬高了底线（`1% low` / 最坏情况），还是只美化了合成场景？
- 是否兼顾 ALU、显存带宽、缓存局部性与 VGPR 占用，未引发其他 Pass 回退？
- 是否跨 GPU 架构通用，并守住光影包作者的单套编写自由？
