# 3-Tier Decision Metabolism Protocol ("决策落盘与新陈代谢协议")

To prevent historical decisions from either **evaporating from memory** (causing repeated self-contradiction every two weeks) or **ossifying into sacred dogma** (handcuffing VoxelC's future evolution), every finalized council decision MUST be routed through one of three metabolic tiers by `scribe`.

---

## 1. The Three Metabolic Tiers

| Tier | Where It Lives | Lifespan & Visibility | When to Use |
| :--- | :--- | :--- | :--- |
| **Tier 1: Constitutional Invariant (`架构宪法铁律`)** | [conductor/architecture-paradigms.md](../../../../conductor/architecture-paradigms.md) (+ `contractTest` CI guard) | Long-lived; read by all agents | Cross-module boundaries, zero-allocation hot-path laws, hardware safety invariants proven across multiple stages. *(Note: `scribe` drafts the proposed diff; Coordinator asks user before editing `architecture-paradigms.md`.)* |
| **Tier 2: Active Stage Decision (`活跃阶段契约`)** | [conductor/decisions/ACTIVE.md](../../../../conductor/decisions/ACTIVE.md) (**Hard Cap: `<= 15` entries**) | Bounded by explicit `Kill-Switch / Revisit Trigger` | Directional architectural, hardware-vs-DX, or roadmap trade-offs whose validity depends on current project stage, hardware targets, or assumptions. |
| **Tier 3: Track-Scoped Tactic (`局部战术权衡`)** | Target Track's `conductor/tracks/<track_id>/spec.md` | Auto-retires when the Track completes | Implementation-specific choices confined to a single upcoming or active Track. *(Written only if user opts in at Phase 5 handoff.)* |

---

## 2. Mandatory Schema for `conductor/decisions/ACTIVE.md`

Every entry in `ACTIVE.md` MUST stay compact (`<= 8` lines / single table row + bullet block) and **MUST include a concrete `失效/重审触发器 (Kill-Switch / Revisit Trigger)`**. Vague triggers like *"when needed in the future"* are forbidden.

Valid Kill-Switch examples:
- **Milestone-bound**: *"进入 `stage3_shader_operator_fusion` 或开放第三方自定义着色器阶段时自动重审"*
- **Metric-bound**: *"当 `BLIT_VOXEL` 实测超过 `0.35 ms` 或 live ISA VGPR 突破 `64` 时自动失效"*
- **Assumption-bound**: *"仅在尚未启用 Tier-A KTX2 数组纹理池的前提下成立；Phase 3 合入后废止"*

### Entry Template

```markdown
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句核心决定，明确做什么、不做什么>
- **核心取舍 (Why & Rejected Alternatives)**: <当时为了保什么而牺牲了什么；为什么否决了方案 B>
- **成立前提 (Assumptions)**: <本决定赖以成立的当前项目/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体的 Track 节点、量化指标阈值或架构事件；一旦触发，本条不再具有约束力>
```

---

## 3. Metabolic Turnover Rules (Preventing Bloat & Dogma)

1. **Cold Storage Isolation (`conductor/decisions/archive/`)**:
   - Whenever an active decision is **overturned**, **expired via its Kill-Switch**, or **promoted to Tier 1 (`architecture-paradigms.md`)**, `scribe` removes it from `ACTIVE.md` and writes a permanent archival record to `conductor/decisions/archive/DEC-YYYYMMDD-XX-<slug>.md` recording:
     - Original decision & assumptions
     - Date & reason of retirement (`SUPERSEDED_BY: DEC-...`, `EXPIRED_TRIGGER_MET`, or `PROMOTED_TO_CONSTITUTION`)
   - **Daily Coding Isolation**: Normal coding agents do NOT load `conductor/decisions/archive/`. Only `fact-checker` queries `archive/` during council sessions when checking *"Did we already debate and reject this idea before, and do those old reasons still hold today?"*
2. **Hard Capacity Watermark (`<= 15` Active Entries)**:
   - Before adding entry `#16` to `ACTIVE.md`, `scribe` MUST audit existing entries and propose at least one candidate to **Archive** (trigger already met / track finished), **Merge** (consolidate related decisions), or **Promote** (battle-tested into `architecture-paradigms.md`), confirmed with the user via Coordinator.
3. **Round-0 Auto-Challenge**:
   - In every council meeting's Phase 1, `fact-checker` scans `ACTIVE.md` against current [conductor/tracks.md](../../../../conductor/tracks.md) progress. Any decision whose Kill-Switch milestone has arrived is flagged `[METABOLISM_DUE]` upfront so old compromises never silently block new stages.
