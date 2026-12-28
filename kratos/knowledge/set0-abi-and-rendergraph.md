---
verified: 2026-12-27
anchors: [voxelc-core/src/main/resources/assets/voxelc/shaders/common/frame_bindings.slang, voxelc-core/src/main/resources/assets/voxelc/shaders/common/v2_types.slang]
---

# Set 0 Binary ABI, RenderGraph & Preserved Staging Slots

## 1. 无空洞 `Set 0` 全局描述符契约（`SET0_BINDING_COUNT = 20`，`Stage 2` 扩至 `21`）
搭配 `Set 1` Push Descriptors（`PushDescriptorWriter[16]`）与 `Set 2` Bindless Textures：
- **`0..2`**（`ConstantBuffer<T>` `UNIFORM_BUFFER`）：`uFrame (336B)`、`uShading (80B)`、`uSkyCloud (320B)`。
- **`3..8`**：`uSectionOrder (3)`、`uDynamicGeneralQuads (4)`、`uQuads (5, Stream 0 8B)`、`uStaticGeneralQuads (6, Stream 1 80B)`、`uSectionVisibleBits (7, 1-bit/ownerSlot 异步可见性反馈)`、`uSectionMetas (8)`。
- **`9..15`**：`uMacroMaskWords (9)`、`uLightGridWords (10, NonWritable LDG.E.CI)`、`uBiomePalettes (11)`、`uMaterials (12)`、`uMaterialVariants (13)`、`uMacroMaskHeaders (14)`、`uDynamicAnimFrames (15)`。
- **`16..19`**：`uBlockAtlas (16)`、`uLightmap (17)`、`uClipmapVolume3D (18, LINEAR Sampler3D, 1×1×1 占位)`、`uClipmapVolume3DMax (19, MAX 归约采样器共享 ImageView)`。
- **`20`（`Stage 2` 预留）**：`uTemporal (176B ConstantBuffer<TemporalUniforms>)`。

## 2. `VisBuffer64` 与公共 API 冻结合同
- 统一 `8×4` 交错 `uint64_t` SSBO：`revZ24 + 40-bit VisPayload [22b ownerSlot | 16b localIndex]`，`0ULL` 为天空哨兵；严禁在任何 Pass 硬编码旧 `14b/16b` 或 `17b/13b` 移位掩码，全部经 `common/v2_types.slang` 辅助函数解码。
- `api/voxelc_api.slang` 直接导入 Set 0 / Set 2（`0` 个 Set-1 全局），以不透明 `struct VisPayload { uint lo32; uint hi8; }` 暴露稳定访问器。
- 所有 `std430`/`std140` 布局变更须同步通过 `ShaderDescriptorBindingParityTest` 与 `ShaderStructLayoutParityTest`。

## 3. 声明式 `RenderGraph` 与 `VulkanSync2` 单真相源
- 默认管线（World / 两阶段 SPD Hi-Z / Sky & Clouds / `HandTileRoi` 第一人称手）与光影包 Hook（`BEFORE` / `REPLACE` / `AFTER`）全部走同一套零分配 `RenderGraph` + `RenderGraphExecutor` + `Sync2BarrierEmitter` -> `VulkanSync2`（严禁双轨执行器）。
- 条件跳过 Pass 时，屏障与 Image Layout 必须对齐零分配扁平 `RuntimeResourceStateTracker`，绝不盲目索引静态 RAR 消元后的 `BarrierBatch`。

## 4. 合法保留的阶段预留槽（勿误删为死码）
- **光影包自定义与历史槽**：`RenderResourceRegistry`、`VmaGraphResourceAllocator`、`VmaVulkanRuntime.customTargetRegistry(...)`（`custom_colortex0..7` + 3 帧 `DeferredCloseQueue`）专为 `Stage 2` `prev_` 历史与 `Stage 3` `CanvasSurface` 保留。
- **Clipmap 3D 槽（`Set 0 [18..19]`）**：维持 `1×1×1` 占位直至 Stage 2/3 光影包声明 `usesClipmapConeTrace`。
- **地平线与 LOD 主干槽**：`ConfigKey.HORIZON_BACKEND_MODE`（`U3.5` `Stream 3` 预留）及 `C-0` 波次契约（`HorizonArenaPort`/`CutSetDelta`/`PackedNodeKey[56:55]`/`SectionMetaLayout[13:8]`/`BlockStateFlagBit < 36`）保持单测护航。
