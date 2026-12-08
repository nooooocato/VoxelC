# Archived Decision: `[DEC-20261207-03]`

- **Archived At**: `2026-12-08`
- **Retirement Status**: `SUPERSEDED_AND_CONSOLIDATED_BY: DEC-20261208-02`
- **Reason**: `Track 0`, `#1 Stage 1`, and `#2 P4 (dual_tier_texture_contract_p0_20261204)` completed and archived on `main`; remaining Meta-Tooling Freeze (`P6` frozen until `P3` 128-chunk flight gate passes) and active Canvas-First queue (`P2.1 -> P3 -> P3.5 -> Stage 2 -> Stage 3`) were consolidated in place into `[DEC-20261208-02]` in [ACTIVE.md](../ACTIVE.md).

---

## Original Active Record

### [DEC-20261207-03] 元工具冻结令与“画布优先”5-Track 路线图倒转
- **定案结论 (Decision)**: 立即冻结 Agent/Debug 元工具功能扩张（废止 `P0.5 human_ai_copilot_ab_hotswap_20261207`；将 `P6 rendering_research_workbench_p6_20261207` 剥离 `P0.5` 耦合后延后至随机 GI/TSR 阶段按需启用）；无需推倒重写引擎，核心路线图重排为：`#1 Stage 1 -> #2 P4 (KTX2/BCn) -> #3 P5 (Slab Arena + Clipmap LOD 0..5 + ClipmapVolume3D Sampler3D + Async DMA) -> #4 Stage 2 -> #5 Stage 3`。
- **核心取舍 (Why & Rejected Alternatives)**: 扭转“41.6% 运行时 Java 造显微镜工具却任由世界流丢块、`voxelc-texture` 仅 19 行空桩”的路线倒置，以最小改动盘活现有 5 份高质量 Track 设计，优先交付无瑕基础画布。
- **成立前提 (Assumptions)**: 现有 `P0` `VoxelCDebugCli`（像素 X-Ray、`VisualDiffOracle`、`/api/shader-isa`、`.voxelc-repro`）与本地 `.venv` 临时脚本足以支撑 `#1–#5` 确定性画布与图层底座研发。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `#1 Stage 1`、`#2 P4`、`#3 P5` 全部闭环并通过“128 区块鞘翅飞行 10 分钟 0 丢块、0 显存碎片、1440p `1% Low >= 60 FPS`”生死门后，解除 `P6` 科研裁判台冻结。
