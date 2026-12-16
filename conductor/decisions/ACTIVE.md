# VoxelC Active Architectural & Product Decisions (`ACTIVE.md`)

> **Metabolism Policy (Hard Cap: `<= 15` Lean Forward-Looking Entries — Never Expand to 30)**  
> - Only **unfinished, forward-looking stage contracts** live here (`<= 6` lines per entry, zero completed battle reports). Once an entry is merged and mechanically enforced by [architecture-paradigms.md](../architecture-paradigms.md) + `javac`/CI tests, move it to [archive/](./archive/).  
> - Every council session runs a mandatory **Round-0 3-State Pre-Audit** (`[KILL_SWITCH_HIT]` / `[GRADUATED_TO_CI]` / `[PARTIALLY_STALE]`) and **Phase-5 Pruning / In-Place Consolidation** without waiting for entry `#16`.  
> - **For Daily Coding Agents**: Do NOT load files under `conductor/decisions/archive/`.

---

## Active Decisions (`5 / 15`)

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与未完硅片前瞻契约
- **定案结论 (Decision)**: 留守统一 `VisBuffer64` 计算软光栅画布（Stage-1 定律见 `architecture-paradigms.md §3` + `gpuSmoke`）；生产配置 **`kEnableTierATextures=1`** 下死守全仓 **`Local Memory == 0 B`** 硬门禁，`Stage 2` 落地 `4B/px uLightHistory`。`uClipmapVolume3D` 保持门控于 `1×1×1` 占位符直至 Stage 2/3 光影包显式声明 `usesClipmapConeTrace`；维持批处理 `RingStagingBelt`（`3×8 MiB`），仅当 PCIe staging `> 0.3 ms` p99 时方升级专用异步 DMA。
- **核心取舍 (Why & Rejected Alternatives)**: 保住手/实体/地形 100% 同源无接缝画质、单套光影及 `24 MiB` 零浪费显存带宽，拒绝新建图形 MDI 双管线、提前养闲异步传输队列或因测试关闭 Tier-A 掩盖寄存器溢出。
- **成立前提 (Assumptions)**: `HandTileRoi` 维持 `< 0.05 ms`；各硬件路径在 `kEnableTierATextures=1` 下经实机 `/api/shader-isa` 与 `gpuSmoke` 实证零局部内存与零寄存器溢出；`RingStagingBelt` `3×8 MiB` 覆盖当前帧上传峰值。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `kEnableTierATextures=1` 实测任一热路径 `Local Memory > 0 B`、PCIe staging 持续 `> 0.3 ms` p99、`Stage 2 uLightHistory` 落地后 1440p 实测 `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`，或 Nsight/RGP 实测 `micro_quad_raster` L2 扇区浪费 `> 15%` 时触发重审。

### [DEC-20261207-02] 无限 Reversed-Z `VisBuffer64`、`Stream 3` 几何键与 `ATOMS.CAS.64` 边界
- **定案结论 (Decision)**: 维持已落地的无限远 Reversed-Z（`m22=0, m32=zNear`）`revZ24 + 40-bit VisPayload`（`0.05m..46.3 km+`）、`4-bit depthBiasTier` 与 `FACE_INSET >= 0.005m`；前瞻契约：`Stream 3`（`PRIM_STREAM_HORIZON_HF=3u`，`U3.5`）绑定精确 `26-bit` 几何键 `ring:2|layer:1|triHalf:1|cellX:11|cellZ:11` 与 `payload[28:26] = csgFace3`（占用 `[37:26]` 12 保留位中的 3 位）在 `BLIT_HORIZON` 中执行全 FP32 无状态几何与 CSG 重求交；硬件 `ATOMS.CAS.64` 仅限 Post-Core 突破池 Subgroup 预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。
- **核心取舍 (Why & Rejected Alternatives)**: 拒绝有限远 Reversed-Z 远平面裁切与 `6-bit` 重心坐标量化（10× 变焦下产生 `2.87 px` 阶梯），在零额外 `VisBuffer64` 显存开销下消除 `16–46.3 km` 远景 Z-fighting 与悬挑棱边锯齿，并防止非 Post-Core 路径重新引入 `GP104` 64-bit LDS 自旋锁与 Bank 冲突。
- **成立前提 (Assumptions)**: `0.05m` 近平面下无限 `revZ24` 在 `46.3 km` 对角距仍保持亚米步长与 `3.9 mm` `camRel` ULP 精度，且续接切片后并发 `ownerSlot <= 4,194,304`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一场景在 `0.05m..46.3 km+` 出现 `revZ24` 可见 Z-fighting 或重心撕裂、`Stream 3` 变焦步长或 CSG 重求交失真，或并发 `ownerSlot` 需求超过 `4,194,304` 时触发重审。

### [DEC-20261207-04] 单一 `CanvasSurface` 窄腰与 $O(N)$ 有界编译期图层栈（Photoshop 组合架构）
- **定案结论 (Decision)**: `Stage 3` 将 `Stream 0`、`Stream 1/2`、`HandTileRoi` 与 `<0.1%` `FallbackSurfaceAdapter` 封装于引擎解码头后，统一输出单一 `CanvasSurface`（`1× uint32` 双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE`（`IShadingOperator`），配对 `TRANSLUCENT_SURFACE_SHADE`（`ITranslucentOperator` + 活性门控 `0 B` 消除的 `opaque_scene_color/depth` 水体折射与 Beer-Lambert 厚度）；由 `DriverIsaMetrics` 执行 `DIRECT_FUSED (<= 64/96 VGPR && LocalMem == 0 B)` / `SPLIT_GBUFFER` 二元门控，暴露 12–16 步跨级联 `voxelcConeTraceShadow` / `Irradiance` / `Specular`，并将 Tile-LDS SDF 倒角与 `ATOMS.CAS.64` 微原语后置入 Post-Core 突破池。
- **核心取舍 (Why & Rejected Alternatives)**: 将特征组合从 $2^N$ PSO 爆炸线性化为 $O(N)$，消灭双套光影包开发负担，同时严禁向光影包直接导出 `common.material_eval` 内部实现（仅在 `voxelc_api.slang` 暴露窄门面 `voxelcSampleMaterial` / `voxelcSampleHeight`）。
- **成立前提 (Assumptions)**: Slang SSA/DCE 可在 `<= 2` 套拓扑内裁剪未用字段；3D TMU 锥追在 12–16 步内满足远山软阴影与水面反射需求。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 单光影包冷编译 `> 3.0 s`、有效 `VkPipeline` 变体 `> 16`、或 `DIRECT_FUSED` 越过架构 `64/96` VGPR 悬崖未自动回退 `SPLIT_GBUFFER` 时触发重审。

### [DEC-20261210-02] 单轨整合路线（`U1..U3 / D1 / L-0..L-2 [已完成], L-3 [NO-GO 暂缓] -> L-4 [进行中] -> U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`）与诚实四轨门禁
- **定案结论 (Decision)**: 坚持严格单轨推进（同一时刻仅允许 `1` 条活跃 Track）：`U1..U3`、`D1` 与 `L-0..L-2` 已归档完成（`L-3` Phase 0 `NO-GO` 暂缓），当前停留在 `HEAD c8a606ed` 向前精简执行 **`Track L-4`（LOD 清零收口与诚实门禁，受 `[DEC-20261217-01]` 约束）**；`L-4` 一次性诚实验收合入 `main` 后，再按需承接独立的外部双 JVM 基准后续轨与 **`U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`**（`U3.5` 严守后置于 `Stage 3` 之后直写 `CanvasSurface` + `voxelcSampleHorizonNormal`）。
- **核心取舍 (Why & Rejected Alternatives)**: 否决回滚至 `L-0` 前的 `aef2244b`/`main`（会摧毁 10 模块拆分、`<= 100 ms` 安全 `.vclod5`、纯净 `CanvasSurface` 与 Epoch-7 画质），并推迟独立零 VoxelC 外部双 JVM 基准 Mod 至 `L-4` 合入之后避免在 LOD 收口期引入 Loom 打包膨胀；**所有易变数值门槛严格唯一驻留于各活跃 Track 的 `spec.md` 与执行评估器中，严禁跨文档复制**。
- **成立前提 (Assumptions)**: 4 轨物理隔离（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / 无 VVL `runClientWithAgent` `e2a-live`）与 `voxelc-render-debug` 持续拦截视觉与性能回退，发布 JAR 维持 `0 B` 调试泄漏。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一阶段触发 `[DEC-20261217-01]` 或其所在活跃 Track `spec.md` 专属 Kill-Switch 时立即阻断下游阶段并重审。

### [DEC-20261217-01] 连续性优先 LOD 清零收口、诚实三态门禁与 CI/打包卫生（Track `L-4`）
- **定案结论 (Decision)**: 保留 `L-0..L-2` 已毕业底座（10 模块无环 DAG、`STATIC_GENERAL_QUAD=640 MiB`/`VOXEL_QUADS=192 MiB`、`[56:55]` 运行时层级隔离、纯净 `CanvasSurface.baseAlbedo`、`<= 100 ms` 退出），在 `L-4` 锁定连续性优先 LOD 收口：**驻留门控 `L0 -> L1` 交接**（VRAM 保留已上传 `L0_LIVE` 至 ~75% 水位直至 `L1_2M` 就绪，严禁 Java 堆滞留 `LevelChunk`）、**`L1 -> L4` 原地无闪烁重挂**、**33 环径向星爆调度**、**`FM-2` 零分配 `byte[] uploadOutcomes` 闭环**、跨厂商 Subgroup 守卫（`isWave32` / SIMD8 LDS 回退 + `18×3` SPIR-V lint）、实分配器 Fuzz 与 3 项有界抽离；门禁侧彻底删除 GC 扣除与 45 FPS 告警放行，实行原始 `frames.csv` 三态裁决（`PASS` / `INCONCLUSIVE_HOST_NOISE` exit 2 仅阻断最终签收 / `FAIL` exit 1）、`--nonce` 强校验、冷未烘焙 RD=16 裂隙/闪烁/径向神谕与 `[GATE-EDIT]` CI 守卫，同步落地 `gradlew 100755`、生产+`tools/` 解耦 `jscpd <= 1.5%`、3-OS 发布流（`natives-macos-arm64` / `macos-x86_64` 快速失败 / JiJ `lz4-java` / `System.load` 冒烟）与诚实文档定位。
- **核心取舍 (Why & Rejected Alternatives)**: 拒绝靠激进提前卸载 `L0` + 脆弱 `DERIVED`/`fine1m` 竞态补丁治标，拒绝任何 GC 扣除或测试重复度混池掩盖真实回归，拒绝在 `L-4` 内混做外部双 JVM 基准 Mod（洁净后置为 `L-4` 后独立轨）。
- **成立前提 (Assumptions)**: `BLIT_VOXEL` / `QUAD_SETUP <= 48` live VGPR、`0 B LocalMem`、`0/0` Spill 与 `0 B` 发布调试泄漏持续由 `gpuSmoke` / `ReleaseJarPurityTest` 机械守护；`L-3` 保持归档暂缓。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 无 GC 扣除 Lane-4 实机未能达成原始 `1% low >= 60` / `spikes > 50 ms == 0` / `droppedFrameCount == 0` / `exitFlushMs <= 100 ms`，或冷未烘焙 RD=16 实机仍出现天空裂隙、`>= 2%` 整页闪烁、行扫描回退或 `LevelChunk` 堆泄漏时阻断 `U4` 并立即重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
