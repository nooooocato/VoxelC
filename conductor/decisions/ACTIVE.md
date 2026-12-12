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

### [DEC-20261210-01] `U3 / U3.5` 统一 `LOD 1..7` 骨架演进（`LOD 1..2` `MacroCard16`）与 `8 GB` Arena V3 前瞻契约
- **定案结论 (Decision)**: **`U3`** 落地 `LOD 1..4` Stream-0 骨架 + **`LOD 1..2` 剥离优先 `MacroCard16` Stream-1 代理**（`.vclod` v5 `16 B` 盘记录、零 MC 子 JVM `.mca` 烘焙与整数 `2×2×2` 缝合，`<= 49 MiB` 最坏 / `8.9–23.8 MiB` 典型占用于 `640 MiB` `STATIC_GENERAL_QUAD`，`>= 72%` 原位仅剥离 `LOD >= 1` Stream-1 严格先于 `LOD 0` 驱逐且永不阻塞 Stream-0 地形；覆盖 `P0` 透明/染色玻璃/冰/传送门、`P1` 格栅/红树根与 `K3a` 栅栏板及统一物理抗闪烁 `d_max`、`P2` 竹/甘蔗/藤蔓、`P3` 交错 `2m/4m` 作物花草带，外加 `2.5 KB` 自底向上海带/海底传递与真实 `bakedSpriteArgb` 植被泼溅；`LOD 3..4` 维持 `100% Stream 0`）；保留 `U3.5`（`Stream 3`、`BLIT_HORIZON`）与硬件天花板（`BLIT_VOXEL <= 56` `+0` VGPR/`<= 162` 分支、`QUAD_SETUP_GENERAL <= 48`、`RASTER_TRANSLUCENT <= 64`、`LocalMem == 0 B`、`0/0` Spill）。
- **核心取舍 (Why & Rejected Alternatives)**: 守住单画布与 1 套光影包，严厉否决主光栅 3D 盒合并 / 64-tree、3D Voxel SDF、`1m` 持久盘缓存层、GPU 实时列位图、DH 式双着色器、统一别名 `VkBuffer`、默认 `R_live=16c`，以及永久否决 `K2`（`CANOPY_RISE`/`PILLAR` GPU 几何体）与 `K4` `2×2` 树冠合并上限。
- **成立前提 (Assumptions)**: 1440p 下 GTX 1070 8 GB Arena V3 基线为 `VOXEL_QUADS=192 MiB`、`STATIC_GENERAL_QUAD=640 MiB`、`BIOME_PALETTE=64 MiB`，总计 `1.101 GiB`（`< 1.80 GiB` 上限），并为 `U3.5` 预留 `>= 64 MiB` 显存裕度；`.vclod` v5 仅需 `BakeDictionary.bin` 合成 UV，无盘上 Atlas UV 膨胀。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一热路径 `LocalMem > 0 B` 或 Spill、`BLIT_VOXEL > 56` VGPR（`+0` VGPR 违规）或 `> 162` 分支、`QUAD_SETUP_GENERAL > 48`、`RASTER_TRANSLUCENT > 64` 活 VGPR、Stream-1 剥离阻断 Stream-0 或驱逐 `LOD 0`、跨线程 FFM 竞争，或 `8 GB` 总 Arena+Volume 逼近 `1.80 GiB` 上限时立即重审。

### [DEC-20261212-01] LOD 0 Stream-1 `BSK-on-80B`、4-Shell 由内而外树冠实心化与跨频段基础 (`Track U2` 已归档)
- **定案结论 (Decision)**: 在 `80 B GeneralQuad`（`+0 B` VRAM、`Set 0 [7]` `64 B` fallback）上固化 **BSK-on-80B + 跨频段基础**：`packedColor.A` / 基轴半透明 `packedLight[31:24]` 存 `u8 dSurv` 并按降序 `O(n+256)` 零分配计数排序（`SectionMeta.reserved.x` 单调早退 + 3D 块连贯 `1/d` 平滑退场）；`g_SecMinDistEff` 符号位零寄存器 `LOD >= 1` 门控（`QSG <= 72 sm_61/sm_75, <= 75 sm_70`，`+0` 寄存器）+ `1.0 * R_live` 显眼 `rank 0` 植被桥接；树冠采用 **4 层由内而外 SWAR 腐蚀**（`Shell 3/2` 退场、动态 `LAYER_CUTOUT` `Shell 1` `44m` 优先实心化且望远镜 `0 ms` 反实心化、`Shell 0` `84m` 保留外圈绒感、`[-0.20, 1.20]^3` 三轴对称防雨伞分层 + `<= 4×4` 2D 合并）；`RMC`/`RLC` 读取 `u8 × u8 tileSpan` + Tier-A `MacroMask` UV 修复 + `capAniso = !hasTileRepeat`；1D 链 CPU 静态合并封顶 **`maxChainSpan = 4`**（`!hasBakedVertexLight + useSmoothLightGrid`）；跨存档切世界自动刷盘并驱逐旧 `.vclod` 内存，切世界保留 Tier-A 描述符追踪；`SQ48` 延至 Post-`U4`。
- **核心取舍 (Why & Rejected Alternatives)**: 否决 5 桶前缀、Y 轴单向实心化（俯视雨伞分层）、16 格无上限 1D 合并（斜线 AABB $L^2$ 膨胀）与立即 `SQ48`；开发启动默认 `-Xms1G -Xmx8G`（仅 Lane-4 `-Dvoxelc.automation=true` 锁定 `-Xms8G`），避免 128× 资源包与 8 GB 预提交叠加触发系统 Commit OOM。
- **成立前提 (Assumptions)**: `QUAD_SETUP_GENERAL` 保持 `secMinDistEff` 早退、`blit_general` 保持 `!hasBakedVertexLight` 守卫，且 `gpuSmoke` 实测 `QSG <= 48`、`RT <= 64` 活 VGPR 与 `0 B` LocalMem。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `gpuSmoke` 实测 `QUAD_SETUP_GENERAL > 48` 活 VGPR / 任何 Spill，或 Lane-4 森林/平原 `1% low` 退化 `> 3%`，或出现 `RD` 内硬切环/雨伞分层/材质包黑洞；`Track U4` 完成全量 Stream-1 Tier-A 后重审启动 `SQ48`（Escalation #1）。

### [DEC-20261210-02] 单轨整合路线（`U1 [已完成] -> U2 [已完成] -> U3 -> U3.5 -> U4 -> Stage 2 -> Stage 3 -> P6`）与诚实四轨门禁
- **定案结论 (Decision)**: 坚持严格单轨推进（同一时刻仅允许 `1` 条活跃 Track）：`U1` 与 `U2` 均已验收归档，当前解锁 **`U3`**（`LOD 1..4` Stream-0 + `LOD 1..2` `MacroCard16` `<= 512c` + `<= 4,096` 槽变焦 + 子 JVM `.mca` 烘焙）；随后依次推进 `U3.5`（`Stream 3` `512..2048c` + Pack-0 空气透视）、`U4`（FRAPI/CTM）、`Stage 2`、`Stage 3` 与 `P6`（`4×4×4` Brickmap 零拷贝继承 `U1` `long[64]`）。
- **核心取舍 (Why & Rejected Alternatives)**: 以 `256c` 为 8 GB 默认甜点（`1024c/2048c` 为显式选开且仅覆盖已生成 `.mca` 区域）；Lane-4 自动化压测延续 GC 停顿归因口径与 `-Xms8G`/`UseCompactObjectHeaders`（日常手动运行默认 `-Xms1G -Xmx8G`），**所有易变数值门槛严格唯一驻留于各活跃 Track 的 `spec.md` 与执行评估器中，严禁跨文档复制**。
- **成立前提 (Assumptions)**: 4 轨物理隔离（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / 无 VVL `runClientWithAgent` `e2a-live`）与 `voxelc-render-debug` 持续拦截视觉与性能回退，发布 JAR 维持 `0 B` 调试泄漏。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `U2` 未实现 `0 ms` 变焦或 `RD` 内可见分级环、`U3` `512c` 出现轮廓秃化/黑洞或主线程 GC 卡顿、或各 Track 触发其 `spec.md` 专属 Kill-Switch 时触发重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
