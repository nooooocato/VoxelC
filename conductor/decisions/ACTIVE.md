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

### [DEC-20261210-02] 单轨整合路线（`U1..U3 [已完成] -> D1 [观测收尾] -> L-0 -> L-1 -> L-2 -> L-3 -> U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`）与诚实四轨门禁
- **定案结论 (Decision)**: 坚持严格单轨推进（同一时刻仅允许 `1` 条活跃 Track）：`U1..U3` 已验收完成、`D1` 观测收尾后，按 **`L-0 (10-Module Split) -> L-1 (Nested Monotone Core) -> L-2 (Decoration IR & Clean CanvasSurface) -> L-3 (Gated Anisotropic Slabs) -> U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`** 串行推进（已废除旧 `U3.1`，于提交 `fc63be7e` 删除）；统一 LOD 底座重塑细节受 `[DEC-20261216-01]` 约束，之后再依次推进 `U4`（FRAPI/CTM）、`Stage 2`（时域缓存）、`Stage 3`（`CanvasSurface` 光影融合），并将 `U3.5`（`Stream 3` GPU Pass）严格后置于 `Stage 3` 之后一次性直写 `CanvasSurface` + `voxelcSampleHorizonNormal`，最终衔接 `P6`（`4×4×4` Brickmap 零拷贝继承 `U1` `long[64]`）。
- **核心取舍 (Why & Rejected Alternatives)**: 推迟 `U3.5` 至 `Stage 3` 之后避免 `BLIT_HORIZON` 临时着色器双写与 `512c` 法线撕裂，先通过 `L-0..L-3` 彻底重构 10 模块骨架、嵌套单调驻留、纯净 `CanvasSurface` 与门控各向异性底座后再承接 `U4`/`Stage 2`/`Stage 3`；以 `256c` 为 8 GB 默认甜点（`1024c/2048c` 显式选开且仅覆盖已生成 `.mca` 区域），**所有易变数值门槛严格唯一驻留于各活跃 Track 的 `spec.md` 与执行评估器中，严禁跨文档复制**。
- **成立前提 (Assumptions)**: 4 轨物理隔离（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / 无 VVL `runClientWithAgent` `e2a-live`）与 `voxelc-render-debug` 持续拦截视觉与性能回退，发布 JAR 维持 `0 B` 调试泄漏。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一阶段触发 `[DEC-20261216-01]` 或其所在活跃 Track `spec.md` 专属 Kill-Switch 时立即阻断下游阶段并重审。

### [DEC-20261216-01] 统一 LOD 底座重塑（`L-0 -> L-1 -> L-2 -> L-3`，10 模块、嵌套单调驻留、纯净 `CanvasSurface` 与门控各向异性）
- **定案结论 (Decision)**: 按 `L-0 -> L-1 -> L-2 -> L-3` 串行重塑统一 LOD 底座并保持 `STATIC_GENERAL_QUAD=640 MiB`（`VOXEL_QUADS=192 MiB`，仅在 `L-1` 放大化或 `L-3` 确需时从 Arena V3 富余空间扩至 `256 MiB`，守住 `1,843.2 MiB` 上限与 `U3.5 >=149.3 MiB`）：`L-0` 纯机械拆出 10 模块（零依赖纯 JDK `:voxelc-schema` 不入 `-Xbootclasspath/a` + 纯 JDK `:voxelc-lod` 经 `BlockCompressor` SPI 注入 LZ4，零 Vulkan/MC/LZ4，零 `core->lod`）；`L-1` 落地 1-Slice Nested Monotone Residency + 运行时隔离 `PackedNodeKey[56:55]` tier 位（落盘/缓存前剥离，`slotWindow`/`mutationDelta`/`evictChunkColumn`/`findSectionSlot` 严格门控 `tier==L0_LIVE`）+ `64b+` 列 `l0Known`/`l0CpuEmptyMask` + 活跃压缩 `uSectionOrder`（幂等移出休眠父槽并自增 `mutationVersion` + Pin 休眠父槽 + 洞顶 `bfsRadius` 抑制 L1）+ 保留父级 `cellShift` 的 Clip-Derived Child + 双水位 `P_admit`/`P_evict`（净新增 `inflight`，`(P_evict<=0.75 && P_admit<0.85)` 解锁）+ 凹截断 `(δ_xz, δ_y)` 基础 FOV SSE 与窄锥缩放 + 有界异步盘 LRU（`<=256 MiB`）`1m` 静态 `L1` + `<=100 ms` 安全退出（关闭免 `fsync`/去中断、Magic 最后提交或挂载尾部 CRC、`2-5 s` 刷脏周期）；`L-2` 落地统一 `SectionVisualIR`、`BakeDictionary v3`（`flags64[63:36]` `DecoArchetype` + 修通 props `connMask`）、`D0..D7` 装饰分层（`crops/carpets/snow -> Stream 0`，1D 合并铁轨/红石限 `G1 P1 <=24/chunk`）与 `CanvasSurface.baseAlbedo` 纯净分离（post-TMU 无分支 ARGB8 `macroOpticalAux`，`+0` PTX reg）；`L-3`（严格门控于 `L-1` D1 `δ` 直方图与 `gpuSmoke <=48 VGPR`）按需启用各向异性 `G2(2x1)/G3(4x1)/G4(8x2)/G5(16x4)` + 烘焙外缘封边 + `quad_setup_general` AABB 适配。
- **核心取舍 (Why & Rejected Alternatives)**: 选 `M-B` 10 模块（先做零逻辑改动 `L-0`）而非 `M-A` 8 模块，以换取 AI Agent 目录级零噪音上下文与 `<1 s` 零 Vulkan/Loom `:voxelc-lod:fastTest`；否决互斥 Cut-Set（`N+3`/TLSF 死锁）、4 象限切片（`+30..83.6%` slab 膨胀）、纯 RAM `1m L1`（联机重连丢历史）、在 `U3.5` 前砍掉 16m（512c `VOXEL_QUADS` OOM）、缩减 `STATIC_GENERAL_QUAD` 至 `576 MiB`（丛林剥离）、以及将 `floraSplat`/水体吸收混入 `baseAlbedo`。
- **成立前提 (Assumptions)**: `L-0` 严格零行为变更；`BLIT_VOXEL <=48 VGPR / <=3,500 inst / <=162 br`、`QUAD_SETUP <=48 VGPR / <=3,000 inst`、`QUAD_SETUP_GENERAL <=48 VGPR`、`0/0` Spill、`0 B` LocalMem 均由 `ptxas`/`gpuSmoke` 死守；易变数值门禁仍唯一驻留于各轨 `spec.md`。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `L-1` `PyramidResidencyFuzzTest`（10k 帧）出现空洞/重叠或 Lane-4 1440p RD12 128c 出现 `fwdHolePx>0` / `turnaroundMissingCols>0` / `exitFlushMs>100 ms`；`L-2` `macroOpticalAux` 突破 `3,500` inst / `162` br / `48` live VGPR；或 `L-3` `gpuSmoke >48` VGPR 或放大化 `SectionMeta` 压力失控时立即重审。

<!-- Entry Schema (managed by voxelc-council scribe — <= 6 lines, forward-looking constraints only):
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束，明确做什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
-->
