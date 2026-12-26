# VoxelC Product Ambitions (`[Horizon]`)

> **硬禁令**：本文件仅供架构决策与方案评估时参照，确保底层设计不把未来焊死。**日常开发与当前 Track 严禁提前实现此处的任何能力或预埋 0-caller 空壳。**

## 远期演进方向（均非活跃 Track；近期候选与待验证项见 `kratos/BACKLOG.md`）
- `[Horizon]` **Track U4 — Fabric FRAPI / Continuity CTM 模组生态与 Stream 1 Tier-A 推广**：复用 `CowSectionSnapshot` COW `BlockEntityRenderData`、运行时 `REQUIRES_FRAPI_EMIT` 路由、Bake-Time-Only Stream 1 Tier-A 推广、非轴向绕序规范化（为后续 `SQ48` 铺路）与单次 `.ktx2` JFA 升级；底层不引入第二套模型快照结构。
- `[Horizon]` **Stage 2 — 通用时域重投影底座与 `4B/px` 平滑光照缓存**：在 `Set 0 [20]` 追加 `176B` `ConstantBuffer<TemporalUniforms>`（不破坏 `0..19`）、声明式 `prev_` Ping-Pong 历史分配、`uLightHistory`（`R16G16_UNORM`，被光影替换自动裁剪为 `0 B`）、上一帧坐标空间 Phase-1 Hi-Z 与零空洞纯旋转 Phase-2 跳过、`TILE_CLASSIFY` 遮挡解除队列。
- `[Horizon]` **Stage 3 — 统一 `CanvasSurface` 窄腰、$O(N)$ Slang LayerStack 与锥追 SDK**：单一 `CanvasSurface`（单 `uint32` 双 `oct16` 法线）+ `TRANSLUCENT_SURFACE_SHADE`（按需活性门控 `opaque_scene_*`）、`DriverIsaMetrics` 二元门控（`DIRECT_FUSED` vs `SPLIT_GBUFFER`）、按需 LabPBR 1.3（Pack-0 `0 ms / 0 B / 0 VGPR`）与非 DDA 3D TMU `voxelcConeTrace{Shadow,Irradiance,Specular}`（仅光影声明时激活 `Set 0 [18..19]`）。
- `[Horizon]` **Track U3.5 — `Stream 3` 2.5D 平滑地平线高度场（`LOD 5..7`, `512–2048c = 32.8 km`）**：严格后置 Stage 3，激活 `PRIM_STREAM_HORIZON_HF = 3u`（26-bit 几何键 + `csgFace3`）、12 B 4 平面 SoA + 4 角膨胀 `MaxMip` + `uHorizonCsg` 悬挑、`BLIT_HORIZON` 直写 `CanvasSurface` + `voxelcSampleHorizon{Normal,Shadow}`、`SectionVisualIR` 单遍顺手提取（禁双轨 `.mca` 烘焙）。
- `[Horizon]` **P6 — 范围封顶渲染研究工作台与按需二次光线 `4×4×4` 64-Tree Brickmap**：dev-only `RGBA32F` 渐进真值累加 + 4 个无状态 `.venv` 裁判（FLIP/能量守恒、2D FFT、时序闪烁、Pareto），及零拷贝复用 `U1` `long[64]` 的包门控二次光线 Brickmap（主可见性永守 `VisBuffer64`）。
- `[Horizon]` **外部独立双 JVM Vanilla-vs-VoxelC 对比基准 Mod**：与发布包物理隔离的跨进程客观性能对照。

## 明确不做的事（Anti-Goals）
- **永不做** 传统 OpenGL 渲染器或与计算软光栅并行的图形 MDI 双管线（防止分裂光影体系与双倍维护面）。
- **永不做** 主光线 64-Tree 射线追踪替代 `VisBuffer64` 主可见性。
- **永不带入** 任何 `voxelc-debug-*` 代码进发布 `voxelc.jar`（`0 B` 硬门禁），永不在非开发分支耦合 Python 框架到 Gradle。
- **永不用** GC 停顿扣除、45 FPS 告警放行或关闭 Tier-A 来制造假性能/假寄存器绿灯。
- **永不预分配** Stage 2/3 前的真实 `uClipmapVolume3D`（维持 `1×1×1` 占位），永不将 `voxelc-schema` 放入 `-Xbootclasspath/a`，永不复活 OpenCL、互斥 Cut-Set 或 4 象限超节点。
