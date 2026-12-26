SUPERSEDED_BY: DEC-20261210-02 (updated with Track L-4) & DEC-20261217-01
ARCHIVED_DATE: 2026-12-17
ARCHIVE_REASON: Roadmap pre-L-4 snapshot archived after L-0..L-2 completion, L-3 Phase 0 NO-GO deferral, and insertion of Track L-4 (LOD Clean Closure & Honest Gates) before U4.

### [DEC-20261210-02] 单轨整合路线（Pre-L-4 快照：`U1..U3 [已完成] -> D1 [观测收尾] -> L-0 -> L-1 -> L-2 -> L-3 -> U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`）
- **定案结论 (Decision)**: 坚持严格单轨推进（同一时刻仅允许 `1` 条活跃 Track）：`U1..U3` 已验收完成、`D1` 观测收尾后，按 **`L-0 (10-Module Split) -> L-1 (Nested Monotone Core) -> L-2 (Decoration IR & Clean CanvasSurface) -> L-3 (Gated Anisotropic Slabs) -> U4 -> Stage 2 -> Stage 3 -> U3.5 -> P6`** 串行推进（已废除旧 `U3.1`，于提交 `fc63be7e` 删除）；统一 LOD 底座重塑细节受 `[DEC-20261216-01]` 约束，之后再依次推进 `U4`、`Stage 2`、`Stage 3`，并将 `U3.5` 严格后置于 `Stage 3` 之后一次性直写 `CanvasSurface` + `voxelcSampleHorizonNormal`，最终衔接 `P6`。
- **核心取舍 (Why & Rejected Alternatives)**: 推迟 `U3.5` 至 `Stage 3` 之后避免 `BLIT_HORIZON` 临时着色器双写与 `512c` 法线撕裂，先通过 `L-0..L-3` 重构 10 模块骨架、嵌套单调驻留、纯净 `CanvasSurface` 与门控各向异性底座后再承接 `U4`/`Stage 2`/`Stage 3`；所有易变数值门槛唯一驻留各活跃 Track `spec.md` 与执行评估器中。
- **成立前提 (Assumptions)**: 4 轨物理隔离与 `voxelc-render-debug` 持续拦截视觉与性能回退，发布 JAR 维持 `0 B` 调试泄漏。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 任一阶段触发 `[DEC-20261216-01]` 或其所在活跃 Track `spec.md` 专属 Kill-Switch 时立即阻断下游阶段并重审。
