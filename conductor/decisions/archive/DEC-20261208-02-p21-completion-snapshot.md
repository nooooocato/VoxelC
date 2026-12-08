# Archived Decision Snapshot: [DEC-20261208-02] (Pre-Refresh Snapshot)

- **RETIREMENT_REASON**: `CONSOLIDATED_IN_PLACE` — `P2.1` (`p2_stabilization_and_mip_lod_20261208`) graduated/merged on `main`; `P3.5` micro-cutout guard updated by `[DEC-20261208-03]`.
- **ARCHIVED_AT**: `2026-12-08`
- **ACTIVE_SUCCESSOR**: `[DEC-20261208-02]` (refreshed in-place in `conductor/decisions/ACTIVE.md`) & `[DEC-20261208-03]`

---

## Original Text Before Phase-5 Refresh

### [DEC-20261208-02] 元工具冻结延续、画布优先活跃队列（`P2.1 -> P3 -> P3.5`）、双层冷路径 LOD 观测与 Stage 3 LabPBR 预留
- **定案结论 (Decision)**: *(吸收合并原 `[DEC-20261207-03]`)* 延续元工具功能扩张冻结（`P6` 科研裁判台冻结至 `P3` 通关），当前活跃路线锁定为：**`P2.1`（`p2_stabilization_and_mip_lod_20261208`：`PreparableReloadListener` + `index.txt` 先行免 PNG 解码热命中 + 上传后释放 `byte[]` + `UPDATE_AFTER_BIND` 布局安全扩容 + `>2,048` 层多池溢出 + `COLOR` `MUTABLE_FORMAT_BIT` + `GpuPassId` 双射）`-> P3`（`world_streaming_lod_v4`：Phase 0 抽离 `SectionResidencyCoordinator` 与声明式 `Set 0/2` 绑定表、`VoxelSectionSnapshot` 携带 `18^3` `±1` 含对角邻域 halo、`BlockStateDescriptorTable.requiresFrapiEmit`）`-> P3.5`（`frapi_ctm`：基于 `P3` COW 快照实现 Continuity FRAPI、仅烘焙期已晋升精灵赋 `materialId>0`、解耦 `raster_larrabee:174` `bakedLight` 与 `MacroMask`、不动 `72`-VGPR `quad_setup_general:172`）`-> Stage 2 -> Stage 3`**；豁免零新端点、零热路径 VGPR（`dispatchesTranslucent=false`，仅冷路径 `DEBUG_BLIT` + `xray` `LodProbe`）的两步领域观测（`P2.1` `TEXTURE_MIP_LOD id=11`、`P3` `GEOMETRY_LOD id=12`）；LabPBR 严禁放入 `P3.5`，锁定在 `Stage 3`（冻结 `32B MaterialEntry`/`24B MaterialVariant`，预留变体级冷表 `uMaterialVariantPbr[] [8B]` + `Set 2 [3..4]` + `kEnablePbrMaps`，`_n` 线性 `BC7_UNORM` 3D 归一化 Mip，`_s` 保护 `[230..255]` 金属枚举与 `A=255` 零发光哨兵的无混叠 Mip，Pack-0 下 **0 编码 / 0 VRAM / 0 VGPR**）。
- **核心取舍 (Why & Rejected Alternatives)**: 根除 72s 主线程白屏、6.7s 热启动全量 PNG 解码与 VVL 竞态，避免在即将被 `P3` 删除的 `RenderSectionRegion` 上将 ~10 个文件白写两遍，并防止无 PBR 管线时强载 `3,107` 张贴图炸穿 `64/64` VGPR 与 8GB 显存。
- **成立前提 (Assumptions)**: `P3` `LOD 1..5` 代理体素走 Stream 0（已 Tier-A）不依赖 Stream 1 Tier-A；冷路径 `DEBUG_BLIT` 对正式着色 PSO 保持 `0` VGPR 增量。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `P3` 通过“128 区块鞘翅飞行 10 分钟 0 丢块、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`”生死门后自动解除 `P6` 冻结；若 `P2.1` 热重载仍 `> 0.5 s`、`DEBUG_BLIT` `ptxas > 76` / 出现 Spill、或 `P3` `18^3` 快照无法覆盖 Continuity 对角连接查询时立即重审。
