# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`5 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与未完硅片前瞻契约
- **定案结论 (Decision)**: 留守统一 `VisBuffer64` 计算软光栅画布（已落地 Stage-1 硅片定律见 `architecture-paradigms.md §3` + `gpuSmoke`）；当前前瞻硬约束锁定为：`uClipmapVolume3D` 配合 `worldEpoch` 围栏 `transferQueue()`（单队列句柄别名，专供体素阴影/气候体积），`Stage 2` 落地 `4B/px uLightHistory`，且在生产配置 **`kEnableTierATextures=1`** 下死守全仓 **`Local Memory == 0 B`** 硬门禁。
- **核心取舍 (Why & Rejected Alternatives)**: 保住手/实体/地形 100% 同源无接缝画质与单套光影，拒绝新建图形 MDI 双管线或因默认测试关闭 Tier-A 掩盖寄存器/局部内存回归。
- **成立前提 (Assumptions)**: `HandTileRoi` 维持 `< 0.05 ms`；各硬件路径在 `kEnableTierATextures=1` 下经实机 `/api/shader-isa` 与 `gpuSmoke` 实证零局部内存与零寄存器溢出。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `kEnableTierATextures=1` 实测任一热路径 `Local Memory > 0 B`，或 `Stage 2 uLightHistory` 落地后 1440p 实测 `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`、或 Nsight/RGP 实测 `micro_quad_raster` L2 扇区浪费 `> 15%` 时触发重审。

### [DEC-20261207-02] `VisBuffer64` 续槽扩展、`2-bit depthBiasTier` 与 Post-Core `ATOMS.CAS.64` 边界
- **定案结论 (Decision)**: `VisBuffer64` `revZ24 + 40-bit Payload` ABI 及 `raster_larrabee` 0-atomic 32-bit SoA 均由 `ShaderStructLayoutParityTest` 与 `architecture-paradigms.md §3` 固化；前瞻约束锁定为：`P3` Ph1+ 仅当密集 Mod/微雕段 Stream-1 越过 `65,535` 面时启用纯 CPU 误差分片续接 `ownerSlot`（`Slice 0 = Stream 0 + B0/B1 hull`、`Slice 1..K = B2/B3 micro-detail` 且 `Slice >= 1` 置 `voxelQuadCount=0`），辅以 `2-bit` Stream-1 `depthBiasTier` + `FACE_INSET >= 0.005m` 抑制高空共面 Z-fighting；硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池经 Subgroup 预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 零额外显存、零 Shader/ABI 改动下解锁超远 Clipmap 视距与高密微雕无损容纳，同时防止非 Post-Core 路径重新引入 `GP104` 64-bit LDS 自旋锁与 Bank 冲突。
- **成立前提 (Assumptions)**: Reversed-Z 24-bit 深度（相对精度 `7.6e-6`）配合 `2-bit depthBiasTier` + `FACE_INSET >= 0.005m` 在 128–256 区块高空/远景下具备充足共面裕度。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `P3 world_streaming_lod_v4` 在 128–256 区块远景掠射角或 `Y=400` 俯视实测仍出现 `revZ24` 肉眼可见 Z-fighting，或计入续接切片后并发 `ownerSlot` 需求超过 `4,194,304` 时触发重审。

### [DEC-20261207-04] 单一 `CanvasSurface` 窄腰与 $O(N)$ 有界编译期图层栈（Photoshop 组合架构）
- **定案结论 (Decision)**: `Stage 3` 将 `Stream 0`、`Stream 1/2`、`HandTileRoi` 与 `<0.1%` `FallbackSurfaceAdapter` 封装于引擎解码头后，统一输出单一 `CanvasSurface`（`1× uint32` 双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE`（`IShadingOperator`），配对 `TRANSLUCENT_SURFACE_SHADE`（`ITranslucentOperator` + 活性门控 `0 B` 消除的 `opaque_scene_color/depth` 水体折射与 Beer-Lambert 厚度）；由 `DriverIsaMetrics` 执行 `DIRECT_FUSED (<= 64/96 VGPR && LocalMem == 0 B)` / `SPLIT_GBUFFER` 二元门控，暴露 12–16 步跨级联 `voxelcConeTraceShadow` / `Irradiance` / `Specular`，并将 Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语后置入 Post-Core 突破池。
- **核心取舍 (Why & Rejected Alternatives)**: 将特征组合从 $2^N$ PSO 爆炸线性化为 $O(N)$，消灭双套光影包开发负担，同时严禁向光影包直接导出 `common.material_eval` 内部实现（仅在 `voxelc_api.slang` 暴露窄门面 `voxelcSampleMaterial` / `voxelcSampleHeight`）。
- **成立前提 (Assumptions)**: Slang SSA/DCE 可在 `<= 2` 套拓扑内裁剪未用字段；3D TMU 锥追在 12–16 步内满足远山软阴影与水面反射需求。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 单光影包冷编译 `> 3.0 s`、有效 `VkPipeline` 变体 `> 16`、或 `DIRECT_FUSED` 越过架构 `64/96` VGPR 悬崖未自动回退 `SPLIT_GBUFFER` 时触发重审。

### [DEC-20261208-03] 枚举原始表、`P3 Ph4` 流式光学定案与 `P3.5` 百倍拓扑契约（含 `P3` 豁免）
- **定案结论 (Decision)**: **(1) `§1.7` 零膨胀边界**：`voxelc-api` 零 JSON、`voxelc-core` 零 `Files.*`、`ConfigKey`+`ConfigTable` 禁 `Map<String,Object>` 与材质包越权写性能键，闭合域走枚举原始表、无界域经边缘 `Gson` 编译入 `BlockStateDescriptorTable` SoA。**(2) `P3 Ph4` 架构定案**：单一真源 `CLIPMAP_MAX_LOD = 3`（`2m/4m/8m` 贪心子块，删 `lod==5` `512m` 与 `LOD 4` 单体）；重载 DAG `#4 -> #3`（先清 GPU/Tier-A 再烘焙描述符）+ 3 处 `LiquidBlock`/`waterlogged` 叶修复 + `.vclod` v3 稳定 `(spriteKey, faceRole)` 调色板与包哈希；`LAYER_SOLVER` 扩容 `16M/4M/262k/131k`（删 `GpuRenderSession` 钳制、跳过 `count<=1` 无着色 `BiomePalette`、`<= 1.8 GiB`）+ `STATE_PRESSURE_EVICTED`（`85%/75%` 施密特迟滞背压，禁即时 `STATE_DIRTY`）+ COW `N+3` `DeferredArenaFreeRing` + 3 槽 `SECTION_ORDER` + BFS/Hi-Z 旋转边缘守卫（严禁在 `VulkanRenderGraphCommandSink` 清零 Bin-1 `tileCounts`）；`891L` `MacroVoxelDownsampler` 依真实职责拆为 `MacroCellAggregator` + `MacroSectionMesher`（各 `<= 250L`）+ 3-shader 统一 `QuadData.word1[21:18]` `topDrop4`（`quad_setup` `LDG.E.64` 合并、0 额外 VGPR、`0.000m` 海面高）+ 100% 删除 `translucent_to_opaque`/`solidifyPreblend`/`brightSkyBase`（`LOD 1` Stream-1 贪心水/玻璃 + `LOD 2..3` Beer-Lambert/暴露顶面天光/`ao=1.0`/`MAT_CLASS_WATER`）+ 烘焙真实逐精灵 `meanLuma` 植被混合 + 仅地平线 `fadePhase8`。**(3) `P3.5` 收口（`Option A + A2`）**：唯一 `.ktx2` 升级（仅 `albedo.a==0` JFA 外扩，禁染 `_n.a/_s.a`，`texture_rules.json` `deepMerge`、贴花禁 Castaño 放大、动画 `MacroMask` 取并集、线性 `UNORM`），`18^3` COW 上落地 SWAR 空气漫水 + `<=2/16m` 浅浮雕剥离 + FRAPI 面哈希 LRU + `Shell 1` Early-Z 墙 + `A2` 剔除 + `RASTER_MICRO_CUTOUT` 3 文件拆分（顺势折叠 `GpuPassId`）并物理删除 V3/`32 MiB` sidecar，同时将 `QUAD_SETUP_GENERAL` `ptxas=90` 的 `P3` 临时豁免机械锁回 `STRICT_BUDGETS <= 76`。
- **核心取舍 (Why & Rejected Alternatives)**: 冻结 `80B GeneralQuad` ABI，以全库生产净负增长与 `>800L` 真实职责分裂（`MacroVoxelDownsampler`）替代机械总行数一刀切；用施密特迟滞背压、`DeferredArenaFreeRing` 与 4-bit `topDrop4` 替代竞态 `STATE_DIRTY`、越界 `LOD 4/5` 及暗黑 `solidifyPreblend` 伪影。
- **成立前提 (Assumptions)**: `QUAD_SETUP_GENERAL` `ptxas=90` 临时豁免在 `P3` 保持 `0/0` Spill 且不扩散；`LAYER_SOLVER` 稳态显存 `<= 1.8 GiB`；`P3` 期间 `tuningParams.z` 暂兼容米制表，待 `P3.5` 切为纯几何误差 $\epsilon_b^2$。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 出现全库生产净正膨胀、`Map<String,Object>`/`core` `Files.*`/材质包越权写性能键、`128` 区块飞行或 `Y=400` 俯视破洞、`QUAD_SETUP_GENERAL` 在 `P3` `> 96` VGPR 或 Spill 或未在 `P3.5` 退场锁回 `<= 76`、`BLIT_GENERAL > 64` VGPR、或 `lod.json` 误触发 `.ktx2` 重编码时立即重审。

### [DEC-20261209-01] `P3 Ph4` 顺序准入锁、防伪语义预言机门禁与 `P3 -> P3.5 -> Stage 2 -> Stage 3` 路线
- **定案结论 (Decision)**: 保持 `P6` 科研裁判台冻结至 `P3` 通过 `128` 区块生死门。锁定 **`P3 Ph4 (4.0..4.5)` 严格顺序准入门禁**：`4.0` 必须在 `4.1` 地形修改前先行落地——完成静态 `LOD 0` 非流式对照 `0/0/0` 校准、`LiveGpuCheck` 在 `ConnectException` 时非零退出，以及 `voxelc-debug-core` + `ProbeCommand` 内新增的 `T0` 与 `B1–B3` 语义材质/视觉预言机（同时冻结 `ClientCaptureService` 于 `799L` `< 800L`），且全套在 `P3.1` 归档基线 `d3ad46da` 上证红；后续每笔 `4.1..4.4` 提交必须指名其清零的具体红灯指标且不得回退任何已绿指标。延续路线 **`P3` 128 区块终审 `-> P3.5`（`18^3` COW Continuity FRAPI、仅烘焙晋升精灵 `materialId>0`、解耦 `raster_larrabee` `bakedLight`/`MacroMask`）`-> Stage 2 -> Stage 3`**（LabPBR 严禁提前进入，锁定至 `Stage 3` 懒加载 `uMaterialVariantPbr[] [8B]` + `Set 2 [3..4]` + `Pack-0 0/0/0`）。
- **核心取舍 (Why & Rejected Alternatives)**: 先立可证伪的红灯对照与语义预言机再动手改地形，彻底杜绝无基线盲修与指标此消彼长；冻结 `ClientCaptureService` 膨胀并隔离 `SyncVal` / 扫屏时序污染，同时严守 `P3.5` 零额外纹理采样开销与 `Stage 3` Pack-0 零成本退化边界。
- **成立前提 (Assumptions)**: `P3.1` 归档基线 `d3ad46da` 已提供 720p 32 帧锁页示波器、独立 `SyncVal` 轨道与 `VoxelC::*` 调试标签；新增 `T0`/`B1–B3` 预言机严格落于 `voxelc-debug-core` 与 `ProbeCommand`，零字节污染发布 JAR 与 `ClientCaptureService`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `4.0` 静态 `LOD 0` 对照未能跑通 `0/0/0`、任一 `4.1..4.4` 修复打红其他已绿预言机或将日常 E2A 推至 `> 3 min`、`ClientCaptureService` 突破 `800L`、或 `P3` 通过 `128` 区块 10 分钟飞行门禁（届时自动解除 `P6` 冻结）时触发重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
