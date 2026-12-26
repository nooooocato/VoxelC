# Actionable Backlog (`cap: 30`)

> 仅放**近期可执行或待验证**的缺陷、未开跑候选方案与审查遗留（1 行 1 项，上限 `30`，由 `scripts/check-ledger.mjs` 机械计行并在 `>= 80%` 时告警；完整代谢规则见 `PROTOCOL.md §4.5`）。

| 优先级 | 待办 / 待验证事项（1 行说清目标与关键边界） | 来源 / 锚点 |
| :--- | :--- | :--- |
| P1 | `[待清理 / CI 红灯]` **存量生产+`tools/` 代码重复率 `1.72% > 1.5%` 门禁超标**（迁移前 `main @ 6367bcf5` 基线，热点集中在 `voxelc-core` 928L、`voxelc-lod` 879L、`voxelc-adapter` 442L、`tools <-> voxelc-debug-core` 303L）；运行 `npm run radar:dup` 复现 | `.github/workflows/ci.yml` / `scripts/run-jscpd.mjs` |
| P1 | `[待开轨]` **Track U4 — Fabric FRAPI / Continuity CTM 生态、Stream 1 Bake-Time Tier-A 推广与 `.ktx2` JFA 升级**：复用 `CowSectionSnapshot` COW `BlockEntityRenderData`、运行时 `REQUIRES_FRAPI_EMIT` 路由、解耦 `raster_larrabee` `MacroMask`、非轴向绕序规范化（铺路 `SQ48`）与 `SpriteSourceEnumerator` | `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/frapi_ctm_mod_ecosystem_u4_20261210/spec.md` |
| P2 | `[待验证]` **独立零 VoxelC 双 JVM Vanilla-vs-VoxelC 外部对比基准 Mod**：`L-4` 后置项，物理隔离 Loom 打包，避免污染主发行包 | `[DEC-20261210-02]` |
| P2 | `[待开轨 / 后置 U4]` **Stage 2 — 通用时域重投影底座与 `4B/px uLightHistory`**：`Set 0 [20]` `176B` `ConstantBuffer<TemporalUniforms>`、声明式 `prev_` Ping-Pong SDK、上一帧空间 Phase-1 Hi-Z 与零空洞纯旋转 Phase-2 跳过、`TILE_CLASSIFY` 遮挡解除队列 | `[DEC-20261207-01]`, `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/stage2_temporal_substrate_and_light_cache_20261206/spec.md` |
| P2 | `[待开轨 / 后置 Stage 2]` **Stage 3 — 统一 `CanvasSurface` + `TRANSLUCENT_SURFACE_SHADE` 窄腰、$O(N)$ Slang LayerStack、按需 LabPBR 1.3 与 `voxelcConeTrace*` SDK**：`DIRECT_FUSED`/`SPLIT_GBUFFER` ISA 门控与 Pack-0 `0 B` LabPBR 守卫 | `[DEC-20261207-04]`, `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/stage3_shader_operator_fusion_20261207/spec.md` |
| P3 | `[待开轨 / 后置 Stage 3]` **Track U3.5 — `Stream 3` 2.5D 平滑地平线高度场（`LOD 5..7`, `512–2048c`）**：`26-bit` 几何键 + `csgFace3`、`12 B` SoA + 4 角 `MaxMip` + `uHorizonCsg`、`BLIT_HORIZON` 直写 `CanvasSurface` + `voxelcSampleHorizon{Normal,Shadow}`、`SectionVisualIR` 单遍顺手提取 | `[DEC-20261207-02]`, `[DEC-20261217-01]`；历史草案 `git show 6367bcf5:conductor/tracks/stream3_smooth_horizon_heightfield_u35_20261210/spec.md` |
| P3 | `[待验证 / 按需挂起]` **P6 — 范围封顶渲染研究工作台与按需二次光线 `4×4×4` 64-Tree Brickmap**：dev-only `RGBA32F` 渐进累加 + 4 个无状态 `.venv` 裁判（FLIP/FFT/时序/Pareto），及复用 `U1` `long[64]` 的包门控二次光线 SDK（主可见性永守 `VisBuffer64`） | `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/rendering_research_workbench_p6_20261207/spec.md` |
| P3 | `[清理小债]` 刷新 `voxelc-core` 4 处旧 Javadoc/Atlas 注释中的 `conductor` 字样指向 `kratos/`（`RenderResourceRegistry` / `VmaGraphResourceAllocator` / `VmaVulkanRuntime` / `RenderGraphAtlasExporterTest`） | `voxelc-core/src/main/java/dev/voxelc/core/rendergraph/RenderResourceRegistry.java:21` |
| P3 | `[治理可选]` 评估将 `npm run check:ledger` + `npm run lint:js` + `npm run test:scripts` 接入 `.github/workflows/ci.yml`，以及后续是否增量引入 Java `Spotless` | `.github/workflows/ci.yml` |
