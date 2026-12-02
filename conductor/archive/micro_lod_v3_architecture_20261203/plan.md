# Implementation Plan: Micro-LOD V3 三层架构收口重构

## Phase 1: Core 数据模型、动态槽位编排器与 Slang 常量表生成器
- [x] Task: 为 `LodRuleCompiler`、`LodGlobalTuning` 与 `LodSlangTableGenerator` 编写 TDD 失败测试（Red Phase）
  - [x] 在 `voxelc-core` 新增 `LodRuleCompilerTest`：覆盖 `0 = protected` 固定、`1..15` 动态分配、超 15 槽位 WARN 降级、黑名单短路、配置优先级（`blocks/tags` > `modelPrototypes` > 兜底）以及 `SectionMeta` 尾部截断距离自动分档
  - [x] 新增 `LodSlangTableGeneratorTest`：覆盖 `globalTuning` 与 `kLodProfiles[16]` 源码生成、通过 `VirtualShaderOverlay` 注入 `common/lod_profile_table.slang` 编译 SPIR-V 1.5 及 `ShaderCacheKey.overlayDigest` 变化验证
  - [x] 运行 `./gradlew :voxelc-core:test` 确认 Red Phase 失败
- [x] Task: 实现 `voxelc-core` 编排层与 16-bit 预烘焙位契约（Green Phase） [1900a73]
  - [x] 新增纯 DTO `LodGlobalTuning`、`ModelPrototype`、`LodRuleSpec`、`CompiledLodTable` 与 `LodRuleCompiler`
  - [x] 在 `GeneralQuadLayout` 中新增 `packedMeta[31:16]` 的 `planeRank` / `facingGroup` / `coherentHash` / `canStretch` / `solidifyPreblend` / `isOuterShell` 编解码方法（保持 `GeneralQuad = 80B` 冻结）
  - [x] 实现 `LodSlangTableGenerator` 生成 `common/lod_profile_table.slang`，并提供 classpath 默认兜底文件 `common/lod_profile_table.slang`
  - [x] 删除手写 `MicroLodConfigParser.java` 及其旧解析测试
  - [x] 运行 `./gradlew :voxelc-core:test` 确认 Green Phase 通过
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [checkpoint: 7712ba4]

## Phase 2: GPU 着色器瘦身与撤回 `uLodProfiles` SSBO 侵入管线
- [x] Task: 更新 Shader 契约测试与描述符绑定测试（Red Phase）
  - [x] 更新 `PhysicalCutoutLodShaderContractTest`、`HiZPhase2AndPrecisionContractTest`、`PerQuadHiZCullingContractTest`、`ComputeDispatchAndDescriptorPlanTest`、`VulkanRuntimeTest`：断言 `QUAD_SETUP` 回归 `16 SSBO + 2 Sampler`、`cutout_lod.slang` 零方块语义常量且使用 `kLodProfiles` + `kLodGlobalTuning`
  - [x] 运行 `./gradlew :voxelc-core:test` 确认 Red Phase 失败
- [x] Task: 撤回 `uLodProfiles` SSBO 并重写零方块语义 GPU 内核（Green Phase） [02d9136]
  - [x] 撤回 `ViewportResourceSet`、`VmaVulkanRuntime`、`ComputePassId`、`ComputeDispatchTemplate`、`VulkanFrameExecutor`、`VoxelCGpuBridge`、`LazyOverlayTargetsTest` 中的 `uLodProfiles` SSBO 绑定与上传代码
  - [x] 更新 `v2_types.slang` 暴露 `packedMeta[31:16]` 预烘焙字段解码器，移除硬编码的方块语义 `LOD_PROFILE_*` 常量
  - [x] 彻底瘦身 `cutout_lod.slang`：删除旧版 ~400 行 `evalCutoutLod*` / `evalCropGridCollapse` / `evalEmissiveMultiPlaneCollapse` / `shouldCullClutterQuad` 与硬编码调教常数，重写为 `pid == 0u` 短路 + Section 级 `groupshared` 仰角增益 + 4 个正交通用原语
  - [x] 更新 `quad_setup.slang`、`shading_common.slang`、`debug_blit.slang` 统一读取 `common/lod_profile_table.slang` 编译期常量（彻底消除链条拉伸 UV 错位，且 `shading_common` 实心化防过曝系数来自 `kLodGlobalTuning`）
  - [x] 运行 `./gradlew :voxelc-core:test` 确认 SPIR-V 1.5 编译与 `ArrayStride` 全部通过
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [checkpoint: c8da1e2]

## Phase 3: Core `QuadLodBaker` 与 Adapter Gson / 原版 `parent` 原型扫描接线
- [x] Task: 编写 Gson 配置加载、原版 `parent` 原型扫描与拓扑预烘焙 TDD 测试（Red Phase）
  - [x] 在 `voxelc-adapter` 新增 `MicroLodGsonLoaderTest` 与 `VanillaModelPrototypeScannerTest`：覆盖 Gson 加载 `default.json` + 用户覆盖（含 `globalTuning`）、`models/block/*.json` `parent` 链归并（`cross` / `tinted_cross` / `crop` / `template_fire_floor` / `leaves` / `cube_all` / `vine` / `rail_flat` / `redstone_dust_side`）
  - [x] 扩展 `QuadLodBakerTest` / `MicroLodV2ClassifierTest`：覆盖薄片正反面同 `planeRank` 配对、单面火焰 `facingGroup` 保护、半格红石 `canStretch=0`、满格同 `BlockState` 水平链 `canStretch=1`、配置黑名单跳过几何分析
  - [x] 运行 `./gradlew :voxelc-core:test :voxelc-adapter:test` 确认 Red Phase 失败
- [x] Task: 实现 `QuadLodBaker`、Gson 加载器、原型扫描器并完成全链路接线（Green Phase） [d978391]
  - [x] 在 `voxelc-core` 实现 `QuadLodBaker`（统一处理静态模型 + 流体 + 1D 链条的拓扑预烘焙与尾部排序）
  - [x] 在 `voxelc-adapter` 实现 `MicroLodGsonLoader`（基于 MC `com.google.gson`）与 `VanillaModelPrototypeScanner`，升级 `default.json` 为新版全数据驱动 Schema（含 `globalTuning` 与所有内置规则）
  - [x] 瘦身 `SubchunkExtractor`、`FluidQuadExtractor`、`VanillaFluidQuadBridge`、`MinecraftSubchunkSource`，清理 `PhysicalCutoutLodClassifier` / `Chain1dRunDetector` 中被 `QuadLodBaker` 取代的冗余代码，按 `BlockState` 缓存配置匹配结果
  - [x] 将 `LodSlangTableGenerator` 生成的 `VirtualShaderOverlay` 接入客户端 Shader 编译与热重载路径（`VoxelCLiveRenderer` / `VoxelCRegistrySync` / `VoxelCClientMod`），确保 `F3+T` + 重载 Shader 完整生效
  - [x] 运行 `./gradlew test` 确认全部 5 模块 Green Phase 通过
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [checkpoint: 739f0e2]

## Phase 4: 清理审计、端到端集成验收与质量门禁
- [x] Task: 端到端集成验证与死代码清理 [06aa4ef]
  - [x] 审计 `voxelc-core` 与 `voxelc-adapter` 确认无孤立旧类、无硬编码调教常量、无模块边界违规
  - [x] 编写端到端测试验证：改 JSON → Gson 解析 → `LodRuleCompiler` → `LodSlangTableGenerator` → `VirtualShaderOverlay` 编译 SPIR-V + `QuadLodBaker` 预烘焙完整闭环
  - [x] 运行 `./gradlew test` 与 `npx jscpd` 门禁（总重复率 `< 3%`）
- [x] Task: Phase Verification & Checkpoint (Refer to workflow.md) [checkpoint: 8c64293]

## Phase: Review Fixes
- [x] Task: Apply review suggestions 1afeeee
