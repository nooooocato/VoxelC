# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Active Entries)**  
> - Every entry here is a **stage-bounded active decision**, NOT eternal dogma. Each entry MUST declare explicit **`成立前提 (Assumptions)`** and a concrete **`失效与重审触发器 (Kill-Switch / Revisit When)`**.  
> - Once a decision's Kill-Switch milestone/threshold is reached, it loses automatic binding force and must be re-evaluated, promoted to [architecture-paradigms.md](../architecture-paradigms.md) (+ CI guard), or retired into [archive/](./archive/).  
> - Purely track-local tactical choices belong in `conductor/tracks/<track_id>/spec.md` rather than here.  
> - **For Coding Agents**: Do NOT load files under `conductor/decisions/archive/` as active constraints.

---

## Active Decisions (`7 / 15`)

### [DEC-20261207-01] 坚守 MC 统一计算软光栅画布与真实硅片专用电路榨取路线
- **定案结论 (Decision)**: 留守 `MC 26.3 + Renderpearl` 统一 `VisBuffer64` 计算软光栅（地形、`HandTileRoi`、Stream 2，淘汰 `hand_fast_*`）；`Track 0` 清退 8 路未接线的 `R64_UINT`（`VisBufferImageR64`）与未启用的 `ILightGrid`/`OCCUPANCY_BITMAP` 池，固守 `8×4` 洗牌 `VisBufferSsbo`（`32 LSU/SM` 100% `256B` 合并 `LDG.E.64/STG.E.64` 且零争用 `GP104` `24 KB` TEX L1），全面压榨真实硅片：`ConstantBuffer`（`UBO` 1 周期 `LDC` 广播、`c[bank][off]` 折叠与 `VK_ACCESS_2_UNIFORM_READ_BIT` 屏障护卫）、只读 `NonWritable`（`LDG.E.CI`）与 Set-1 只读图像 `Sampler2D.Load`（`TLD.LZ`）、2 参数无返回 `RED.E` + `<=2` 轮 `VOTE.BALLOT` L2 原子剥离（禁用 `sm_70+` `WaveMatch`）、热循环零 64b 乘 / 32b `%`、近景 `LOD 0` 平滑光照保留零漏光 `uLightGridWords`（`Set 0 binding 10`，`NonWritable -> LDG.E.CI` + Stage 1 远景 1-tap + Stage 2 `4B/px uLightHistory` 1-tap 2D TMU，避免 1-block 薄墙 3D 三线性阳光泄漏并省下 8GB VRAM），而 `Sampler3D` + `samplerFilterMinmax`（`Set 0 bindings 18..19`：`LINEAR` + `MAX` 共享同一 `24 MiB` `R8G8B8A8_UNORM` 图像视图）100% 专供 `P5` 环形 `uClipmapVolume3D`、`BC1–BC7` 硬件解压、`IPackedMath` `4x8BitPacked` `DP4A`（`OpSDot`/`OpSUDot`，封禁软件模拟 `16Bit` `DP2A`）、Renderpearl `VulkanDevice.transferQueue()`（`QueueFamily 1` 双 DMA 引擎 + 单队列句柄别名守卫）、轴对齐求交与全仓 **`Local Memory == 0 B`** 硬 CI 门禁。
- **核心取舍 (Why & Rejected Alternatives)**: 保住手/实体/地形 100% 同源无接缝画质与单套光影，避免新建图形 MDI 管线或双套着色器；同时拒绝维持关闭 TMU/`LDC`/`LDG.CI`、滥用 `RW*` 与 64b/32b 乘除及 CAS 自旋的低效路径。
- **成立前提 (Assumptions)**: 宿主具备 Vulkan 1.2+ Graphics/Swapchain 队列与桌面级 GPU；`HandTileRoi`（`<15%` 屏幕 L2 驻留）将手部压缩至 `~0.03–0.05 ms`；各硬件单元均经 `nvoglv64`/驱动 ISA 实证无伪加速。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `Stage 1` + `Stage 2 uLightHistory` 落地后若 1440p 实测 `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`，或 Nsight/RGP 实测 `micro_quad_raster` 在 `8×4` SSBO 下 L2 扇区浪费 `> 15%`，则分别自动触发硬件混合光栅或 `R64_UINT` 图像路径重审。

### [DEC-20261207-02] VisBuffer64 升级 revZ24 + 40-bit Payload 并死守 Larrabee 32-bit SoA 零原子
- **定案结论 (Decision)**: `VisBuffer64` 升级为 `[63:40] = revZ24 (asuint(clamp(revZ,0,1)) >> 6)` + `[39:0] = 2b stream + 22b ownerSlot (4.19M) + 16b localIndex (65k)`（`16B TileMeta` 尺寸不变，`payloadLo32` 存 `word3`、`payloadHi8` 存 `word0[31:24]`），废止 `17b/13b` 挤压与 CPU 多槽拆分；清退死宏 `USE_SHARED_INT64_ATOMICS`，`raster_larrabee`（`2×2` 棋盘无交叠 Warp 归属）永久死守 **0 原子 32-bit SoA**（`g_TileDepth = (revZ24 << 8) | payloadHi8`、`g_TilePrim = payloadLo32`，Early-Z 上界打包为 `((asuint(maxNdcZ)>>6)<<8)|0xFF`），彻底规避 `GP104` `ATOMS.CAST.SPIN.64` 自旋环与 64-bit LDS 2-way Bank 冲突；硬件 `ATOMS.CAS.64`（`shaderSharedInt64Atomics`）仅限 `Stage 3` 经 Subgroup 寄存器预归约后仍发生跨 Lane 碰撞的 Tile-LDS Scatter 微原语（且受限于 `<= 24 KB/WG`，严守 `96 KB/SM` 中 Vulkan `48 KB/WG` 硬顶）。
- **核心取舍 (Why & Rejected Alternatives)**: 零额外显存/LDS 突破 `14-bit` 视距死锁并消除 `131,072` 槽位溢出；同时否决在无碰撞的 `raster_larrabee` 引入 64-bit LDS 原子的伪优化，保住 `0/0` Spill 与全速 32-bit LDS 吞吐。
- **成立前提 (Assumptions)**: Reversed-Z `[0, 1]` 下 24-bit 浮点深度（`7e+17m`，相对精度 `7.6e-6`）较共面偏移（`5e-4`）具 `>60×` 裕度；`raster_larrabee` 棋盘分片在 Warp 内保持写地址严格互斥。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `stage1` / `world_streaming_lod_v4` 在 128–256 区块远景掠射角实测出现 `revZ24` 肉眼可见 Z-fighting，或单视口并发驻留段需求超过 `4,194,304` 槽时自动触发重审。

### [DEC-20261207-03] 元工具冻结令与“画布优先”5-Track 路线图倒转
- **定案结论 (Decision)**: 立即冻结 Agent/Debug 元工具功能扩张（废止 `P0.5 human_ai_copilot_ab_hotswap_20261207`；将 `P6 rendering_research_workbench_p6_20261207` 剥离 `P0.5` 耦合后延后至随机 GI/TSR 阶段按需启用）；无需推倒重写引擎，核心路线图重排为：`#1 Stage 1 -> #2 P4 (KTX2/BCn) -> #3 P5 (Slab Arena + Clipmap LOD 0..5 + ClipmapVolume3D Sampler3D + Async DMA) -> #4 Stage 2 -> #5 Stage 3`。
- **核心取舍 (Why & Rejected Alternatives)**: 扭转“41.6% 运行时 Java 造显微镜工具却任由世界流丢块、`voxelc-texture` 仅 19 行空桩”的路线倒置，以最小改动盘活现有 5 份高质量 Track 设计，优先交付无瑕基础画布。
- **成立前提 (Assumptions)**: 现有 `P0` `VoxelCDebugCli`（像素 X-Ray、`VisualDiffOracle`、`/api/shader-isa`、`.voxelc-repro`）与本地 `.venv` 临时脚本足以支撑 `#1–#5` 确定性画布与图层底座研发。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `#1 Stage 1`、`#2 P4`、`#3 P5` 全部闭环并通过“128 区块鞘翅飞行 10 分钟 0 丢块、0 显存碎片、1440p `1% Low >= 60 FPS`”生死门后，解除 `P6` 科研裁判台冻结。

### [DEC-20261207-04] 单一 CanvasSurface 窄腰与 O(N) 有界编译期图层栈（Photoshop 组合架构）
- **定案结论 (Decision)**: 上半场 `VisBuffer64` 软光栅微内核封死，将 `Stream 0`、`Stream 1/2` 与 `<0.1%` 特殊原版兜底（`FallbackSurfaceAdapter` 包装 `SEED_VANILLA_SOLID`）隐藏于引擎内部解码头，统一汇聚为单一 `CanvasSurface`（打包双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE` 的单套 Slang `IShadingOperator` 图层栈，并配对 `TRANSLUCENT_SURFACE_SHADE`（`ITranslucentOperator` + 活性门控 `0 B` 消除的 `opaque_scene_color/depth` 水体折射与 Beer-Lambert 厚度）；保留 `Stage 3` 经 `DriverIsaMetrics` 一次性门控的 `DIRECT_FUSED (<= 64 VGPR)` / `SPLIT_GBUFFER` 二元切分与纯逐像素后处理融合，暴露非网格、非 DDA 的 12–16 tap 级联跳层 `voxelcConeTraceShadow` + `voxelcConeTraceSpecular`；将 Tile-LDS SDF 倒角与经 Subgroup 预归约的 `ATOMS.CAS.64` 多层体积微原语干净移入 **Post-Core Breakthrough Pool #1**（激活 Pool #1 时仍严格受 `[DEC-20261207-02]` 的 `ATOMS.CAS.64` 约束）。
- **核心取舍 (Why & Rejected Alternatives)**: 将自由特征组合从 $2^N$ PSO 编译爆炸与 Uber-Kernel VGPR 雪崩线性化为 $O(N)$，既兑现“基础玩家 0 寄存器税、专业创作者强力叠加”的 Photoshop 体验，又彻底消灭双套光影体系与 `voxelc_api.slang` 绑定腐烂。
- **成立前提 (Assumptions)**: Slang SSA 内联与死代码消除可在 `<= 2` 套着色拓扑下消除未启用字段；硬件 `Sampler3D` Mipmap 锥追可在 12–16 次级联跳层采样内满足跨视距软阴影与镜面反射需求。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 若单光影包在 `RefuxSlangBackend` 冷编译耗时 `> 3.0 s`、生成的有效 `VkPipeline` 变体数 `> 16`、或 `DIRECT_FUSED` 实测越过目标架构 `64/96` VGPR 悬崖却未回退 `SPLIT_GBUFFER` 时立即触发重审。

### [DEC-20261207-05] 宿主纯数据薄缝守卫与零调用盆景清退（保留独立体素引擎种子）
- **定案结论 (Decision)**: 确立零 MC 依赖的 `voxelc-core`（Push-DTO + 原生 Vulkan 句柄 + `HeadlessVulkanContext`）为未来孵化独立体素渲染/游戏引擎的唯一真种子；在 `#3 P5` 与 `#5 Stage 3` 中清退 `voxelc-adapter` 内 0 生产调用的 `MinecraftHostWorldPort`/`MinecraftHostModelPort` 空壳与碰撞的旧版 `voxelc_api.slang` Set-0 声明，并补齐 `ChunkSectionsToRenderMixin` 对原版 `renderOit` 的拦截。
- **核心取舍 (Why & Rejected Alternatives)**: 终结 `architecture-paradigms.md §5` 特赦令掩护下的死代码盆景与上下文幻觉，用真实运行的 Headless Vulkan 内核替代空 Lambda 假多宿主接口，降低跨模块散弹修改税。
- **成立前提 (Assumptions)**: `voxelc-core` 当前对 `HostWorldPort`/`HostModelPort`/`HostClientPort` 保持 `0` import，且 `./gradlew gpuSmoke` 与 `.voxelc-repro` 可脱离 MC 独立验证全管线。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当正式立项接入第二个非-Minecraft 宿主（需跨宿主共享世界拉取/模型转换 SPI）时，基于已实战验证的 `voxelc-core` DTO 边界重新提炼最小多宿主接口。

### [DEC-20261207-06] 同代异构芯片分级路由（细粒度硬件加速探针 + 芯片簇级 Profile 级联）
- **定案结论 (Decision)**: 将 `BackendProfile` 精简为 3 个 100% 实接档（`BASELINE_SSBO`、`IMR_SSBO_MINMAX`、`IMR_SSBO_MODERN_FP16`），严禁仅凭架构世代名（如“Pascal”或“Turing”）粗暴推断指令吞吐；硬件特化路由统一采用“**Vulkan 细粒度硬件加速布尔探针**（如 `integerDotProduct4x8BitPacked*Accelerated`、`cooperativeMatrix`、`rayQuery`） **∩ `GpuProfileRegistry` 五级 JSON 级联（`default -> tier -> vendor -> arch -> chip`）**”双轴机制，显式区分同代异构核心（如 `GP100 sm_60` [2:1 FP16 / 无 DP4A / 默认 L1] vs `GP104 sm_61` [1:64 FP16 / 原生 DP4A / 默认 L2-only]，以及 `TU106` vs 无 Tensor/RT 的 `TU116`）。
- **核心取舍 (Why & Rejected Alternatives)**: 既消除 `CapabilityEvaluator` 把 `IMR_DISCRETE` 误判为 `fastHalf` 和 `2^N` Profile 枚举爆炸的隐患，又避免维护数百张显卡 PCI-ID 硬编码表或落入驱动软件模拟伪加速陷阱。
- **成立前提 (Assumptions)**: 同代芯片的指令集功能差异可通过 Vulkan 1.2+ `VkPhysicalDevice*Features/Properties` 精确探测，而吞吐率比例悬崖（如 `GP104` 1:64 FP16、各核心簇 `maxFusedShadingVgprs` 与缓存容量）可由轻量级 `chip` 簇 JSON（`<10` 个芯片簇配置文件）表达。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `/gpu_profiles/*.json` 芯片簇文件超过 `12` 个，或出现 Vulkan 设备属性/PCI 范围无法区分同芯片簇内致命吞吐率悬崖导致实机选错 Profile 时，触发微基准启动自检（Micro-Benchmark Probe）机制重审。

### [DEC-20261208-01] Agent-First 源码内 `javac` 穷尽表驱动句柄表 `FrameResourceTable` 与免落盘 Slang 内存表展开
- **定案结论 (Decision)**: 否决运行期 `Map<String,Object>` 动态注册表、向 `build/generated` 生成 Java/Slang 的 Gradle/`buildSrc`/APT 元工具、跨入 GPU 的 KV 参数袋与单体 Uber-UBO，以及单开重构 Track；改为通过 `#1 Stage 1` 前置短平快重构赛道 `exhaustive_frame_table_p0_20261208` 先行消灭 `FRAME_RING` 与 `GLOBAL_EXTERNAL` 的 7 层透传与 6 处重复 `switch`（0 行 `.slang` 与 GPU ABI 变更，避免与 Stage 1 重度 SASS 改动混入同一超大 PR）——Java 侧（**路径 B+**）在 `voxelc-core`（`dev.voxelc.core.vulkan.runtime` 包私有）引入按 `slotCount` 参数化的零分配原始数组表 `FrameResourceTable`（Stage 1 传 `EngineGraphResource.COUNT`，实现 `ResourceHandleTable` `int slot` 读取并将 `RuntimeResourceStateTracker` 元数据解耦为静态 `byte[]`，为 Stage 2/3 `prev_*` 与 `custom_colortex0..7` 冷路径 `RenderResourceRegistry` 顺延 `[COUNT..totalSlots-1]` 及 `Set 3` 留出零双轨切口），将 Ring 选择从 Adapter `GpuRenderSession` 收回 `VulkanFrameExecutor`（保障 World/Hand/`gpuSmoke`/`.voxelc-repro` 四路同源），并由 `FrameResourceTableFiller` 顶层**无 `default` 的 Java 25 `switch (EngineGraphResource)` 表达式**（按枚举顺序逐项显式填充或标记子帧 `absent(res)`/可选 `fallback`，禁按 `storageClass()` 分派、禁枚举构造器 lambda 防包环；同法将 `ExecutionParams` 10 布尔收敛为 `FramePassActivation` 对 `ComputePassId` 的无 `default` 穷尽 `switch` 表达式）经 C2 `tableswitch` 展开（`~0.05 µs/frame`、`0 B` 分配）；同步升级 `EngineGlobalDescriptorSet.dirtyMask` 为 `long`、`FrameUniforms` 折叠 3 重载并直写复用 `ByteBuffer`（清退每帧 `new Matrix4f`/`.clone()`/`duplicate()`）、`FrameFlagBit` 管控 `binAndDebug.z[15:3]`，并修复 `SpirvInspector`（`wc >= 4` 补采 `RowMajor/ColMajor`）及 L1 `ShaderStructLayoutParityTest` `std140` 零洞与矩阵主序断言；Slang/GPU 侧确立 `VirtualShaderOverlay` 纯内存编译前表格展开（沿用 `LodSlangTableGenerator` 先例）为 `#5 Stage 3` `IShadingOperator` 图层栈胶水的唯一展开路径。
- **核心取舍 (Why & Rejected Alternatives)**: 针对“AI Agent 主力开发、无 LSP、依赖 `rg` + `javac` 闭环”现实，拒绝 `build/generated` 代码生成（避免 `.gitignore` 致 `rg` 失明、误改产物死循环与撕裂 `F9` 热重载）及“精简成不校验偏移的跨语言魔法”幻想，换取：① `rg <ENUM_NAME>` 在 `src/` 真身内三点星型全命中；② 漏填资源或 Pass 时 `javac` 当场红灯阻断（配 L0 探针按名报出缺失槽位 + 读集位掩码防 `0L` `DEVICE_LOST`）；③ 多 Agent 并行开发零构造器/`switch` 撞车；④ 0% GPU 硅片税（保 1 周期 `LDC`、`<= 64/96 VGPR`、`Local Memory == 0 B`、`F9` 热重载零撕裂）。
- **成立前提 (Assumptions)**: 内置 `EngineGraphResource` 规模处于数十槽量级（`tableswitch` 单帧 `< 0.2 µs`）；主力研发以 CLI Agent（`rg` + `javac` + `fastTest/contractTest`）为主；内置 UBO 严格维持 `16B`（`vec4/uint4/float4x4`）行排布使 `std140 == std430`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: (a) `#3 P5` 过 128 区块飞行门禁后，若单 Track 内仍发生 `>= 2` 次 `FrameUniforms` Slang↔Java 偏移手写错位，则单独解冻评估“从 SPIR-V 反射单向生成并**提交入库 `src/`**（严禁入 `build/generated`）的 Java Offset 常量”；(b) 若 Stage 3 光影包动态图资源与内置槽合计突破 `64` 槽（超出 `long` 容量），则将 `populatedMask/requiredResourceMask` 升级为 `long[2]` 定长位集。
- **落地状态 (Delivery)**: 已由 `exhaustive_frame_table_p0_20261208` 全量交付（`FrameResourceTable`/`FrameResourceTableFiller`、`FramePassActivation`、`FrameFlagBit`、直写复用 `ByteBuffer` 的零分配 `FrameUniforms`、`SpirvInspector` `wc >= 4` `RowMajor`/`ColMajor` 修复、L1 `std140` 校验及 `ArchitectureBoundaryGuardTest` 守卫）；`stage1_tile_dispatch_and_blit_opt_20261206` 已于此前并入 `main` 并归档至 `conductor/archive/stage1_tile_dispatch_and_blit_opt_20261206/`。

<!-- Entry Schema (managed by voxelc-council scribe):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句核心决定，明确做什么、不做什么>
- **核心取舍 (Why & Rejected Alternatives)**: <当时为了保什么而牺牲了什么；为什么否决了备选方案>
- **成立前提 (Assumptions)**: <本决定赖以成立的当前项目/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体的 Track 节点、量化指标阈值或架构事件；一旦触发，本条自动进入可推翻状态>
-->
