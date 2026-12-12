# 3-Tier Decision Metabolism Protocol ("决策落盘与三态新陈代谢协议")

Loaded in **Phase 5** after user ruling so historical decisions neither evaporate from memory, ossify into unchallengeable dogma, nor bloat `./conductor/decisions/ACTIVE.md` for daily coding agents.

---

## 1. The Three Metabolic Tiers

| Tier | Canonical Location | Lifespan & Audience | When to Use |
| :--- | :--- | :--- | :--- |
| **Tier 1: Constitutional Invariant (`架构宪法铁律`)** | `./conductor/architecture-paradigms.md` (+ mechanical `javac` / L1 `contractTest` CI guard) | Long-lived; read by all agents | Cross-module boundaries, zero-allocation/data-plane laws, and silicon invariants already merged on `main` and mechanically enforced by CI. |
| **Tier 2: Active Stage Decision (`活跃阶段契约`)** | `./conductor/decisions/ACTIVE.md` (**Hard Cap: `<= 15` entries, `<= 6` lines each**) | Forward-looking only; bounded by `Kill-Switch` & `Graduation` | Active cross-track architectural, silicon-vs-DX, or staging contracts **not yet fully guarded by CI**. |
| **Tier 3: Track-Scoped Tactic (`局部战术权衡`)** | `./conductor/tracks/<track_id>/spec.md` | Auto-retires when the Track archives | Implementation choices, reused libraries, SSOT numeric gate thresholds, and `Provisional` performance baselines scoped to one Track. |

---

## 2. Mandatory Compact Schema for `./conductor/decisions/ACTIVE.md`

- **Hard Size Cap (`<= 15` entries, `<= 6` lines per entry)**: Daily coding agents load `ACTIVE.md`; exceeding 15 entries dilutes instruction following.
- **Forward-Looking Constraints Only**: Never append `"落地状态 / Delivery"` battle reports or completed track logs into `ACTIVE.md`.
- **Concrete `失效与重审触发器 (Kill-Switch)`**: Cite a verifiable track milestone, quantitative threshold breach, or architectural event.

~~~markdown
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束：明确接下来必须守什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <赖以成立的当前阶段/硬件/负载前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
~~~

---

## 3. Scaled 3-State Scan & User-Confirmed Pruning Rules

### Step A — Round-0 Scan (`fact-checker`)
1. **Every Session (Topic-Scoped)**: Scan `ACTIVE.md` for entries touching `<TOPIC>` whose assumption or threshold broke (`[KILL_SWITCH_HIT]`, unlocked for council redesign) or that overlap `<TOPIC>` / list completed milestones (`[PARTIALLY_STALE]`, candidate for in-place refresh/merge).
2. **Whole-Brain / Deep-5 Sessions OR `ACTIVE.md >= 10` Entries (Full Sweep)**: Scan all entries in `ACTIVE.md` to also flag `[GRADUATED_TO_CI]` (100% merged on `main`, documented in `architecture-paradigms.md`, and mechanically enforced by CI).

### Step B — Phase-5 User-Approved Execution (`scribe`)
`scribe` executes **ONLY actions explicitly confirmed by the user** in Phase 3/5:
1. **Graduate & Archive (`[GRADUATED_TO_CI]`)**: Confirm/insert the approved 1-line rule in `./conductor/architecture-paradigms.md` and move the old `ACTIVE.md` entry into `./conductor/decisions/archive/DEC-YYYYMMDD-XX-<slug>.md` with `RETIREMENT_REASON: GRADUATED_TO_CONSTITUTION_AND_CI (<paradigm section + CI test>)`.
2. **Consolidate In Place (`[PARTIALLY_STALE]` & Superseded)**: Refresh or merge overlapping entries in place inside `ACTIVE.md` rather than stacking duplicate `[DEC-*]` blocks; if an older DEC ID is superseded by a new DEC ID, archive the old snapshot to `./conductor/decisions/archive/` with `SUPERSEDED_BY: DEC-...`.
3. **Track Handoff, Write-Time `plan.md` Pairing & Single-Source Threshold Discipline (Tier 3)**: When user-confirmed writes modify `./conductor/tracks/<track_id>/spec.md` (chosen data representation, reused classpath libraries, deferred hooks, `Provisional` baselines, or SSOT gate thresholds), **pair the write with `./conductor/tracks/<track_id>/plan.md`** so affected `FR-*`, scope boundaries, and acceptance oracles stay mapped to pending/delta tasks and gates (plus `metadata.json` `governing_decisions` / `updated_at` if `[DEC-*]` links changed). **Immutable History Guard**: Never alter or uncheck completed `[x]` milestones or `[checkpoint: <sha>]` phases in `plan.md`—when amending an active or partially completed phase, adjust only pending `[ ]` tasks or append a delta/follow-up task/phase. Keep volatile numeric gate thresholds in the active Track's `spec.md` (SSOT), paired `plan.md` gates, and executable evaluator rather than duplicating threshold tables across `ACTIVE.md` and `architecture-paradigms.md`.