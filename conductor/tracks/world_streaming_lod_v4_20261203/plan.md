# Implementation Plan: Priority 3 — Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD (`0..3`), Toroidal `Sampler3D` Clipmap Volume & Async DMA Streaming (`v4`)

## Phase 0: 反散弹前置接缝、`FrameResourceTable` 泛化配置表脊柱（边缘 `Gson`）与三域光学耦合 `LodParameterSolver`（`FR-0`） [checkpoint: 2b306b1]
*Goal: 从 `8077e3b` 干净基线出发，严守 `[DEC-20261208-01]` 枚举序号原始表铁律（新增生产代码严控 `<= 400L`、全库净删 `~ -700L`，严禁手搓 JSON 库、严禁 `Map<String,Object>` 动态层与 `Builder`、严禁 `voxelc-core` 磁盘 I/O 与 `Stage 3` `ShaderPack*` 盆景）：抽离区块驻留职责、落地 `~35L` `Set2Binding` 零包装描述符表、基于 `ConfigKey`/`ConfigTable` + 边缘 `Gson` 统一持久化配置，并打通 `(f_y, \epsilon_{px})` 三域光学标尺与 `blit_voxel` `+L` Mip 接缝修复。*

- [x] Task: 从 `GpuRenderSession` 抽离 `SectionResidencyCoordinator` + `GpuBindlessMaterialState`（瘦身回 `~600L`），并用 `EngineGraphResource.bySet0Binding` (`Set 0`) + `~35L` `enum Set2Binding` (`Set 2`) + `ReproBundleCodec` 无 `default` 穷尽 `switch` 建立零包装持久描述符表（严禁新建 `323L` `PersistentDescriptorSchema`，Slang 头文件正则断言严格放在 L1 `src/test`） 37effc6
- [x] Task: 落地 `FrameResourceTable` 泛化的统一配置表脊柱（`voxelc-api` 纯 JDK `ReloadImpact` + `enum ConfigKey` `~22` 项含 `byte layerMask` `[BUILTIN..SESSION]` + `ConfigTable` `int[COUNT]` 原始数组与 6 行位异或 `diffImpact`；`voxelc-agent` `RuntimeConfigSchema` 遍历 `ConfigKey` 瘦身 `~290L` 且 `POST /api/config` 仅写 `SESSION` 层；`voxelc-core` 纯内存 `ConfigResolver` + 5 序号 `VulkanCapabilityClamp` [`0` `Files.*`, `0` `ShaderPack*`]；`voxelc-adapter` `GsonConfigStore` 用 `~18L` `Gson` `JsonObject` `deepMerge` 处理 `lod.json`/`defaults.json`/`client.json` [损坏先备 `.bak`，`PACK` 仅限 3 个美术倍率键]，物理删除 `TerrainConfig`、`VoxelCOptions` 与 `voxelc-texture` `MiniJsonParser`） 7e931bd
- [x] Task: 实现无状态 `LodParameterSolver`（从 `ConfigTable` 原始位计算 $f_y = \frac{1}{2}H|P_{11}|$, $\epsilon_{\text{px}}$, $k_{\text{micro}}/k_{\text{macro}}/\text{mipLodBias}$ 及 `float[6]` 环半径 -> 写归一化增益入 `tuningParams.z`、接入 Stream-0 Tier-A `LiveTierAVulkanOps` `VkSampler` `mipLodBias`/`maxAnisotropy`），并修复 `blit_voxel.slang:160-166` 导数除 `2^L` 导致的 `-L` 级 Mip 跳变 9500890

## Phase 1: 64B `SectionMeta` V4（`22b/16b` 寻址 + `>65,535` 续接切片支持 + `worldFrame16` 修改戳）与双 PSO `LOD 0..5` 缩放 [checkpoint: 061dca6]
*Goal: 直接消费 Stage 1 的 40-bit `VisBuffer64`，原生支持 `>65,535` 面重度模组区块的 CPU 续接 `ownerSlot`（共享 `lightGridSlot`、`0` GPU ABI 改动），在 `VmaVulkanRuntime` 自举 `worldFrame16` 写入 `+28 packedModifyStamps`，打通 `1 << lod` 缩放、蓝噪声过渡与高空 `|V_y|` 植被顶面染色混合。*

- [x] Task: 落地 64B `SectionMetaLayout` V4（`LOD 0..7`、`worldFrame16 -> +28 packedModifyStamps`、24-bit `biomePaletteSlot`、CPU 误差分区续接 `ownerSlot` 链）与 `quad_setup*` / `blit_voxel` `LOD` 缩放、蓝噪声渐变及 `|V_y|` 俯视防隐形染色 061dca6
  - [x] 编写失败单测与 SPIR-V 契约测试：校验常规单槽 1:1 直存、`>65,535` 面多槽续接 `0` 丢面且不重复分配 `LightGrid`、`720p` vs `4K` 等像素误差、`0/0` spill、`Local Memory == 0 B` 与 `<= 64` VGPR 目标 061dca6

## Phase 2: `BlockStateDescriptorTable`、8GB 安全 `SizeClassSlabAllocator`（`<= 1.8 GiB`）、`Set 0 [18..19]` 双采样器 `ClipmapVolume3D` 与 `worldEpoch` 异步 DMA [checkpoint: 6d3ffcc]
*Goal: 保留零薄墙漏光的 `10: uLightGridWords` 近景光照，将 `Sampler3D`（`18=LINEAR` + `19=MAX` 共用 24 MiB 视图）100% 专供可动态太阳重照亮的环形 `ClipmapVolume3D`，并用带单队列别名与跨维度 `worldEpoch` 围栏的 `VulkanDevice.transferQueue()` 卸载上传。*

- [x] Task: 实现 `BlockStateDescriptorTable`（融合 `P2` `MacroMaskRegistry` `opaqueRatio`、完整 4-bit `lightEmission`、地表植被/薄贴花光学染色代理、静态 BE `>64m` / 玻璃 / 传送门代理元数据、`lodProxyMaterialId` 及供 `P3.5` O(1) 路由的 `requiresFrapiEmit` 布尔位）及解耦容量的 `SizeClassSlabAllocator` Arena V3（8GB 卡总预算严控 `<= 1.8 GiB`） dfa7727
- [x] Task: 落地 `Set 0 [18..19]` 环形 `ClipmapVolume3DManager`（`24 MiB` `R8G8B8A8_UNORM`，**地表高度区间钳制的 `volCenterY[k]` 防 `Y=400+` 高空悬空裁剪** + 整数 Section 环绕防边境之地抖动 + 1 纹素清零护城河 + 分摊式 `~0.03 ms` 太阳角变化重照亮）与 `AsyncTransferUploadDispatcher`（直取 Renderpearl `transferQueue()` + 单队列句柄别名守卫 + 跨维度传送门 `worldEpoch` / `timelineSemaphore` 围栏 + `VulkanSync2` QFOT） ac126ff
  - [x] 编写边境之地 `±30,000,000` 环绕精度测试与下界/主世界快速切维度 DMA 并发 VVL `0` 错误压力测试 ac126ff

## Phase 3: 无状态 `CameraView`、事件驱动 COW 世界流式调度、原版抑编保留与 `F10` 远景屏蔽 [checkpoint: ff12c3d]
*Goal: 根除飞行丢块与 500ms GC，同时防止误删 `SectionCompilerMixin` 抑编导致原版后台双份编译。*

- [x] Task: 参数化无状态 `CameraView` 遍历，落地 `ChunkResidencyTable` + `WorldStreamingScheduler` + 主线程微秒级 COW `PalettedContainer.copy()` `VoxelSectionSnapshot` 推送（**携带完整 `18×18×18` `±1` 含边角对角邻域 halo + 群系 + 光照**，为 `P3.5` Continuity CTM 预留零锁底座）；剥离 `SectionCompilerMixin` 寄生提取**但完整保留 `cir` 原版编译短路**（`OFF`/`F10` 恢复），并在 `F10` 差分模式下自动屏蔽 `LOD >= 1` 远景环 bc48d7c

## Phase 4: 标尺校准、系统性流式/LOD 重建（`LOD 0..3`）、`.vclod` v3 缓存与 **128 区块飞行生死门** 签收
*Goal: 按 `4.0 -> 4.5` 严格顺序一次性清零 7 项实机 LOD/流式根因与 `P3.1`（已归档于 `d3ad46da`，其中 `visBufferRing` 跨帧竞态已由 `fd3e08f9` 闭环并退役）抓获的 3 项 P0 缺陷。**防死循环铁律**：严禁在 `4.0` 完成前改动任何地形/LOD 代码；`4.1 ~ 4.4` 每次提交必须点名其归零的红灯指标并保持其余绿灯无回归。**熔断提示**：严禁预建 `Stage 3` `ShaderPack*`/LabPBR、严禁改动已冻结在 `799L` 的 `ClientCaptureService` 或重复修改 `visBufferRing`；若任一子步骤新增生产代码异常膨胀或产生新 `>= 800L` 文件，须先暂停向用户汇报。*

- [x] **Task 4.0（硬前置 — 标尺校准与语义视觉探针，严禁先改地形）** 49e71155
  - [x] 运行静态 `LOD 0` 无流式对照组，验证 `TemporalOscilloscope` 读出 `abaFlicker / rotationalHole / flash == 0 / 0 / 0`（若 `abaFlicker` 仍非零，先校准示波器阈值消除误报再进入 `4.1`） 49e71155
  - [x] 修复 `LiveGpuCheck`（`ConnectException` 必须返回非零退出码，禁止假绿退出 `0`） 49e71155
  - [x] 在 `voxelc-debug-core` 与 `ProbeCommand` 中落地 `T0` CPU 确定性不变量单测与 `B1–B3` 语义视觉/材质探针（**冻结 `ClientCaptureService` 于 `799L` 与 `RuntimeResourceStateTracker` 于 `784L`，严禁膨胀**），并在 `d3ad46da` 基线上全部跑出红灯：`T0`（`waterlogged=true` 树叶禁映水贴图且保留 `BIOME_TINTED`/`!FLUID`/`!TRANSLUCENT`、重载后绑定与描述符一致、`.vclod` v3 换包不串号、`CLIPMAP_MAX_LOD == 3` 单一真源）、`B1`（海面 `0↔1↔2` 跨环 `ΔY <= 0.01m` 与 `ΔE`）、`B2`（树叶饱和度 + `0` 水流动画 UV 帧跳变 + `+Y` 裸面/融合面亮度一致）、`B3`（染色玻璃 `130–150m` 跨距 `ΔE` 连续无跳变） 49e71155
- [x] **Task 4.1（单一真源封顶 `CLIPMAP_MAX_LOD = 3`）**：将 `ConfigKey.CLIPMAP_MAX_LOD` 全局统一为单一真源 `3`（`LOD 0..3`：`1m/2m/4m/8m` 对应 `16³/8³/4³/2³` 贪心子区块），同步对齐 `LodParameterSolver`、`ClipmapLodManager`、`MacroVoxelDownsampler`、`DebugViewMode.GEOMETRY_LOD` 与 `xray`，物理删除 `lod == 5` `512m` 特殊分支与 `LOD 4` 单体塌缩路径，清零 `target(5) != resident(4)` 无限抖动（打绿 `T0` 封顶不变量） 73de42c1
- [x] **Task 4.2（材质管线 DAG、3 处水淹树叶止血与 `.vclod` v3 稳定调色板）** df11947e
  - [x] 翻转 `VoxelCClientRuntime` 资源重载顺序：先执行 `#4`（`TierATextureCoordinator` 清空 `materialBindingsByKey` 并重建绑定），再执行 `#3`（`resourcePackAssets.reload()` + `BlockStateDescriptorBaker` 烘焙） df11947e
  - [x] 落地 3 处水淹树叶止血：(1) `BlockMaterialRegistry` 仅对 `instanceof LiquidBlock` 走 `fluidModelSet`（返回 `TINT_WATER`）；(2) `BlockStateDescriptorBaker` 仅对纯流体打 `FLUID`/`TRANSLUCENT` 标志并保留树叶 `BIOME_TINTED`；(3) `ProxyMatKey` 纳入 `waterlogged` 并在面代理查询时规范化 `WATERLOGGED=false` df11947e
  - [x] 升级 `VclodCodec.FORMAT_VERSION = 3`：废弃裸运行时 `materialId` 序列化，改存稳定 `(spriteKey, faceRole)` 调色板 + 资源包哈希校验，预留 `QuadData.word1[21:18]`（`topDrop4`），并保留 `onWorldUnload`/退服确定性刷盘（打绿 `T0` 与 `B2` 树叶贴图/零水流动画） df11947e
- [x] **Task 4.3（流式容量解锁、驱逐迟滞背压、COW `N+3` Arena 与旋转边缘守卫 — 清零 `P3.1` 抓获的 3 项 P0 缺陷）** af6d6dd8
  - [x] 将 `AdaptiveParameterSolver` 写入 `LAYER_SOLVER` 并破除 `GpuRenderSession` 硬夹断：扩容至 `16M` Stream-0、`4M` Stream-1、**`262,144` Section 槽位（同步 `ConfigKey`/`VmaVulkanRuntime`/`ViewportSizing`）**、**`131,072` `BiomePalette` 槽位且 `BackgroundSectionPacker` 跳过无染色区块（`effectiveCount <= 1`）**，全套预算维持 `~765 MiB << 1.8 GiB` af6d6dd8
  - [x] 根除 `RD>=10` + 25 3D 包无限驱逐活锁：`ChunkResidencyTable.markEvictedFromArena` 严禁直接置 `STATE_DIRTY`，改切 **`STATE_PRESSURE_EVICTED`** 并引入施密特触发迟滞背压（`85%` 停止新上传准入 / `75%` 恢复，优先驱逐最远视锥外 `LOD >= 1`，禁驱逐近 `>= 180` 帧或视锥内热块） af6d6dd8
  - [x] 根除飞行单帧闪块：区块更新/换级采用 COW 分配新 `ownerSlot`，旧 `ownerSlot`/几何 Slab/`LightGrid`/`BiomePalette` 整体进入 **`DeferredArenaFreeRing` 延迟至 `frameIndex + 3` 释放**；`VmaVulkanRuntime` 无条件 3-slot 缓冲 `SECTION_ORDER`（`192 KiB`，修复非 ReBAR GP104 单缓冲撕裂）；全空区块写 `STATE_RESIDENT_EMPTY` 墓碑（打绿 `e2a_fixed_flight` / `randomFlight` `abaFlicker == 0`） af6d6dd8
  - [x] 根除 `360°/s` 单帧边缘破洞：删除 `SectionResidencyCoordinator` 视锥外 `>16` 区块 `1s` 立即驱逐；`WorldStreamingScheduler` 引入视锥 + 角速度（`|omega| > 30°/s`）优先级；`SectionVisibilityTraverser` BFS 视锥外扩 `+16m` 且在 `|omega| > 45°/s` 时绕过 `lod==0 && chebXz<=32` 跳剪；Phase-1 Hi-Z 通过 `ConstantBuffer` 传 `prevCamRelViewProj`（`LDC` 零额外 SSBO）加屏幕预裁剪边缘守卫（`minPx < 0 || maxPx >= W/H -> visible`）并在 `dot(currFwd, prevFwd) < cos(15°)` 时绕过 Hi-Z（**严禁在 `VulkanRenderGraphCommandSink` 清零 Bin-1 `tileCounts`**，打绿 `overlook_sweep_360` `rotationalHole == 0`） af6d6dd8
- [x] **Task 4.4（几何与光学重建 — 拆类、贪心子区块、三着色器 `topDrop4`、水/玻璃与真实 `meanLuma` 植被混合）** 1b4a6c46
  - [x] 按职责拆分 `891L` `MacroVoxelDownsampler` -> `MacroCellAggregator`（光学/体素聚合，`<= 250L`）+ `MacroSectionMesher`（`LOD 1..3` 全级贪心合并与 `QuadData` 发射，`<= 250L`），彻底消除整段单体大块与高空穿帮 1b4a6c46
  - [x] 在 **`quad_setup.slang`**（合并 `uQuads[idx]` 为单次 `LDG.E.64` `uint2` 消除重复 `word1` 读取，仅 `sectionLod > 0u` 启用）、**`blit_voxel.slang`** 与 **`debug_blit.slang`**（同步补齐 `SECTION_BOUNDARY` `lodScale`）三处统一落地 `QuadData.word1[21:18]` `topDrop4`（`topDrop3 = word1[20:18] ∈ [0..7]` + `fluidInset = word1[21]` `-0.125m` -> 水顶面精确对齐 `62.875000m`，`0` 额外 VGPR） 1b4a6c46
  - [x] 100% 物理删除 `translucent_to_opaque` / `solidifyPreblend` / `brightSkyBase`（`default.json`、`cutout_lod.slang`、`general_shading.slang`），对 `glass_inner` 边界切换做邻居驻留延迟；`LOD 1` 走 Stream-1 贪心半透明水/玻璃片（`1–4` 面/段），`LOD 2..3` 走 Stream-0 `topDrop4` + CPU Beer-Lambert 水柱吸收 + `ao = 1.0` + 暴露顶面天光钳制 + `MAT_CLASS_WATER`（打绿 `B1` 与 `B3`） 1b4a6c46
  - [x] `BlockStateDescriptorBaker` 为所有 `BIOME_TINTED` 精灵烘焙真实 `meanLuma`（删除 `0xE0E0E0` 硬编码）；`volumeAlbedo.a` 写入真实覆盖度 `w ∈ [0, 0.75]`（删除 `0xFF` 硬编码），`blit_voxel.slang` 改为细节保留微对比度混合；`fadePhase8` 蓝噪声仅限远地平线新块到达（`dist > 0.85 * R_max`）启用（打绿 `B2` 亮度/拼布一致性） 1b4a6c46
- [ ] **Task 4.5（128 区块终审签收 — Stage C Go/No-Go 门禁）**：验证冷路径 `DebugViewMode.GEOMETRY_LOD (id=12)` + `VoxelCDebugCli xray` `lodProbe.clipmapLod (0..3)` 零热路径 VGPR 增量；在 GTX 1070 跑通 `e2a-run` + `T0/B1–B3` **连续 3 次全绿**、4 书签目视复核，以及 **128 区块（含 `Y=400` 高空俯视）10 分钟鞘翅飞行 `0` 丢块、`0` 闪烁/破洞/活锁、`0` VVL / VMA 错误、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`、GP104 热 Pass `<= 64` VGPR / `Local Memory == 0 B`** 终审签收
