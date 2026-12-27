# Actionable Backlog (`cap: 30`)

> 仅放**近期可执行或待验证**的缺陷、未开跑候选方案与审查遗留（1 行 1 项，上限 `30`，由 `scripts/check-ledger.mjs` 机械计行并在 `>= 80%` 时告警；完整代谢规则见 `PROTOCOL.md §4.5`）。

| 优先级 | 待办 / 待验证事项（1 行说清目标与关键边界） | 来源 / 锚点 |
| :--- | :--- | :--- |
| P1 | `[待开轨]` **Track U4 — Fabric FRAPI / Continuity CTM 生态、Stream 1 Bake-Time Tier-A 推广与 `.ktx2` JFA 升级**：复用 `CowSectionSnapshot` COW `BlockEntityRenderData`、运行时 `REQUIRES_FRAPI_EMIT` 路由、解耦 `raster_larrabee` `MacroMask`、非轴向绕序规范化（铺路 `SQ48`）与 `SpriteSourceEnumerator` | `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/frapi_ctm_mod_ecosystem_u4_20261210/spec.md` |
| P2 | `[待验证]` **独立零 VoxelC 双 JVM Vanilla-vs-VoxelC 外部对比基准 Mod**：`L-4` 后置项，物理隔离 Loom 打包，避免污染主发行包 | `[DEC-20261210-02]` |
| P2 | `[待开轨 / 后置 U4]` **Stage 2 — 通用时域重投影底座与 `4B/px uLightHistory`**：`Set 0 [20]` `176B` `ConstantBuffer<TemporalUniforms>`、声明式 `prev_` Ping-Pong SDK、上一帧空间 Phase-1 Hi-Z 与零空洞纯旋转 Phase-2 跳过、`TILE_CLASSIFY` 遮挡解除队列 | `[DEC-20261207-01]`, `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/stage2_temporal_substrate_and_light_cache_20261206/spec.md` |
| P2 | `[待开轨 / 后置 Stage 2]` **Stage 3 — 统一 `CanvasSurface` + `TRANSLUCENT_SURFACE_SHADE` 窄腰、$O(N)$ Slang LayerStack、按需 LabPBR 1.3 与 `voxelcConeTrace*` SDK**：`DIRECT_FUSED`/`SPLIT_GBUFFER` ISA 门控与 Pack-0 `0 B` LabPBR 守卫 | `[DEC-20261207-04]`, `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/stage3_shader_operator_fusion_20261207/spec.md` |
| P3 | `[待开轨 / 后置 Stage 3]` **Track U3.5 — `Stream 3` 2.5D 平滑地平线高度场（`LOD 5..7`, `512–2048c`）**：`26-bit` 几何键 + `csgFace3`、`12 B` SoA + 4 角 `MaxMip` + `uHorizonCsg`、`BLIT_HORIZON` 直写 `CanvasSurface` + `voxelcSampleHorizon{Normal,Shadow}`、`SectionVisualIR` 单遍顺手提取 | `[DEC-20261207-02]`, `[DEC-20261217-01]`；历史草案 `git show 6367bcf5:conductor/tracks/stream3_smooth_horizon_heightfield_u35_20261210/spec.md` |
| P3 | `[待验证 / 按需挂起]` **P6 — 范围封顶渲染研究工作台与按需二次光线 `4×4×4` 64-Tree Brickmap**：dev-only `RGBA32F` 渐进累加 + 4 个无状态 `.venv` 裁判（FLIP/FFT/时序/Pareto），及复用 `U1` `long[64]` 的包门控二次光线 SDK（主可见性永守 `VisBuffer64`） | `[DEC-20261210-02]`；历史草案 `git show 6367bcf5:conductor/tracks/rendering_research_workbench_p6_20261207/spec.md` |
| P2 | `[待开轨 / 视觉增强]` **未烘焙边界 RTS 战争迷雾遮罩（2D 已烘焙覆盖场 + 地平线边缘柔雾）**：用跟随玩家的低显存 2D 已烘焙覆盖/距离场纹理（`< 64 KiB`）柔化未烘焙硬断崖并给未探索区域铺设低空云雾，同时保持已烘焙 `512c` 清晰度；独立排期评估 `Set 0` 绑定与 `<= 64 VGPR` 预算 | `2026-12-27` 首次冷试吃 UB 讨论拍板 |
| P3 | `[待验证]` **刷新 `L4 coverageReport` 基线**：`build/reports/atlas/coverage.md` 仍为 `2026-12-15` 基线，留待独立低熵时段刷新 | `kratos/PROTOCOL.md §5` |
| P3 | `[重构债]` **耦合状态机 / 着色器残余重复与超大控制器复杂度减负**：`jscpd` 已降至 `1.49% <= 1.5%` 绿灯，剩余 `RootHorizonGridScanner`/`SectionVisibilityTraverser`/`CutSetMaskSolver`/`micro_quad_raster.slang` 等高风险热点与 `>= 1,500L` 核心控制器拆解须在独立轨配 `ResidencyFuzzOracle`/`hot-eval` 串行推进 | `build/reports/atlas/index.md` / `build/reports/jscpd/jscpd-report.json` |
| P2 | `[待开轨 / 数据防呆]` **`.vclod5` 调色板 `[SENTINEL]` RMW 写入与解包防御加固**：在 `VclodV5Codec` / `VclodPyramidPageFlusher` 刷盘与解包/rollup 路径拦截 `palCount==1 && vqCount>0` / `optHash==0` 的非法无适配器写盘记录，防止离线脚本或缺失 `MaterialPaletteAdapter` 状态污染远景纹理图集 | `scoped_e2a_and_baseline_green_20261227` 现场排障取证 |
