# Archived Decision: `[DEC-20261208-04]`

- **Archived At**: `2026-12-09`
- **Retirement Status**: `GRADUATED_TO_CONSTITUTION_AND_CI (merged & archived in d3ee94d8; forward-looking anti-artificial-split rule and P3.5 GpuPassId fold preserved in [DEC-20261208-03])`

---

## Original Active Record

### [DEC-20261208-04] 架构健康度定性与 P3-Mid（Ph2→Ph3）Option-B 手术刀硬化轨（禁停工大重构）
- **定案结论 (Decision)**: 定性核心脊柱健康（历史 `>9` 文件提交仅 `22–23/149` 属结构返工/善后，占 850 次提交 `2.6%`）；**严禁停工大拆分**（禁止拆分 `ClientFramePipeline`/`GpuRenderSession`/`TierATextureCoordinator`/`v2_types.slang`/`FrameUniformsLayout` 及重构已定于 `P3.5` 删除的 15 个 V3 文件）。在 `P3` Phase 2 与 Phase 3 间插入紧凑型 **Option-B 硬化轨 `p3_mid_hardening_and_hygiene_20261208`（`~1–1.5d`）** 交付：(1) `HeadlessVulkanGpuSmokeTest` `.withTierATextures(true)` 实机 ISA 检查；(2) `TierATextureCoordinator` 无头 L2 + 实机 E2A `F3+T`/换包/编码中取消死锁压测；(3) `quad_setup_dynamic.slang:41,51` `ConstantBuffer` `LDC` 2 行修复；(4) 从 `voxelc_api.slang` 移除未用 `__exported import`（`bindless_bindings`/`shading_common`）并将 `ArchitectureBoundaryGuardTest:646` 升级为**传递 `__exported import` 图禁令**（`VoxelCFrameContext` 依 Law 5 延至 Stage 3）；(5) 清空过时 `PAUSED_DUAL_TIER_ALLOWLIST`、将 `ClientFramePipeline:816` 原始 `VK10` 探针迁入 `VulkanPhysicalDeviceInfo`/`RenderpearlVulkanBackendPort`、物理删除 0 调用 V2 `FrameUniformsLayout:535-560`，并将 `SubchunkExtractor.BlockClassification` 5 个伸缩构造器收敛接入 Phase 2 `BlockStateDescriptorTable`；(6) 执行 `Anti-C2`（`1` 逻辑修复 = `1` 原子提交）并在 `P3.5` 新增 `RASTER_MICRO_CUTOUT` 时顺势完成数据驱动 `GpuPassId` 折叠（`~6` 文件）。
- **核心取舍 (Why & Rejected Alternatives)**: 既否决停工大重写（避免重演 `<600L` 古德哈特空转并卡死 P2 后玩家交付），也否决放任 CI 盲区与旧提取器套娃带入 `P3` Phase 3（`RASTER_TRANSLUCENT 64/64` 零余量、Tier-A 重载 AB-BA 死锁爆发与 `BlockClassification` 二次返工风险）；趁 Phase 2 刚落盘 `BlockStateDescriptorTable` 的干净检查点花 `~1–1.5d` 一次封堵再接力 `P3` Phase 3–4。
- **成立前提 (Assumptions)**: `gpuSmoke(TierA=1)` 与实机 E2A `/api/shader-isa` 实测 `kEnableTierATextures=1` 下 `RASTER_TRANSLUCENT <= 64` VGPR 且 `0 B LocalMem`；**严禁删除** `material_eval.slang::sampleTieredColorGradRect`（`BLIT_VOXEL` 0-Spill 守卫）；`BlockStateFlagBit` 复用现有 32-bit 位集零新增大包装类。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `gpuSmoke(TierA=1)` 或实机 E2A 测得任一热 Pass `> 64` 实机 VGPR 或 `Local Memory > 0 B`、Tier-A 重载压测暴露第 2 处锁序死锁（届时才按锁域拆分 `TierATextureCoordinator`）、或本硬化轨工期滑坡超过 `2` 天演变为结构重写时立即重审。
