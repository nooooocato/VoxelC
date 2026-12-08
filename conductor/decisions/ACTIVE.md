# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`5 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与真实硅片专用电路路线
- **定案结论 (Decision)**: 留守 `MC 26.3 + Renderpearl` 统一 `VisBuffer64` 计算软光栅（地形、`HandTileRoi`、Stream 2，`8×4` 合并 `VisBufferSsbo`）；全面锁定真实硅片电路：`ConstantBuffer`（1 周期 `LDC` + `VK_ACCESS_2_UNIFORM_READ_BIT`）、只读 `NonWritable`（`LDG.E.CI`）与 Set-1 只读图像 `Sampler2D.Load`（`TLD.LZ`）、2 参数 `RED.E` + `<=2` 轮 `VOTE.BALLOT`（禁 `sm_70+` `WaveMatch`）、热循环禁 64b 乘 / 32b `%`、近景 `LOD 0` 保留零薄墙漏光 `uLightGridWords` + Stage 2 `4B/px uLightHistory`、将 `Sampler3D` + `samplerFilterMinmax`（`Set 0 [18..19]` `LINEAR`+`MAX` 共用 `24 MiB` 视图）100% 专供 `P3` 环形 `uClipmapVolume3D`、`BC1–BC7` 硬件解压、`IPackedMath` `4x8BitPacked` `DP4A`（禁 `16Bit` `DP2A`）、Renderpearl `VulkanDevice.transferQueue()`（单队列句柄别名 + `worldEpoch` 围栏）与全仓 **`Local Memory == 0 B`** 硬门禁。
- **核心取舍 (Why & Rejected Alternatives)**: 保住手/实体/地形 100% 同源无接缝画质与单套光影，拒绝新建图形 MDI 双管线，同时根除关闭 TMU/`LDC`/`LDG.CI` 及编译器伪加速的低效路径。
- **成立前提 (Assumptions)**: `HandTileRoi` 维持 `< 0.05 ms`；各硬件路径经实机 `/api/shader-isa` 实证零寄存器溢出。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `Stage 2 uLightHistory` 落地后若 1440p 实测 `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`，或 Nsight/RGP 实测 `micro_quad_raster` 在 `8×4` SSBO 下 L2 扇区浪费 `> 15%`，则触发混合光栅或 `R64_UINT` 重审。

### [DEC-20261207-02] `VisBuffer64` `revZ24 + 40-bit Payload` 寻址与 Larrabee 32-bit SoA 零原子铁律
- **定案结论 (Decision)**: `VisBuffer64` 固定为 `[63:40] = revZ24` + `[39:0] = 2b stream + 22b ABI ownerSlot (4.19M，与运行时常驻预算解耦) + 16b localIndex (65k)`（1:1 段槽映射，禁拆槽）；`raster_larrabee` 永久死守 **0 原子 32-bit SoA**（规避 `GP104` `ATOMS.CAST.SPIN.64` 自旋环与 64-bit LDS 2-way Bank 冲突）；硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池经 Subgroup 寄存器预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 零额外显存解锁超远 Clipmap 视距并维持全速 32-bit LDS 吞吐与 `0/0` Spill。
- **成立前提 (Assumptions)**: Reversed-Z 24-bit 浮点深度（相对精度 `7.6e-6`）在 128–256 区块内具备充足共面裕度。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `P3 world_streaming_lod_v4` 在 128–256 区块远景掠射角实测出现 `revZ24` 肉眼可见 Z-fighting，或并发段槽需求超过 `4,194,304` 时触发重审。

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

### [DEC-20261208-02] 元工具冻结延续、画布优先活跃队列（`P2.1 -> P3 -> P3.5`）、双层冷路径 LOD 观测与 Stage 3 LabPBR 预留
- **定案结论 (Decision)**: *(吸收合并原 `[DEC-20261207-03]`)* 延续元工具功能扩张冻结（`P6` 科研裁判台冻结至 `P3` 通关），当前活跃路线锁定为：**`P2.1`（`p2_stabilization_and_mip_lod_20261208`：`PreparableReloadListener` + `index.txt` 先行免 PNG 解码热命中 + 上传后释放 `byte[]` + `UPDATE_AFTER_BIND` 布局安全扩容 + `>2,048` 层多池溢出 + `COLOR` `MUTABLE_FORMAT_BIT` + `GpuPassId` 双射）`-> P3`（`world_streaming_lod_v4`：Phase 0 抽离 `SectionResidencyCoordinator` 与声明式 `Set 0/2` 绑定表、`VoxelSectionSnapshot` 携带 `18^3` `±1` 含对角邻域 halo、`BlockStateDescriptorTable.requiresFrapiEmit`）`-> P3.5`（`frapi_ctm`：基于 `P3` COW 快照实现 Continuity FRAPI、仅烘焙期已晋升精灵赋 `materialId>0`、解耦 `raster_larrabee:174` `bakedLight` 与 `MacroMask`、不动 `72`-VGPR `quad_setup_general:172`）`-> Stage 2 -> Stage 3`**；豁免零新端点、零热路径 VGPR（`dispatchesTranslucent=false`，仅冷路径 `DEBUG_BLIT` + `xray` `LodProbe`）的两步领域观测（`P2.1` `TEXTURE_MIP_LOD id=11`、`P3` `GEOMETRY_LOD id=12`）；LabPBR 严禁放入 `P3.5`，锁定在 `Stage 3`（冻结 `32B MaterialEntry`/`24B MaterialVariant`，预留变体级冷表 `uMaterialVariantPbr[] [8B]` + `Set 2 [3..4]` + `kEnablePbrMaps`，`_n` 线性 `BC7_UNORM` 3D 归一化 Mip，`_s` 保护 `[230..255]` 金属枚举与 `A=255` 零发光哨兵的无混叠 Mip，Pack-0 下 **0 编码 / 0 VRAM / 0 VGPR**）。
- **核心取舍 (Why & Rejected Alternatives)**: 根除 72s 主线程白屏、6.7s 热启动全量 PNG 解码与 VVL 竞态，避免在即将被 `P3` 删除的 `RenderSectionRegion` 上将 ~10 个文件白写两遍，并防止无 PBR 管线时强载 `3,107` 张贴图炸穿 `64/64` VGPR 与 8GB 显存。
- **成立前提 (Assumptions)**: `P3` `LOD 1..5` 代理体素走 Stream 0（已 Tier-A）不依赖 Stream 1 Tier-A；冷路径 `DEBUG_BLIT` 对正式着色 PSO 保持 `0` VGPR 增量。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `P3` 通过“128 区块鞘翅飞行 10 分钟 0 丢块、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`”生死门后自动解除 `P6` 冻结；若 `P2.1` 热重载仍 `> 0.5 s`、`DEBUG_BLIT` `ptxas > 76` / 出现 Spill、或 `P3` `18^3` 快照无法覆盖 Continuity 对角连接查询时立即重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
