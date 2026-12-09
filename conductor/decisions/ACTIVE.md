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

### [DEC-20261208-03] 枚举原始表范式推广、三域光学耦合与 `P3 -> P3.5` 多 Mod 百倍无损拓扑契约（含 `P3` 临时豁免修订）
- **定案结论 (Decision)**: **(1) `P3` Ph1–4 延续枚举原始表与边缘 `Gson` 零膨胀边界**（`architecture-paradigms.md §1.7`：`voxelc-api` 零 JSON、`voxelc-core` `0` `Files.*` 磁盘 I/O、`ConfigKey`+`ConfigTable` 严禁 `Map<String,Object>` 与材质包越权写性能/显存键，闭合域走枚举序号原始表，无界域经边缘 `Gson` 一次编译入 `BlockStateDescriptorTable` 扁平原始 SoA）。**(2) 三域光学耦合、`P3` Ph1–4 超远景保活与 `P3.5` 百倍拓扑收口（`Option A + A2`）**：`P3` 采用 2D XZ 圆柱全高 Clipmap 环 + 地表钳制 `uClipmapVolume3D` `volCenterY[k]` + 各向异性 Beer-Lambert 树冠/竖直连续柱保活 + 地表植被/薄贴花 `|V_y|` 顶面染色 + `lightEmission >= 4` 最小 `1 px` 能量守恒保活 + `>65m` 静态 BE 代理盒（`P3` 期间保留 Stream-1 V3 回退零退化）；`P3.5` 合并唯一一次 `.ktx2` 版本升级（仅 `albedo.a==0` 驱动 JFA 边缘外扩，严禁污染 `_n.a/_s.a`，`texture_rules.json` `deepMerge`、贴花禁 Castaño Alpha 放大、动画 `MacroMask` 取全帧并集、线性 `UNORM` 协商），在 `18^3` COW 快照上落地 `2.2 KB` L1 $O(n)$ `18^3` SWAR 空气漫水 + `<=2/16m` `zMin` 浅浮雕剥离 + FRAPI 面哈希 LRU -> `p0..p3` 误差桶、`Shell 1` `packedMeta[15]` Early-Z 遮挡墙（`Shell 0` 永不固化，`#voxelc:disable_volumetric_cutout`）、`packedLight[8:1]` 静态 `greedySpan`、`A2`（`<0.35 px` 非发光纯 3D 细丝剔除，禁跨半透明层）、3 文件 `RASTER_MICRO_CUTOUT` 拆分与 `BLIT_GENERAL` 0-sidecar 清理，并**原地物理删除** `VanillaModelPrototypeScanner`、`CutoutSpriteMaskCache` 反射、$O(n^2)$ `QuadLodBaker`、`LodSlangTableGenerator` 等 V3 启发式及 `32 MiB` `uStaticGeneralLodSidecars`（`Set 0 [7]` 绑 `64B` 占位）；并延续反人为拆分铁律：**严禁无锁序死锁/真实职责分裂证据的停工拆大类；在 `P3.5` 新增 `RASTER_MICRO_CUTOUT` 时顺势完成数据驱动 `GpuPassId` 折叠**。
- **核心取舍 (Why & Rejected Alternatives)**: 保持 `80B GeneralQuad` 冻结 ABI 零跨流重构，以**全库生产代码净负增长 + 零结构反模式**替代机械总行数上限（`P3` Ph0 核脊 `397 SLOC`、净生产增量 `-171 LOC` 且 `0` `Map<String,Object>`/`core` 磁盘 I/O，全票裁定原 `450 LOC` 总量红线为假阳性），零岔路并入 `P3 -> P3.5` 净删 `~2.5k+` 行脆弱代码，并授予 `QUAD_SETUP_GENERAL` 离线 `ptxas=90 > 76`（当前由 `ShaderStaticMetricsReportTest` `96` 上限掩盖）**仅限 `P3` 期间的限时豁免**，锁定 `P3.5` 完成 V3 物理删除 + `RASTER_MICRO_CUTOUT` 拆分后机械收紧 `STRICT_BUDGETS <= 76` 为 `P3.5` 硬退场门禁。
- **成立前提 (Assumptions)**: `P3` 期间 `tuningParams.z` 传归一化 `(f_y/1028.3)/(epsNorm*kMicro)` 兼容现行米制表，待 `P3.5` 切为纯几何误差 $\epsilon_b^2$；`512x+` 冷编码期 Tier-B 流式限流防 8GB OOM；`QUAD_SETUP_GENERAL` `ptxas=90` 临时豁免在 `P3` 期间保持 `0/0` 寄存器溢出且不扩散至其他热 Pass。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 出现**全库生产净正增长**或任何 `Map<String,Object>`/`core` `Files.*`/材质包越权写性能键、`P3/P3.5` 在 `Create + BOP + FramedBlocks + C&B` 128 区块 10 分钟鞘翅飞行或 `Y=400` 俯视出现丢面/楼梯破洞、`VisualDiffOracle` FLIP 超限、`P3.5` 退场门未将 `QUAD_SETUP_GENERAL` `STRICT_BUDGETS` 机械锁回 `<= 76`（或 `P3` 期间升至 `> 96`/出现 Spill）、`BLIT_GENERAL` 越 `64` VGPR、或 `lod.json` 误触发 `.ktx2` 重编码时立即重审。

### [DEC-20261209-01] 定向解冻时序示波器与三轨 SyncVal、防伪实机 E2A 门禁、画布路线（`P3.1 -> P3 终审 -> P3.5 -> Stage 2 -> Stage 3`）与 Stage 3 LabPBR 预留
- **定案结论 (Decision)**: *(修订并吸收原 `[DEC-20261208-02]`)* 保持 `P6` 科研裁判台冻结至 `P3` 通关，针对 `P3` 暴露的时序/竞态盲区**定向解冻 `<= 1.5d` 专项轨 `e2a_temporal_oscilloscope_and_syncval_20261209`（插入在现 `P3` 两步金丝雀修复［Commit 1 `world_pre_transfer`+Clipmap -> Commit 2 `RuntimeResourceStateTracker` 2-slot `visBufferRing` 跨帧屏障］之后、`P3` Ph4 128 区块飞行终审之前；清退孤立 20Hz `TickTraceRecorder/Player` 对冲 ~435 LOC，净增 `<= +450` 主代码 LOC）**：① **零观测者效应 `720p` 单块锁页连拍**（预分配单块 `HOST_CACHED|MAPPED` VMA Slab，每帧整块拷贝 `OUT_COLOR`+`OUT_DEPTH`+`HiZ_Mip3` `7.4 MB/f ≈ 0.65 ms` DMA，连拍期 `0` 分配/`0` `ImageIO`，`N+3` 后执行同 `gameTick` `abaFlicker`、零视差 2D 单应 `K R_{k+m} R_k^T K^-1` `rotationalHole`、`flash` 与同视图固定种子 `steadyRef` 判据并仅对异常三联帧直出 PNG；扁平 `ProbeSpec` + JEP 458 `tools/ProbeCommand.java`）；② **三轨 SyncVal 物理隔离**（轨道 1 `gpuSmoke` 常开 `SyncVal` + 真实生产图 3 帧无 Fence 背靠背提交；轨道 2 `720p` 60Hz `runClientVvl` 关 SyncVal 跑持久化正常地形 `voxelc_autotest_terrain`［种子 `20260326L`，4 地形书签 + `Y=260` 空中 5 站台］；轨道 3 `e2a-plan` 命中屏障/图/传输/环文件时触发 `640x360` 关抓帧 `runClientSyncVal`，`onGpuInitialized` Frame-0 挂载 + `VoxelC::*` `VK_EXT_debug_utils` 硬阻断隔离）；③ **机械防伪 SOP 与防僵尸进程**（封禁 `research` 子代理，强制 `self` + 客户端回显 `-Dvoxelc.e2a.nonce` 写出 `e2a_verdict.json` + 客户端内置 TTL 自毁看门狗 + `ProcessHandle` 退出强校验，且须在 `0bef0d7f` 与 Commit 1 双金丝雀上先红后绿自证）；路线接续 **`P3` 128 区块终审 `-> P3.5`（基于 `18^3` COW 快照落地 Continuity FRAPI、仅烘焙期已晋升精灵赋 `materialId>0`、解耦 `raster_larrabee:174` `bakedLight`/`MacroMask`）`-> Stage 2 -> Stage 3`**（LabPBR 严禁入 `P3.5`，锁定在 `Stage 3` 懒加载变体级 `uMaterialVariantPbr[] [8B]` + `Set 2 [3..4]` + `kEnablePbrMaps`，`_n` 线性 3D 归一化 Mip，`_s` 保护 `[230..255]` 金属枚举与 `A=255` 哨兵无混叠 Mip，Pack-0 **0 编码/0 VRAM/0 VGPR**）。
- **核心取舍 (Why & Rejected Alternatives)**: 终结只读子代理无头自嗨、稳态等待抹平瞬态破洞/闪烁及基础 VVL 漏检跨帧 WAR/WAW 竞态，同时物理隔离 SyncVal `5–20x` CPU 减速与 `ImageIO` 12 线程抢核对 60Hz 扫屏时序的污染，并用清退旧 `TickTrace*` 守住反代码膨胀红线。
- **成立前提 (Assumptions)**: `720p` 32 帧锁页 Slab（`~237 MB`）在 32GB 内存与 PCIe 3.0 x16 下单帧 DMA `< 1 ms`；`VoxelC::*` 调试标签可无歧义区分引擎与 Renderpearl 宿主同步告警。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 若新示波器/SyncVal 在 `0bef0d7f` 或 Commit 1 金丝雀上未能复现亮红灯、日常轨道 2 单次 Phase 实机验收耗时 `> 3 min`、净增主代码突破 `+600 LOC`、或 `P3` 通关 128 区块 10 分钟飞行生死门（届时自动解除 `P6` 冻结）时触发重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
