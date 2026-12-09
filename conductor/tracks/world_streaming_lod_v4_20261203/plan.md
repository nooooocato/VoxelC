# Implementation Plan: Priority 3 — Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD (`0..5`), Toroidal `Sampler3D` Clipmap Volume & Async DMA Streaming (`v4`)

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

## Phase 4: 不光秃/高空防穿帮 `ClipmapLodManager`（`LOD 0..5`）、零热路径 VGPR `GEOMETRY_LOD` 视图、`.vclod` LZ4 缓存与 **128 区块飞行生死门** 签收
- [~] Task: 实现 **2D XZ 圆柱全高覆盖** `ClipmapLodManager`（由 `LodParameterSolver` 驱动环半径 $R_L$，3D 距离选级防高空卸载脚下大地）、光学不光秃 `MacroVoxelDownsampler`（各向异性 Beer-Lambert 树冠/竖直树干瀑布保活 + 麦田/花海/高草/薄贴花地表顶面染色 + `lightEmission >= 4` 夜晚村庄发光汇入 + 双层草侧群系合成）、冷路径 `DebugViewMode.GEOMETRY_LOD (id=12)` + `VoxelCDebugCli xray` `lodProbe.clipmapLod`（对热路径 PSO 保持 `0` VGPR 增量）及带 `onWorldUnload`/退服强制刷盘的 `.vclod` LZ4 缓存，并在 GTX 1070 完成 **128 区块（含 `Y=400` 高空俯视）10 分钟鞘翅飞行 `0` 丢块、远景林草不光秃、配置重启持久化、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`** 终审签收
  - [ ] **清零 `P3.1` 时序示波器实机抓获的 3 项 P0 缺陷并打绿 `e2a-run`**：(1) `RD>=10` + 25 个 3D 材质包下 `VmaRegionArena.allocatePoolWithEviction -> ChunkResidencyTable.markEvictedFromArena -> STATE_DIRTY` 无限驱逐↔重传活锁（复现：`.\gradlew :voxelc-adapter:runClientVvl "-Dvoxelc.automation=true" "-Dvoxelc.automation.renderDistance=16"`）；(2) `360°/s` 旋转扫屏 1 帧边缘区块破洞（`terrain_overlook` `probe --frames 32 --yaw-rate 6`，右下角 `16×16` 水体区块单帧消失露出海底，证据 `overlook_sweep_360/anomaly_frame_002..004.png`）；(3) 直线/随机航向飞行 1 帧区块闪现/闪灭（`e2a-run --flight-seed 6617304162245883450`，丛林岛东缘第 8 帧区块闪现第 9 帧消失，证据 `e2a_fixed_flight/anomaly_frame_007..009.png`）
