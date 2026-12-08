# Implementation Plan: Priority 3 — Unified World Streaming, Size-Class Slab Arena V3, Clipmap Voxel LOD (`0..5`), Toroidal `Sampler3D` Clipmap Volume & Async DMA Streaming (`v4`)

## Phase 0: 反散弹前置接缝（`SectionResidencyCoordinator` 抽离与声明式 `Set 0 / Set 2` 绑定表，`FR-0`）
*Goal: 在不动 GPU 算法的前提下先把 `GpuRenderSession`（908 行）里的旧区块驻留职责拆出干净接缝，并建立单源声明式全局描述符绑定表，消除 `Set 0 [18..20]` 的 4 文件散弹同步。*

- [ ] Task: 从 `GpuRenderSession` 抽离 `SectionResidencyCoordinator`（将 `GpuRenderSession` 瘦身回 `~600L`），并在 `voxelc-core` 建立单源声明式 `Set 0 / Set 2` 绑定表（联通 `EngineGlobalDescriptorSet`、`DescriptorPlanBuilder`、`ReproBundleCodec` 与 L1 `frame_bindings.slang` 契约断言）

## Phase 1: 64B `SectionMeta` V4（1:1 `22b/16b` 无拆槽 + `worldFrame16` 修改戳自举）与双 PSO `LOD 0..5` 缩放
*Goal: 直接消费 Stage 1 的 40-bit `VisBuffer64`，在 `VmaVulkanRuntime` 自举 `worldFrame16` 写入 `+28 packedModifyStamps`（免除 Stage 2 重复改 Arena），打通 `1 << lod` 基向量缩放与蓝噪声过渡。*

- [ ] Task: 落地 64B `SectionMetaLayout` V4（`LOD 0..7`、`worldFrame16 -> +28 packedModifyStamps`、24-bit `biomePaletteSlot`）与 `quad_setup*` / `blit_voxel` `LOD` 缩放及蓝噪声跨环渐变
  - [ ] 编写失败单测与 SPIR-V 契约测试：校验超 `8,192`（至 `24,576+`）Quads 单槽 1:1 直存、`0/0` spill、`Local Memory == 0 B` 与 `<= 64` VGPR 目标

## Phase 2: `BlockStateDescriptorTable`、8GB 安全 `SizeClassSlabAllocator`（`<= 1.8 GiB`）、`Set 0 [18..19]` 双采样器 `ClipmapVolume3D` 与 `worldEpoch` 异步 DMA
*Goal: 保留零薄墙漏光的 `10: uLightGridWords` 近景光照，将 `Sampler3D`（`18=LINEAR` + `19=MAX` 共用 24 MiB 视图）100% 专供可动态太阳重照亮的环形 `ClipmapVolume3D`，并用带单队列别名与跨维度 `worldEpoch` 围栏的 `VulkanDevice.transferQueue()` 卸载上传。*

- [ ] Task: 实现 `BlockStateDescriptorTable`（融合 `P4` `MacroBlockMaskBaker` `opaqueRatio`、`lodProxyMaterialId` 及供 `P3.5` O(1) 路由的 `requiresFrapiEmit` 布尔位）及解耦容量的 `SizeClassSlabAllocator` Arena V3（8GB 卡总预算严控 `<= 1.8 GiB`）
- [ ] Task: 落地 `Set 0 [18..19]` 环形 `ClipmapVolume3DManager`（`24 MiB` `R8G8B8A8_UNORM`，整数 Section 环绕防边境之地抖动 + 1 纹素清零护城河 + 分摊式 `~0.03 ms` 太阳角变化重照亮）与 `AsyncTransferUploadDispatcher`（直取 Renderpearl `transferQueue()` + 单队列句柄别名守卫 + 跨维度传送门 `worldEpoch` / `timelineSemaphore` 围栏 + `VulkanSync2` QFOT）
  - [ ] 编写边境之地 `±30,000,000` 环绕精度测试与下界/主世界快速切维度 DMA 并发 VVL `0` 错误压力测试

## Phase 3: 无状态 `CameraView`、事件驱动 COW 世界流式调度、原版抑编保留与 `F10` 远景屏蔽
*Goal: 根除飞行丢块与 500ms GC，同时防止误删 `SectionCompilerMixin` 抑编导致原版后台双份编译。*

- [ ] Task: 参数化无状态 `CameraView` 遍历，落地 `ChunkResidencyTable` + `WorldStreamingScheduler` + 主线程微秒级 COW `PalettedContainer.copy()` `VoxelSectionSnapshot` 推送（**携带完整 `18×18×18` `±1` 含边角对角邻域 halo + 群系 + 光照**，为 `P3.5` Continuity CTM 预留零锁底座）；剥离 `SectionCompilerMixin` 寄生提取**但完整保留 `cir` 原版编译短路**（`OFF`/`F10` 恢复），并在 `F10` 差分模式下自动屏蔽 `LOD >= 1` 远景环

## Phase 4: `ClipmapLodManager`（`LOD 0..5`）、零热路径 VGPR `GEOMETRY_LOD` 视图、`.vclod` LZ4 缓存与 **128 区块飞行生死门** 签收
- [ ] Task: 实现 `ClipmapLodManager`、`MacroVoxelDownsampler`、冷路径 `DebugViewMode.GEOMETRY_LOD (id=12)` + `VoxelCDebugCli xray` `lodProbe.clipmapLod`（对热路径 PSO 保持 `0` VGPR 增量）及带 `onWorldUnload`/退服强制刷盘的 `.vclod` LZ4 缓存，并在 GTX 1070 完成 **128 区块 10 分钟鞘翅飞行 `0` 丢块、`<= 1.8 GiB` 显存、1440p `1% Low >= 60 FPS`** 终审签收
