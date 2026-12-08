# Archived Decision: `[DEC-20261207-06]`

- **ARCHIVED_AT**: `2026-12-08`
- **RETIREMENT_REASON**: `GRADUATED_TO_CONSTITUTION_AND_CI (architecture-paradigms.md §3 + GpuProfileRegistryTest + ArchitectureBoundaryGuardTest; landed in 496d59a7)`

---

## Original Active Record

### [DEC-20261207-06] 同代异构芯片五级分级路由（细粒度硬件加速探针 ∩ 芯片簇级 Profile 级联）
- **定案结论 (Decision)**: 维持 3 个实接 `BackendProfile`（`BASELINE_SSBO`、`IMR_SSBO_MINMAX`、`IMR_SSBO_MODERN_FP16`），严禁仅凭世代名推断指令吞吐；统一采用“Vulkan 细粒度硬件加速探针（`4x8BitPacked`、`cooperativeMatrix`、`rayQuery`）∩ `GpuProfileRegistry` 五级 JSON 级联（`default -> tier -> vendor -> arch -> chip`）”区分同代异构核心（如 `GP104 sm_61` vs `GP100 sm_60`、`TU116` vs `TU106`）。
- **核心取舍 (Why & Rejected Alternatives)**: 防止 `IMR_DISCRETE` 误判 `fastHalf` 与驱动软件模拟伪加速，同时避免维护数百张 PCI-ID 硬编码表。
- **成立前提 (Assumptions)**: 吞吐率悬崖可由 `< 12` 个芯片簇 JSON 结合 Vulkan 1.2+ 属性探针精确覆盖。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: 当 `/gpu_profiles/chip_*.json` 超过 `12` 个，或 Vulkan 属性无法区分同簇内致命吞吐悬崖导致选错 Profile 时，触发启动微基准自检（Micro-Benchmark Probe）重审。
