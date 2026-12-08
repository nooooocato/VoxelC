# VoxelC 资源包兼容性、实机修复与下一阶段功能缺口报告

> **验证日期:** 2026-12-08  
> **关联 Track:** `dual_tier_texture_contract_p0_20261204`  
> **实机环境:** Windows 11 · JDK 25 · Minecraft 26.3 (Fabric) · NVIDIA GeForce GTX 1070 (`sm_61`) · Vulkan Validation Layers (`VVL`) 开启  
> **检查目录:** `voxelc-adapter/run/resourcepacks`

---

## 一、本次已定位并修复的系统与配置问题

### 1. Tier A 材质在 Diff 视图整体偏绿/偏暗（色域空间不匹配）
- **根因:** `GpuTextureFormatNegotiator` 为 Tier A 颜色池分配了 `VK_FORMAT_BC7_SRGB_BLOCK` / `VK_FORMAT_R8G8B8A8_SRGB` 视图，导致 GPU 采样器自动执行硬件 `sRGB → Linear (x^2.2)` 转换；而 VoxelC 的 Vanilla 兼容 LDR 管线（`uBlockAtlas` 与 `uOutColor`）统一在 **UNORM** 空间直出，无 `Linear → sRGB` 编码步骤，从而导致所有提升至 Tier A 的材质整体发暗并在 signed diff 中呈现大面积绿色负差。
- **修复:** 在 `GpuTextureFormatNegotiator` 增加 `toUnormColorFormat()` / `negotiateLdrColorFormat()`，将 `BC7_SRGB / RGBA8_SRGB / ASTC_SRGB / ETC2_SRGB` 映射为同字节布局的 `UNORM` 格式，并在 `TierATextureCoordinator` 创建颜色池时使用 `UNORM`（KTX2 转码仍保留原语义目标）。
- **实机验证:** 128×128 `零雾构想 v5003` 草方块地面在 Vanilla Diff 中达到 **`PSNR = 40.05 dB`、`MAE = 1.55/255`、`meanSignedLumaDelta = -0.82/255`**（偏亮 14,084 px vs 偏暗 13,245 px，绿偏彻底归零）。

### 2. 资源加载期批量预编译缓存 + 磁盘热缓存持久化（并保留流式开关）
- **需求:** 在资源包加载时一次性并行预编码缓存，未来正式发布时可一键关闭运行时流式编译。
- **实现:**
  - 新增 `TierATextureCoordinator.prewarmFromResourceManager(ResourceManager)`，在 `onResourceReload` 阶段遍历 `textures/block/*.png`，自动跳过 LabPBR 伴随贴图（`_n.png` / `_s.png` / `_e.png`，共跳过 `3,107` 张），读取伴随 `.png.mcmeta` 动画配置，利用 `AsyncTextureCompiler.compileBatchAndWait(...)` 多线程并行编译并直接以标准 `.ktx2` 格式写入 `.voxelc-cache/textures/default-pack/<namespace>/<path>_<hash8>.ktx2`（透明镂空通道独立输出 `_alpha.ktx2`，无 `.vctex` 专有封装）。
  - 新增 `setStreamingCompilationEnabled(boolean)` 开关：关闭后仅使用预加载缓存晋升 Tier A，不再触发运行时流式编译。
  - 修复 `PackTextureDiskCache` 热启动索引持久化（`index.txt`）与孤儿清理顺序（先加载并标记命中，再执行 `pruneOrphans` 并刷盘，同时自动清理历史 `.vctex` 遗留文件，每次启动仅递增一次 `generation.txt`）。
- **实机实测:**
  - **首次冷加载:** `1,755 / 4,862` 方块贴图全部预编码落盘为标准 `.ktx2`（`skippedSidecars=3,107`, `skippedIneligible=0`），耗时 `~72–90 s`。
  - **二次热加载:** **`1,755 / 1,755` (`100%` 磁盘缓存命中，`encoded=0`)，耗时 `6.72 s`**。

### 3. 方块动画 `.mcmeta` 真实帧序与帧率解析 + 多变体方块 Tier A 晋升
- **问题 1:** 原实现以硬编码 `4 FPS` 线性循环动画，未解析 `.png.mcmeta` 的 `frametime`、`interpolate`、`frames[]` 自定义序列及 `width/height`。
  - **修复:** 新增 `SpriteMcmetaAnimationSpec`，完整解析 Minecraft 20 TPS 动画规范并驱动 Plan-A `DynamicAnimFrame.ofLayerMode(...)` 零拷贝层级插值（如 `sea_lantern`、`prismarine`）。
- **问题 2:** `BlockMaterialRegistry` 原仅在所有变体共享同一贴图矩形时才注册 Tier A，导致 `零雾构想 v5003` 中带有多贴图随机变体的方块（如 `grass_block` 顶面 `grass_block_top{,1,2,3}`）和草方块侧面叠加层停留在 `TIER_B(slot=0)`。
  - **修复:** 改为按变体逐一绑定精灵并按精灵名分组晋升，实机 X-Ray 验证 `grass_block` 顶面已正式运行在 **`TIER_A(pool=0, layer=1)`**。

### 4. 自定义 3D 完整固体方块模型自动路由至 Stream 1（原工作台/书架/音符盒被扁平化或缺失）
- **根因:** `BlockProfileRegistry` 将所有 `state.isSolidRender() == true` 方块路由至 Stream 0（单 6 面立方体），丢失了 `立体模型 工作方块`、`显示 音符盒信息` 等 3D 凹凸/多元素模型；同时 `MinecraftSubchunkSource.extractStaticModelQuads` 仅对 `hasRandomOffset == true` 的方块执行抽取。
- **修复:** 新增资源包级 O(1) 缓存 `Custom3DModelCache`，自动检测含非剔除元素（`getQuads(null)`）、非单位外表面凹凸元素、非草侧叠加的多面片或单面发光覆盖的固体方块，在 `MinecraftSubchunkSource.classify()` 与 `extractStaticModelQuads()` 中自动路由至 Stream 1 完整渲染。
- **实机对比（`rp_showcase_fixed`，8 种代表方块同框对比 Vanilla）:**
  - `crafting_table`（3D 皮革垫/锯子/锤子）、`bookshelf`（3D 凹陷书架与书脊）、`note_block`（3D/信息模型）、`oak_leaves`（3D 繁茂树叶）、`sea_lantern`、`prismarine`、`stone`、`oak_planks` **全部 100% 生效并对齐 Vanilla**。
  - 整帧对比指标：**`PSNR = 36.42 dB`**（修复前 `28.10 dB`）、**`MAE = 1.90/255`**、**`meanSignedLumaDelta = -0.54/255`**、**`VVL Errors = 0`**。

### 5. `BLIT_VOXEL` 实机 `LocalMem = 16 B` 消除（全 17 Pass `0` 溢出）
- **问题:** 启用 `kEnableTierATextures = 1` 后，`BLIT_VOXEL` 在 GTX 1070 上因 `MaterialEntry` / `PlaneBasis` / `atlasUv` 活跃区间跨越双重采样调用，导致驱动在 40 VGPR 边界溢出 `16 B` 局部内存。
- **修复:** 新增 `material_eval.slang::sampleTieredColorGradRect` 延迟计算 Tier B 矩形缩放，缩短 `blit_voxel.slang` 中 `MaterialEntry` 与 `PlaneBasis` 的生命周期。
- **实机 `/api/shader-isa` 验证:** 全 17 个计算 Pass 达成 **`LocalMem = 0 B`、`Spill = 0`、`Viol = False`、`VGPR <= 64`**（其中 `BLIT_VOXEL: VGPR=53, LDS=0 B, LocalMem=0 B`；`RASTER_LARRABEE: VGPR=45`；`RASTER_LARRABEE_CUTOUT: VGPR=54`；`BLIT_GENERAL: VGPR=48`；`RASTER_TRANSLUCENT: VGPR=64`）。

### 6. `voxelc-adapter/run/options.txt` 资源包加载顺序修正
已修正 `resourcePacks` 列表顺序（Minecraft 中**靠后 = 更高优先级**），未删除任何原始文件：
1. 将 `FreshAnimations_v1.11.2_26.1+.zip` 置于 `FA+All_Extensions-v1.10.2.zip` 下方（官方要求主包在下、扩展包在上）。
2. 将基础包 `!!§r§f§l 零雾构想 v5003` 置于 `!!§r§f§l 零雾构想26.2兼容包` 与所有功能子包下方。
3. 移除与 `无缝玻璃 100%` 互斥重复启用的 `无缝玻璃 75%` 与 `无缝玻璃 常规`（保留 `无缝玻璃 100%`）。

---

## 二、`resourcepacks/` 目录全量资源包清单与生效状态

| 资源包文件 | 类别 | 当前生效状态 | 说明 |
| :--- | :--- | :--- | :--- |
| `!!§r§f§l 零雾构想 v5003 §7- 2025-11-04 §0.zip` | 128×128 主材质 + 动画 + 模型 + PBR | **核心已生效** | 1,755 张方块贴图全部预缓存至 Tier A (`BC7_UNORM`)；85 个 `.mcmeta` 动画已解析；585 个方块模型与 122 个 blockstate 已生效。3,107 张 LabPBR `_n/_s` 贴图待下阶段 PBR 管线支持。 |
| `!!§r§f§l 零雾构想26.2兼容包 §7- 2026-09-16 §0.zip` | MC 26.2/26.3 兼容覆盖 | **已生效** | 已置于主包上方优先覆盖 52 张新版本贴图与字体。 |
| `!§r§f§l 立体模型 常规` / `工作方块` / `床` / `门` | 3D JSON 方块模型 | **已生效** | 通过 `Custom3DModelCache` 自动路由至 Stream 1，工作台、书架等 3D 模型实机渲染完全正常。 |
| `!§r§f§l 树叶 繁茂模型` / `红色白桦树` / `枯萎状态显示` | 3D 繁茂树叶与变色 | **已生效** | 48 个繁茂树叶交叉模型与树叶状态已由 Stream 1 正确渲染。 |
| `!§r§f§l 完美 玻璃模型` / `红色下界砖块镜子` | 玻璃/砖块自定义模型 | **已生效** | 原版 JSON 模型已加载生效。 |
| `!§r§f§l 显示 流体方向` / `显示 音符盒信息` / `矿物 关闭发光` | 流体动画 / 音符盒 / 矿物模型 | **已生效** | 流体动画贴图、音符盒 3D/信息模型与非发光矿物模型已生效。 |
| `§cCozyUI§b+` / `§cMCsans§b+` / `§cEmoji§b+` / `§7- 清除提示信息` | GUI / 字体 / 图标 | **已生效** | 由原版 Minecraft GUI 渲染层直接生效。 |
| `FreshAnimations_v1.11.2_26.1+.zip` + `FA+All_Extensions-v1.10.2.zip` | 生物实体骨骼动画 (**OptiFine CEM**) | **未生效（原版缺失模组/引擎能力）** | 内含 436 个 `assets/minecraft/optifine/cem/*.jem/.jpm` 动画定义，**原版 MC 26.3 与当前 VoxelC 均不含 CEM 加载器**；需要安装 **EMF + ETF** 模组或在 VoxelC 下阶段实现原生 CEM 支持。 |
| `!§r§f§l 连接 木板` / `连接 自然` / `无缝玻璃 100%` / `无缝 铜格栅` / `无缝 红石灯` / `矿物 连接描边` / `完美 草方块侧面` | 连接材质 (**OptiFine CTM**) | **未生效（原版缺失模组/引擎能力）** | 内含 2,385+ 个 `assets/minecraft/optifine/ctm/` 规则文件（`ctm` / `ctm_compact` / `overlay` / `random`），需要 **Continuity** 类 CTM 引擎或 VoxelC 原生连接材质管线。 |
| `连接材质Fusion移植（1.3.14+）by 做材质の依斯那等7个文件.rar` | Fusion 格式连接材质压缩包 | **未加载（.rar + 需 Fusion 模组）** | 该文件仍是 `.rar` 归档（Minecraft 已打印 `Found non-pack entry ..., ignoring`），且解压后需配合 **Fusion** 连接材质模组使用。 |
| `零雾构想 - 永久买断制-零雾构想 - v5003.zip` (235 MB) | 外层分发总压缩包 | **无需启用** | 根目录不含 `pack.mcmeta`，其内部子包均已正确解压在 `resourcepacks/` 根目录，保留不动即可。 |

---

## 三、下一阶段（Next Track）功能缺口与建议路线图

基于上述资源包实测分析，建议按优先级在下一 Track 规划以下能力：

### P0 — 连接材质系统（OptiFine CTM / Continuity / Fusion）
- **痛点:** 约 8 个高视觉权重子包（无缝玻璃、无缝红石灯、无缝铜格栅、木板连接、自然地形连接、草方块完整侧面、矿物连接描边）完全依赖 `optifine/ctm/*.properties` 或 Fusion 连接规则。
- **架构建议:**
  - 在 `voxelc-adapter` 抽取阶段（`SubchunkExtractor` / `MinecraftSubchunkSource`）解析 CTM `.properties`（优先支持 `method=ctm`、`ctm_compact`、`overlay`、`random`、`horizontal`、`vertical`），利用现有 `18³` 邻域快照计算 47-tile 连接位掩码。
  - 通过 `BlockMaterialRegistry` 为连接变体注册 Tier A 纹理层句柄，保持 Stream 0 贪婪合并（按连接状态拆分边界）与零运行时 CPU 分配。

### P1 — 实体动画与随机生物材质（OptiFine CEM / EMF + ETF 兼容或原生实现）
- **痛点:** `FreshAnimations` + `FA+All_Extensions`（436 个 `.jem/.jpm` 文件）因原版 MC 无 CEM/实体骨骼表达式引擎，所有生物动作目前均无法生效。
- **架构建议:**
  - **短期兼容路径:** 在 Fabric 侧验证与 `Entity Model Features (EMF)` + `Entity Texture Features (ETF)`（适配 MC 26.3 版本后）在 Stream 2 动态捕获管线下的兼容；确保 Stream 2 正确捕获动态变形后的骨骼 `GeneralQuad` 顶点与自定义实体贴图槽。
  - **长期原生路径:** 若需脱离第三方模组，在 `voxelc-adapter` 引入轻量 `.jem/.jpm` 解析器与受控表达式求值器，驱动实体部件变换矩阵。

### P2 — Stream 1 `GeneralQuad` 晋升至 Tier A（BC7 / BC4 + MacroMask 全链路）
- **痛点:** 目前 Stream 0（完整固体方块）已全面运行在 Tier A `BC7_UNORM` 128×128 纹理数组上，而 Stream 1（繁茂树叶、3D 工作台、书架、栅栏、花卉等）仍通过 `uBlockAtlas`（Tier B）采样；高分辨率资源包下超大图集可能引发图集压力与低效 Mip 过滤。
- **架构建议:**
  - 在 `MinecraftSubchunkQuadCollector` 提取 `BakedQuad` 时解析精灵对应 `TierATextureCoordinator` 句柄，对 UV 落在单精灵内的 Stream 1 面片自动写入 `materialId` / Tier A `colorTexHandle` + `alphaTexHandle`（BC4 独立 Alpha 通道）与动态 2-bit `MacroMaskHeader`，并保留越界 UV 自动回退 Tier B 的零破坏安全阀。

### P3 — LabPBR 伴随贴图（`_n.png` / `_s.png` / `_e.png`）与光影包接口
- **痛点:** `零雾构想 v5003` 包含 **3,107 张** LabPBR 法线/高光贴图，当前预缓存已主动跳过以节省 64% 编码时间与显存。
- **架构建议:**
  - 结合后续光影包（Shader Pack）Track，为 `TierATextureArrayPoolManager` 扩展 `NORMAL`（BC5/RG8）与 `SPECULAR`（BC7/RGBA8）池类型，并在 `MaterialEntry` 或扩展 PBR 材质表中关联句柄，仅在光影管线激活时按需预编译。

### P4 — 正式发布模式配置项（关闭运行时流式编译 & 预加载进度 UI）
- **现状:** `TierATextureCoordinator.setStreamingCompilationEnabled(boolean)` 开关已内置就绪，但尚未暴露至用户配置文件/设置界面；首次冷编译 1,755 张 128×128 贴图（~72s）期间缺少细粒度进度提示。
- **架构建议:**
  - 在 VoxelC 配置文件暴露 `enableRuntimeStreamingTextureCompile`（开发期 `true`，发布版可默认 `false`）及预编码线程数配置。
  - 在原版资源加载进度条中汇报 Tier A 预编码进度（`已编码 / 总计`），提升首次加载高分辨率资源包的交互体验。

---

## 四、实机与自动化门禁验证汇总

| 验证项 | 结果 | 关键实测数据 |
| :--- | :--- | :--- |
| 实机 Vanilla Diff — 纯草地 (`tier_a_unorm_check`) | **PASS** | `PSNR = 40.05 dB`, `MAE = 1.55/255`, `meanSignedLumaDelta = -0.82/255`, `VVL = 0` |
| 实机 Vanilla Diff — 8 方块 3D 展示台 (`rp_showcase_fixed`) | **PASS** | `PSNR = 36.42 dB`, `MAE = 1.90/255`, `meanSignedLumaDelta = -0.54/255`, `VVL = 0` |
| 实机 X-Ray — 多变体 `grass_block` / `prismarine` | **PASS** | `grass_block` -> `TIER_A(pool=0, layer=1)`; `prismarine` -> `TIER_A(pool=0, layer=6)` |
| 实机全 17 Pass Vulkan Driver ISA (`/api/shader-isa`) | **PASS** | 全 17 Pass `LocalMem = 0 B`, `Spill = 0`, `Viol = False`, `VGPR <= 64` |
| 实机 Tier A 预加载热缓存 | **PASS** | 冷加载 `1,755` 张 (~72s)；热启动 **`1,755 / 1,755` (100% 命中) 仅 `6.72 s`** |
| 实机 VMA / LWJGL 退出泄漏检查 | **PASS** | `VoxelC client frame pipeline closed cleanly.`，VoxelC 侧 **0 泄漏** |
| 8 模块 `jscpd` 重复率门禁 (`< 3%`) | **PASS** | **2.54% lines / 1.28% tokens** |
