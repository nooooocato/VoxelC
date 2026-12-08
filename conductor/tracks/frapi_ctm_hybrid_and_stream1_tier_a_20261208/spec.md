# Specification — P3.5: COW-Snapshot FRAPI 混合流兼容（Continuity / 模组方块 CTM）与 Stream 1 Tier A 晋升

**Track ID:** `frapi_ctm_hybrid_and_stream1_tier_a_20261208`  
**Type:** Feature  
**Status:** Queued (**P3.5** — Executes **after** `p2_stabilization_and_mip_lod_20261208` and `world_streaming_lod_v4_20261203`)  
**Governing Decisions:** `[DEC-20261207-01]`, `[DEC-20261207-03]`, `[DEC-20261208-02]` in [ACTIVE.md](../../decisions/ACTIVE.md)  
**Prerequisite Baseline:** `p2_stabilization_and_mip_lod_20261208` (async `PreparableReloadListener`, `index.txt`-first warm cache, `>2,048` multi-pool spill, `enableStreamingTextureCompile`, `TEXTURE_MIP_LOD`) and `world_streaming_lod_v4_20261203` (`18^3` `±1`-halo COW `VoxelSectionSnapshot`, `BlockStateDescriptorTable.requiresFrapiEmit`, `ChunkResidencyTable` dirty-remesh scheduler).  
**Target Modules:** `voxelc-adapter`, `voxelc-core` (`raster_larrabee.slang:174` `bakedLight`/`MacroMask` decoupling), `voxelc-texture` (`0` binary contract changes)

---

## 1. Overview & Motivation

在完成 `dual_tier_texture_contract_p0_20261204`、`p2_stabilization_and_mip_lod_20261208` 与 `P3`（`world_streaming_lod_v4_20261203`）后，VoxelC 已拥有无阻塞 `.ktx2` 预缓存、128–256 区块零丢块 COW 世界流与 `BlockStateDescriptorTable`。本 Track 在稳定的 `18^3` 不可变快照底座上一次性补齐 Fabric 生态 CTM 与 Stream 1 Tier A 闭环（零 `RenderSectionRegion` 返工）：

1. **Fabric Rendering API (`FRAPI`) 区块模型接入：** 基于 `P3` `VoxelSectionSnapshot` 的 `18×18×18` 邻域快照（含面/棱/对角角点、群系与光照）提供无锁 `SnapshotBlockView implements BlockAndTintGetter`，使 **Continuity**（无缝玻璃、连接木板/自然、完美草侧、无缝铜格栅/红石灯、矿物连接描边）以及依赖 `FabricBlockStateModel.emitQuads(...)` 的 Fabric 模组自定义方块在 VoxelC 中原生生效。
2. **Stream 1 `GeneralQuad` 安全晋升至 Tier A：** 将繁茂树叶、3D 自定义固体模型、无缝玻璃等烘焙期已就绪的 Stream 1 面片接入 Tier A `BC7_UNORM` / `BC4_UNORM` 纹理数组与动态 2-bit `MacroMaskHeader`，同时严守 Tier B ↔ Tier A 局部/图集 UV 不变量与 GP104 `<= 64` VGPR 红线。
3. **CTM 动态精灵通过策略接口纳入标准 `.ktx2` 预缓存：** 通过 `SpriteSourceEnumerator` 将 Continuity `optifine/ctm/**/*.png` 纳入 `index.txt` 先行的后台预热与多池分区，防止 `TierATextureCoordinator` 再度膨胀。

---

## 2. Functional Requirements

### FR-1: 基于 `P3` `18^3` COW 快照的 FRAPI 邻域模型采集与混合流智能分流
1. **O(1) 表驱动原版快速路径守卫（Zero-Overhead Table Guard）：**
   - 直接读取 `P3` `BlockStateDescriptorTable` 在资源重载期预烘焙的 `requiresFrapiEmit` 布尔位（仅当 `BlockStateModel` 非原版静态变体模型 / 覆写了自定义 `FabricBlockStateModel.emitQuads(...)` / 被 Continuity `CtmBlockStateModel`、`EmissiveBlockStateModel` 或模组 FRAPI 模型包装时为 `true`），禁止逐体素执行 `instanceof`；普通原版方块保持零开销快路径。
   - 在 `voxelc-adapter` 实现无锁只读 **`SnapshotBlockView implements BlockAndTintGetter`**，直接包装 `P3` `VoxelSectionSnapshot`（含完整 `18×18×18` `±1` 面/棱/对角角点邻域 halo、群系与打包光照），**严禁依赖或复活已被 `P3` 删除的 `RenderSectionRegion`**。
   - 复用每个后台网格线程（`voxelc-mesher-*`）独立的实例级 `MutableMesh`（来自 `Renderer.get().mutableMesh()`）与 `SpriteFinder` 引用，禁止按方块重复分配。
2. **Stream 1 方块完整 FRAPI 抽取与生态契约守卫：**
   - 对本就路由至 Stream 1 的非完整/半透明/镂空方块（如 `minecraft:glass`、`minecraft:copper_grate`、树叶、3D 模型、模组非满方块），调用 `FabricBlockStateModel.emitQuads(emitter, snapshotBlockView, pos, state, random, cullTest)`，完整保留逐顶点 UV、颜色、法线、`ChunkSectionLayer`、发光、`ambientOcclusion`、`tintIndex` 与面剔除语义。
   - **非仿射 UV 与切线连续性守卫（`[DEC-20261208-02]`）**：`80B GeneralQuad` 仅承载仿射 UV（`origin/axisU/axisV`）+ 3-bit `normalDirHint`；凡 FRAPI 发射出非仿射梯形畸变 UV 的面片，必须标记 `NON_AFFINE` auxFlag 并自动回退至 **Tier B（`materialId = 0`）**，严禁强行烘焙近似仿射导致贴图扭曲；`ctm_compact` 四分块与 `overlay` 面片必须保持源精灵局部 `[0, 1]^2` UV 不翻转，D4 旋转/镜像手性位显式记录供 `Stage 3` POM 切线空间推导。
   - **发光语义优先级隔离**：Continuity/FRAPI `EmissiveBlockStateModel` 产出的发光面片严格定义为**几何级全亮叠加层（`EMISSIVE_OVERLAY`）**，不得污染 `Stage 3` LabPBR 纹素级 `_s.a`（`0..254`，`255=无发光`）/ `_e`（`getMaterialPbrEmissive`）通道，防止双重叠加发光。
3. **Stream 0 固体方块混合流智能分流（保住 8B 贪婪合并）：**
   - 对 `STREAM0_SOLID` 固体方块且 `requiresFrapiEmit == true` 的模型，在后台抽取阶段评估该位置 `(x, y, z)` 的 6 个暴露面：
     - **留在 Stream 0（快路径）：** 若所有暴露面均仅发射 **1 个标准单位外表面四边面**（或标准 2-quad 草方块侧面叠加），且无非单位凹凸几何或额外覆盖层，则通过 `BlockMaterialRegistry` 按实际发射出的 `(TextureAtlasSprite, uvTransform, tintType, emissive, overlaySprite)` 动态解析/复用 `materialId`（保持 `materialId` 为贪婪合并键，相同 CTM 贴图相邻面继续进入 **Stream 0 8B 贪婪合并**）。
     - **精准降级至 Stream 1（慢路径）：** 若该特定体素发射了 **多面片/四分块分割（`ctm_compact`）**、**边缘叠加层（`overlay`）**、**自定义 3D 非单位外表面** 或 **逐面发光覆盖（`EmissiveBlockStateModel`）**，仅将该特定体素路由至 **Stream 1** 完整渲染，并保持 `solidOpaque` 与 `aoSolid` 掩码正确以防相邻固体面错误剔除穿孔。

### FR-2: Stream 1 `GeneralQuad` 安全晋升至 Tier A（BC7/BC4 + 动态 2-bit MacroMask）
1. **单精灵 UV 边界校验与烘焙期已晋升铁律（`[DEC-20261208-02]`）：**
   - 在 `MinecraftSubchunkQuadCollector` / `SubchunkStream1Baker` 抽取 Stream 1 静态面片时，仅当满足以下全部条件时，才将 `GeneralQuad` 绑定至对应 `MaterialEntry`（`materialId > 0`）并将 UV 重映射为精灵局部 `[0, 1]^2`：
     1. 精灵尺寸满足 Tier A 2 的幂范围（`4..4096`）且四边面 UV 为仿射（非 `NON_AFFINE`）；
     2. 4 个顶点 UV 全部严格落在单精灵矩形内（`isUvInsideSingleSpriteBounds`）；
     3. **烘焙当下精灵已完成 Tier A 池晋升（`promotedSprites.get(key) != null`）**——严禁对已绑定至 Stream 1 的材质执行无重烘焙的原地 Tier B ↔ Tier A 切换（避免 `[0,1]^2` 局部 UV 与全图集 UV 语义倒挂）；后台稍晚完成流式编译的精灵保持 `materialId = 0`（Tier B 正确显示），并由 `P3` `ChunkResidencyTable` 低优先级脏段重烘焙平滑晋升。
2. **零破坏 Tier B 自动回退：**
   - 对非 PoT、非仿射 UV、跨精灵 UV 越界、烘焙时尚未晋升或自定义纹理的 Stream 1 面片，保持 `materialId = 0` + 全图集 UV，无缝走 Tier B `uBlockAtlas`。
3. **`raster_larrabee` 静态光照与 `MacroMask` 解耦 + `QUAD_SETUP_GENERAL` 寄存器护卫：**
   - 修复 `raster_larrabee.slang:174-184`：解耦 `META_HAS_BAKED_VERTEX_LIGHT` 与 `getMaterialMacroMaskId(mat)` / `maskUsesSpriteUv` 判定，使带烘焙顶点光的静态 Stream 1 Tier A 树叶与 3D 模型真正启用动态 2-bit `MacroMaskHeader` 与 `BC4` `g_AlphaArrays[]`。
   - **严守 `72`-VGPR `quad_setup_general.slang:172` 红线**：保持 `:172` 微面片镂空散射仅针对 Tier B（禁止引入 `g_ColorArrays` / `uDynamicAnimFrames` 导致寄存器膨胀或 `LocalMem > 0 B`；远景 `<=10px` 树叶继续走 `:160` 零采样 `LOD_ACTION_SOLIDIFY_OPAQUE` 微面片散射，中景 `<=10px` 镂空安全落入 `54`-VGPR `RASTER_LARRABEE_CUTOUT`）。

### FR-3: `SpriteSourceEnumerator` 策略扩展与 CTM 标准 `.ktx2` 预缓存
1. 从 `TierATextureCoordinator` 抽离 **`SpriteSourceEnumerator` 策略接口**（原版方块图集 / Continuity `optifine/ctm/**/*.png` / Mod API，保持 `TierATextureCoordinator` 低于 800 行软警告），过滤 `_n/_s/_e.png` LabPBR 伴随贴图与非 PoT 贴图；
2. 复用 `P2.1` 已落地的 **`index.txt` 先于 `ImageIO.read` 哈希命中**、**`List<PoolState>` `>2,048` 层多池溢出**（按基础精灵 vs CTM/Stream 1 分池以最大化 Warp 内 `WaveActiveAllEqual(poolId)` 一致率）及 **后台 `PreparableReloadListener`**，确保热启动 `100%` 缓存命中且零解码阻塞。

---

## 3. Non-Functional Requirements

- **NFR-1（模块边界与零 `RenderSectionRegion`）：** Fabric API (`net.fabricmc.fabric.api.client.renderer.v1.*`) 严格限定在 `voxelc-adapter`（基于 `SnapshotBlockView` 包装 `P3` `VoxelSectionSnapshot`），`voxelc-core` / `voxelc-texture` / `voxelc-api` 零 Minecraft/Fabric 依赖；`VulkanSync2` 唯一屏障所有权不变。
- **NFR-2（Shader 寄存器与局部内存红线）：** 全计算 Pass 实机 `/api/shader-isa` 维持 **`LocalMem == 0 B`**、**`Spill == 0`**、**`Viol == False`**、热着色 Pass **`VGPR <= 64`**（`QUAD_SETUP_GENERAL` `0` VGPR 增长）；离线 `ShaderStaticMetricsReportTest` 零回归。
- **NFR-3（性能红线 `< 10%`）：** 在开启 Continuity + EMF + ETF + 128×128 `零雾构想 v5003` 的 128 区块实机场景中，区块网格化平均耗时与整帧 `worldTotalMedianMs` 回归 `< 10%`，继续通过 `P3` 的 128 区块飞行 `1% Low >= 60 FPS` 门禁。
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

- LabPBR `_n.png` / `_s.png` / `_e.png` 法线高光多通道池化与着色解码（已按 `[DEC-20261208-02]` 锁定在 `#5 Stage 3` 的按需懒加载 `uMaterialVariantPbr[]` + `Set 2 [3..4]` 契约中）。
- 在 VoxelC 内部从零重写 OptiFine CEM/CTM 解释器（通过 Modrinth Maven 集成的 EMF + ETF + Continuity 标准接口兼容解决）。
