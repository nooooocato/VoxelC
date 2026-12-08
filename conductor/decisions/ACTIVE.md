# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`6 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与真实硅片专用电路路线
- **定案结论 (Decision)**: 留守 `MC 26.3 + Renderpearl` 统一 `VisBuffer64` 计算软光栅（地形、`HandTileRoi`、Stream 2，`8×4` 合并 `VisBufferSsbo`）；全面锁定真实硅片电路：`ConstantBuffer`（1 周期 `LDC` + `VK_ACCESS_2_UNIFORM_READ_BIT`）、只读 `NonWritable`（`LDG.E.CI`）与 Set-1 只读图像 `Sampler2D.Load`（`TLD.LZ`）、2 参数 `RED.E` + `<=2` 轮 `VOTE.BALLOT`（禁 `sm_70+` `WaveMatch`）、热循环禁 64b 乘 / 32b `%`、近景 `LOD 0` 保留零薄墙漏光 `uLightGridWords` + Stage 2 `4B/px uLightHistory`、将 `Sampler3D` + `samplerFilterMinmax`（`Set 0 [18..19]` `LINEAR`+`MAX` 共用 `24 MiB` 视图）100% 专供 `P3` 环形 `uClipmapVolume3D`、`BC1–BC7` 硬件解压、`IPackedMath` `4x8BitPacked` `DP4A`（禁 `16Bit` `DP2A`）、Renderpearl `VulkanDevice.transferQueue()`（单队列句柄别名 + `worldEpoch` 围栏）与全仓 **`Local Memory == 0 B`** 硬门禁。
- **核心取舍 (Why & Rejected Alternatives)**: 保住手/实体/地形 100% 同源无接缝画质与单套光影，拒绝新建图形 MDI 双管线，同时根除关闭 TMU/`LDC`/`LDG.CI` 及编译器伪加速的低效路径。
- **成立前提 (Assumptions)**: `HandTileRoi` 维持 `< 0.05 ms`；各硬件路径经实机 `/api/shader-isa` 实证零寄存器溢出。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `Stage 2 uLightHistory` 落地后若 1440p 实测 `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`，或 Nsight/RGP 实测 `micro_quad_raster` 在 `8×4` SSBO 下 L2 扇区浪费 `> 15%`，则触发混合光栅或 `R64_UINT` 重审。

### [DEC-20261207-02] `VisBuffer64` `revZ24 + 40-bit Payload` 寻址、误差分片续槽与 Larrabee 32-bit SoA 零原子铁律
- **定案结论 (Decision)**: `VisBuffer64` 固定为 `[63:40] = revZ24` + `[39:0] = 2b stream + 22b ABI ownerSlot (4.19M，与运行时常驻预算解耦) + 16b localIndex (65k)`：标准 `<= 65,535`-quad 段保持 `1:1` 段槽映射，仅当密集 Mod/微雕段 Stream-1 越过 `65,535` 面时允许纯 CPU **误差分片续接 `ownerSlot` 切片**（`Slice 0 = Stream 0 + B0/B1 hull`，`Slice 1..K = B2/B3 micro-detail` 共享 `sectionCoord`/`lightGridSlot`/`packedModifyStamps` 且 `Slice >= 1` 置 `voxelQuadCount=0`，`0` GPU 着色器/`VisBuffer64` ABI 改动且 `0` 丢面）；辅以 `2-bit` Stream-1 `depthBiasTier` + `FACE_INSET >= 0.005m` 抑制高空 `revZ24` 共面贴花 Z-fighting；`raster_larrabee` 永久死守 **0 原子 32-bit SoA**（规避 `GP104` `ATOMS.CAST.SPIN.64` 自旋环与 64-bit LDS 2-way Bank 冲突），硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池经 Subgroup 寄存器预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 零额外显存、零 Shader/ABI 改动下解锁超远 Clipmap 视距与高密微雕无损容纳，并维持全速 32-bit LDS 吞吐与 `0/0` Spill。
- **成立前提 (Assumptions)**: Reversed-Z 24-bit 浮点深度（相对精度 `7.6e-6`）配合 `2-bit depthBiasTier` + `FACE_INSET >= 0.005m` 在 128–256 区块高空/远景下具备充足共面裕度。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `P3 world_streaming_lod_v4` 在 128–256 区块远景掠射角或 `Y=400` 俯视实测仍出现 `revZ24` 肉眼可见 Z-fighting，或计入续接切片后并发 `ownerSlot` 需求超过 `4,194,304` 时触发重审。

### [DEC-20261207-04] 单一 `CanvasSurface` 窄腰与 $O(N)$ 有界编译期图层栈（Photoshop 组合架构）
- **定案结论 (Decision)**: `Stage 3` 将 `Stream 0`、`Stream 1/2`、`HandTileRoi` 与 `<0.1%` `FallbackSurfaceAdapter` 封装于引擎解码头后，统一输出单一 `CanvasSurface`（`1× uint32` 双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE`（`IShadingOperator`），配对 `TRANSLUCENT_SURFACE_SHADE`（`ITranslucentOperator` + 活性门控 `0 B` 消除的 `opaque_scene_color/depth` 水体折射与 Beer-Lambert 厚度）；由 `DriverIsaMetrics` 执行 `DIRECT_FUSED (<= 64/96 VGPR && LocalMem == 0 B)` / `SPLIT_GBUFFER` 二元门控，暴露 12–16 步跨级联 `voxelcConeTraceShadow` / `Irradiance` / `Specular`，并将 Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语后置入 Post-Core 突破池。
- **核心取舍 (Why & Rejected Alternatives)**: 将特征组合从 $2^N$ PSO 爆炸线性化为 $O(N)$，消灭双套光影包开发负担，同时严禁向光影包直接导出 `common.material_eval` 内部实现（仅在 `voxelc_api.slang` 暴露窄门面 `voxelcSampleMaterial` / `voxelcSampleHeight`）。
- **成立前提 (Assumptions)**: Slang SSA/DCE 可在 `<= 2` 套拓扑内裁剪未用字段；3D TMU 锥追在 12–16 步内满足远山软阴影与水面反射需求。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 单光影包冷编译 `> 3.0 s`、有效 `VkPipeline` 变体 `> 16`、或 `DIRECT_FUSED` 越过架构 `64/96` VGPR 悬崖未自动回退 `SPLIT_GBUFFER` 时触发重审。

### [DEC-20261207-06] 同代异构芯片五级分级路由（细粒度硬件加速探针 ∩ 芯片簇级 Profile 级联）
- **定案结论 (Decision)**: 维持 3 个实接 `BackendProfile`（`BASELINE_SSBO`、`IMR_SSBO_MINMAX`、`IMR_SSBO_MODERN_FP16`），严禁仅凭世代名推断指令吞吐；统一采用“Vulkan 细粒度硬件加速探针（`4x8BitPacked`、`cooperativeMatrix`、`rayQuery`）∩ `GpuProfileRegistry` 五级 JSON 级联（`default -> tier -> vendor -> arch -> chip`）”区分同代异构核心（如 `GP104 sm_61` vs `GP100 sm_60`、`TU116` vs `TU106`）。
- **核心取舍 (Why & Rejected Alternatives)**: 防止 `IMR_DISCRETE` 误判 `fastHalf` 与驱动软件模拟伪加速，同时避免维护数百张 PCI-ID 硬编码表。
- **成立前提 (Assumptions)**: 吞吐率悬崖可由 `< 12` 个芯片簇 JSON 结合 Vulkan 1.2+ 属性探针精确覆盖。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `/gpu_profiles/chip_*.json` 超过 `12` 个，或 Vulkan 属性无法区分同簇内致命吞吐悬崖导致选错 Profile 时，触发启动微基准自检（Micro-Benchmark Probe）重审。

### [DEC-20261208-02] 元工具冻结延续、画布优先活跃队列（`P3 -> P3.5 -> Stage 2 -> Stage 3`）、冷路径 LOD 观测与 Stage 3 LabPBR 预留
- **定案结论 (Decision)**: 延续元工具功能扩张冻结（`P6` 科研裁判台冻结至 `P3` 通关），当前活跃路线锁定为：**`P3`（`world_streaming_lod_v4_20261203`：Phase 0 抽离 `SectionResidencyCoordinator` 与基于 `EngineGraphResource.bySet0Binding` + `~35L` `enum Set2Binding` + 无 `default` 穷尽 `switch` 的零包装描述符表（严禁重复 `List<Set0Entry>` 与 `src/main` 正则解析 Slang）、`VoxelSectionSnapshot` 携带 `18^3` `±1` 含对角邻域 halo、`BlockStateDescriptorTable.requiresFrapiEmit`）`-> P3.5`（`frapi_ctm_hybrid_and_stream1_tier_a_20261208`：基于 `P3` COW 快照实现 Continuity FRAPI、仅烘焙期已晋升精灵赋 `materialId>0`、解耦 `raster_larrabee:174` `bakedLight` 与 `MacroMask`、P3.5 按 `[DEC-20261208-03]` 拆分 3 文件 `RASTER_MICRO_CUTOUT` 间接队列压低 Setup 寄存器并解锁微面 Tier-A）`-> Stage 2 -> Stage 3`**；豁免零新端点、零热路径 VGPR（`dispatchesTranslucent=false`，仅冷路径 `DEBUG_BLIT` + `xray` `LodProbe`）的 `P3` `GEOMETRY_LOD id=12` 观测；LabPBR 严禁放入 `P3.5`，锁定在 `Stage 3`（冻结 `32B MaterialEntry`/`24B MaterialVariant`，预留变体级冷表 `uMaterialVariantPbr[] [8B]` + `Set 2 [3..4]` + `kEnablePbrMaps`，`_n` 线性 `BC7_UNORM` 3D 归一化 Mip，`_s` 保护 `[230..255]` 金属枚举与 `A=255` 零发光哨兵的无混叠 Mip，Pack-0 下 **0 编码 / 0 VRAM / 0 VGPR**）。
- **核心取舍 (Why & Rejected Alternatives)**: 避免在即将被 `P3` 删除的 `RenderSectionRegion` 上重复建设，将 PBR 贴图与解耦延迟至独立管线阶段，防止在无 PBR 管线时强载数千张纹理炸穿 `64/64` VGPR 与 8GB 显存。
- **成立前提 (Assumptions)**: `P3` `LOD 1..5` 代理体素走 Stream 0（已 Tier-A）不依赖 Stream 1 Tier-A；冷路径 `DEBUG_BLIT` 对正式着色 PSO 保持 `0` VGPR 增量。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `P3` 通过“128 区块鞘翅飞行 10 分钟 0 丢块、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`”生死门后自动解除 `P6` 冻结；若 `DEBUG_BLIT` `ptxas > 76` / 出现 Spill、或 `P3` `18^3` 快照无法覆盖 Continuity 对角连接查询时立即重审。

### [DEC-20261208-03] 枚举原始表范式推广、三域光学耦合与 `P3 -> P3.5` 多 Mod 百倍无损拓扑契约
- **定案结论 (Decision)**: **(1) `[DEC-20261208-01]` 枚举原始表范式推广（闭合域 $|K|\le 64$ vs 无界域 $|K|\to\infty$）与 `P3` `FR-0` 零膨胀配置脊柱**：严禁手写 `JsonDom`（`voxelc-api` 保持纯 JDK 25 零 JSON 类；边缘层 `voxelc-adapter/texture/core` 直接复用现成 `Gson`，物理删除 `MiniJsonParser`、`TerrainConfig`、`VoxelCOptions`，零兼容壳且 `voxelc-core` `0` `Files.*` 磁盘 I/O）、严禁 `Map<String,Object>` 配置层/25 字段 `Builder`/跨文件重复字符串 `switch`、严禁在 `P3` 提前造 `Stage 3` `ShaderPack*`/`ClampedField` 盆景。在 `voxelc-api` 定义 `enum ConfigKey`（`~22` 项 $\ll 64$：`apiKey`, 可空 `jsonPath`, `Kind`, `def/min/maxBits`, `ReloadImpact`, `byte layerMask` `[BUILTIN < SOLVER < PACK < CURATOR < USER < JVM < SESSION]`, `minExclusive`，删重复 `texLodScale`）+ `ConfigTable`（`int[COUNT]` `-0.0f->+0.0f` 规范化原始位 + `long presentMask/clampedMask` + `byte[COUNT] sourceLayer` + 6 行位异或 `diffImpact`）：调试键 `jsonPath=null` 且 `POST /api/config` 仅写 `SESSION` 层（`voxelc-agent` `RuntimeConfigSchema` 遍历 `ConfigKey` 瘦身 `~290L` 并以原始 `int[]` 跨 `ControlHostBridge`）；材质包 `PACK` 位（单热调文件 `assets/voxelc/lod.json`，`0` `.ktx2` 重编码）仅开放 `{sampler.mipLodBias, microLod.scale, clipmapLod.scale}` 封死显存/线程劫持；损坏 `client.json` 先备份 `.bak` 禁抹零；末尾经 `Vulkan 硬件上限 ∩ 激活光影正确性不变量` 硬钳制（明示 `clampedMask`）；闭合域（`SizeClassSlabAllocator` 11 档 `long` 位集、`ClipmapLodManager` 6 级数组、`BlockStateFlagBit`/`SectionMetaFlagBit`）一律走枚举序号原始表，无界域（`texture_rules.json` 通配符、`blockTags`、数万 `BlockState`）仅在重载期经 `Gson` 一次性编译进 `int blockStateId` 扁平原始 SoA（`BlockStateDescriptorTable`）。**(2) 三域光学耦合、`P3` 超远景/高空不光秃与 `P3.5` 百倍拓扑收口（`Option A + A2`）**：`LodParameterSolver` 将材质 Mipmap、Cutout/半透明 Micro-LOD 与 `P3` Clipmap (`LOD 0..5`) 统一于物理屏幕焦距标尺 $f_y = \frac{1}{2}H|P_{11}|$ + 主感知误差 $\epsilon_{\text{px}}$ 与正交域倍率 $(k_{\text{tex}}, k_{\text{micro}}, k_{\text{macro}})$ 并修复 `blit_voxel.slang:162` `+L` Mip 接缝；`P3` 采用 2D XZ 圆柱全高 Clipmap 环 + 地表钳制 `uClipmapVolume3D` `volCenterY[k]` + 各向异性 Beer-Lambert 树冠/竖直连续柱保活 + 地表植被/薄贴花 `|V_y|` 顶面染色 + `lightEmission >= 4` 最小 `1 px` 能量守恒保活 + `>65m` 静态 BE 代理盒（`P3` 期间保留 Stream-1 V3 回退零退化）；`P3.5` 合并唯一一次 `.ktx2` 版本升级（仅由 `albedo.a==0` 驱动 JFA 边缘外扩，严禁污染 `_n.a/_s.a`、`texture_rules.json` `getResourceStack` `Gson` `deepMerge`、贴花禁 Castaño Alpha 放大、动画 `MacroMask` 取全帧并集、线性 `UNORM` 协商），在 `18^3` COW 快照上落地 `2.2 KB` L1 $O(n)$ `18^3` SWAR 空气漫水 + `<=2/16m` `zMin` 浅浮雕剥离 + FRAPI 面哈希 LRU -> `p0..p3` $\epsilon_q$ 误差桶、`Shell 1` `packedMeta[15]` Early-Z 遮挡墙（`Shell 0` 永不固化，`#voxelc:disable_volumetric_cutout`）、`packedLight[8:1]` 静态 `greedySpan`、`A2`（`<0.35 px` 非发光纯 3D 细丝剔除，禁跨半透明层）、3 文件 `RASTER_MICRO_CUTOUT` 拆分与 `BLIT_GENERAL` 0-sidecar 清理，并**原地物理删除** `VanillaModelPrototypeScanner`、`CutoutSpriteMaskCache` 反射、$O(n^2)$ `QuadLodBaker`、`LodSlangTableGenerator` 等 V3 启发式及 `32 MiB` `uStaticGeneralLodSidecars`（`Set 0 [7]` 绑 `64B` 占位）。
- **核心取舍 (Why & Rejected Alternatives)**: 配置+`LodParameterSolver` 新增生产代码严控 `<= 450 LOC`（全库净负增长）、严禁 `Map<String,Object>` 动态配置层与材质包越权写性能/显存键；保持 `80B GeneralQuad` 冻结 ABI 零跨流霰弹枪重构，零岔路并入 `P3 -> P3.5`（拒绝单开前置配置轨、拒绝 `A1` 半透明污染水体折射、拒绝 `Stage 2` TAA 前随机抖动噪点），在净删 `~2.5k+` 行脆弱代码的同时达成 `100x–500x` 多 Mod 无损加速并死守 `Stage 3` `DIRECT_FUSED <= 64 VGPR`。
- **成立前提 (Assumptions)**: `ConfigKey <= 64` 枚举位集足够覆盖全部配置键且 `Gson` 仅驻留边缘加载器；`P3` 期间 `tuningParams.z` 传归一化 `(f_y/1028.3)/(epsNorm*kMicro)` 兼容现行米制表，待 `P3.5` 切为纯几何误差 $\epsilon_b^2$；`512x+` 冷编码期 Tier-B 流式限流防 8GB OOM。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 配置+`LodParameterSolver` 新增生产代码 `> 450 LOC`、出现 `Map<String,Object>` 动态配置层或材质包越权写性能/显存键、`P3/P3.5` 在 `Create + BOP + FramedBlocks + C&B` 128 区块 10 分钟鞘翅飞行或 `Y=400` 俯视下出现丢面/楼梯百叶窗破洞、`VisualDiffOracle` FLIP 超限、`QUAD_SETUP_GENERAL` `ptxas > 76`、`BLIT_GENERAL` 越 `64` VGPR、或调整 `lod.json` 误触发 `.ktx2` 重编码时立即重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
