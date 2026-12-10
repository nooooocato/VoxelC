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

### [DEC-20261207-02] `VisBuffer64` `2-bit depthBiasTier`、`revZ24` 容差与 Post-Core `ATOMS.CAS.64` 边界
- **定案结论 (Decision)**: `VisBuffer64` `revZ24 + 40-bit Payload` ABI、0-atomic 32-bit SoA 与 `>65,535` 面 CPU `ownerSlot` 续接既成基线；前瞻约束锁定为：`2-bit` Stream-1 `depthBiasTier` + `FACE_INSET >= 0.005m` 抑制 128–256 区块高空共面 Z-fighting，且硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池经 Subgroup 预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 零额外显存、零 Shader/ABI 改动下守住超远视距几何精度，同时防止非 Post-Core 路径重新引入 `GP104` 64-bit LDS 自旋锁与 Bank 冲突。
- **成立前提 (Assumptions)**: Reversed-Z 24-bit 深度（相对精度 `7.6e-6`）配合 `2-bit depthBiasTier` + `FACE_INSET >= 0.005m` 在 128–256 区块高空/远景下具备充足共面裕度，且续接切片后并发 `ownerSlot` 需求可控。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 128–256 区块远景掠射角或 `Y=400` 俯视实测出现 `revZ24` 肉眼可见 Z-fighting，或计入续接切片后并发 `ownerSlot` 需求超过 `4,194,304` 时触发重审。

### [DEC-20261207-04] 单一 `CanvasSurface` 窄腰与 $O(N)$ 有界编译期图层栈（Photoshop 组合架构）
- **定案结论 (Decision)**: `Stage 3` 将 `Stream 0`、`Stream 1/2`、`HandTileRoi` 与 `<0.1%` `FallbackSurfaceAdapter` 封装于引擎解码头后，统一输出单一 `CanvasSurface`（`1× uint32` 双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE`（`IShadingOperator`），配对 `TRANSLUCENT_SURFACE_SHADE`（`ITranslucentOperator` + 活性门控 `0 B` 消除的 `opaque_scene_color/depth` 水体折射与 Beer-Lambert 厚度）；由 `DriverIsaMetrics` 执行 `DIRECT_FUSED (<= 64/96 VGPR && LocalMem == 0 B)` / `SPLIT_GBUFFER` 二元门控，暴露 12–16 步跨级联 `voxelcConeTraceShadow` / `Irradiance` / `Specular`，并将 Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语后置入 Post-Core 突破池。
- **核心取舍 (Why & Rejected Alternatives)**: 将特征组合从 $2^N$ PSO 爆炸线性化为 $O(N)$，消灭双套光影包开发负担，同时严禁向光影包直接导出 `common.material_eval` 内部实现（仅在 `voxelc_api.slang` 暴露窄门面 `voxelcSampleMaterial` / `voxelcSampleHeight`）。
- **成立前提 (Assumptions)**: Slang SSA/DCE 可在 `<= 2` 套拓扑内裁剪未用字段；3D TMU 锥追在 12–16 步内满足远山软阴影与水面反射需求。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 单光影包冷编译 `> 3.0 s`、有效 `VkPipeline` 变体 `> 16`、或 `DIRECT_FUSED` 越过架构 `64/96` VGPR 悬崖未自动回退 `SPLIT_GBUFFER` 时触发重审。

### [DEC-20261208-03] `P3.3` 零 ABI 视觉救治契约、`P3.5` 百倍拓扑与 `P3.6` 跨段合并前瞻锁
- **定案结论 (Decision)**: **(1) `P3.3` 零 ABI 视觉救治**：保留 `P3.2` 性能底座（`ArenaRegionBuckets` 已吸收并退役原 `S1` 粗视锥重做）及 `8 B QuadData` / `64 B SectionMeta` 零膨胀，强制 `R0_xz >= Vanilla RD` 2D 圆柱门控、GPU-Commit 原子交接、删除 `foldLod1ToLod2IntoScratch` 的单调暴露表层投票、`100%` 实心边界剔除+悬崖/岸线裙边，以及 `LOD >= 1` 复用 `QuadData.word0[30:23]`（逐面 `(sky4<<4)|blk4`）+ `word1[23:22]`（`porosityAo2`）配合 `VclodCodec` v4 自动失效旧盘缓存（反膨胀守零死代码 + `jscpd < 3%`）。**(2) `P3.5`（`Option A + A2`）与 `P3.6`（数据门控）**：`P3.5` 保持 100% 纯净不混入远景合并，完成唯一 `.ktx2` 升级、`18^3` 复用 `CowSectionSnapshot`（`BlockAndTintGetter` + COW `BlockEntityRenderData`，`< 800L`）与运行时 `liveModelSet` `requiresFrapiEmit` 的 SWAR/FRAPI/`RASTER_MICRO_CUTOUT` 拆分（先将 `VOLUMETRIC_HIGH_FILL_CUTOUT` 迁至 `MacroMaskRegistry` 再删 `CutoutSpriteMaskCache`），并将 `QUAD_SETUP_GENERAL` 从 `P3` 临时豁免（`ptxas=90`）机械锁回 `STRICT_BUDGETS <= 76`；仅当实测 `RD=128` 槽位 `>= 60%` 或冲击 `RD=256` 时于 `P3.5` 后解冻 `P3.6`（`SectionMeta.lodAndFlags[17]` `FLAG_MACRO_64M` `64m³` 宏段）。
- **核心取舍 (Why & Rejected Alternatives)**: 否决推翻重做、主光栅 64-tree、垂直树看板、`8³` 拆段（`4×–6×` 爆槽）与全方块预烘焙灰度边角 AO 叠层纹理（`Texture2DArray[256]`：破坏 Stream 0↔1 一致性与 `Stage 3` `CanvasSurface.ao`、增加 `+33–50%` `BLIT_VOXEL` TMU 流量/VGPR 风险，且在 `LOD 1..3` 产生子像素混叠并导致宏面片膨胀 `+105.8%`；保持 `LOD 0` 解析 `evalSmoothAo4` + `LOD 1..3` `P3.3` 逐面光照/`porosityAo2`），用 `~650` 行精准策略重写与零成本空闲位复用一次性根治中景/衔接/镂空/光照。
- **成立前提 (Assumptions)**: `QUAD_SETUP_GENERAL` 临时豁免在 `P3.3–P3.4` 维持 `0/0` Spill 且不扩散至 `P3.5`；`RD=12..32` 全 `LOD 0` 仅占 `<= 10.3%` 的 `262,144` 槽位。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 出现未审计膨胀、`jscpd >= 3%`/无调用盆景、`P3.3` 突破 `8 B QuadData` 或 `LocalMem > 0 B`、`QUAD_SETUP_GENERAL` `> 96` VGPR 或未在 `P3.5` 锁回 `<= 76`、`BLIT_GENERAL > 64` VGPR 时立即重审。

### [DEC-20261209-01] `P3.3 -> P3.4 -> P3.5 -> P3.6 -> Stage 2 -> Stage 3 -> P6` 冻结路线与四轨防回归门禁
- **定案结论 (Decision)**: `P3`/`P3.2` 已于 `1b7d7ce4` 归档；**硬冻结 `P3.5+` 路线**，优先顺次执行 **`P3.3`（LOD 视觉与零护城河救治）`-> P3.4`（单人本地 `.mca` 离线预编码，严格隔离于 `voxelc-adapter`，借 `chunkScanner` 限流 + `LANE_CODEC` 让步，不触发世界生成）`-> P3.5` `-> P3.6`（数据门控 `FLAG_MACRO_64M`）`-> Stage 2` `-> Stage 3`（LabPBR 懒加载 `Pack-0 0/0/0`）`-> P6`（区块对齐固定深度 1-bit `4×4×4` Brickmap + 命中后 1 次 `uClipmapVolume3D` TMU 解析，经 `voxelc_api.slang` 暴露 `voxelcTraceVoxel{AnyHit,Ray}` 且严禁进入 `DIRECT_FUSED`）**。`P3.3` 必须全绿通过 4 轨验证（Lane-1 `gpuSmoke`、Lane-2 `runClientVvl` 含玩家场景多分辨率/高空 `0` 护城河/`0` 镂空/单调性/`ΔE`/光照方差预言机、Lane-3 `runClientSyncVal`、Lane-4 无 VVL `e2a-live` 且不逊于 `P3.2` 基线）。
- **核心取舍 (Why & Rejected Alternatives)**: 将验证层（Lanes 1–3）与性能测量（Lane 4）物理隔离，先用 `P3.3` 救活视觉与无缝交接再做 `P3.4` 预烘焙（避免把坏视觉烤满硬盘）与 `P3.5` Micro-LOD；严禁将二次光线树暴露原始节点布局或塞进 `DIRECT_FUSED` 撞 `64` VGPR 悬崖。
- **成立前提 (Assumptions)**: `e2a-live` 经 `verify-verdict` 校对新鲜度与无 VVL/VSync 污染；调试探针隔离在 `voxelc-debug-core` 与 `ProbeCommand`（冻结 `ClientCaptureService < 800L`，发布 JAR `0 B` 泄漏）。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `P3.3` 任一视觉预言机失败、Lane-4 `1% low`/主机 RT/GC/write-amp 显著退化于 `P3.2`、`ClientCaptureService >= 800L`、或 `P3.3` + `P3.4` 完整签收归档（届时自动解冻 `P3.5`）时触发重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
