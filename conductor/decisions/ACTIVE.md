# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`5 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与未完硅片前瞻契约
- **定案结论 (Decision)**: 留守统一 `VisBuffer64` 计算软光栅画布（Stage-1 定律见 `architecture-paradigms.md §3` + `gpuSmoke`）；生产配置 **`kEnableTierATextures=1`** 下死守全仓 **`Local Memory == 0 B`** 硬门禁，`Stage 2` 落地 `4B/px uLightHistory`。`uClipmapVolume3D` 保持门控于 `1×1×1` 占位符直至 Stage 2/3 光影包显式声明 `usesClipmapConeTrace`；维持批处理 `RingStagingBelt`（`3×8 MiB`），仅当 PCIe staging `> 0.3 ms` p99 时方升级专用异步 DMA。
- **核心取舍 (Why & Rejected Alternatives)**: 保住手/实体/地形 100% 同源无接缝画质、单套光影及 `24 MiB` 零浪费显存带宽，拒绝新建图形 MDI 双管线、提前养闲异步传输队列或因测试关闭 Tier-A 掩盖寄存器溢出。
- **成立前提 (Assumptions)**: `HandTileRoi` 维持 `< 0.05 ms`；各硬件路径在 `kEnableTierATextures=1` 下经实机 `/api/shader-isa` 与 `gpuSmoke` 实证零局部内存与零寄存器溢出；`RingStagingBelt` `3×8 MiB` 覆盖当前帧上传峰值。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `kEnableTierATextures=1` 实测任一热路径 `Local Memory > 0 B`、PCIe staging 持续 `> 0.3 ms` p99、`Stage 2 uLightHistory` 落地后 1440p 实测 `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`，或 Nsight/RGP 实测 `micro_quad_raster` L2 扇区浪费 `> 15%` 时触发重审。

### [DEC-20261207-02] 无限 Reversed-Z `VisBuffer64`、`4-bit depthBiasTier`、`Stream 3` 几何键与 `ATOMS.CAS.64` 边界
- **定案结论 (Decision)**: 采用无限远 Reversed-Z（`m22=0, m32=zNear`）`revZ24 + 40-bit VisPayload` 统一覆盖 `0.05m..46.3 km+`（零远平面裁切）：`Stream 0/1/2` 维持 `22b ownerSlot + 16b localIndex`，`Stream 3`（`PRIM_STREAM_HORIZON_HF=3u`）绑定精确 `26-bit` 几何键 `ring:2|layer:1|triHalf:1|cellX:11|cellZ:11` 与 `payload[28:26] = csgFace3`（占用 `[37:26]` 12 保留位中的 3 位），在 `BLIT_HORIZON` 中执行全 FP32 无状态几何与 CSG 重求交；在 `U1` 强制落地 `4-bit depthBiasTier` + `FACE_INSET >= 0.005m`，硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池 Subgroup 预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 拒绝有限远 Reversed-Z 远平面裁切与 `6-bit` 重心坐标量化（10× 变焦下产生 `2.87 px` 阶梯），在零额外 `VisBuffer64` 显存开销下消除 `16–46.3 km` 远景 Z-fighting 与悬挑棱边锯齿，并防止非 Post-Core 路径重新引入 `GP104` 64-bit LDS 自旋锁与 Bank 冲突。
- **成立前提 (Assumptions)**: `0.05m` 近平面下无限 `revZ24` 在 `46.3 km` 对角距仍保持亚米步长与 `3.9 mm` `camRel` ULP 精度，`4-bit depthBiasTier` + `FACE_INSET >= 0.005m` 提供充足共面裕度，且续接切片后并发 `ownerSlot <= 4,194,304`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一场景在 `0.05m..46.3 km+` 出现 `revZ24` 可见 Z-fighting 或重心撕裂、`Stream 3` 变焦步长或 CSG 重求交失真，或并发 `ownerSlot` 需求超过 `4,194,304` 时触发重审。

### [DEC-20261207-04] 单一 `CanvasSurface` 窄腰与 $O(N)$ 有界编译期图层栈（Photoshop 组合架构）
- **定案结论 (Decision)**: `Stage 3` 将 `Stream 0`、`Stream 1/2`、`HandTileRoi` 与 `<0.1%` `FallbackSurfaceAdapter` 封装于引擎解码头后，统一输出单一 `CanvasSurface`（`1× uint32` 双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE`（`IShadingOperator`），配对 `TRANSLUCENT_SURFACE_SHADE`（`ITranslucentOperator` + 活性门控 `0 B` 消除的 `opaque_scene_color/depth` 水体折射与 Beer-Lambert 厚度）；由 `DriverIsaMetrics` 执行 `DIRECT_FUSED (<= 64/96 VGPR && LocalMem == 0 B)` / `SPLIT_GBUFFER` 二元门控，暴露 12–16 步跨级联 `voxelcConeTraceShadow` / `Irradiance` / `Specular`，并将 Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语后置入 Post-Core 突破池。
- **核心取舍 (Why & Rejected Alternatives)**: 将特征组合从 $2^N$ PSO 爆炸线性化为 $O(N)$，消灭双套光影包开发负担，同时严禁向光影包直接导出 `common.material_eval` 内部实现（仅在 `voxelc_api.slang` 暴露窄门面 `voxelcSampleMaterial` / `voxelcSampleHeight`）。
- **成立前提 (Assumptions)**: Slang SSA/DCE 可在 `<= 2` 套拓扑内裁剪未用字段；3D TMU 锥追在 12–16 步内满足远山软阴影与水面反射需求。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 单光影包冷编译 `> 3.0 s`、有效 `VkPipeline` 变体 `> 16`、或 `DIRECT_FUSED` 越过架构 `64/96` VGPR 悬崖未自动回退 `SPLIT_GBUFFER` 时触发重审。

### [DEC-20261210-01] 统一 `LOD 0..7` 四 SSOT 同源骨架、水密数学律与 `Stream 3` 单画布契约
- **定案结论 (Decision)**: 锁定四大唯一事实源与硅片/I/O 不变量：**四大 SSOT** 为渲染线程独占 `WorldSectionResidencyTable`（`55-bit NodeKey`、MPSC+Seqlock `octantFullOpaque8`、`VmaRegionArena.commitNodeSwap` + 可变尺度 `ArenaRegionBuckets` + 每池 `TLSF(16, SL=8)`）、`26.8 KB` L2 IR（`18³` SWAR + `long[64]` `4×4×4` 64叉树砖块索引 + 引用计数释放回调 halo 池）、`CompiledLodPolicyTable[0..7]`（`LOD 0` `1m` 实时 + GPU 焦段 `M0..M3` 夹紧 `<=0.85*R_live`；`LOD 1..4` `100% Stream 0` 水密+Porter-Duff 防秃体素至 `512c`，且全部 `#minecraft:logs` 保留于统一 `P_solid` 确保 0 非对称破洞与 0 木屋擦除；`LOD 5..7` `Stream 3` 2.5D 平滑高度场 `H0/H1 2048²` + 4角扩张 `MaxMip` + `12 B` 4平面 SoA + 原位升级的 `uHorizonCsg` `R32_UINT`/`+0 B` 至 `2048c`，下界回落 Stream 0）与共享 `1 KB` `PlanarGreedyMergeKernel`。**硅片与 I/O 铁律**：剔除沉睡 `fadePhase8/fadeIn` `[16:8]`（`[10:8]=nodeShift`）与地表以上单调 CPU BFS（仅保留 `~60L` 屋顶下非单调 Portal BFS）；`BLIT_VOXEL` `+0` VGPR（`<=56` 活 VGPR、`<=162` 分支、无分支未烘焙 `MAT_CLASS_WATER`）、`QUAD_SETUP` Phase-2 `recordOccluded=false`、`QUAD_SETUP_GENERAL <= 74 ptxas`（`RASTER_MICRO_CUTOUT`）、`RASTER_TRANSLUCENT <= 64` 活 VGPR（`0` 跨像素 `RWTexture2D` 读）；Windows 11 单写者 `.vclod` v5（`256m` 打包页、`formatVersion|geometryEpoch|opticalPolicyHash`、IO 线程可缓存堆外 LZ4 解压、静默栅栏 `Arena.close`）+ 独立 Jar-in-Jar 纯 JDK 子 JVM `.mca` 收件箱烘焙器。
- **核心取舍 (Why & Rejected Alternatives)**: 守住单画布与 1 套光影包，严厉否决主光栅 3D 盒合并 / 64-tree（多出 `2.1–4.0×` 前向面）、3D Voxel SDF（`6–8×` 显存与 `93–104` warp 步）、`1m` 持久盘缓存层、GPU 实时列位图、DH 式双着色器、统一别名 `VkBuffer`、默认 `R_live=16c`，以及永久否决 `K2`（`CANOPY_RISE`/`PILLAR` GPU 几何体）与 `K4` `2×2` 树冠合并上限（受 GP104 SPIR-V/VGPR 上限与 `VOXEL_QUADS` 膨胀约束）。
- **成立前提 (Assumptions)**: 1440p 下 GTX 1070 8 GB 通过 `U2` `+0 B` 净显存重平衡（`BIOME_PALETTE 128->64 MiB` + 实省 `64 MiB` 退役 sidecar -> `VOXEL_QUADS 192 MiB` + `64 MiB` `U3.5` 预留，每池 `TLSF(16, SL=8)`），`1024c/2048c` 含 `Stream 3` (`uHorizonCsg` `+0 B`) 约 `~800/858 MiB`；6 面边界锚点、`v=0..dim-1` 裙边与 `commitNodeSwap` 可保零空洞零闪烁。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一热路径 `LocalMem > 0 B` 或 Spill、`BLIT_VOXEL > 56` VGPR 或 `> 162` 分支、`QUAD_SETUP_GENERAL` 未锁回 `<= 74 ptxas`、`RASTER_TRANSLUCENT > 64` 活 VGPR、跨线程 FFM/盘缓存竞争或 `VOXEL_QUADS` 在 `512c` 爆 `192 MiB` 池时立即重审。

### [DEC-20261210-02] 地板优先五轨整合路线（`U1 -> U2 -> U3 -> U3.5 -> U4 -> Stage 2 -> Stage 3 -> P6`）与诚实四轨门禁
- **定案结论 (Decision)**: 正式废止原 `P3.3/P3.4/P3.5/P3.6` 碎片拆分，切换至严格单轨推进的 **`U1 -> U2 -> U3 -> U3.5 -> U4 -> Stage 2 -> Stage 3 -> P6`** 整合路线（同一时刻仅允许 `1` 条活跃 Track）：**地板优先硬门禁**强制在 `U1`（拆为 `U1a–U1d` 四步可独立回滚）全绿通过自动化 `0`-void 水密预言机与开发者 5 场景签字前，**严禁编写任何 `Stream 3`、`2048c` 或 `P6` GPU 代码**。随后 `U2` 交付 `Band 1` `M0..M3` 提帧 + `0 ms` 变焦 + 4 档预设；`U3` 交付 `LOD 1..4`（`<=512c`，`2m <=256c`）+ 防秃算子 + `<=4,096` 槽变焦 + 子 JVM `.mca` 烘焙；`U3.5` 交付 `Stream 3` `512..2048c` + Pack-0 空气透视；`U4` 交付 FRAPI/CTM；`P6` 二次光追 `4×4×4` Brickmap 零拷贝原样继承 `U1` 的 `long[64]`。
- **核心取舍 (Why & Rejected Alternatives)**: 拒绝带病硬上远景或把未修好几何烤满硬盘，以 `256c` 为 8 GB 默认甜点（`1024c/2048c` 为显式选开且诚实声明仅覆盖已生成 `.mca` 区域，未生成区呈空气透视雾）；`Lane-4` `onePercentLowFps` 改为带 GC 停顿归因口径并固化 `-Xms8G`/`UseCompactObjectHeaders`，**所有易变数值门槛严格唯一驻留于各活跃 Track 的 `spec.md` 与执行评估器中，严禁跨文档复制**。
- **成立前提 (Assumptions)**: 4 轨物理隔离（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / 无 VVL `runClientWithAgent` `e2a-live`）与 `voxelc-render-debug` 自动化水密预言机可真实暴露视觉空洞与性能退化，且发布 JAR 维持 `0 B` 调试泄漏。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `U1` 任意子步破洞或 `e2a-live` 出现非 GC 归因回退、`U2` 未实现 `0 ms` 变焦或 `RD` 内可见分级环、`U3` `512c` 出现轮廓秃化/黑洞或主线程 GC 卡顿、或各 Track 触发其 `spec.md` 专属 Kill-Switch 时触发重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
