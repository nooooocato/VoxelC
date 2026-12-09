# 3-Tier Decision Metabolism Protocol ("决策落盘与每会强制三态新陈代谢协议")

To prevent historical decisions from **evaporating from memory** (self-contradiction), **ossifying into sacred dogma**, or **polluting daily Coding Agent context** (`Lost-in-the-Middle` bloat), every council session MUST run a **pre-debate 3-state audit in Round 0** and **post-decision pruning in Phase 5**.

---

## 1. The Three Metabolic Tiers

| Tier | Where It Lives | Lifespan & Visibility | When to Use |
| :--- | :--- | :--- | :--- |
| **Tier 1: Constitutional Invariant (`架构宪法铁律`)** | [conductor/architecture-paradigms.md](../../../../conductor/architecture-paradigms.md) (+ `javac` / `contractTest` CI guard) | Long-lived; read by all agents | Cross-module boundaries, zero-allocation/exhaustive-table laws, and silicon invariants already proven in `main` and mechanically enforced by CI. |
| **Tier 2: Active Stage Decision (`活跃阶段契约`)** | [conductor/decisions/ACTIVE.md](../../../../conductor/decisions/ACTIVE.md) (**Hard Cap: `<= 15` entries — NEVER expand to 30!**) | Forward-looking only; bounded by `Kill-Switch` & `Graduation` | Unfinished cross-track architectural, silicon-vs-DX, or roadmap constraints that are **not yet fully enforced by CI**. |
| **Tier 3: Track-Scoped Tactic (`局部战术权衡`)** | Target Track's `conductor/tracks/<track_id>/spec.md` | Auto-retires when the Track archives | Implementation choices confined to a single upcoming or active Track. |

---

## 2. Mandatory Compact Schema for `conductor/decisions/ACTIVE.md`

- **Hard Cap `<= 15` Entries & Compactness (`<= 6` lines per entry)**: Daily coding agents read `ACTIVE.md`. Expanding past 15 entries causes severe token bloat and instruction dilution.
- **Forward-Looking Only (Zero Battle-Report Bloat)**: Do **NOT** append `"落地状态 (Delivery)"` summaries or keep already-archived track histories inside `ACTIVE.md`. Once a rule is merged and guarded by CI + `architecture-paradigms.md`, archive it!
- **Concrete `失效与重审触发器 (Kill-Switch)`**: Must cite a specific track milestone, quantitative metric (`VGPR > 64`, `ms > X`, `VRAM > Y`), or architecture event.

```markdown
### [DEC-YYYYMMDD-XX] <简明决策标题>
- **定案结论 (Decision)**: <1~2句前瞻性现行约束：明确接下来必须守什么、禁什么>
- **核心取舍 (Why & Rejected Alternatives)**: <保什么、牺牲什么、否决了什么>
- **成立前提 (Assumptions)**: <赖以成立的当前阶段/硬件前提>
- **失效与重审触发器 (Kill-Switch / Revisit When)**: <具体量化阈值、里程碑或架构事件>
```

---

## 3. Per-Meeting Mandatory 3-State Audit & Pruning Rules (Runs on EVERY Session!)

> **Anti-Accumulation Law**: Do **NOT** wait until entry `#16` to clean `ACTIVE.md`! Every single council session executes the two-step loop below even when `ACTIVE.md` only has `5 / 15` entries.

### Step A — Round 0 Pre-Meeting Scan (`fact-checker` + Coordinator)
Before domain seats debate, `fact-checker` scans **every** entry in `ACTIVE.md` against `main` code, `conductor/tracks.md`, `conductor/architecture-paradigms.md`, and CI tests, flagging any matching entry with one of three tags:
1. 🔴 **`[KILL_SWITCH_HIT]`**: Assumption broken or metric threshold breached -> unlocked for the council to overturn or replace.
2. 🟢 **`[GRADUATED_TO_CI]`**: Feature/refactor is 100% merged on `main`, its 1-line law exists in `architecture-paradigms.md`, and `javac` / `ArchitectureBoundaryGuardTest` / L1 `contractTest` mechanically blocks regressions -> queued for Phase-5 archival.
3. 🟡 **`[PARTIALLY_STALE]`**: Lists completed/archived tracks in a roadmap queue or overlaps with today's agenda -> queued for Phase-5 **in-place refresh/consolidation** rather than appending a separate overlapping `[DEC-*]`.

### Step B — Phase 5 Post-Decision Pruning & Cold Storage (`scribe`)
At the end of **every** session where `ACTIVE.md` is updated:
1. **Graduate & Archive (`[GRADUATED_TO_CI]`)**: Move graduated entries out of `ACTIVE.md` into `conductor/decisions/archive/DEC-YYYYMMDD-XX-<slug>.md` recording original text + `RETIREMENT_REASON: GRADUATED_TO_CONSTITUTION_AND_CI (<paradigm section + test class>)`.
2. **Consolidate In Place (`[PARTIALLY_STALE]` & Superseded)**: Update partially stale roadmap/contract entries in place (removing already-archived track steps and merging overlapping amendments; if an older DEC ID is folded into a new DEC ID, archive the old snapshot to `conductor/decisions/archive/` with `SUPERSEDED_BY: DEC-...`).
3. **Cold Storage Isolation**: Daily coding agents NEVER load `conductor/decisions/archive/`; only `fact-checker` consults `archive/` when checking whether a newly proposed idea was previously falsified.
4. **Single-Source Threshold Discipline (Anti-Context-Pollution)**: Keep volatile numeric gate thresholds and CLI parameter presets in **one** place—the active Track's `spec.md` and its single executable evaluator (`tools/E2aLiveEvaluator.java`). `ACTIVE.md`, `architecture-paradigms.md`, workflows, and council charters store durable direction, boundaries, and kill-switch principles by reference rather than copying full threshold tables (eliminating stale-number drift across files).
