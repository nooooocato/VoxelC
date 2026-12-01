# Implementation Plan: Route A Pure-Compute Performance Optimization (`route_a_compute_perf_20261130`)

## Phase 1: `BLIT_GENERAL` & `BLIT_VOXEL` Wave 聚合与空 Warp 跳过 [checkpoint: 3c0d512]
- [x] Task: 编写 `blit_general.slang` / `blit_voxel.slang` SPIR-V 编译与绑定契约回归测试（Red Phase） `0f43d1f`
  - [x] 在 `voxelc-core` 补充 `blit_general` 与 `blit_voxel` 编译期宏变体（含 `USE_VIS_R64_IMAGE` 与 `USE_FAST_HALF`）SPIR-V 校验测试
- [x] Task: 实现 `BLIT_GENERAL` `WaveActiveAllEqual(primId)` 聚合与空 Wave 提前退出 `3c0d512`
  - [x] 在 `blit_general.slang` 对 `resolveGeneralQuadAndInvH` 接入 `WaveActiveAllEqual(primId)` + `WaveReadLaneFirst(...)` 快路径，消除同图元像素重复矩阵与逆单应性计算
  - [x] 在 `blit_general.slang` 入口加入 `WaveActiveAnyTrue(isGeneralPixel)` 早期退出，跳过纯体素/天空覆盖的 Wave
  - [x] 审查并清理 `blit_voxel.slang` 热路径中的冗余计算与分支，确保 `uOutColor` / `uOutDepth` 与 `F10` Diff View 零偏差
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 2: `RASTER_LARRABEE` LDS `uint32` SoA 化与双 PSO 拆分 [checkpoint: 43d6195]
- [x] Task: 编写 `RASTER_LARRABEE` 双 PSO 变体与双队列路由单元测试（Red Phase） `aeefec6`
  - [x] 在 `voxelc-core` 补充 `raster_larrabee.slang` `OPAQUE_ONLY` vs `WITH_CUTOUT` 宏编译与 SPIR-V 绑定契约测试
  - [x] 为 `ComputePassId` / `VulkanComputePipelineSet` / `VulkanFrameExecutor` 补充双 PSO 管线创建与 Indirect Dispatch 序列单元测试
- [x] Task: 将 `raster_larrabee.slang` 共享内存重构为 `uint32` SoA `43d6195`
  - [x] 将 `g_TileVis[1024]` 拆分为 `groupshared uint g_TileDepth[1024]` 与 `groupshared uint g_TilePrim[1024]`
  - [x] 更新 `updateSubblockAndTileMinDepth`、`rasterizeBatch` 及写回路径，仅在深度胜出时写入 `g_TilePrim`，保留 Wave16/32/64 兼容回退
- [x] Task: 实现 `RASTER_LARRABEE` `OpaqueOnly` / `WithCutout` 双 PSO 拆分与分流调度 `43d6195`
  - [x] 通过编译期宏将 `raster_larrabee.slang` 拆分为纯 Opaque（剥离 `uMaterials`、`uCutoutAlphaMasks`、`uBlockAtlas`、`g_Textures[]` 与 `SampleGrad` 分支）与含 Cutout 两个独立 PSO
  - [x] 在 `quad_setup_common.slang`（标记 Tile 含 Cutout 标志位）、`tile_prefix_sum.slang`（按标志位拆分 `ActiveTileWorkList` 到两段连续区间，不改 `TileWorkItem` 16B `std430` 布局）与 `VulkanFrameExecutor` 接入双 Indirect Dispatch
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 3: `PHASE2` 零复活 / 静止视角空转消除 [checkpoint: dad16a8]
- [x] Task: 编写 `PHASE2` 静止视角跳过与运动保守回退单元测试（Red Phase） `915a00f`
  - [x] 在 `voxelc-core` 为 `VulkanFrameExecutor` 的 Phase-2 触发判定（静止视角跳过 vs 相机移动/旋转/区块更新保守执行）编写单元测试
- [x] Task: 实现 `PHASE2` 零复活 / 静止视角安全跳过 `dad16a8`
  - [x] 在 `VulkanFrameExecutor` 识别连续静止帧且无新区块上传/无动态图元遮挡变化的安全条件，跳过无效 `PHASE2` 重测，保留相机移动与旋转时 100% Zero-Hole 保守性
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase 4: 全量门禁与 GTX 1070 真机性能对比验证 [checkpoint: 02ab116]
- [x] Task: 全量构建、重复率门禁与真机回归对比 `02ab116`
  - [x] 运行 `.\gradlew build` 与 `npx jscpd ... --threshold 3` 确保全量测试与代码重复率门禁通过
  - [x] 执行 `.\gradlew :voxelc-adapter:runClient` 在 GTX 1070（`1920×1009`，`SHADED`）拉取 `http://127.0.0.1:26300/api/metrics` 对比 `4.179 ms` p50 基线，并确认 `F10` Vanilla Diff View 零视觉回归
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md)

## Phase: Review Fixes
- [x] Task: Apply review suggestions `d416ad1`
