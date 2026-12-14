# Archived Decision: `[DEC-20261212-01]`

- **Archived At**: `2026-12-14`
- **Retirement Status**: `GRADUATED_TO_CONSTITUTION_AND_CI`
- **RETIREMENT_REASON**: `GRADUATED_TO_CONSTITUTION_AND_CI (architecture-paradigms.md §3/§4 + U2SidecarRetirementContractTest, BskSurvivalCodecTest, ConservativeTwoShellCanopyTest, ChainMergeTilingTest, ShaderStaticMetricsReportTest)`

---

## Original Active Record

### [DEC-20261212-01] LOD 0 Stream-1 `BSK-on-80B`、4-Shell 由内而外树冠实心化与跨频段基础 (`Track U2` 已归档)
- **定案结论 (Decision)**: 在 `80 B GeneralQuad`（`+0 B` VRAM、`Set 0 [7]` `64 B` fallback）上固化 **BSK-on-80B + 跨频段基础**：`packedColor.A` / 基轴半透明 `packedLight[31:24]` 存 `u8 dSurv` 并按降序 `O(n+256)` 零分配计数排序（`SectionMeta.reserved.x` 单调早退 + 3D 块连贯 `1/d` 平滑退场）；`g_SecMinDistEff` 符号位零寄存器 `LOD >= 1` 门控（`QSG <= 72 sm_61/sm_75, <= 75 sm_70`，`+0` 寄存器）+ `1.0 * R_live` 显眼 `rank 0` 植被桥接；树冠采用 **4 层由内而外 SWAR 腐蚀**（`Shell 3/2` 退场、动态 `LAYER_CUTOUT` `Shell 1` `44m` 优先实心化且望远镜 `0 ms` 反实心化、`Shell 0` `84m` 保留外圈绒感、`[-0.20, 1.20]^3` 三轴对称防雨伞分层 + `<= 4×4` 2D 合并）；`RMC`/`RLC` 读取 `u8 × u8 tileSpan` + Tier-A `MacroMask` UV 修复 + `capAniso = !hasTileRepeat`；1D 链 CPU 静态合并封顶 **`maxChainSpan = 4`**（`!hasBakedVertexLight + useSmoothLightGrid`）；跨存档切世界自动刷盘并驱逐旧 `.vclod` 内存，切世界保留 Tier-A 描述符追踪；`SQ48` 延至 Post-`U4`。
- **核心取舍 (Why & Rejected Alternatives)**: 否决 5 桶前缀、Y 轴单向实心化（俯视雨伞分层）、16 格无上限 1D 合并（斜线 AABB $L^2$ 膨胀）与立即 `SQ48`；开发启动默认 `-Xms1G -Xmx8G`（仅 Lane-4 `-Dvoxelc.automation=true` 锁定 `-Xms8G`），避免 128× 资源包与 8 GB 预提交叠加触发系统 Commit OOM。
- **成立前提 (Assumptions)**: `QUAD_SETUP_GENERAL` 保持 `secMinDistEff` 早退、`blit_general` 保持 `!hasBakedVertexLight` 守卫，且 `gpuSmoke` 实测 `QSG <= 48`、`RT <= 64` 活 VGPR 与 `0 B` LocalMem。
- **失效与重审触发器 (Kill-Switch / Revisit When)**: `gpuSmoke` 实测 `QUAD_SETUP_GENERAL > 48` 活 VGPR / 任何 Spill，或 Lane-4 森林/平原 `1% low` 退化 `> 3%`，或出现 `RD` 内硬切环/雨伞分层/材质包黑洞；`Track U4` 完成全量 Stream-1 Tier-A 后重审启动 `SQ48`（Escalation #1）。
