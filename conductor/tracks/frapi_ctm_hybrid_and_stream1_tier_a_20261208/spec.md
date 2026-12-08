# Specification — FRAPI 混合流兼容（Continuity / 模组方块 CTM）与 Stream 1 Tier A 晋升

**Track ID:** `frapi_ctm_hybrid_and_stream1_tier_a_20261208`  
**Type:** Feature  
**Status:** Approved  
**Target Modules:** `voxelc-adapter`, `voxelc-core` (minimal shader/material contract support if needed), `voxelc-texture` (no breaking binary contract changes)

---

## 1. Overview & Motivation

在完成 `dual_tier_texture_contract_p0_20261204` 后，VoxelC 的 Stream 0 固体地形已全面运行在纯标准 `.ktx2` 预缓存 + `BC7_UNORM` Tier A 纹理数组上，且通过 Modrinth Maven 集成的 **EMF + ETF** 已使 `FreshAnimations` 实体骨骼动画与动态眼球在 Stream 2 下 100% 生效。

但当前仍存在四项影响高分辨率资源包与 Fabric 生态完整体验的核心缺口：
1. **Fabric Rendering API (`FRAPI`) 区块模型未接入：** `MinecraftSubchunkSource` 目前直接调用原版无邻域参数的 `BlockStateModel.collectParts()`，导致 **Continuity**（无缝玻璃、连接木板/自然、完美草侧、无缝铜格栅/红石灯、矿物连接描边）以及依赖 `FabricBlockStateModel.emitQuads(...)` 的 Fabric 模组自定义方块在 VoxelC 中无法生效。
2. **Stream 1 `GeneralQuad` 仍停留在 Tier B 图集：** 繁茂树叶、3D 自定义固体模型、无缝玻璃等 Stream 1 面片仍通过 `uBlockAtlas` 采样，尚未接入 Tier A `BC7_UNORM` / `BC4_UNORM` 纹理数组与动态 2-bit `MacroMaskHeader`。
3. **CTM 动态引入的精灵未纳入资源加载期 `.ktx2` 预缓存：** Continuity 通过 `optifine/ctm/*.png` 等路径注入方块图集的贴图目前未被 `prewarmFromResourceManager()` 覆盖。
4. **发布期流式编译开关与加载进度提示未暴露：** `TierATextureCoordinator.setStreamingCompilationEnabled(boolean)` 尚未接入 `VoxelCoptions.txt`，且冷编码期间缺乏细粒度进度汇报。

本 Track 通过在 `voxelc-adapter` 引入 **FRAPI 混合流适配器**、打通 **Stream 1 Tier A 晋升闭环**、扩展 **CTM `.ktx2` 预缓存** 并补齐 **配置与进度反馈**，在守住 Stream 0 贪婪合并性能与零泄漏/零溢出红线的前提下，实现 Continuity 与主流 FRAPI 模组方块的原生级兼容。

---

## 2. Functional Requirements

### FR-1: Fabric Rendering API (`FRAPI`) 邻域模型采集与混合流智能分流
1. **O(1) 原版快速路径守卫（Zero-Overhead Fast Path）：**
   - 仅当 `BlockStateModel` 非原版静态变体模型（或覆写了自定义 `FabricBlockStateModel.emitQuads(...)` / 被 Continuity `CtmBlockStateModel`、`EmissiveBlockStateModel` 或模组 FRAPI 模型包装）时，才启用 FRAPI 邻域发射路径；普通原版方块保持现有零开销路径。
   - 复用每个后台网格线程（`voxelc-mesher-*`）独立的 `ThreadLocal` / 实例级 `MutableMesh`（来自 `Renderer.get().mutableMesh()`）与 `SpriteFinder` 引用，禁止按方块重复分配。
2. **Stream 1 方块完整 FRAPI 抽取：**
   - 对本就路由至 Stream 1 的非完整/半透明/镂空方块（如 `minecraft:glass`、`minecraft:copper_grate`、树叶、3D 模型、模组非满方块），调用 `FabricBlockStateModel.emitQuads(emitter, region, pos, state, random, cullTest)`，将输出的 `QuadView` 转换并完整保留其逐顶点 UV、颜色、法线、`ChunkSectionLayer`、发光（`emissive()` / `lightmap`）、`ambientOcclusion`、`tintIndex` 与面剔除语义。
3. **Stream 0 固体方块混合流智能分流（保住 8B 贪婪合并）：**
   - 对 `STREAM0_SOLID` 固体方块且被 FRAPI/Continuity 包装的模型，在后台抽取阶段评估该位置 `(x, y, z)` 的 6 个暴露面：
     - **留在 Stream 0（快路径）：** 若某位置的所有暴露面均仅发射 **1 个标准单位外表面四边面**（或标准 2-quad 草方块侧面叠加），且无非单位凹凸几何或额外覆盖层，则通过 `BlockMaterialRegistry` 按实际发射出的 `(TextureAtlasSprite, uvTransform, tintType, emissive, overlaySprite)` 动态解析/复用 `materialId`（并自动绑定至 Tier A），继续进入 **Stream 0 8B 贪婪合并**（相同 CTM 贴图相邻面依然合并）。
     - **精准降级至 Stream 1（慢路径）：** 若该特定体素发射了 **多面片/四分块分割（`ctm_compact`）**、**边缘叠加层（`overlay`，如 `连接 自然` 草边过渡或 `矿物 连接描边`）**、**自定义 3D 非单位外表面** 或 **逐面发光覆盖（`EmissiveBlockStateModel`）**，仅将该特定体素路由至 **Stream 1** 完整渲染，同区块内未触发叠加的内部固体体素仍留在 Stream 0。
   - 任何单块降级至 Stream 1 时，需保证相邻 Stream 0 固体面不产生错误背面剔除缝隙（正确处理 `solidOpaque` 与 `aoSolid` 掩码）。

### FR-2: Stream 1 `GeneralQuad` 晋升至 Tier A（BC7/BC4 + 动态 2-bit MacroMask）
1. **单精灵 UV 边界校验与自动晋升：**
   - 在 `MinecraftSubchunkQuadCollector` / `SubchunkStream1Baker` 抽取 Stream 1 静态 `BakedQuad` / `QuadView` 时，解析其对应 `TextureAtlasSprite`。
   - 满足以下全部条件时，将 `GeneralQuad` 绑定至对应的 `MaterialEntry`（获得 Tier A `colorTexHandle`、Cutout 独立 `alphaTexHandle`、`animSlot` 与动态 2-bit `macroMaskId`），并将四边面 UV 从全图集归一化区间重映射为精灵局部 `[0, 1]^2` UV（保持 `evalAffineUvAndDerivs` 导数与 `blit_general.slang` / `raster_larrabee.slang` 采样契约一致）：
     1. 精灵尺寸满足 Tier A 2 的幂范围（`4..4096`）；
     2. 四边面 4 个顶点的 UV 全部严格落在单精灵矩形内（`TierATextureCoordinator.isUvInsideSingleSpriteBounds(...)`）；
     3. 精灵已在 `TierATextureCoordinator` 注册/预缓存。
2. **零破坏 Tier B 自动回退：**
   - 对非 2 的幂尺寸、跨精灵 UV 越界、未注册精灵或自定义绑定纹理的 Stream 1 面片，保持 `materialId = 0` + 全图集 UV，无缝走 Tier B `uBlockAtlas`，零缺失贴图、零花屏。
3. **热晋升一致性：**
   - 当静态区块在冷启动后台编解码完成前就已上传至 GPU 时，通过 `MaterialEntry` 句柄原子切换（Stage-0 帧边界升级）实现无重网格化的 Tier B → Tier A 平滑切换（或对未晋升材质安全使用图集回退）。

### FR-3: CTM 与扩展图集精灵纳入标准 `.ktx2` 预缓存
1. 扩展 `TierATextureCoordinator.prewarmFromResourceManager(ResourceManager)` 的扫描范围：
   - 除 `textures/block/*.png` 外，同时发现资源包中由 Continuity / OptiFine CTM 引用的 `optifine/ctm/**/*.png`（以及可选的自定义命名空间方块/CTM 贴图），过滤 `_n/_s/_e.png` LabPBR 伴随贴图与非 PoT 贴图；
   - 继续严格沿用 **纯标准 `.ktx2`**（`<namespace>/<path>_<hash8>.ktx2` 与 `_alpha.ktx2`）、**单文件 `index.txt`** 及 **默认 3 线程低优先级（`Thread.NORM_PRIORITY - 1`）** 策略，避免 CPU 满载。
2. 确保热启动磁盘缓存命中率 `100%`（未修改的资源包零重新编码）。

### FR-4: 发布开关配置与预编码进度反馈
1. **`VoxelCoptions.txt` 新增配置项：**
   - 新增 `enableStreamingTextureCompile`（默认 `true`，支持 `-Dvoxelc.texture.streaming=false` 覆盖，旧版 `VoxelCoptions.txt` 自动平滑追加）；
   - 启动时传入 `TierATextureCoordinator.setStreamingCompilationEnabled(...)`；当设为 `false` 时，运行时不再触发未预缓存精灵的流式编码（已预缓存的 `.ktx2` 仍正常晋升 Tier A，未缓存精灵安静回退 Tier B）。
2. **预编码进度汇报：**
   - 冷编码超过阈值（例如 `freshlyEncoded > 0`）时，每完成一定步长（如每 10% 或每 200 张）在日志输出清晰进度（`[encoded/total] %, threads=N`），并在客户端加载阶段（如可用）汇报可读状态，避免用户误以为卡死。

---

## 3. Non-Functional Requirements

- **NFR-1（模块边界不可突破）：** 严格遵守 8 模块隔离律——Fabric API (`net.fabricmc.fabric.api.client.renderer.v1.*`) 严格限定在 `voxelc-adapter`，`voxelc-core` / `voxelc-texture` / `voxelc-api` 零 Minecraft/Fabric 依赖；`VulkanSync2` 唯一屏障所有权不变。
- **NFR-2（Shader 寄存器与局部内存红线）：** 若涉及 `.slang` 调整，全 17 个计算 Pass 实机 `/api/shader-isa` 必须维持 **`LocalMem == 0 B`**、**`Spill == 0`**、**`Viol == False`**、**`VGPR <= 64`**；离线 `ShaderStaticMetricsReportTest` 零回归。
- **NFR-3（性能红线 `< 10%`）：**
  - 在开启 Continuity + EMF + ETF + 128×128 `零雾构想 v5003` 实机场景中，相对无 CTM 基准：
    - 区块网格化平均耗时增长 `< 10%`（无 CTM 区块 0 开销）；
    - Stream 0 贪婪合并率在非叠加固体地形上保持稳定；
    - GPU 整帧 `worldTotalMedianMs` 回归 `< 10%`（预期因 Stream 1 切至 BC7/BC4 + MacroMask 实际持平或更优）。
- **NFR-4（代码质量与内存卫生）：**
  - 稳态热路径零 GC 堆分配（`ThreadMXBean` 校验）；
  - 全量 `./gradlew repoAtlas build gpuSmoke` 通过，阻塞 PMD（`methodReportLevel=80`）0 违规，8 模块 `npx jscpd < 3%`，VVL `0` 错误，VMA / LWJGL 退出 `0` VoxelC 泄漏。

---

## 4. Acceptance Criteria

1. **Continuity CTM 视觉验收（Live Vanilla Diff）：**
   - 3×3 `minecraft:glass`（`无缝玻璃 100%`）在 VoxelC 中合并为完整无内框玻璃，与 Vanilla Diff 对齐；
   - 2×2 `minecraft:grass_block` 台阶（`完美 草方块侧面`）侧面呈全绿连接草面；
   - 3×3 `minecraft:oak_planks`（`连接 木板`）、`minecraft:copper_grate`（`无缝 铜格栅`）、`minecraft:redstone_lamp`（`无缝 红石灯`）与 `连接 自然` 边缘过渡在 VoxelC 中均生效并与 Vanilla 对齐；
   - 同一实机场景中 **EMF + ETF（`FreshAnimations` 村民眼睛/动作 + 白斑马 0 z-fighting）** 保持 100% 正常。
2. **Stream 1 Tier A 晋升验收（Live X-Ray）：**
   - 对繁茂树叶（`minecraft:oak_leaves`）、3D 工作台（`minecraft:crafting_table`）及无缝玻璃执行 `VoxelCDebugCli xray`，确认其 `tierInfo` 显示 **`TIER_A(...)`**（而非 `TIER_B(bindlessSlot=0)`），且 Cutout 树叶 `MacroMask` 正常工作、无透明边缘伪影。
3. **CTM 预缓存与发布开关验收：**
   - 二次启动日志确认包含 CTM 贴图在内的全量精灵命中率为 `100%`（`encoded=0`），并发受 `VoxelCoptions.txt` `textureEncodeThreads`（默认 `3`）控制；
   - 设置 `enableStreamingTextureCompile:false` 后，预缓存精灵仍正常晋升 Tier A，未缓存精灵无报错回退 Tier B。
4. **全量门禁与性能基准：**
   - `./gradlew repoAtlas build gpuSmoke` 全部通过；
   - 8 模块 `npx jscpd < 3%`；
   - Live `/api/shader-isa` 全 17 Pass `LocalMem = 0 B`、`Spill = 0`、`VGPR <= 64`；
   - 实机 VVL `0` 错误、退出 `0` VoxelC 泄漏、GPU 帧耗时与网格化耗时相对基准回归 `< 10%`。

---

## 5. Out of Scope

- LabPBR `_n.png` / `_s.png` / `_e.png` 法线高光多通道池化与光影着色管线（留给后续光影包 Track）。
- 在 VoxelC 内部从零重写 OptiFine CEM/CTM 解释器（通过 Modrinth Maven 集成的 EMF + ETF + Continuity 标准接口兼容解决）。
- 非 Fabric/非 FRAPI 渲染器专用私有扩展（如 Sodium 私有 CTM 钩子，本 Track 面向官方 `fabric-renderer-api-v1`）。
