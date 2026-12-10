# Specification — P3.5: COW-Snapshot FRAPI 混合流兼容、Stream 1 Tier A 晋升与百倍无损拓扑 Micro-LOD 收口（V3 启发式退役）

**Track ID:** `frapi_ctm_hybrid_and_stream1_tier_a_20261208`  
**Type:** Feature + Core Architecture Consolidation  
**Status:** Queued (**P3.5** — Executes **after** archived `P3`/`P3.2` [`1b7d7ce4`] and queued `P3.3` `lod_visual_rescue_and_zero_moat_handoff_20261210` + `P3.4` `sp_local_mca_prebake_20261210`)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-02]`, `[DEC-20261207-04]`, `[DEC-20261208-03]`, `[DEC-20261209-01]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** Archived `p2_stabilization_and_mip_lod_20261208`, `world_streaming_lod_v4_20261203` (`P3`), and `host_perf_and_streaming_stabilization_20261209` (`P3.2`, `1b7d7ce4`: `CowSectionSnapshot implements BlockAndTintGetter` preserving `LOD 0` `borderStates[1736]` 6-face/12-edge/8-corner halo, `ArenaRegionBuckets`, `<=3`-core unified pool, `BlockStateFlagBit.CUSTOM_3D_MODEL` & `VOLUMETRIC_HIGH_FILL_CUTOUT`), plus `P3.3` (Vanilla-RD cylindrical `LOD 0` floor, zero-ABI per-face `LOD >= 1` light + `porosityAo2`) and `P3.4` (SP `.mca` pre-bake).  
**Target Modules:** `voxelc-texture` (single `.ktx2` encoder bump: `albedo.a==0` JFA dilation + `texture_rules.json` overlay merge), `voxelc-core` (`O(n)` `18^3` SWAR topological baker, `RASTER_MICRO_CUTOUT` 3-file split, `BLIT_GENERAL` 0-sidecar cleanup, `MacroSectionMesher` sidecar-ref removal & V3 `32 MiB` Sidecar retirement), `voxelc-adapter` (reuse `CowSectionSnapshot` directly as `BlockAndTintGetter` [< 800L] + COW `BlockEntityRenderData` capture, live-model `REQUIRES_FRAPI_EMIT` detection, `SpriteSourceEnumerator` shrinking `TierATextureCoordinator` [1,068L -> < 800L], `VOLUMETRIC_HIGH_FILL_CUTOUT` migration off reflection-based `CutoutSpriteMaskCache` onto `MacroMaskRegistry`, `getResourceStack` `texture_rules.json` merge & legacy JSON/reflection deletion)

---

## 1. Overview & Motivation

在完成 `dual_tier_texture_contract_p0_20261204`、`p2_stabilization_and_mip_lod_20261208` 与 `P3`（`world_streaming_lod_v4_20261203`）后，VoxelC 已拥有无阻塞 `.ktx2` 预缓存、128–256 区块零丢块 COW 世界流与 `BlockStateDescriptorTable`。本 Track 在稳定的 `18^3` 不可变快照底座上一次性补齐 Fabric 生态 CTM 与 Stream 1 Tier A 闭环（零 `RenderSectionRegion` 返工）：

1. **Fabric Rendering API (`FRAPI`) 区块模型接入：** 直接复用 `P3.2` 已实现 `BlockAndTintGetter` 且保留完整 `LOD 0` `18×18×18` 邻域（`borderStates[1736]` 含 6 面/12 棱/8 对角角点、群系与光照）的 **`CowSectionSnapshot`**（不再新建冗余 `SnapshotBlockView`，并将其从 `804L` 压回 `< 800L`），补齐主线程 COW **`BlockEntityRenderData`**（`RenderDataBlockEntity.getRenderData()`）采集，同时升级 `BlockStateDescriptorBaker.bakeSingleState` 检查运行时 `liveModelSet.get(state)` 修复原版方块 CTM 漏检，使 **Continuity**（无缝玻璃、连接木板/自然、完美草侧、无缝铜格栅/红石灯、矿物连接描边）以及依赖 `FabricBlockStateModel.emitQuads(...)` / `RenderDataBlockEntity` 的 `FramedBlocks`、`Chisels & Bits` 等模组自定义方块在 VoxelC 中原生生效。
2. **Stream 1 `GeneralQuad` 安全晋升至 Tier A + 合并唯一一次 `.ktx2` 编码升级（`albedo.a==0` JFA 边缘外扩 + `texture_rules.json` 栈合并）：** 将繁茂树叶、3D 自定义固体模型、无缝玻璃等烘焙期已就绪的 Stream 1 面片接入 Tier A `BC7_UNORM` / `BC4_UNORM` 纹理数组、4 级 `MacroMask` 与离线 Jump-Flood 空洞外扩，彻底替代运行时 6-tap 糊孔。
3. **CTM 动态精灵通过策略接口纳入标准 `.ktx2` 预缓存：** 通过 `SpriteSourceEnumerator` 将 Continuity `optifine/ctm/**/*.png` 纳入 `index.txt` 先行的后台预热与多池分区，防止 `TierATextureCoordinator` 再度膨胀。
4. **多 Mod 百倍无损拓扑 Micro-LOD 收口与 V3 启发式原地物理删除（`[DEC-20261208-03]` `Option A + A2`）：** 在 `P3` `18^3` COW 快照上用 `2.2 KB` L1 $O(n)$ `18^3` SWAR 外部空气漫水拓扑分类器 + FRAPI 面哈希 LRU + 3 文件 `RASTER_MICRO_CUTOUT` 间接队列拆分解耦，原地物理删除 `VanillaModelPrototypeScanner`、`CutoutSpriteMaskCache` 反射、$O(n^2)$ `QuadLodBaker`、`LodSlangTableGenerator`、`BLIT_GENERAL` 6-tap 糊孔/锁链重算及 **`32 MiB` `uStaticGeneralLodSidecars`**（净删 `~2.5k+` 行脆弱代码，死守 `Stage 3` `DIRECT_FUSED <= 64 VGPR`）。

---

## 2. Functional Requirements

### FR-1: 基于 `P3` `18^3` COW 快照的 FRAPI 邻域模型采集与混合流智能分流
1. **O(1) 表驱动原版快速路径守卫（Zero-Overhead Table Guard）与运行时模型探测修复：**
   - 升级 `BlockStateDescriptorBaker.bakeSingleState`（修复现有 `:390-395` 仅查 `EntityBlock`/非 `minecraft:` ID 的缺陷），在资源重载期检查 `liveModelSet.get(state)`：仅当运行时 `BlockStateModel` 非原版静态变体模型 / 覆写了自定义 `FabricBlockStateModel.emitQuads(...)` / 被 Continuity `CtmBlockStateModel`、`EmissiveBlockStateModel` 或模组 FRAPI 模型包装（包含被包装的 `minecraft:glass`、`oak_planks`、`grass_block` 等原版方块）时将 `requiresFrapiEmit` 置为 `true`，禁止逐体素执行 `instanceof`；普通原版方块保持零开销快路径。
   - **直接复用 `CowSectionSnapshot`（严禁新建冗余 `SnapshotBlockView` 包装类）**：`CowSectionSnapshot` 已实现 `BlockAndTintGetter` 且在 `LOD 0` 下完整持有 `borderStates[1736]`（6 面/12 棱/8 对角角点 halo、群系与打包光照），同时将其从 `804L` 整理瘦身至 `< 800L` 并**严禁依赖或复活已被 `P3` 删除的 `RenderSectionRegion`**。
   - **主线程 COW `BlockEntityRenderData` 采集（修复 `FramedBlocks` / `Chisels & Bits`）**：在 `CowSectionSnapshot` 主线程 `LOD 0` 捕获阶段按稀疏表采集该段内实现了 Fabric `RenderDataBlockEntity` 的 `getRenderData()` 快照（严禁保留活体 `BlockEntity` 或 `ClientLevel` 引用），在 `CowSectionSnapshot.getBlockEntityRenderData(BlockPos)` 中无锁返回，消除 `getBlockEntity() == null` 导致的伪装材质静默失效。
   - 复用每个后台网格线程（`voxelc-mesher-*`）独立的实例级 `MutableMesh`（来自 `Renderer.get().mutableMesh()`）与 `SpriteFinder` 引用，禁止按方块重复分配。
2. **Stream 1 方块完整 FRAPI 抽取与生态契约守卫：**
   - 对本就路由至 Stream 1 的非完整/半透明/镂空方块（如 `minecraft:glass`、`minecraft:copper_grate`、树叶、3D 模型、模组非满方块），调用 `FabricBlockStateModel.emitQuads(emitter, snapshotBlockView, pos, state, random, cullTest)`，完整保留逐顶点 UV、颜色、法线、`ChunkSectionLayer`、发光、`ambientOcclusion`、`tintIndex` 与面剔除语义。
   - **非仿射 UV 与切线连续性守卫（`[DEC-20261208-03]`）**：`80B GeneralQuad` 仅承载仿射 UV（`origin/axisU/axisV`）+ 3-bit `normalDirHint`；凡 FRAPI 发射出非仿射梯形畸变 UV 的面片，必须标记 `NON_AFFINE` auxFlag 并自动回退至 **Tier B（`materialId = 0`）**，严禁强行烘焙近似仿射导致贴图扭曲；`ctm_compact` 四分块与 `overlay` 面片必须保持源精灵局部 `[0, 1]^2` UV 不翻转，D4 旋转/镜像手性位显式记录供 `Stage 3` POM 切线空间推导。
   - **发光语义优先级隔离**：Continuity/FRAPI `EmissiveBlockStateModel` 产出的发光面片严格定义为**几何级全亮叠加层（`EMISSIVE_OVERLAY`）**，不得污染 `Stage 3` LabPBR 纹素级 `_s.a`（`0..254`，`255=无发光`）/ `_e`（`getMaterialPbrEmissive`）通道，防止双重叠加发光。
3. **Stream 0 固体方块混合流智能分流（保住 8B 贪婪合并）：**
   - 对 `STREAM0_SOLID` 固体方块且 `requiresFrapiEmit == true` 的模型，在后台抽取阶段评估该位置 `(x, y, z)` 的 6 个暴露面：
     - **留在 Stream 0（快路径）：** 若所有暴露面均仅发射 **1 个标准单位外表面四边面**（或标准 2-quad 草方块侧面叠加），且无非单位凹凸几何或额外覆盖层，则通过 `BlockMaterialRegistry` 按实际发射出的 `(TextureAtlasSprite, uvTransform, tintType, emissive, overlaySprite)` 动态解析/复用 `materialId`（保持 `materialId` 为贪婪合并键，相同 CTM 贴图相邻面继续进入 **Stream 0 8B 贪婪合并**）。
     - **精准降级至 Stream 1（慢路径）：** 若该特定体素发射了 **多面片/四分块分割（`ctm_compact`）**、**边缘叠加层（`overlay`）**、**自定义 3D 非单位外表面** 或 **逐面发光覆盖（`EmissiveBlockStateModel`）**，仅将该特定体素路由至 **Stream 1** 完整渲染，并保持 `solidOpaque` 与 `aoSolid` 掩码正确以防相邻固体面错误剔除穿孔。

### FR-2: Stream 1 `GeneralQuad` 安全晋升至 Tier A（BC7/BC4 + 动态 2-bit MacroMask）
1. **单精灵 UV 边界校验与烘焙期已晋升铁律（`[DEC-20261209-01]`）：**
   - 在 `MinecraftSubchunkQuadCollector` / `SubchunkStream1Baker` 抽取 Stream 1 静态面片时，仅当满足以下全部条件时，才将 `GeneralQuad` 绑定至对应 `MaterialEntry`（`materialId > 0`）并将 UV 重映射为精灵局部 `[0, 1]^2`：
     1. 精灵尺寸满足 Tier A 2 的幂范围（`4..4096`）且四边面 UV 为仿射（非 `NON_AFFINE`）；
     2. 4 个顶点 UV 全部严格落在单精灵矩形内（`isUvInsideSingleSpriteBounds`）；
     3. **烘焙当下精灵已完成 Tier A 池晋升（`promotedSprites.get(key) != null`）**——严禁对已绑定至 Stream 1 的材质执行无重烘焙的原地 Tier B ↔ Tier A 切换（避免 `[0,1]^2` 局部 UV 与全图集 UV 语义倒挂）；后台稍晚完成流式编译的精灵保持 `materialId = 0`（Tier B 正确显示），并由 `P3` `ChunkResidencyTable` 低优先级脏段重烘焙平滑晋升。
2. **零破坏 Tier B 自动回退：**
   - 对非 PoT、非仿射 UV、跨精灵 UV 越界、烘焙时尚未晋升或自定义纹理的 Stream 1 面片，保持 `materialId = 0` + 全图集 UV，无缝走 Tier B `uBlockAtlas`。
3. **`raster_larrabee` 静态光照与 `MacroMask` 解耦 + 3 文件 `RASTER_MICRO_CUTOUT` 间接队列拆分（`[DEC-20261208-03]`）：**
   - 修复 `raster_larrabee.slang:174-184`：解耦 `META_HAS_BAKED_VERTEX_LIGHT` 与 `getMaterialMacroMaskId(mat)` / `maskUsesSpriteUv` 判定，使带烘焙顶点光的静态 Stream 1 Tier A 树叶与 3D 模型真正启用 4 级 2-bit `MacroMask` 与 `BC4` `g_AlphaArrays[]`，并在 `RASTER_LARRABEE_CUTOUT` 按 `g_Batch[q]` 做 Warp 级 `resolveRawGeneralQuadForPrim` 提升（少 `32x` 重复加载）。
   - **3 文件拆出 `RASTER_MICRO_CUTOUT`（替代原 `:172` 内联散射限制）**：将微面片镂空像素散射从 `QUAD_SETUP_GENERAL` 拆为独立轻量间接队列 Pass（仅触碰 `quad_setup_general.slang`、`ComputePassId`、`ProductionRenderGraphBuilder`，`0` Set-0 ABI 改动）——消灭 31/32 线程空等，令 Setup 自动死代码消除 UV/光照加载（`88B -> 48B`，离线 `ptxas` 从 `90` 压至 `<= 64`），同时**解锁微面片镂空完整支持 Tier A `BC7/BC4` + `MacroMask`**！

### FR-3: `SpriteSourceEnumerator` 策略扩展与 CTM 标准 `.ktx2` 预缓存
1. 从已膨胀至 `1,068L` 的 `TierATextureCoordinator` 抽离 **`SpriteSourceEnumerator` 策略接口**（原版方块图集 / Continuity `optifine/ctm/**/*.png` / Mod API，硬目标将 `TierATextureCoordinator` 压回 **`< 800L`**），过滤 `_n/_s/_e.png` LabPBR 伴随贴图与非 PoT 贴图；
2. 复用 `P2.1` 已落地的 **`index.txt` 先于 `ImageIO.read` 哈希命中**、**`List<PoolState>` `>2,048` 层多池溢出**（按基础精灵 vs CTM/Stream 1 分池以最大化 Warp 内 `WaveActiveAllEqual(poolId)` 一致率）及 **后台 `PreparableReloadListener`**，确保热启动 `100%` 缓存命中且零解码阻塞；
3. **合并唯一一次 `.ktx2` 编码升级与材质包栈合并修复（`[DEC-20261208-03]`）**：
   - 将 `ResourcePackSpriteDecoder.loadRulesConfig` 与 `TextureRuleConfig` 升级为 `getResourceStack("voxelc:texture_rules.json")` 自底向上增量覆盖（单包哈希 100% 兼容）；补齐 `GpuTextureFormatNegotiator` 线性 `UNORM` 协商通道，并对 `512x+` 冷流式编码期 Tier-B 回退实施限流/降采样防 8GB OOM；
   - 在 `voxelc-texture` 为 `CUTOUT` 精灵实施**严格仅由 `albedo.a == 0` 掩码驱动的 Jump-Flood RGB 空洞外扩**（严禁对 `_n.a == 0` 或 `_s.a == 0` 独立触发外扩；贴花覆盖层如 `TINT_GRASS_SIDE` 禁用 Castaño Alpha 增益防泥土悬崖泛绿；动态多帧精灵 `MacroMask` 取全帧 Alpha 并集）。

### FR-4: 零分配 $O(n)$ 拓扑 Micro-LOD 烘焙器、全品类防穿帮规则与 V3 启发式/Sidecar 原地退役（`Option A + A2`）
1. **零分配 `Stream1SectionScratch` 与二阶 `TopologicalQuadClassifier`（`0` JSON 硬编码，`0` $O(n^2)$）：**
   - 静态 `BlockState` 查 `P3` `BlockStateDescriptorTable`（$O(1)$）；动态 FRAPI / Multipart / `FramedBlocks` / `Chisels & Bits` 模型走**发射面列表内容哈希 LRU**，未命中时在 `2.2 KB` `ThreadLocal` L1 缓冲区执行严格 $O(n)$ 拓扑分类：**① `18^3`（`long[92]`）SWAR 外部空气漫水填充**（被不透明壁全封闭的 `SEALED` 内腔如机械外壳内齿轮在 `0m` 构建期直接剔除；楼梯、十字管道、漏斗、45°百叶窗、露天院墙全方向精确标为 `EXTERIOR`，`0` 破洞）**+ ② 仅限背后 `<= 2/16m` 实心底板的 `6×16^2` `zMin` 浅浮雕剥离** -> 按几何尺度 $\epsilon_q$ 排序写入既有 `SectionMeta.reserved.xy` (`p0..p3`)，并将 `FrameUniforms.tuningParams.z` 切换为物理 $S_{\text{micro}} = f_y / (\epsilon_{\text{px}} k_{\text{micro}})$（`0 B` UBO 增长）。
2. **森林三壳 SWAR Early-Z、`A2` 细丝与全品类防穿帮细节：**
   - **浓密树冠（属性自动识别：满格轮廓 + Cutout + 邻面不自剔除 + 覆盖率 $\ge 0.5$，支持 1 行 `#voxelc:disable_volumetric_cutout` 数据包标签豁免）**：`long[64]` SWAR 壳层腐蚀在构建期剔除 `Shell >= 3`；**最外层 `Shell 0` 永不固化**（单次采样 Tier-A `BC4` 保覆盖率 Mip，彻底消除 V3 外层糊叶）；次外层 **`Shell 1` 置位 `GeneralQuad.packedMeta[15]`**（孔隙率 AO `0.45..0.55`、贪心合并 `<= 2×2`），在距离超阈值时由 Setup 统一翻转为 `RENDER_LAYER_OPAQUE`（保留 `IS_FOLIAGE`）进入 Larrabee Subpass 0 充当 **Early-Z 遮挡墙**；
   - **静态合并、深度偏移与全品类保活**：利用 `P2` 释放的 `packedLight[8:1]` 存放 1D/2D 静态合并 `(spanU-1, spanV-1)`，补入 2-bit Stream-1 `depthBiasTier`（水流 `FACE_INSET >= 0.005m` 防高空 `revZ24` 闪烁）；执行 **`A2` 纯净材质域规则**（`< 0.35 px` 纯 3D 非发光细丝在 TAA 前按桶剔除，严禁跨入 `RASTER_TRANSLUCENT` 污染水体折射，豁免 `STRUCTURAL_LATTICE` 脚手架立柱与建筑围栏硬剔除；`lightEmission >= 4` 火把/灯笼严禁剔除，钳制最小 `1.0 px` 并按面积比能量守恒衰减防“幽灵光斑”；清玻璃远景保留最小高光反射壳；静态 `BlockEntity` 生成 `>64m` `MIN_DIST_PROXY` 轻量盒）。
3. **`BLIT_GENERAL` 零 LOD 化与 V3 遗产原地物理删除（Law 5 零架构盆景）：**
   - 在 `BLIT_GENERAL` 先执行 `0`-VGPR `uv = clamp(uv, 0.0, 0.9999)` 再重构 `camRelPos` 与 `texUv`；**彻底剥离** `BLIT_GENERAL` 与 `RASTER_TRANSLUCENT` 中的 `uStaticGeneralLodSidecars` 读取、`evalChain1dLodStretch`、5–6 次 `sampleCutoutShellHoleFallbackRgb` 填洞重采样及原版假天光 `solidifyPreblend`（直降 `12..16` 活跃 VGPR，为 `Stage 3` `DIRECT_FUSED <= 64 VGPR` 留足裕度）；
   - **先解耦再物理删除（Law 5 零架构盆景）**：先把 `P3.2` 引入的 `VOLUMETRIC_HIGH_FILL_CUTOUT` 烘焙（`BlockStateDescriptorBaker.java:60,194-197`、`MinecraftSubchunkSource.java:264`）从含私有反射的 `CutoutSpriteMaskCache` 迁移至零反射的 `MacroMaskRegistry`，并剥离 `MacroSectionMesher.java:401` 对 `StaticGeneralLodSidecarLayout.EMPTY` 的残余引用；随后在同一 Track 内物理删除 `VanillaModelPrototypeScanner.java`、`CutoutSpriteMaskCache.java`（彻底消除 `SpriteContents` 私有反射）、$O(n^2)$ `QuadLodBaker.java`、`MicroLodGsonLoader.java`、`LodSlangTableGenerator.java` 及 **`32 MiB` `uStaticGeneralLodSidecars` SSBO**（`Set 0 [7]` 绑定 `64B fallbackStorageBuffer`，保持 `Set 0 [0..20]` 无缝编号不变）。

---

## 3. Non-Functional Requirements

- **NFR-1（模块边界与零 `RenderSectionRegion`）：** Fabric API (`net.fabricmc.fabric.api.client.renderer.v1.*`) 严格限定在 `voxelc-adapter`（直接复用实现 `BlockAndTintGetter` 的 `CowSectionSnapshot` `< 800L`，`TierATextureCoordinator` 瘦身至 `< 800L`），`voxelc-core` / `voxelc-texture` / `voxelc-api` 零 Minecraft/Fabric 依赖；`VulkanSync2` 唯一屏障所有权不变。
- **NFR-2（Shader 寄存器与局部内存红线）：** 全计算 Pass 实机 `/api/shader-isa` 维持 **`LocalMem == 0 B`**、**`Spill == 0`**、**`Viol == False`**、热着色 Pass **`VGPR <= 64`**；拆出 `RASTER_MICRO_CUTOUT` 后 `QUAD_SETUP_GENERAL` 离线 `ptxas <= 64`（从 `90` 压回 `<= 76` 硬门禁内）；离线 `ShaderStaticMetricsReportTest` 零回归。
- **NFR-3（百倍多 Mod 吞吐与零GC红线）：** `Stream1SectionScratch` 稳态区块构建 `ThreadMXBean` **`0 B` 堆分配/section**，4,096 面合成微雕单块拓扑分类严格 $O(n)$（无 $O(n^2)$ 退化）；在 `Create + BOP + FramedBlocks + Chisels & Bits + Continuity + EMF/ETF` 场景下，达成 **`0` 丢面、`0` 楼梯/管道/百叶窗破洞、`VisualDiffOracle` FLIP 达标、显存立省 `32 MiB` Sidecar**，并持续通过当前 Lane-4 无 VVL `e2a-live` 性能基线（阈值单一真源见 `E2aLiveEvaluator`）。
- **NFR-4（代码质量与内存卫生）：** 稳态热路径零 GC 堆分配；全量 `./gradlew repoAtlas build gpuSmoke` 通过，阻塞 PMD（`methodReportLevel=80`）0 违规，8 模块 `npx jscpd < 3%`，VVL `0` 错误，退出 `0` VoxelC 泄漏。

---

## 4. Acceptance Criteria

1. **Continuity CTM 视觉验收（Live Vanilla Diff）：**
   - 3×3 `minecraft:glass`（`无缝玻璃 100%`）、2×2 `minecraft:grass_block` 台阶（`完美 草方块侧面`）、3×3 `minecraft:oak_planks`（`连接 木板`）、`copper_grate`、`redstone_lamp` 与跨区块边界对角 `连接 自然` 均与 Vanilla Diff 对齐，且同场 **EMF + ETF（`FreshAnimations`）** 100% 正常。
2. **Stream 1 Tier A 晋升与 Mip LOD 验收（Live X-Ray + `TEXTURE_MIP_LOD`）：**
   - 对繁茂树叶（`oak_leaves`）、3D 工作台（`crafting_table`）及无缝玻璃执行 `VoxelCDebugCli xray` 与 `capture --view TEXTURE_MIP_LOD`，确认 `tierInfo` 显示 **`TIER_A(...)`**、`MacroMask` 生效无透明边缘伪影、无全图集缩微 UV 错位。
3. **CTM 预缓存与多池溢出验收：**
   - 二次启动包含 CTM 贴图在内的全量精灵 `index.txt` 命中率 `100%`（`0` `ImageIO.read` 解码，热重载 `< 0.3 s`），超过 `2,048` 层时平稳溢出至第二池且 `0` VVL 错误。
4. **全量门禁与性能基准：**
   - `./gradlew repoAtlas build gpuSmoke`、8 模块 `npx jscpd < 3%`、实机 `/api/shader-isa`（`LocalMem == 0 B`、`Spill == 0`）与 `< 10%` 性能预算全部通过。

---

## 5. Out of Scope

- LabPBR `_n.png` / `_s.png` / `_e.png` 法线高光多通道池化与着色解码（已按 `[DEC-20261209-01]` 锁定在 `#5 Stage 3` 的按需懒加载 `uMaterialVariantPbr[]` + `Set 2 [3..4]` 契约中）。
- **完整方块烘焙边角半透明灰度 AO 叠加图（`Texture2DArray[256]` 明确否决）**：经盲测实证（`s6_baked_ao_math.py`），在 `LOD 0` 会增加 `+33–50%` `BLIT_VOXEL` 动态 TMU 流量、逼近 GP104 `72->73` VGPR 悬崖（`-14.3%` 入住率）、在完整方块与 Stream-1 楼梯/CTM 接缝处制造 `ΔAO=0.15..0.30` 断崖、破坏 `VisualDiffOracle` 与 `Stage 3` `CanvasSurface.ao` 独立标量通道；在 `LOD 1..3` 处于亚像素（`< 2 px`）、打爆贪心面数 `+105.8%` 且与 `P3.3` `QuadData` 64/64 满载位布局冲突。维持近景解析 `evalSmoothAo4` + `P3.3` 逐面宏光照/`porosityAo2`（风格化折痕 AO 仅在 `Stage 3` 着色器内对 Stream 0+1 统一解析实现）。
- 在 VoxelC 内部从零重写 OptiFine CEM/CTM 解释器（通过 Modrinth Maven 集成的 EMF + ETF + Continuity 标准接口兼容解决）。
