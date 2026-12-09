# Archived Decision Snapshot: `[DEC-20261208-02]` (Pre-Temporal E2A Freeze Snapshot)

- **Archived At**: `2026-12-09`
- **Retirement Status**: `SUPERSEDED_AND_AMENDED_BY: DEC-20261209-01 (static-only E2A freeze assumption hit its Kill-Switch on P3 temporal flicker/edge-hole/SyncVal blind spots; P3.5 FRAPI & Stage-3 LabPBR reservations carried forward into [DEC-20261209-01])`

---

## Original Active Record

### [DEC-20261208-02] 元工具冻结延续、画布优先活跃队列（`P3 -> P3.5 -> Stage 2 -> Stage 3`）、冷路径 LOD 观测与 Stage 3 LabPBR 预留
- **定案结论 (Decision)**: 延续元工具功能扩张冻结（`P6` 科研裁判台冻结至 `P3` 通关），当前活跃路线锁定为：**`P3` Ph1–4（`world_streaming_lod_v4_20261203`：`VoxelSectionSnapshot` 携带 `18^3` `±1` 含对角邻域 halo、`BlockStateDescriptorTable.requiresFrapiEmit`、豁免零新端点与零热路径 VGPR 的冷路径 `GEOMETRY_LOD id=12` `DEBUG_BLIT` + `xray` `LodProbe`）`-> P3.5`（`frapi_ctm_hybrid_and_stream1_tier_a_20261208`：基于 `P3` COW 快照实现 Continuity FRAPI、仅烘焙期已晋升精灵赋 `materialId>0`、解耦 `raster_larrabee:174` `bakedLight` 与 `MacroMask`、按 `[DEC-20261208-03]` 拆分 `RASTER_MICRO_CUTOUT` 解锁微面 Tier-A）`-> Stage 2 -> Stage 3`**；LabPBR 严禁放入 `P3.5`，锁定在 `Stage 3`（冻结 `32B MaterialEntry`/`24B MaterialVariant`，预留变体级冷表 `uMaterialVariantPbr[] [8B]` + `Set 2 [3..4]` + `kEnablePbrMaps`，`_n` 线性 `BC7_UNORM` 3D 归一化 Mip，`_s` 保护 `[230..255]` 金属枚举与 `A=255` 零发光哨兵的无混叠 Mip，Pack-0 下 **0 编码 / 0 VRAM / 0 VGPR**）。
- **核心取舍 (Why & Rejected Alternatives)**: 避免在 `P3` 换血期间重复建设，将 PBR 贴图与解耦延迟至独立管线阶段，防止在无 PBR 管线时强载数千张纹理炸穿 `64/64` VGPR 与 8GB 显存。
- **成立前提 (Assumptions)**: `P3` `LOD 1..5` 代理体素走 Stream 0（已 Tier-A）不依赖 Stream 1 Tier-A；冷路径 `DEBUG_BLIT` 对正式着色 PSO 保持 `0` VGPR 增量。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `P3` 通过“128 区块鞘翅飞行 10 分钟 0 丢块、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`”生死门后自动解除 `P6` 冻结；若 `DEBUG_BLIT` `ptxas > 76` / 出现 Spill、或 `P3` `18^3` 快照无法覆盖 Continuity 对角连接查询时立即重审。
