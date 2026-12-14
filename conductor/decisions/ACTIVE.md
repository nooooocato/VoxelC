# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`6 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与未完硅片前瞻契约
- **定案结论 (Decision)**: 留守统一 `VisBuffer64` 计算软光栅画布（Stage-1 定律见 `architecture-paradigms.md §3` + `gpuSmoke`）；生产配置 **`kEnableTierATextures=1`** 下死守全仓 **`Local Memory == 0 B`** 硬门禁，`Stage 2` 落地 `4B/px uLightHistory`。`uClipmapVolume3D` 保持门控于 `1×1×1` 占位符直至 Stage 2/3 光影包显式声明 `usesClipmapConeTrace`；维持批处理 `RingStagingBelt`（`3×8 MiB`），仅当 PCIe staging `> 0.3 ms` p99 时方升级专用异步 DMA。
- **核心取舍 (Why & Rejected Alternatives)**: 保住手/实体/地形 100% 同源无接缝画质、单套光影及 `24 MiB` 零浪费显存带宽，拒绝新建图形 MDI 双管线、提前养闲异步传输队列或因测试关闭 Tier-A 掩盖寄存器溢出。
- **成立前提 (Assumptions)**: `HandTileRoi` 维持 `< 0.05 ms`；各硬件路径在 `kEnableTierATextures=1` 下经实机 `/api/shader-isa` 与 `gpuSmoke` 实证零局部内存与零寄存器溢出；`RingStagingBelt` `3×8 MiB` 覆盖当前帧上传峰值。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `kEnableTierATextures=1` 实测任一热路径 `Local Memory > 0 B`、PCIe staging 持续 `> 0.3 ms` p99、`Stage 2 uLightHistory` 落地后 1440p 实测 `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`，或 Nsight/RGP 实测 `micro_quad_raster` L2 扇区浪费 `> 15%` 时触发重审。

### [DEC-20261207-02] 无限 Reversed-Z `VisBuffer64`、`Stream 3` 几何键与 `ATOMS.CAS.64` 边界
- **定案结论 (Decision)**: 维持已落地的无限远 Reversed-Z（`m22=0, m32=zNear`）`revZ24 + 40-bit VisPayload`（`0.05m..46.3 km+`）、`4-bit depthBiasTier` 与 `FACE_INSET >= 0.005m`；前瞻契约：`Stream 3`（`PRIM_STREAM_HORIZON_HF=3u`，`U3.5`）绑定精确 `26-bit` 几何键 `ring:2|layer:1|triHalf:1|cellX:11|cellZ:11` 与 `payload[28:26] = csgFace3`（占用 `[37:26]` 12 保留位中的 3 位）在 `BLIT_HORIZON` 中执行全 FP32 无状态几何与 CSG 重求交；硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池 Subgroup 预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 拒绝有限远 Reversed-Z 远平面裁切与 `6-bit` 重心坐标量化（10× 变焦下产生 `2.87 px` 阶梯），在零额外 `VisBuffer64` 显存开销下消除 `16–46.3 km` 远景 Z-fighting 与悬挑棱边锯齿，并防止非 Post-Core 路径重新引入 `GP104` 64-bit LDS 自旋锁与 Bank 冲突。
- **成立前提 (Assumptions)**: `0.05m` 近平面下无限 `revZ24` 在 `46.3 km` 对角距仍保持亚米步长与 `3.9 mm` `camRel` ULP 精度，且续接切片后并发 `ownerSlot <= 4,194,304`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一场景在 `0.05m..46.3 km+` 出现 `revZ24` 可见 Z-fighting 或重心撕裂、`Stream 3` 变焦步长或 CSG 重求交失真，或并发 `ownerSlot` 需求超过 `4,194,304` 时触发重审。

### [DEC-20261207-04] 单一 `CanvasSurface` 窄腰与 $O(N)$ 有界编译期图层栈（Photoshop 组合架构）
- **定案结论 (Decision)**: `Stage 3` 将 `Stream 0`、`Stream 1/2`、`HandTileRoi` 与 `<0.1%` `FallbackSurfaceAdapter` 封装于引擎解码头后，统一输出单一 `CanvasSurface`（`1× uint32` 双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE`（`IShadingOperator`），配对 `TRANSLUCENT_SURFACE_SHADE`（`ITranslucentOperator` + 活性门控 `0 B` 消除的 `opaque_scene_color/depth` 水体折射与 Beer-Lambert 厚度）；由 `DriverIsaMetrics` 执行 `DIRECT_FUSED (<= 64/96 VGPR && LocalMem == 0 B)` / `SPLIT_GBUFFER` 二元门控，暴露 12–16 步跨级联 `voxelcConeTraceShadow` / `Irradiance` / `Specular`，并将 Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语后置入 Post-Core 突破池。
- **核心取舍 (Why & Rejected Alternatives)**: 将特征组合从 $2^N$ PSO 爆炸线性化为 $O(N)$，消灭双套光影包开发负担，同时严禁向光影包直接导出 `common.material_eval` 内部实现（仅在 `voxelc_api.slang` 暴露窄门面 `voxelcSampleMaterial` / `voxelcSampleHeight`）。
- **成立前提 (Assumptions)**: Slang SSA/DCE 可在 `<= 2` 套拓扑内裁剪未用字段；3D TMU 锥追在 12–16 步内满足远山软阴影与水面反射需求。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 单光影包冷编译 `> 3.0 s`、有效 `VkPipeline` 变体 `> 16`、或 `DIRECT_FUSED` 越过架构 `64/96` VGPR 悬崖未自动回退 `SPLIT_GBUFFER` 时触发重审。

### [DEC-20261210-01] `U3 / U3.1 / U3.5` 统一 `LOD 1..7` 骨架演进（`LOD 1..2` `MacroCard16`）与 `8 GB` Arena V3 前瞻契约
- **定案结论 (Decision)**: **`U3`** Phase 1–3 已落地 `LOD 1..4` Stream-0 骨架 + **`LOD 1..2` 剥离优先 `MacroCard16` Stream-1 代理**（`.vclod` v5 盘记录、零 MC 子 JVM `.mca` 烘焙与 `<= 49 MiB` 最坏占用，`>= 72%` 原位剥离 `LOD >= 1` Stream-1 严格先于 `LOD 0` 驱逐且永不阻塞 Stream-0）；**`U3.1`**（`[DEC-20261215-01]`）在不破坏 `8 B QuadData` / `640 MiB STATIC_GENERAL_QUAD` 下合并推进 `core.world` 底座 + Epoch-4 体积 `LOD 1..4` 金字塔与全项目标闭环；`U3.5`（`Stream 3`、`BLIT_HORIZON`）严格后置于 `Stage 3` 之后单次直写 `CanvasSurface`，全程死守硬件天花板（`BLIT_VOXEL <= 48 (TierA=1) / <= 56 (TierA=0)` VGPR/`<= 162` 分支、`QUAD_SETUP_GENERAL <= 48` (`Diag=0`) / `<= 56` (`Diag=1`)、`RASTER_TRANSLUCENT <= 64`、`LocalMem == 0 B`、`0/0` Spill）。
- **核心取舍 (Why & Rejected Alternatives)**: 守住单画布与 1 套光影包，严厉否决主光栅 3D 盒合并 / 64-tree、3D Voxel SDF、`1m` 持久盘缓存层、GPU 实时列位图、DH 式双着色器、统一别名 `VkBuffer`、默认 `R_live=16c`，以及永久否决 `K2`（`CANOPY_RISE`/`PILLAR` GPU 几何体）与 `K4` `2×2` 树冠合并上限。
- **成立前提 (Assumptions)**: 1440p 下 GTX 1070 8 GB Arena V3 基线为 `VOXEL_QUADS=192 MiB`、`STATIC_GENERAL_QUAD=640 MiB`、`BIOME_PALETTE=64 MiB`，总计 `1.101 GiB`（`< 1.80 GiB` 上限），并为 `U3.5` 预留 `>= 64 MiB` 显存裕度；`.vclod` v5 仅需 `BakeDictionary.bin` 合成 UV，无盘上 Atlas UV 膨胀。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一热路径 `LocalMem > 0 B` 或 Spill、`BLIT_VOXEL > 56` VGPR（`+0` VGPR 违规）或 `> 162` 分支、生产 `kEnableDiagCounters=0` 下 `QUAD_SETUP_GENERAL > 48`（或 `Diag=1` `> 56`）、`RASTER_TRANSLUCENT > 64` 活 VGPR、Stream-1 剥离阻断 Stream-0 或驱逐 `LOD 0`、跨线程 FFM 竞争，或 `8 GB` 总 Arena+Volume 逼近 `1.80 GiB` 上限时立即重审。

### [DEC-20261210-02] 单轨整合路线（`U1 [已完成] -> U2 [已完成] -> U3 [已完成] -> U3.1 -> U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`）与诚实四轨门禁
- **定案结论 (Decision)**: 坚持严格单轨推进（同一时刻仅允许 `1` 条活跃 Track）：`U1`、`U2` 与 `U3` 均已验收完成，后续按 **`U3.1 -> U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`** 串行推进；其中 `U3.1`（`[DEC-20261215-01]`）整合 `world` 底座与 Epoch-4 体积 `LOD 1..4` 金字塔并闭环 `REQ-01..44` 与 `GOAL-1..6`，再依次推进 `U4`（FRAPI/CTM）、`Stage 2`（时域缓存）、`Stage 3`（`CanvasSurface` 光影融合），并将 `U3.5`（`Stream 3` GPU Pass）严格后置于 `Stage 3` 之后，使其一次性直接基于 `CanvasSurface` + `voxelcSampleHorizonNormal` 落地且消除 `512c` 法线断层，最终衔接 `P6`（`4×4×4` Brickmap 零拷贝继承 `U1` `long[64]`）。
- **核心取舍 (Why & Rejected Alternatives)**: 推迟 `U3.5` 至 `Stage 3` 之后避免 `BLIT_HORIZON` 临时着色器双写与 `512c` 法线撕裂，同时让 `U4`/`Stage 2`/`Stage 3` 尽早受益于 `U3.1` 的 `2:1` 稳定深度与 `flags64`；以 `256c` 为 8 GB 默认甜点（`1024c/2048c` 显式选开且仅覆盖已生成 `.mca` 区域），**所有易变数值门槛严格唯一驻留于各活跃 Track 的 `spec.md` 与执行评估器中，严禁跨文档复制**。
- **成立前提 (Assumptions)**: 4 轨物理隔离（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / 无 VVL `runClientWithAgent` `e2a-live`）与 `voxelc-render-debug` 持续拦截视觉与性能回退，发布 JAR 维持 `0 B` 调试泄漏。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `U3` `512c` 出现轮廓秃化/黑洞或主线程 GC 卡顿、`U3.1` 触发 `BLIT_VOXEL` / `QSG` 寄存器悬崖或显存回退失效，或各 Track 触发其 `spec.md` 专属 Kill-Switch 时触发重审。

### [DEC-20261215-01] `world` 底座与 Epoch-4 体积 `LOD 1..4` 金字塔统一契约（`REQ-01..44` + `GOAL-1..6` + GP104/TLSF/I/O，Track `U3.1`）
- **定案结论 (Decision)**: 守住冻结 `VisBuffer64`/`8 B QuadData`/`80 B GeneralQuad`/`Set 0[0..19]` 与 `Stage 3 CanvasSurface` 窄腰，在 `core.world` 升级 64 位 `BlockStateFlagBit`、重载烘焙 `faceMat6`/`faceTintMask6`/`modelMask4x4x4`、`BakeDictionary.bin v2` 与统一 `CanonicalColumnSectionCarrier`（根治实时 `nodeFullOpaque8=0`、实时 `SubmergedColumnCarrier=null` 与 `centerOnlyAir()` 幽灵残影，严守 `core.world` 零 `lod/streaming/arena` 导入的无环 DAG）；彻底退役 `foldStream0Octants2x2x2` 与 `~810 LOC` 零调用死代码，将 `LOD 1` 改按 `128 m` 象限 `(1, rx, rz)` 写入标准 `"VCLD"` `pack_%04d.vclod5` 并附 `<= 64 B/sec` 精简边车（`solidCellMask512 + opt fluidMask512 + 16 B top64 + 4 B CellOpticalWord`，全空气/`fullOpaque8==0xFF` 为 `0 B`）驱动体积 `PorterDuffPyramidRollup`，补全 `F3+T` 重载前脏 MP 刷盘并推进 `geometryEpoch 3->4`；着色与树/显存侧启用 `QuadData.word1[16]` `macroFluidInset`（`0.1121 m`）+ `sectionLod != 0u` 门控 16 步 `topDrop4`（`L0..4` 精确 `Y=62.8879 m` 平齐）+ 统一 `L0<->L1` Beer-Lambert（`-49` SPIR-V）、`2:1` 严格四叉树、`fine1m` 缓冲于 `2 m LOD 1` 内、非矛盾 `selfFloorSolid && !isOuterSolidOccluded && isLowerSectionFaceCulledOrCollapsed` 下延 `2.0 * cellScale` 裙边（配 `quad_setup:130` `bmin.y -= 2.0*cellScale`）、纯玻璃 `P0` 透视 + `(gpuSurvKey DESC, prio2 ASC)` 排序 + TLSF 合法 Tier-A/B 剥离与 S0 回退、无阻塞 `Phase 0.5` + `2%` 粗化保留池 + 2 步 `N+3` 逃生阀、打包期 `dSurv` 过滤 `LOD 2 P3 <= 32..48`、双通道 `(selfEmit4, haloBlk4)` 夜景光晕/`P1` 灯笼火把/Stream-2 稀疏信标及 `7.25°` 望远镜闭环。
- **核心取舍 (Why & Rejected Alternatives)**: 以 `128 m` 象限标准 `"VCLD"` 边车方案取代独立 `.vclod5-wal`/`"V5DL"` 魔数与易损 `foldStream0Octants2x2x2` 四边形重体素化（保留只读 FFM 零重网格快读且免除双文件/RMW 灾难），以纯玻璃 `P0` + TLSF 整块剥离/紧凑复制取代直接截断 `SizeClassSlabAllocator` 或实心抠空天窗洞，以 `2.0 * cellScale` 邻接确认裙边取代盲目下垂帘，并以 `(selfEmit4, haloBlk4)` 与 Stream-2 信标取代单火把核爆或 `MacroCard16` 短距截断；维持 `BLIT_VOXEL <= 48 (TierA=1) / <= 56 (TierA=0)` VGPR、`RASTER_TRANSLUCENT <= 64`、`0 B LocalMem`、`0/0` Spill 与 `Stage 2 uPrevLightHistory` 于 `sectionLod==0u` TMU 后门控（`TierA=1` 主线）。
- **成立前提 (Assumptions)**: `core.world <- core.streaming <- core.visibility <- core.lod` 严格无环由 `IntraModulePackageCycleGuardTest` 与 `ArchitectureBoundaryGuardTest` 守卫；`8 GB` Arena V3 `1,514 <= 1,843.2 MiB`（`STATIC_GENERAL_QUAD=640 MiB`、`VOXEL_QUADS=192 MiB`）维持 `+0.0 MiB` 增长；全部易变数值阈值唯一驻留于 `Track U3.1 spec.md`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 实机 `gpuSmoke` 出现 `BLIT_VOXEL TierA=1 > 48` / `TierA=0 > 56` VGPR、`RASTER_TRANSLUCENT > 64`、`LocalMem > 0 B` 或 Spill；`L1.5` 测得边车超出 `+25%` `LOD 1` 字节或 `> 2.5 ms/page`（触发 `4 B -> 2 B` 降级）；高密城区 `VOXEL_QUADS >= 65%` 原地折 `2m` 失效或 Stream-1 剥离产生建筑洞/TLSF 异常；或退出刷盘/Lane-4 指标违背 `Track U3.1 spec.md` 硬门槛时立即重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
