# Specification: Route A Pure-Compute Performance Optimization (`route_a_compute_perf_20261130`)

## 1. Overview
在保持 VoxelC 100% 纯计算光栅化全链路可控（不引入硬件光栅化/ROP）、严守四模块边界以及冻结 `std430` GPU 结构体契约（`v2_types.slang` 不变）的前提下，针对 GTX 1070（`1920×1009`，`SHADED`，`FRAME_SPAN` 实测 `4.18 ms` p50 / `4.23 ms` avg）上占比最高的纯计算瓶颈实施三项零契约破坏优化，进一步压低锁帧 GPU 占用率并提升极限 FPS：
1. **`BLIT_GENERAL` 与 `BLIT_VOXEL` 着色开销压降**（当前合计 `0.92 ms` p50 / `1.085 ms` avg）
2. **`RASTER_LARRABEE` 双 PSO 拆分 + LDS `uint32` SoA**（当前 `0.85 ms` p50 / `0.981 ms` avg）
3. **`PHASE2` 零复活 / 静止视角空转消除**（当前 `0.17 ms` p50 / `0.199 ms` avg，且实测 `HIZ_RESURRECTED_SECTIONS = 0`）

## 2. Functional Requirements

### FR-1: `BLIT_GENERAL` Wave 聚合与空 Warp 跳过（`blit_general.slang` & `blit_voxel.slang`）
- 在 `blit_general.slang` 中为 `resolveGeneralQuadAndInvH` 接入 `WaveActiveAllEqual(primId)` + `WaveReadLaneFirst(...)` 快路径（与 `blit_voxel.slang` 对齐），消除同一图元覆盖的相邻像素重复执行 4×4 矩阵乘法与 3×3 逆单应性计算。
- 在 `blit_general.slang` 入口增加 `WaveActiveAnyTrue(isGeneralPixel)` 早期存活检查，当整个 Wave 均非 `PRIM_STREAM_STATIC_GENERAL` / `PRIM_STREAM_DYNAMIC_GENERAL`（例如纯体素或天空像素覆盖）时提前退出，避免无谓寄存器与指令开销。
- 检查并清理 `blit_voxel.slang` 与 `blit_general.slang` 热路径中的重复计算与冗余分支，保持 `uOutColor` / `uOutDepth` 输出及 `F10` Vanilla Diff View 零像素偏差。

### FR-2: `RASTER_LARRABEE` 双 PSO 拆分与 LDS `uint32` SoA（`raster_larrabee.slang` & `voxelc-core`）
- **Dual-PSO 拆分（不动 2-Bin 缓冲契约）**：
  - 通过编译期宏将 `raster_larrabee.slang` 拆分为两个独立 Compute PSO：
    - `RASTER_LARRABEE_OPAQUE`（纯 Opaque 专用：剥离 `uMaterials`、`uCutoutAlphaMasks`、`uBlockAtlas`、`g_Textures[]` 纹理采样与 `loadGeneralQuadForPrim` / `solveScreenToPlaneUv` 分支，显著压低 Pascal VGPR 占用并提升 Occupancy）；
    - `RASTER_LARRABEE_CUTOUT`（含 Cutout Tile 专用：保留完整 Cutout Subpass 1 与 AlphaMask/SampleGrad 路径）。
  - 在 `quad_setup_common.slang`（标记 Tile 含 Cutout 标志位）、`tile_prefix_sum.slang`（按标志位将 `ActiveTileWorkList` 拆分到两段连续区间，不改变 `TileWorkItem` 16B `std430` 布局）与 `VulkanFrameExecutor` 中路由至对应 Indirect Dispatch，保证纯体素 Tile 100% 走低 VGPR `OPAQUE` PSO。
- **LDS `uint32` SoA 化**：
  - 将 `raster_larrabee.slang` 中的 `groupshared uint64_t g_TileVis[1024]` 拆分为两个独立的 `uint32` Subblock-Major 数组：`groupshared uint g_TileDepth[1024]` 与 `groupshared uint g_TilePrim[1024]`。
  - 保留当前 2×2 Checkerboard 无竞争所有权与 Wave16/32/64 跨架构兼容回退；深度比较与 `updateSubblockAndTileMinDepth` 仅访问 32-bit `g_TileDepth`，仅在像素深度胜出时写入 `g_TilePrim`，最终写回 `uVisBuffer` 时重新拼装为 `uint64_t`。

### FR-3: `PHASE2` 零复活 / 静止视角空转消除（`quad_setup.slang` / `VulkanFrameExecutor` / `tile_prefix_sum.slang`）
- 诊断并消除 `HIZ_RESURRECTED_SECTIONS = 0`（且 `uOccludedQuads` 无实际可见复活）时 `PHASE2` 仍消耗 `~0.17–0.20 ms`（p95 达 `0.36 ms`）的无效 GPU 开销：
  - 针对相机几乎静止（帧间 ViewProj 矩阵与相机位置无显著变化且无新区块/动态遮挡变化）的场景，提供零漏洞的安全跳过或轻量重测策略，同时保留相机移动、旋转或场景更新时 100% Zero-Hole 保守性。

## 3. Non-Functional Requirements
- **模块边界**：严守 `voxelc-api` / `voxelc-core` / `voxelc-adapter` / `voxelc-agent` 隔离。
- **契约冻结**：`shaders/common/v2_types.slang` 所有 `std430` 结构体（含 `RasterQuad` 144B、`TileWorkItem` 16B）及 `api/voxelc_api.slang` 保持零变更。
- **跨 GPU 兼容**：所有优化不得破坏 Wave16（Mali）/ Wave32 / Wave64（Adreno）兼容回退路径。
- **代码质量**：`./gradlew build` 100% 通过，`npx jscpd` 重复率 `< 3%`。

## 4. Acceptance Criteria
1. `./gradlew build`（含全部 GPU-free JUnit 5 与 Slang SPIR-V 编译/契约测试）100% 通过。
2. `npx jscpd ... --threshold 3` 重复率门禁通过。
3. GTX 1070 真机相同 Perf 视角（`1920×1009`，`SHADED`，`http://127.0.0.1:26300/api/metrics`）对比：
   - `BLIT_GENERAL` 耗时显著低于 `0.480 ms` p50 基线；
   - `RASTER_LARRABEE` 耗时显著低于 `0.854 ms` p50 基线；
   - `PHASE2` 在静止视角下接近 `0 ms`（相比 `0.170 ms` p50 基线明显下降）；
   - 整帧 `FRAME_SPAN` 明显低于 `4.179 ms` p50 基线，`F10` Vanilla Diff View 零视觉回归。

## 5. Out of Scope
- `RasterQuad` 144B → 64B 结构体瘦身及 `std430` 布局变更。
- 任何硬件光栅化 / Geometry / Vertex / Mesh Shader 回流。
