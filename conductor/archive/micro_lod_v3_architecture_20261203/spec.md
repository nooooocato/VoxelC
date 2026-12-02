# Specification: Micro-LOD V3 三层架构收口重构

## 1. Overview
将 `physical_cutout_lod` 分支当前分散在 15+ 文件中的 Micro-LOD 实现，彻底收口为 **Adapter（事实与配置采集）→ Core（统一规则编排与拓扑预烘焙）→ GPU（零方块语义、近零分支执行）** 三层纯数据驱动架构，复用 `voxelc-shader-compiler` 现有的 `VirtualShaderOverlay` 实现编译期常量表注入，并彻底清理旧实现中的硬编码参数、手写 JSON 解析器、冗余 SSBO 管线与废弃着色器死代码。

## 2. Functional Requirements

### FR-1: Gson 驱动的双层配置与全参数数据化
- 删除 `voxelc-core` 中手写的 `MicroLodConfigParser`；在 `voxelc-adapter` 中直接使用 Minecraft 本体自带的 `com.google.gson` 读取资源包 `assets/voxelc/lod_profiles/*.json` 与用户覆盖 `<gameDir>/config/voxelc_micro_lod.json`。
- **彻底去硬编码**：不仅是各 Profile 的距离与动作，连全局感知过渡曲线与着色调教参数（仰角增益 `elevGainMin/Max/Slope`、八度过渡比 `octaveRatio`、实心化防过曝预混系数 `solidifyFogWeight` / `solidifyAlphaBoost` 等）全部纳入 JSON `globalTuning` 段并随常量表注入 Shader。

### FR-2: 原版模型 `parent` 原型扫描 + 配置优先分类
- 资源包重载时，`voxelc-adapter` 用 Gson 轻扫 `assets/*/models/block/*.json` 的 `parent` 继承链，归并标准几何原型（`CUBE_VOLUMETRIC`、`CUBE_GLASS`、`CROSS`、`CROP_GRID`、`FIRE_MULTIPLANE`、`FLAT_SHEET`、`PARTIAL_OVERLAY`、`FLUID_TRANSLUCENT`），并对代码生成的 Mod 模型保留 `BakedQuad` 薄片配对兜底。
- **配置优先顺序**：`disabledBlocks/Tags` 黑名单（直接短路为 `0 = protected`，跳过一切几何分析）→ 显式 `match.blocks/tags` → `modelPrototypes` + `renderLayers`/`emissive` 自动匹配 → `BakedQuad` 兜底；结果按 `BlockState` 缓存为 O(1) 查找。

### FR-3: Core 动态槽位编排（`0` 固定、`1..15` 动态）与尾部截断协同
- `LodRuleCompiler` 在 `voxelc-core` 中将启用的规则按声明顺序动态映射至 `1..15`（超限打印 WARN 并安全降级为 `0 = protected`，绝不崩溃）。
- Stream 1 排序与 `SectionMeta` 尾部截断边界由 Core 根据各槽位最早淘汰距离自动分档生成，保持现有 GPU 整段跳过优化（`resolveActiveGeneralQuadCount`）不退化。

### FR-4: 冻结 80B `GeneralQuad` 的 16-bit CPU 拓扑预烘焙（`packedMeta[31:16]`）
`QuadLodBaker` 在 CPU 建网时预烘焙并打包至 Stream 1 空闲位 `packedMeta[31:16]`：
- `[17:16]` `planeRank`（`0..3`）：同薄片正反双面强制共享同一 `planeRank`；树叶壳深、玻璃内外层、十字 2→1、井字 4→2→1、火焰 N→2→1 全部统一到此字段。
- `[20:18]` `facingGroup`（`0..7`：`0..5 = ±X/±Y/±Z`，`6/7 = 斜交 A/B`）：保障单面火焰/玻璃/作物仅裁背向相机的面，绝不破向或单侧隐形。
- `[28:21]` `coherentHash`（`0..255`）：按方块格/链条预烘焙一致性抖动值。
- `[29]` `canStretch`（仅满格且同 `BlockState` 的连续 1D 链条置 1，防半格红石/曲线铁轨错拉）、`[30]` `solidifyPreblend`、`[31]` `isOuterShell`。

### FR-5: `VirtualShaderOverlay` 编译期注入与热重载接线
- `LodSlangTableGenerator` 生成虚拟文件 `common/lod_profile_table.slang`（含 `kLodGlobalTuning` 与 `static const LodProfileGpu kLodProfiles[16]`），接入客户端 Shader 编译管线的 `VirtualShaderOverlay`（复用 `ShaderCacheKey.overlayDigest` 自动失效缓存）；类路径保留默认兜底文件。
- **热重载契约**：`F3+T` 重载资源时刷新配置与原型表，重载 Shader 时自动生成并编译最新 `common/lod_profile_table.slang`；`quad_setup`、`shading_common`、`debug_blit` 三处共享同一份编译期常量表，彻底消除链条拉伸 UV 错位。

### FR-6: 彻底清理旧实现膨胀代码
- 撤回 `uLodProfiles` SSBO 对 7 个 Vulkan 管线文件的侵入改动（`QUAD_SETUP` 恢复为 16 SSBO + 2 Sampler）。
- 删除 `cutout_lod.slang` 中旧版 `evalCutoutLodPreClip/PostClip`、`evalCropGridCollapse`、`evalEmissiveMultiPlaneCollapse`、`shouldCullClutterQuad` 等冗余代码与硬编码常量，合并为单一零方块语义通用内核（`pid == 0u` 短路 + Section 级 `groupshared` 仰角增益 + 4 个正交原语）。
- 瘦身 `PhysicalCutoutLodClassifier` / `SubchunkExtractor` / `FluidQuadExtractor`，确保无孤立死代码且所有新模块真实接入运行链路。

## 3. Non-Functional Requirements
- 严格遵守 `AGENTS.md` 模块边界：`voxelc-core` 零 `net.minecraft.*` / `com.google.gson.*` 依赖。
- 冻结二进制契约不变：`GeneralQuad = 80B`、`SectionMeta = 48B`、`FrameUniforms = 272B`、`LodProfileGpu = 32B`。
- 代码重复率 `npx jscpd` 保持 `< 3%`；新增/重构源码文件不超过 ~600 行且职责清晰拆分。

## 4. Acceptance Criteria
1. `voxelc-core` 中不再存在手写 JSON 解析器；`voxelc-adapter` 使用 Gson 完整加载 `default.json` + 用户覆盖 JSON（含 `globalTuning`）。
2. `quad_setup.slang` 绑定数回归 `16 SSBO + 2 Sampler`；`cutout_lod.slang` 不再包含任何方块语义常量或硬编码调教常数，且代码量显著瘦身。
3. 端到端测试验证：修改 JSON 里的距离/全局参数 → `LodSlangTableGenerator` 生成不同 `VirtualShaderOverlay` → `ShaderCacheKey.overlayDigest` 变化且 SPIR-V 1.5 编译通过。
4. 单元测试覆盖：薄片正反面同 `planeRank` 配对、单面火焰朝向保护、半格红石禁止拉伸、同 `BlockState` 水平链、黑名单短路、`>15` 槽位降级告警。
5. `./gradlew test` 全部 5 模块通过，`npx jscpd < 3%`。

## 5. Out of Scope
- 不修改远视距 Clipmap Voxel LOD（属于 `world_streaming_lod_v3_20261202`）。
- 不做游戏内实时滑块热改 LOD 距离（明确按“重载资源 → 重载 Shader”生效）。
