# 3-Tier Decision Metabolism Protocol ("决策落盘与分级新陈代谢协议")

*Note for Coordinator: Load this reference lazily in **Phase 5** (after user ruling) so Phases 0--4 stay lean.*

To keep historical rulings from **evaporating** (self-contradiction), **ossifying into untouchable dogma**, or **bloating daily Coding Agent context** (`Lost-in-the-Middle`), every council ruling is routed into one of three tiers and pruned under explicit user confirmation.

---

## 1. The Three Metabolic Tiers

| Tier | Target Location | Lifespan & Audience | Routing Rule |
| :--- | :--- | :--- | :--- |
| **Tier 1: Constitutional Invariant (`架构宪法铁律`)** | `./conductor/architecture-paradigms.md` (+ mechanical `javac` / `contractTest` CI guard) | Permanent; loaded by all agents | Proven cross-module boundaries, memory/concurrency laws, and silicon invariants already merged on `main` and mechanically guarded by CI. |
| **Tier 2: Active Stage Decision (`活跃阶段契约`)** | `./conductor/decisions/ACTIVE.md` (**Hard Cap: `<= 15` entries, `<= 6` lines each**) | Forward-looking only; bounded by `Kill-Switch` & `Graduation` | Cross-track architectural, silicon-vs-DX, or staging contracts **not yet fully enforced by CI**. |
| **Tier 3: Track-Scoped Tactic (`局部战术权衡`)** | `./conductor/tracks/<track_id>/spec.md` | Auto-retires when Track archives | Implementation details, local thresholds, and scope boundaries confined to a single Track. |

---

## 2. Mandatory Compact Schema for `./conductor/decisions/ACTIVE.md`

- **Hard Size Ceiling (`<= 15` entries, `<= 6` lines per entry)**: Daily coding agents read `ACTIVE.md`. Never expand past 15 entries and never append `"落地状态 / Delivery Battle Reports"`.
- **Single-Source Threshold Discipline**: Keep volatile numeric gate tables and CLI presets in **one** place — the active Track's `spec.md` + executable evaluator (or `./conductor/tech-stack.md` for global baselines). `ACTIVE.md` stores durable constraints and kill-switch triggers by reference rather than duplicating threshold tables across files.

~~~markdown
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束：明确接下来必须守什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <赖以成立的当前阶段/硬件/基线前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
~~~

---

## 3. Scaled 3-State Audit & User-Gated Pruning Rules

### Step A — Round-0 Scan (`fact-checker`)
1. **Every Session (Topic-Scoped Check)**: Check all entries in `ACTIVE.md` for overlap or tension with `<TOPIC>`, flagging:
   - `[KILL_SWITCH_HIT]`: Assumption invalidated or kill-switch metric breached -> unlocked for council redesign.
   - `[PARTIALLY_STALE]`: Overlaps `<TOPIC>` or lists completed milestones -> candidate for Phase-5 in-place consolidation.
2. **Heavy Gear Sessions OR `ACTIVE.md >= 10` Entries (Full Graduation Sweep)**: Also verify remaining entries against `main` + CI to flag:
   - `[GRADUATED_TO_CI]`: 100% merged on `main`, codified in `./conductor/architecture-paradigms.md`, and mechanically enforced by `javac` / boundary / L1 tests -> candidate for cold-storage archival.

### Step B — Explicit User Approval Gate (Phase 3 -> Phase 5)
- **Non-Negotiable Rule**: Coordinator MUST list exact `[DEC-*]` IDs proposed for archival or in-place merge in Phase 3. `scribe` may ONLY archive, overwrite, or promote entries that the user confirmed.

### Step C — Cold Storage Execution (`scribe` in Phase 5)
1. **Graduate & Archive (`[GRADUATED_TO_CI]`)**: Ensure the 1-line rule exists in `./conductor/architecture-paradigms.md`, remove the entry from `ACTIVE.md`, and write `./conductor/decisions/archive/DEC-YYYYMMDD-XX-<slug>.md` preserving original text + `RETIREMENT_REASON: GRADUATED_TO_CONSTITUTION_AND_CI (<paradigm section + test class>)`.
2. **Consolidate In Place (`[PARTIALLY_STALE]` & Superseded)**: Refresh stale entries in place instead of stacking duplicate `[DEC-*]` blocks. When an older DEC ID is superseded by a new DEC ID, archive the old snapshot to `./conductor/decisions/archive/` with `SUPERSEDED_BY: DEC-...`.
3. **Track Handoff Hygiene (when user requests syncing to `conductor/tracks/<track_id>/spec.md`)**: Anchor prose with agreed core data layouts & classpath libraries to reuse, list explicitly deferred hooks not to pre-build, keep validation-layer overhead out of performance gates, mark unmeasured host/FPS targets `Provisional` until baseline calibration, and treat approximate refactor size expectations as soft review hints rather than binary LOC gates.