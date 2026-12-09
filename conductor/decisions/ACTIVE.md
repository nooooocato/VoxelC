# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`5 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与未完硅片前瞻契约
- **定案结论 (Decision)**: 留守统一 `VisBuffer64` 计算软光栅画布（Stage-1 定律见 `architecture-paradigms.md §3` + `gpuSmoke`）；生产配置 **`kEnableTierATextures=1`** 下死守全仓 **`Local Memory == 0 B`** 硬门禁，`Stage 2` 落地 `4B/px uLightHistory`。暂停零填充 `uClipmapVolume3D` 分配与上传，门控于 `1×1×1` 占位符直至 Stage 2/3 光影包显式声明 `usesClipmapConeTrace`；物理删除未接入且阻塞的 `AsyncTransferUploadDispatcher`，保留批处理 `RingStagingBelt`（`3×8 MiB`），仅当 PCIe staging `> 0.3 ms` p99 时方升级专用异步 DMA。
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

### [DEC-20261208-03] `§1.7` 零膨胀、`P3.2` 宿主稳态净负增长契约与 `P3.5` 百倍拓扑收口
- **定案结论 (Decision)**: **(1) `§1.7` 零膨胀边界（见 `architecture-paradigms.md §1.7`）**：`voxelc-api` 零 JSON、`voxelc-core` 零 `Files.*`、`ConfigKey`+`ConfigTable` 禁 `Map<String,Object>` 与材质包越权写性能键。**(2) `P3.2` 宿主稳态与净负 LOC 契约（基于 `ec61972b` 前进，全库生产净 LOC `< 0` vs `ec61972b`）**：`S0` 删 `AsyncTransferUploadDispatcher`（`-416L`）、死代码 `volTexels`（`16 KB/sec`）、零填充 `uClipmapVolume3D` 上传（`-24 MiB`）与兼容构造器，默认关闭 `c2me`/`scalablelux`（`-Dvoxelc.perfCompat=true` 作为第二测试矩阵列）；`S1` 将 `ArenaResidentTracker`（`33.3 MB` AoS）坍缩为紧凑扁平 SoA + `int[] lastUsedFrame` 时钟指针淘汰、`37×24×37` L1/L2 局域窗 BFS（废除 `highAltitudeOpenSky` 与 `chebXz<=18` 否决）、无锁 MPSC `WorldStreamingScheduler`、纯回调 `horizonColumns` 并修复 `3×3` 悬崖卡死；`S2` 统一优先级执行器 `clamp(P_phys-3,1,4)`、接通 `VmaRegionArena.updateSectionLighting`（`0` 几何重网格）、共享面邻居标脏与异步邻区编辑、将 `CUSTOM_3D_MODEL`/`VOLUMETRIC_HIGH_FILL_CUTOUT` 烘焙入 `BlockStateFlagBit`、`LOD 1->2` `~8 KB` L1d SoA 折叠及 `.vclod` `LOD 1` 查表与 `R_1` 光学淡入淡出；`S3` Worker 纯 RAM `findSection`、单 IO 线程 `LoadDeque > QuiescentFlushDeque`、`RD+2` 外静默区通过适配层边缘 MC `lz4-java` 刷盘 `v3`（encode->CRC32->skip/compress，删 `8 MiB/min` 限速与纯 Java LZ4）、`[RD-2,RD]` 预取 + `<=0.3ms` 回退捕获、`128` 区域脏上限与 `<=250ms` `close()`。**(3) `P3.5`（`Option A + A2`）**：唯一 `.ktx2` 升级与 `18^3` COW 上 SWAR/`<=2/16m` 剥离/FRAPI LRU/`Shell 1`/`RASTER_MICRO_CUTOUT` 3 文件拆分，并将 `QUAD_SETUP_GENERAL` 从 `90` 机械锁回 `STRICT_BUDGETS <= 76`。
- **核心取舍 (Why & Rejected Alternatives)**: 在 `ec61972b` 上以全库净负代码量根除宿主机流式卡顿、分配风暴与死代码上传，拒绝无限制加线程/加缓存掩盖架构债，保留 `P3.5` `Option A + A2` 与 `80B GeneralQuad` ABI 冻结边界。
- **成立前提 (Assumptions)**: `QUAD_SETUP_GENERAL` `ptxas=90` 临时豁免在 `P3.2` 维持 `0/0` Spill 且不扩散至 `P3.5`；`LAYER_SOLVER` 稳态显存 `<= 1.8 GiB`；适配层边缘 `lz4-java` 由 `voxelc-adapter` 注入且不污染 `voxelc-core`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 相对 `ec61972b` 出现全库生产净正增长、违反 `§1.7` 边界、出现 `3×3` 悬崖卡顿/地平线破洞、`QUAD_SETUP_GENERAL` 在 `P3.2` `> 96` VGPR 或 Spill 或未在 `P3.5` 锁回 `<= 76`、`BLIT_GENERAL > 64` VGPR 时立即重审。

### [DEC-20261209-01] `P3.2` `e2a-live` 实机出闸门禁与 `P3.5 -> Stage 2 -> Stage 3 -> P6` 冻结锁
- **定案结论 (Decision)**: 暂不归档 `P3`（`ec61972b`），将 `Task 4.5` 原样承接为 **`P3.2`（`host_perf_and_streaming_stabilization_20261209`）唯一出闸门禁**（待合并 `conductor-review` 后一并归档 `P3`/`P3.2`）；**硬冻结 `P3.5 -> Stage 2 -> Stage 3 -> P6`**，直至 `P3.2` 在 i7-8700/GTX1070 真实运动世界通过 **`e2a-live`**（`1440p, tickFreeze=false, 128c, 30 m/s` 飞行+360°+`Y=400`+退出，`C2ME` 关/开双矩阵，`gitHead==HEAD`，`1% Low >= 60`，`RT p99 <= 1.5 ms`，`alloc <= 50 MB/s`，`exit <= 250 ms`，`0` 地平线破洞，`LocalMem == 0 B`，相对 `ec61972b` 生产净 LOC `< 0`）并通过合并 `conductor-review`；仅当 `e2a-live` 实测击穿 `vis > 0.5 ms`、`write-amp > 3×` 或 `staging > 0.3 ms` 时方升级 GPU `SECTION_CULL` / `.vclod` v4 / Worker 打包环。
- **核心取舍 (Why & Rejected Alternatives)**: 以真实无冻结 128 区块飞行实机遥测替代静态截图与局部微基准自嗨，宁可冻结下游特性轨道也绝不把主机分配风暴、IO 阻塞与假绿状态带入 `P3.5` 与 `Stage 2/3`；同时避免过早发明 GPU `SECTION_CULL` 或 `.vclod` v4 增加复杂度。
- **成立前提 (Assumptions)**: `e2a-live` 严格校对 `gitHead==HEAD` 且覆盖 `C2ME` 默认关闭与 `-Dvoxelc.perfCompat=true` 双列；`voxelc-debug-core` 探针与 `ClientCaptureService`（`< 800L`）保持零发布膨胀。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `e2a-live` 击穿 `vis > 0.5 ms`、`write-amp > 3×` 或 `staging > 0.3 ms`（触发升级 GPU `SECTION_CULL` / `.vclod` v4 / Worker 打包环），或 `P3.2` 完整通过双列 `e2a-live` 与 `conductor-review`（自动解冻 `P3.5` 顺序推进）时触发重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
