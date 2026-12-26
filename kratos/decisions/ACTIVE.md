# Active Forward-Looking Decisions (`5 / 15`)

> **本仓上限 <= 15 条**（每条短小精炼；已入 CI 100% 机械拦截的规则按 Code Eats Prose 移出归档为 `GRADUATED-<slug>.md`）。只放未完成、跨 Track 生效的前瞻契约；代谢细则见 `PROTOCOL.md §4.5`。

### [DEC-20261207-01] 坚守统一 `VisBuffer64` 计算软光栅画布与未完硅片前瞻契约 `tags: [visbuffer, gpu, isa, stage2]`
- **定案与放弃**：留守统一 `VisBuffer64` 计算软光栅画布，生产配置 `kEnableTierATextures=1` 下全仓死守 `Local Memory == 0 B`；`Stage 2` 落地 `4B/px uLightHistory`；`uClipmapVolume3D` 维持 `1×1×1` 占位直至 Stage 2/3 光影包显式声明 `usesClipmapConeTrace`；维持批处理 `RingStagingBelt`（`3×8 MiB`）。放弃图形 MDI 双管线、提前养闲异步 DMA 队列或关闭 Tier-A 掩盖寄存器溢出。
- **成立前提**：`HandTileRoi < 0.05 ms`，实机 `/api/shader-isa` 与 `gpuSmoke` 持续验证 `0 B` LocalMem / `0` Spill，`3×8 MiB` 覆盖帧上传峰值。
- **Kill-Switch**：`kEnableTierATextures=1` 任一热路径 `Local Memory > 0 B`、PCIe staging 持续 `> 0.3 ms` p99、`Stage 2` 落地后 1440p `BLIT_VOXEL > 1.0 ms`、`HAND_SUBFRAME > 0.06 ms`，或 Nsight/RGP 实测 `micro_quad_raster` L2 扇区浪费 `> 15%`。

### [DEC-20261207-02] 无限 Reversed-Z `VisBuffer64`、`Stream 3` 几何键与 `ATOMS.CAS.64` 边界 `tags: [visbuffer, stream3, u35, horizon]`
- **定案与放弃**：维持无限远 Reversed-Z `revZ24 + 40-bit VisPayload`（`0.05m..46.3 km+`）与 `FACE_INSET >= 0.005m`；前瞻锁定 `Stream 3`（`PRIM_STREAM_HORIZON_HF=3u`，`U3.5`）使用 `26-bit` 几何键 `ring:2|layer:1|triHalf:1|cellX:11|cellZ:11` + `payload[28:26] = csgFace3` 在 `BLIT_HORIZON` 做全 FP32 无状态重求交；硬件 `ATOMS.CAS.64` 仅限 Post-Core Subgroup 预归约后的低冲突 Tile-LDS 微原语（`<= 24 KB/WG`）。放弃有限远平面裁切、`6-bit` 重心量化与非 Post-Core 64-bit LDS 自旋锁。
- **成立前提**：`0.05m` 近平面下 `46.3 km` 仍具亚米步长与 `3.9 mm` `camRel` 精度，并发 `ownerSlot <= 4,194,304`。
- **Kill-Switch**：`0.05m..46.3 km+` 出现可见 `revZ24` Z-fighting / 重心撕裂、`Stream 3` 变焦 CSG 失真，或并发 `ownerSlot > 4,194,304`。

### [DEC-20261207-04] 单一 `CanvasSurface` 窄腰与 $O(N)$ 编译期图层栈 `tags: [stage3, shader-pack, canvas-surface, cone-trace]`
- **定案与放弃**：`Stage 3` 将 `Stream 0/1/2`、`HandTileRoi` 与 `< 0.1%` `FallbackSurfaceAdapter` 封装于解码头后统一输出单一 `CanvasSurface`（单 `uint32` 双 `oct16` `geoNormal`/`shadedNormal`）喂给 `TILE_SURFACE_SHADE`，配对 `TRANSLUCENT_SURFACE_SHADE`（活性门控 `0 B` 消除的 `opaque_scene_color/depth`）；按 `DriverIsaMetrics` 执行 `DIRECT_FUSED (<= 64/96 VGPR && LocalMem == 0 B)` / `SPLIT_GBUFFER` 二元门控并暴露 12–16 步 `voxelcConeTrace*` SDK。放弃 $2^N$ PSO 组合、双套光影包与向外部直接导出 `common.material_eval`。
- **成立前提**：Slang SSA/DCE 在 `<= 2` 套拓扑内裁净未用字段；3D TMU 锥追在 12–16 步满足远山软阴影与反射。
- **Kill-Switch**：单光影包冷编译 `> 3.0 s`、有效 `VkPipeline` 变体 `> 16`，或 `DIRECT_FUSED` 越过 `64/96` VGPR 悬崖未自动回退 `SPLIT_GBUFFER`。

### [DEC-20261210-02] 单轨整合演进序与诚实四轨门禁 `tags: [roadmap, gates, l3, l3-perf]`
- **定案与放弃**：严守单轨串行推进（同一时刻最多 `1` 条活跃 Track）：`U1..U3 / D1 / L-0..L-2 / L-4` 已验收合入 `main`（`L-3` Phase-0 `NO-GO` 封存）；后续按序承接 `U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`（外部双 JVM 基准 Mod 独立运行；`U3.5` 严守后置 `Stage 3` 直写 `CanvasSurface`）。放弃回滚 `L-0` 前基线与跨文档复写易变阈值。
- **成立前提**：4 轨物理隔离（`gpuSmoke` / `runClientVvl` / `runClientSyncVal` / 无 VVL `runClientWithAgent` `e2a-live`）与发布包 `0 B` 调试泄漏守卫持续有效。
- **Kill-Switch**：任一阶段触发 `[DEC-20261217-01]` 或所在 Track `spec.md` 专属 Kill-Switch 时立即阻断下游阶段并重审。

### [DEC-20261217-01] 硬件预算标定、诚实三态门禁与 `U3.5` 衔接契约 `tags: [lod, budget, gates, u35]`
- **定案与放弃**：`Track L-4` 主体（1-Slice 嵌套单调 `LOD 0..4`、`fine1m->2m` 原地降级、`512c` 高空静默与诚实三态门禁）已合入并由 `E2aGateThresholds.java` / 测试锁死；保留跨轨持续前瞻红线：GP104 `BLIT_VOXEL <= 64 VGPR` 且 `0 B LocalMem / 0 Spill`、8 GB VRAM 上限 `2.45 GiB (2,508.8 MiB)`、原始 `frames.csv` 无 GC 扣除三态裁决（`PASS >= 60` / `INCONCLUSIVE_HOST_NOISE [45, 60)` / `FAIL`）；并锁定 `Track U3.5` 衔接契约：`[384c..512c]` 蓝噪点交错退场、`[256c..512c]` 远景法线柔化与共源 `voxelcSampleHorizonShadow`、`SectionVisualIR` 单遍顺手提取 `HorizonHfCellSummary`（严禁双轨 `.mca` 烘焙）。放弃互斥 Cut-Set、4 象限超节点与一切 GC 扣除/45 FPS 放行豁免。
- **成立前提**：GP104 `<= 64` VGPR 保 50% Occupancy；8 GB Arena + `ClipmapVolume3D` + 未来 `U3.5` 合计 `1,535.7 MiB` 远低于 `2.45 GiB`；`L-3` 维持 `NO-GO`。
- **Kill-Switch**：实机出现 `LocalMem > 0 B` / 任一 Spill / `BLIT_VOXEL > 64 VGPR` / 8 GB 显存 `> 2.45 GiB`、无 GC 扣除 Lane-4 原始 `1% low < 60`（非主机噪声）或 `spikes > 50 ms > 0` / `droppedFrameCount > 0` / `exitFlushMs > 100 ms`，或 `512c` 静默/`1m->2m` 降级/`LevelChunk` 堆泄漏回归时阻断下游并重审。
