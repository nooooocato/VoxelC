SUPERSEDED_BY: DEC-20261216-01
ARCHIVED_DATE: 2026-12-16
RETIREMENT_REASON: SUPERSEDED_BY_LOD_REDESIGN_COUNCIL

### [DEC-20261210-01] `U3 / U3.1 / U3.5` 统一 `LOD 1..7` 骨架演进（`LOD 1..2` `MacroCard16`）与 `8 GB` Arena V3 前瞻契约
- **定案结论 (Decision)**: **`U3`** Phase 1–3 已落地 `LOD 1..4` Stream-0 骨架 + **`LOD 1..2` 剥离优先 `MacroCard16` Stream-1 代理**（`.vclod` v5 盘记录、零 MC 子 JVM `.mca` 烘焙与 `<= 49 MiB` 最坏占用，`>= 72%` 原位剥离 `LOD >= 1` Stream-1 严格先于 `LOD 0` 驱逐且永不阻塞 Stream-0）；**`U3.1`**（`[DEC-20261215-01]`）在不破坏 `8 B QuadData` / `640 MiB STATIC_GENERAL_QUAD` 下合并推进 `core.world` 底座 + Epoch-4 体积 `LOD 1..4` 金字塔与全项目标闭环；`U3.5`（`Stream 3`、`BLIT_HORIZON`）严格后置于 `Stage 3` 之后单次直写 `CanvasSurface`，全程死守硬件天花板（`BLIT_VOXEL <= 48 (TierA=1) / <= 56 (TierA=0)` VGPR/`<= 162` 分支、`QUAD_SETUP_GENERAL <= 48` (`Diag=0`) / `<= 56` (`Diag=1`)、`RASTER_TRANSLUCENT <= 64`、`LocalMem == 0 B`、`0/0` Spill）。
- **核心取舍 (Why & Rejected Alternatives)**: 守住单画布与 1 套光影包，严厉否决主光栅 3D 盒合并 / 64-tree、3D Voxel SDF、`1m` 持久盘缓存层、GPU 实时列位图、DH 式双着色器、统一别名 `VkBuffer`、默认 `R_live=16c`，以及永久否决 `K2`（`CANOPY_RISE`/`PILLAR` GPU 几何体）与 `K4` `2×2` 树冠合并上限。
- **成立前提 (Assumptions)**: 1440p 下 GTX 1070 8 GB Arena V3 基线为 `VOXEL_QUADS=192 MiB`、`STATIC_GENERAL_QUAD=640 MiB`、`BIOME_PALETTE=64 MiB`，总计 `1.101 GiB`（`< 1.80 GiB` 上限），并为 `U3.5` 预留 `>= 64 MiB` 显存裕度；`.vclod` v5 仅需 `BakeDictionary.bin` 合成 UV，无盘上 Atlas UV 膨胀。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一热路径 `LocalMem > 0 B` 或 Spill、`BLIT_VOXEL > 56` VGPR（`+0` VGPR 违规）或 `> 162` 分支、生产 `kEnableDiagCounters=0` 下 `QUAD_SETUP_GENERAL > 48`（或 `Diag=1` `> 56`）、`RASTER_TRANSLUCENT > 64` 活 VGPR、Stream-1 剥离阻断 Stream-0 或驱逐 `LOD 0`、跨线程 FFM 竞争，或 `8 GB` 总 Arena+Volume 逼近 `1.80 GiB` 上限时立即重审。
