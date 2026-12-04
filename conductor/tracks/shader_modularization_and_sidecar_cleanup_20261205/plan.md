# Implementation Plan: Slang Orthogonal Modularization, On-Demand Sidecar & VGPR Preservation (Track D)

## Phase 1: Sidecar 按需条件读与多 Pass 拉伸链 UV 统一
*Goal: 彻底删除 `cutout_lod.slang` 1..15 全表扫描与 `shading_common.slang` 猜 UV 脏补丁，统一 1D 拉伸链在所有 Pass 中的几何与 UV 语义。*

- [ ] Task: 绑定 `uStaticGeneralLodSidecars` 至 `blit_general` / `raster_translucent` / `debug_blit` 并恢复精确 `pid` 门控
  - [ ] 编写失败 Shader 契约测试验证：清晰玻璃（未开 `TRANSLUCENT_TO_OPAQUE`）不被错误实心化、不同半透明材质拥有各自独立 `solidifyDist`、非树叶外壳 Cutout 不盲目触发孔洞 RGB 回退、SPIR-V 绑定一致性测试全绿
  - [ ] 更新 `ComputePassId`、`DescriptorPlan` 与 3 个 Pass 绑定，严格以 `if (hasGeneralLodSidecar(gq))` 按需读取 8B sidecar，删除 `cutout_lod.slang` 1..15 全表扫描并恢复精准 `LOD_ACTION_HOLE_RGB_FALLBACK` / `ALPHA_CUTOFF_0_1` 门控
- [ ] Task: 统一 1D 拉伸链（Chain Stretch）在 `quad_setup_general` / `raster_larrabee` / `blit_general` / `debug_blit` 的 UV 与几何语义
  - [ ] 编写失败契约测试覆盖拉伸链在 `raster_larrabee` Alpha 测试与 `blit_general` 颜色采样的 UV/Mip 一致性及 `debug_blit` 线框正确性
  - [ ] 落地统一拉伸链实现，删除 `shading_common.slang` `uv < 0 || uv > 1` 猜测补丁与 `cutout_lod.slang` 死代码
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行 `ShaderDescriptorBindingParityTest` 与 `ShaderStaticMetricsReportTest`（`0/0` spill，`ptxas` 在预算内）

## Phase 2: Slang 公共库正交分层、去重与死代码清理
*Goal: 将超 600 行的 `v2_types.slang` 和 `shading_common.slang` 拆清职责边界，消灭重复辅助函数与位宽偏差。*

- [ ] Task: 净化 `v2_types.slang` 与合并 `material_eval.slang`
  - [ ] 将 `resolveGeneralMaterialBinding` / `getCutoutMaskId` 等资源查表函数从 `v2_types.slang` 迁入 `material_eval.slang`（`v2_types.slang` 保持纯 POD + 位域解码 `< 600` 行）
  - [ ] 修复 `getGeneralOverlayFlags` 位掩码与 Java `GeneralQuadLayout` `[19:16]` 对齐；抽取 `resolveTierALayers(...)` 消除 `material_eval.slang` 4× 重复代码；删除 `shading_common.slang` 重复的 `sampleGeneralAlbedo*`
- [ ] Task: 拆分 `shading_common.slang`（756 行）并清理死代码与过期注释
  - [ ] 按正交职责拆分 `shading_common.slang` 为 `lighting_fog.slang`、`general_quad_resolve.slang`、`general_shading.slang`（均 `< 600` 行）
  - [ ] 暴露 `public waveBroadcastGeneralQuad` 消除 `blit_general.slang` 11 行重复手写广播；清理 `TranslucentAlphaMeta.flags` 残留位补丁、死函数与过期注释
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行全量 Shader 契约测试与 `npx jscpd < 3%`

## Phase 3: 编译期优化、热路径 VGPR 守护与 `sky_and_clouds` 精炼
*Goal: 守住实机 `<= 64 VGPR` / 离线 `ptxas <= 76` / `0/0` spill 红线，并优化 `sky_and_clouds.slang`。*

- [ ] Task: 优化 `blit_voxel.slang` 与 `raster_translucent.slang` 热路径 VGPR 压力
  - [ ] 剥离 `blit_voxel.slang` 草地侧面叠加不必要的双帧动态动画展开，利用 Slang 编译期多态/特化常量压缩分支
  - [ ] 简化 `raster_translucent.slang` Stage 2 Alpha 剪枝采样路径（无需完整颜色着色链路），验证 `BLIT_VOXEL` / `BLIT_GENERAL` / `RASTER_TRANSLUCENT` 静态与实机 VGPR 改善
- [ ] Task: 精炼 `sky_and_clouds.slang`
  - [ ] 消除 `reconstructViewRay` 2/3 冗余 `float4x4` 矩阵乘、提取魔术数为命名常量、补齐相机在云块内部着色与 DDA 步数保护、清理/消费未用 `SkyAndCloudUniforms` 字段
- [ ] Task: Phase Verification & Checkpoint (Refer to `conductor/workflow.md`)
  - [ ] 运行全 6 模块 `./gradlew build`、`ShaderStaticMetricsReportTest`（`sm_61` / `sm_86` 全 Pass `0/0` spill，热路径 `ptxas <= 76`）与 `npx jscpd < 3%`
  - [ ] 运行 `:voxelc-adapter:runClientWithAgent` 拉取 `GET /api/shader-isa` 核验实机驱动 VGPR 尽量 `<= 64`、零 spill，并目视验证藤蔓拉伸链、清晰/染色玻璃、水、草地与天空渲染质量
