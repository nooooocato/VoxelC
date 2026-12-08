# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`6 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与未完硅片前瞻契约
- **定案结论 (Decision)**: 留守统一 `VisBuffer64` 计算软光栅画布（已落地 Stage-1 硅片定律见 `architecture-paradigms.md §3` + `gpuSmoke`）；当前前瞻硬约束锁定为：`P3` 将 `Sampler3D` + `samplerFilterMinmax`（`Set 0 [18..19]` `LINEAR`+`MAX` 共用 `24 MiB` 视图）100% 专供环形 `uClipmapVolume3D` 配合 Renderpearl `VulkanDevice.transferQueue()`（单队列句柄别名 + `worldEpoch` 围栏），`Stage 2` 落地 `4B/px uLightHistory`，且在生产配置 **`kEnableTierATextures=1`** 下死守全仓 **`Local Memory == 0 B`** 硬门禁。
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

### [DEC-20261208-02] 元工具冻结延续、画布优先活跃队列（`P3 -> P3.5 -> Stage 2 -> Stage 3`）、冷路径 LOD 观测与 Stage 3 LabPBR 预留
- **定案结论 (Decision)**: 延续元工具功能扩张冻结（`P6` 科研裁判台冻结至 `P3` 通关），当前活跃路线锁定为：**`P3` Ph1–4（`world_streaming_lod_v4_20261203`：`VoxelSectionSnapshot` 携带 `18^3` `±1` 含对角邻域 halo、`BlockStateDescriptorTable.requiresFrapiEmit`、豁免零新端点与零热路径 VGPR 的冷路径 `GEOMETRY_LOD id=12` `DEBUG_BLIT` + `xray` `LodProbe`）`-> P3.5`（`frapi_ctm_hybrid_and_stream1_tier_a_20261208`：基于 `P3` COW 快照实现 Continuity FRAPI、仅烘焙期已晋升精灵赋 `materialId>0`、解耦 `raster_larrabee:174` `bakedLight` 与 `MacroMask`、按 `[DEC-20261208-03]` 拆分 `RASTER_MICRO_CUTOUT` 解锁微面 Tier-A）`-> Stage 2 -> Stage 3`**；LabPBR 严禁放入 `P3.5`，锁定在 `Stage 3`（冻结 `32B MaterialEntry`/`24B MaterialVariant`，预留变体级冷表 `uMaterialVariantPbr[] [8B]` + `Set 2 [3..4]` + `kEnablePbrMaps`，`_n` 线性 `BC7_UNORM` 3D 归一化 Mip，`_s` 保护 `[230..255]` 金属枚举与 `A=255` 零发光哨兵的无混叠 Mip，Pack-0 下 **0 编码 / 0 VRAM / 0 VGPR**）。
- **核心取舍 (Why & Rejected Alternatives)**: 避免在 `P3` 换血期间重复建设，将 PBR 贴图与解耦延迟至独立管线阶段，防止在无 PBR 管线时强载数千张纹理炸穿 `64/64` VGPR 与 8GB 显存。
- **成立前提 (Assumptions)**: `P3` `LOD 1..5` 代理体素走 Stream 0（已 Tier-A）不依赖 Stream 1 Tier-A；冷路径 `DEBUG_BLIT` 对正式着色 PSO 保持 `0` VGPR 增量。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `P3` 通过“128 区块鞘翅飞行 10 分钟 0 丢块、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`”生死门后自动解除 `P6` 冻结；若 `DEBUG_BLIT` `ptxas > 76` / 出现 Spill、或 `P3` `18^3` 快照无法覆盖 Continuity 对角连接查询时立即重审。

### [DEC-20261208-03] 枚举原始表范式推广、三域光学耦合与 `P3 -> P3.5` 多 Mod 百倍无损拓扑契约（含 `P3` 临时豁免修订）
- **定案结论 (Decision)**: **(1) `P3` Ph1–4 延续枚举原始表与边缘 `Gson` 零膨胀边界**（`architecture-paradigms.md §1.7`：`voxelc-api` 零 JSON、`voxelc-core` `0` `Files.*` 磁盘 I/O、`ConfigKey`+`ConfigTable` 严禁 `Map<String,Object>` 与材质包越权写性能/显存键，闭合域走枚举序号原始表，无界域经边缘 `Gson` 一次编译入 `BlockStateDescriptorTable` 扁平原始 SoA）。**(2) 三域光学耦合、`P3` Ph1–4 超远景保活与 `P3.5` 百倍拓扑收口（`Option A + A2`）**：`P3` 采用 2D XZ 圆柱全高 Clipmap 环 + 地表钳制 `uClipmapVolume3D` `volCenterY[k]` + 各向异性 Beer-Lambert 树冠/竖直连续柱保活 + 地表植被/薄贴花 `|V_y|` 顶面染色 + `lightEmission >= 4` 最小 `1 px` 能量守恒保活 + `>65m` 静态 BE 代理盒（`P3` 期间保留 Stream-1 V3 回退零退化）；`P3.5` 合并唯一一次 `.ktx2` 版本升级（仅 `albedo.a==0` 驱动 JFA 边缘外扩，严禁污染 `_n.a/_s.a`，`texture_rules.json` `deepMerge`、贴花禁 Castaño Alpha 放大、动画 `MacroMask` 取全帧并集、线性 `UNORM` 协商），在 `18^3` COW 快照上落地 `2.2 KB` L1 $O(n)$ `18^3` SWAR 空气漫水 + `<=2/16m` `zMin` 浅浮雕剥离 + FRAPI 面哈希 LRU -> `p0..p3` 误差桶、`Shell 1` `packedMeta[15]` Early-Z 遮挡墙（`Shell 0` 永不固化，`#voxelc:disable_volumetric_cutout`）、`packedLight[8:1]` 静态 `greedySpan`、`A2`（`<0.35 px` 非发光纯 3D 细丝剔除，禁跨半透明层）、3 文件 `RASTER_MICRO_CUTOUT` 拆分与 `BLIT_GENERAL` 0-sidecar 清理，并**原地物理删除** `VanillaModelPrototypeScanner`、`CutoutSpriteMaskCache` 反射、$O(n^2)$ `QuadLodBaker`、`LodSlangTableGenerator` 等 V3 启发式及 `32 MiB` `uStaticGeneralLodSidecars`（`Set 0 [7]` 绑 `64B` 占位）。
- **核心取舍 (Why & Rejected Alternatives)**: 保持 `80B GeneralQuad` 冻结 ABI 零跨流重构，以**全库生产代码净负增长 + 零结构反模式**替代机械总行数上限（`P3` Ph0 核脊 `397 SLOC`、净生产增量 `-171 LOC` 且 `0` `Map<String,Object>`/`core` 磁盘 I/O，全票裁定原 `450 LOC` 总量红线为假阳性），零岔路并入 `P3 -> P3.5` 净删 `~2.5k+` 行脆弱代码，并授予 `QUAD_SETUP_GENERAL` 离线 `ptxas=90 > 76`（当前由 `ShaderStaticMetricsReportTest` `96` 上限掩盖）**仅限 `P3` 期间的限时豁免**，锁定 `P3.5` 完成 V3 物理删除 + `RASTER_MICRO_CUTOUT` 拆分后机械收紧 `STRICT_BUDGETS <= 76` 为 `P3.5` 硬退场门禁。
- **成立前提 (Assumptions)**: `P3` 期间 `tuningParams.z` 传归一化 `(f_y/1028.3)/(epsNorm*kMicro)` 兼容现行米制表，待 `P3.5` 切为纯几何误差 $\epsilon_b^2$；`512x+` 冷编码期 Tier-B 流式限流防 8GB OOM；`QUAD_SETUP_GENERAL` `ptxas=90` 临时豁免在 `P3` 期间保持 `0/0` 寄存器溢出且不扩散至其他热 Pass。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 出现**全库生产净正增长**或任何 `Map<String,Object>`/`core` `Files.*`/材质包越权写性能键、`P3/P3.5` 在 `Create + BOP + FramedBlocks + C&B` 128 区块 10 分钟鞘翅飞行或 `Y=400` 俯视出现丢面/楼梯破洞、`VisualDiffOracle` FLIP 超限、`P3.5` 退场门未将 `QUAD_SETUP_GENERAL` `STRICT_BUDGETS` 机械锁回 `<= 76`（或 `P3` 期间升至 `> 96`/出现 Spill）、`BLIT_GENERAL` 越 `64` VGPR、或 `lod.json` 误触发 `.ktx2` 重编码时立即重审。

### [DEC-20261208-04] 架构健康度定性与 P3-Mid（Ph2→Ph3）Option-B 手术刀硬化轨（禁停工大重构）
- **定案结论 (Decision)**: 定性核心脊柱健康（历史 `>9` 文件提交仅 `22–23/149` 属结构返工/善后，占 850 次提交 `2.6%`）；**严禁停工大拆分**（禁止拆分 `ClientFramePipeline`/`GpuRenderSession`/`TierATextureCoordinator`/`v2_types.slang`/`FrameUniformsLayout` 及重构已定于 `P3.5` 删除的 15 个 V3 文件）。在 `P3` Phase 2 与 Phase 3 间插入紧凑型 **Option-B 硬化轨 `p3_mid_hardening_and_hygiene_20261208`（`~1–1.5d`）** 交付：(1) `HeadlessVulkanGpuSmokeTest` `.withTierATextures(true)` 实机 ISA 检查；(2) `TierATextureCoordinator` 无头 L2 + 实机 E2A `F3+T`/换包/编码中取消死锁压测；(3) `quad_setup_dynamic.slang:41,51` `ConstantBuffer` `LDC` 2 行修复；(4) 从 `voxelc_api.slang` 移除未用 `__exported import`（`bindless_bindings`/`shading_common`）并将 `ArchitectureBoundaryGuardTest:646` 升级为**传递 `__exported import` 图禁令**（`VoxelCFrameContext` 依 Law 5 延至 Stage 3）；(5) 清空过时 `PAUSED_DUAL_TIER_ALLOWLIST`、将 `ClientFramePipeline:816` 原始 `VK10` 探针迁入 `VulkanPhysicalDeviceInfo`/`RenderpearlVulkanBackendPort`、物理删除 0 调用 V2 `FrameUniformsLayout:535-560`，并将 `SubchunkExtractor.BlockClassification` 5 个伸缩构造器收敛接入 Phase 2 `BlockStateDescriptorTable`；(6) 执行 `Anti-C2`（`1` 逻辑修复 = `1` 原子提交）并在 `P3.5` 新增 `RASTER_MICRO_CUTOUT` 时顺势完成数据驱动 `GpuPassId` 折叠（`~6` 文件）。
- **核心取舍 (Why & Rejected Alternatives)**: 既否决停工大重写（避免重演 `<600L` 古德哈特空转并卡死 P2 后玩家交付），也否决放任 CI 盲区与旧提取器套娃带入 `P3` Phase 3（`RASTER_TRANSLUCENT 64/64` 零余量、Tier-A 重载 AB-BA 死锁爆发与 `BlockClassification` 二次返工风险）；趁 Phase 2 刚落盘 `BlockStateDescriptorTable` 的干净检查点花 `~1–1.5d` 一次封堵再接力 `P3` Phase 3–4。
- **成立前提 (Assumptions)**: `gpuSmoke(TierA=1)` 与实机 E2A `/api/shader-isa` 实测 `kEnableTierATextures=1` 下 `RASTER_TRANSLUCENT <= 64` VGPR 且 `0 B LocalMem`；**严禁删除** `material_eval.slang::sampleTieredColorGradRect`（`BLIT_VOXEL` 0-Spill 守卫）；`BlockStateFlagBit` 复用现有 32-bit 位集零新增大包装类。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `gpuSmoke(TierA=1)` 或实机 E2A 测得任一热 Pass `> 64` 实机 VGPR 或 `Local Memory > 0 B`、Tier-A 重载压测暴露第 2 处锁序死锁（届时才按锁域拆分 `TierATextureCoordinator`）、或本硬化轨工期滑坡超过 `2` 天演变为结构重写时立即重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
