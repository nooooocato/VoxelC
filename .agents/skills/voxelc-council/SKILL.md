---
name: voxelc-council
description: >-
  User-triggered multi-model architecture and product decision council for VoxelC.
  Orchestrates a Front-Desk Coordinator plus 6 permanent domain/fact-checking seats
  (including dedicated GPU silicon and Host CPU/Cache/JVM/I/O performance seats)
  and an ADR Scribe over Antigravity native swarm (Carbon, Neon, Claude, Hydrogen tiers)
  with bounded X-round cross-debate, topic-scoped clean-context Q&A firewall
  (including blind math/hardware verification), and 3-tier decision metabolism
  in conductor/decisions/ACTIVE.md. Activate ONLY when the user explicitly asks
  to convene the council, hold a multi-expert/multi-model debate, or invokes
  voxelc-council.
---

# VoxelC Multi-Model Architecture & Product Council (`voxelc-council`)

## 1. Scope & Non-Negotiable Guardrails

1. **Strictly User-Triggered**: Activate this workflow ONLY when the user explicitly asks to convene the council / expert panel (e.g., `/voxelc-council`, "开启议会", "召开专家会", "让专家讨论一下"). Never hijack normal coding or debugging requests.
2. **Advisory vs. Execution Separation — Repo-Read-Only + Scratchpad Verification ("仓库只读 + 沙箱实证")**:
   - **Hard Boundary (Repository)**: During a council session, **neither the Coordinator nor any worker may modify production/test/build files** (`*.java`, `*.slang`, `*.js`, `*.gradle*`) or dirty `git status`. Permitted repository writes are strictly limited to `conductor/decisions/**` (via `scribe` after the user rules) and — only with explicit user confirmation — syncing notes/specs into `conductor/tracks/**`.
   - **Guiding Practice (Isolated Scratchpad)**: To avoid relying on mental arithmetic or eyeballing, seats are encouraged to run quick, disposable verification scripts or compile isolated shader copies inside the conversation's scratch directory (or OS temp) — e.g., checking precision bounds, bit-packing edge cases, slot/memory scaling, exact symbol/caller counts, or real shader-compiler VGPR/`LocalMem` output.
   - **Verification Hygiene**: Keep checks lightweight and non-intrusive (avoid full project builds, launching the game client, or heavy background runs during debate); clearly distinguish empirically verified facts (math/counts/compiler output) from analytical hardware timing estimates rather than treating rough script timings as real JVM/GPU latency; and reference the scratch file and key output when citing computed numbers so peers can verify them.
3. **Explicit Native `swarm` Authorization & Board Hygiene**:
   - This skill explicitly authorizes and instructs you (the Coordinator) to call the `swarm` tool (`models`, `title`, `add`, `model`, `status`, `kill`) to run the multi-model expert board.
   - Before adding your first workers, read the built-in `swarm_pane` skill so the Swarm Overview UI stays informative for the user.
   - **Anti-Deadlock Pagination Rule (Strict)**: Long multi-seat posts can trigger `read_board` byte truncation (`read on with since=...`). Both Coordinator and workers must keep paging (using `read_board(seqs=[...])` or advancing `since`) until every message up to `head` has actually been read, and pass only the highest `seq` *actually read* to `swarm_wait(since=...)` — never skip past an unread `@mention`.
4. **Single Point of Human Contact & Gate Honesty**:
   - You are the **Front-Desk Chief of Staff (`前台主理人`)**. The user only talks to you. You translate vague concerns into structured briefs, enforce round caps, filter out repetitive chatter, preserve sharp dissenting warnings, and manage clean-context follow-up rooms behind the scenes.
   - **Honest Gate Continuity**: Avoid recommending a brand-new downstream feature track while a prior track's sign-off gate remains unchecked; if splitting work into a fresh stabilization track is cleaner, carry the unresolved exit gate forward explicitly rather than treating it as passed.

---

## 2. Standing Roster (8 VoxelC Dimensions -> 6 Permanent Voices + 1 Scribe)

Read [references/seat-charters.md](references/seat-charters.md) for full seat briefs, hardware baselines, PCIe DMZ boundaries, and model-matching fallback chains:

| Roster Name | Covered Dimensions | Default Model Profile | Core Mandate |
| :--- | :--- | :--- | :--- |
| **`fact-checker`** | Grounding & Metabolism Audit | `Carbon Medium` (low hallucination) | Audits real VoxelC code, `conductor/architecture-paradigms.md`, `conductor/decisions/ACTIVE.md`, data-plane wiring/freshness of cited verdicts, and (when relevant) `build.gradle` deps / `build/reports/atlas/`. Neutral facts only. |
| **`arch-agent`** | **(2) Architecture & Paradigms + (7) Agent Velocity/DX** | `Carbon High` | Weighs split vs. merge timing, guards live module boundaries & repo-wide paradigms (`conductor/architecture-paradigms.md`), checks end-to-end data-plane closure, and resists boilerplate bloat & shotgun-edit friction. |
| **`gpu-math`** | **(3) GPU Silicon Microarchitecture/SASS + (4) Rendering Math** | `Neon XHigh` / `Neon High` *(fallback `Carbon High`)* | Owns `vkCmd*` recording & downstream device silicon (SASS/`ATOMS.CAS.64`, 32-bit LDS banks, `96KB`/`48KB` SRAM limits, `DP4A`, TMU/DMA, `<= 64` live VGPRs, `0/0` spills) plus numerical/optical rigor. |
| **`host-perf`** | **(8) Host CPU Microarchitecture, Cache Hierarchy, JVM & Storage/PCIe I/O** | `Claude Opus (High)` *(save quota: `Opus Med` -> fallback `Neon High` -> `Neon Med`)* | Owns upstream of `vkQueueSubmit`: x86/ARM pipeline/SIMD, L1/L2/L3 cache working sets vs pointer-chasing, JVM/GC allocation & lock hygiene, global thread census (`VoxelC + MC + mods`), Render-Thread `1% Low` pacing, and disk/compression I/O. Co-signs the **PCIe DMZ** with `gpu-math`. |
| **`product-player`** | **(1) Future Product Needs + (5) Player UX** | `Claude Opus (Medium)` *(or `High` on roadmap debates; fallback `Carbon High/Med`)* | Cross-family outside-in advocate championing perceived visual value, real moving-world `1% low` frame pacing, load/exit latency, VRAM, harness realism, and roadmap pragmatism. |
| **`shaderpack-dx`** | **(6) Shader Pack Developer UX** *(Independent Seat)* | `Neon High` / `Neon Medium` | Protects Shader Pack author ergonomics, composability, mental-model simplicity, reload speed, and creative freedom against over-hardcoded engine internals. |
| **`scribe`** | Post-Decision Metabolism & Ledger | `Hydrogen High` / `Hydrogen Medium` | Spawned ONLY after user ruling + Q&A wrap-up to update `conductor/decisions/ACTIVE.md` and archive superseded entries. |

---

## 3. End-to-End Council Execution Protocol

### Phase 0 — Model Catalog Discovery & Pre-Meeting Alignment (`ask_question`)

1. Call `swarm(action="models", all=True)` to inspect the exact models currently available to the user.
2. Map each seat (`fact-checker`, `arch-agent`, `gpu-math`, `host-perf`, `product-player`, `shaderpack-dx`, `scribe`) to the closest matching live model name per [references/seat-charters.md](references/seat-charters.md).
3. Call `ask_question` **before spawning any workers** (and **STOP immediately** to wait for the user's answer):
   - **If the user did NOT specify a debate round cap $X$**: Ask the user to select this session's max cross-debate rounds $X$ (e.g., `(Recommended) 最多 2 轮交叉辩论（首轮独立亮牌 + 最多 2 轮互怼，提前收敛即停）`, `最多 1 轮快速交锋`, `最多 3 轮深度博弈`).
   - **Roster Scope (Full vs. Focused)**: Recommend either **Full Council (all 6 seats)** for cross-module architecture/roadmap decisions, or **Focused Council (`fact-checker` + 2–3 directly affected domain seats)** for narrow single-subsystem, pure-shader, or host-only topics so unaffected seats are not spawned just to post `[本维度无冲突]`.
   - **Model Roster Confirmation**: Present the auto-matched model mapping for the selected seats so the user can approve in one click or request adjustments (via `Other`).
   - *(If the user already explicitly stated the round cap $X$ in their opening message, still confirm the selected seats & matched model roster in one concise `ask_question` unless they explicitly asked to skip pre-flight confirmation.)*

### Phase 1 — Round 0 Fact & Mandatory 3-State Metabolism Pre-Audit (`fact-checker` First)

1. Name the session via `swarm(action="title", title="VoxelC Council: <Topic>")` and follow `swarm_pane` overview conventions.
2. Spawn `fact-checker` (`workspace="inherit"`) with the user's question. *(Tip: if this conversation started in a short-lived worktree that has since been merged/removed, state the live main repository root explicitly in worker briefs.)*
3. Wait for `fact-checker` to post its **Grounding & 3-State Metabolism Brief** (`<= 25` lines):
   - Current VoxelC classes, module boundaries, shaders, or benchmarks actually involved.
   - **Contextual Global-Horizon & Data-Plane Check *(apply when the topic touches subsystems, streaming/I/O, parsers/dependencies, data schemas, or cross-module refactors; skip on pure shader-math or narrow UX questions)***:
     - Check relevant `build.gradle` / `gradle/libs.versions.toml` & ClassLoader boundaries (e.g., Bootstrap `voxelc-api` / `-javaagent` `voxelc-agent` vs `Gson`/`lz4-java`/`fastutil`-equipped adapter modules) so the council does not reinvent libraries already on the classpath.
     - Check `conductor/architecture-paradigms.md` (and `conductor/decisions/archive/` titles when analogous) to surface existing repo-wide paradigms that can be generalized rather than designing in a local silo.
     - Glance at data-plane wiring & host footprint: note any subsystem mounted only for lifecycle (`new`/`close`) whose real mutators/consumers have `0` production callers, summarize relevant host thread pools or per-frame working sets vs L2/L3 cache, and check whether cited `e2a_verdict.json` / `e2a_live_verdict.json` matches current `HEAD` (flagging stale verdicts as `[KILL_SWITCH_HIT]`).
   - **Mandatory Per-Meeting 3-State Audit of ALL entries in `conductor/decisions/ACTIVE.md`** (runs on **every** meeting regardless of whether `ACTIVE.md` has 4 or 15 entries — NEVER wait until hitting the 15-entry cap!):
     - `[KILL_SWITCH_HIT]`: An assumption broke or metric threshold fired -> council is free to overturn/redesign it.
     - `[GRADUATED_TO_CI]`: Already 100% implemented on `main`, documented in `conductor/architecture-paradigms.md`, and mechanically guarded by `javac` / `ArchitectureBoundaryGuardTest` / L1 `contractTest` -> flag for Phase-5 archival to `conductor/decisions/archive/` so daily coding agents stop re-reading completed battle reports.
     - `[PARTIALLY_STALE]`: Contains completed/archived track milestones or overlaps with today's topic -> flag for Phase-5 **in-place merge/refresh** rather than stacking duplicate `[DEC-*]` entries.

### Phase 2 — Full-Coverage Round 1 (Parallel) & Bounded Debate (Rounds $2 \dots X$)

1. **Unanchored Parallel Round 1**:
   - Spawn the selected domain seats (all 5 in Full Council mode, or the confirmed 2–3 subset in Focused mode) **in parallel in the same turn** (`workspace="inherit"`), passing the topic + `fact-checker`'s Grounding Brief.
   - **Low-Noise Coverage Rule**: Every spawned seat goes on record. When a seat's dimension turns out to be unaffected, simply post `[本维度无冲突]` + a 1-sentence verification reason rather than stretching for commentary. In Focused mode, note explicitly in Phase 3 which seats were intentionally omitted and why.
2. **Cross-Examination Rounds ($2 \dots X$)**:
   - Inspect Round 1 positions. If all seats already agree with zero hidden trade-offs, stop early and move to Phase 3.
   - Otherwise, post a targeted Round $r$ moderator prompt on the board naming the specific clashing `@seat`s (and `@fact-checker` if any factual claim needs code verification) to attack concrete blind spots and propose actionable compromises.
   - **Contextual Counter-Creep & Sanity Guidance *(use judgment — do NOT turn into boilerplate on small/pure-shader topics)***:
     - *Occam Check against Additive Creep*: Multi-expert compromises tend to stack every seat's wish-list together. Whenever proposals add new layers, classes, or forward hooks for future tracks, nudge seats to ask what can be cut, deferred to its real track (Law 5), or replaced by an existing repo paradigm / classpath library.
     - *Blast-Radius & Quantitative Sanity Check*: Avoid presenting guessed LOC budgets, rough numeric bounds, or wide deletion scopes (`"~350 LOC + delete Foo"`) as verified fact. When a pivotal claim depends on caller counts, bit-packing/scale bounds, or shader register deltas, invite `@fact-checker` or `@gpu-math` to verify it with a quick scratchpad check (or explicitly mark unverified figures as rough analytical estimates). Never turn a net LOC or file line-count target into a hard binary gate (Goodhart's Law trap); rely on data-plane reachability CI, `jscpd`, and review judgment instead.
     - *Baseline-First Performance Thresholds*: Treat any newly proposed host CPU, GC, or FPS target proposed **before** an isolated validation-free baseline exists as **`Provisional`**—calibrate it against real measured hardware/runtime noise (GC pauses, integrated server load, OS scheduling) before locking it into a track gate, and avoid gating on brittle single-frame wall-clock maxima.
   - **Hard Round Cap**: Never exceed round $X$. If sharp disagreement remains after round $X$, halt debate immediately — unresolved value trade-offs belong on the user's desk, not in infinite agent loops.

### Phase 3 — Anti-Sycophancy Synthesis Report ("禁止和稀泥")

Report to the user in a crisp, scannable format:

1. **代码事实与旧决策三态体检 (`Grounding & 3-State Metabolism`)**: 2–4 bullets on real repo constraints + explicit Round-0 status of `ACTIVE.md` (`[KILL_SWITCH_HIT]` to re-debate, `[GRADUATED_TO_CI]` ready to archive, `[PARTIALLY_STALE]` ready to merge in place).
2. **全维度覆盖确认 (`8-Dimension Check`)**: 1-line status per seat (including any `[本维度无冲突]` confirmations so the user sees zero blind spots).
3. **核心分歧与方案权衡表 (`Option A / B / C`)**: Explicit comparison of what each option **wins** and what it **sacrifices** (GPU ALU/VGPR/VRAM, Host CPU/L2-L3/JVM/I/O, module boundary cleanliness, Agent edit locality, Player `1% low` FPS/visuals, ShaderPack DX).
4. **专家尖锐原声摘录 (`Sharp Dissent Quotes` — Mandatory)**: Quote 1–2 verbatim sharpest warnings/objections from dissenting seats (attributed by seat & model) so genuine risks are NEVER smoothed over.
5. Ask the user for their directional decision (or whether they want to explore questions first). *On high-stakes, multi-track architectural or visual-system decisions—especially if consensus felt suspiciously smooth—proactively offer an optional 1-shot blind stress-test (`q-blind`) before locking the ruling.*

### Phase 4 — Post-Decision Clean-Context Q&A Firewall (`前台上下文防火墙`)

Once a direction is chosen (or while the user explores), the user chats naturally with you without memorizing commands. Route every question behind the scenes using **ephemeral topic workers (`q-<topic>`)**:

1. **Same Sub-Topic Follow-Up (`同题连续追问`)**:
   - Keep forwarding to the currently active `q-<topic>` worker so multi-turn derivations stay coherent.
2. **Topic Switch — Implementation / Architecture Detail (`换题落地推演`)**:
   - Immediately `kill` the previous `q-*` worker.
   - `add` a fresh clean-context worker `q-<new-topic>` pinned to the most relevant high-reasoning model, passing **ONLY**:
     - `[15-Line Frozen Council Decision Digest]` (zero prior debate transcripts, zero previous Q&A tangents)
     - `[Relevant Codebase Facts]`
     - `[User's New Question]`
3. **Objective Math / Hardware Limit / Challenging the Decision (`盲测白板求证 — 防迎合偏见`)**:
   - Whenever the user asks an objective mathematical derivation, hardware limit calculation, or questions whether the chosen plan has a flaw:
   - Immediately `kill` any previous `q-*` worker and `add` a **blind clean-room worker** `q-blind-<slug>` (`Carbon High` or `Neon XHigh`).
   - **CRITICAL**: Strip ALL mention of what the council or user decided! Present only the raw mathematical/hardware problem objectively so the model cannot rationalize or flatter the chosen option; where helpful, invite it to check bounds or isolated shader compiles in the scratchpad rather than doing pure mental math. Compare its raw answer against the decision when reporting back.
4. **Cross-Dimension Re-Collision Alert**:
   - If an answer reveals a fresh conflict across two dimensions (e.g., solving a math edge case blows past `64` VGPRs or breaks ShaderPack hooks), explicitly alert the user and ask if they want a 1-round micro-duel between those two standing seats.

### Phase 5 — 3-Tier Decision Metabolism & Clean Shutdown

When the user confirms the direction and Q&A are complete:

1. Follow [references/metabolism-protocol.md](references/metabolism-protocol.md) and spawn `scribe` (`Hydrogen Medium-High`) to classify today's decision **AND execute the Round-0 cleanup on every session** (never waiting for `#16`):
   - **Constitutional Invariant (`[GRADUATED_TO_CI]`)** -> Confirm/promote 1-line rule in `conductor/architecture-paradigms.md` (+ CI guard) and move its full `ACTIVE.md` entry into `conductor/decisions/archive/`.
   - **Stage / Architectural Decision** -> Record in `conductor/decisions/ACTIVE.md` (**hard cap: `<= 15` lean active entries, `<= 6` lines each, zero `"落地状态"` battle reports**; MUST include explicit `成立前提` and `失效/重审触发器`). **Update/merge `[PARTIALLY_STALE]` entries in place** (archiving superseded snapshots to `conductor/decisions/archive/`) instead of stacking overlapping entries.
   - **Purely Track-Tactical** -> Prepare snippet for the target Conductor Track `spec.md` (auto-retires with the track).
2. Cleanly `kill` all remaining swarm workers (`fact-checker`, `arch-agent`, `gpu-math`, `host-perf`, `product-player`, `shaderpack-dx`, `scribe`, and any `q-*` worker) so zero background workers linger.
3. Ask the user **one closing question**: whether to sync the finalized decision into a Conductor Track document (`conductor/tracks/...`) or stop here.
   - *Contextual Handoff Guidance (when syncing an implementation/refactor decision to `spec.md` / `plan.md`)*: Anchor prose requirements with the agreed **core data representation & existing libraries to reuse**, explicitly list **deferred future-stage hooks** not to pre-build, note **key host/GPU budgets and explicit deletions** when relevant, keep performance verification isolated from validation layers and mark unmeasured host/FPS targets `Provisional` until baseline calibration, and—for refactors with bloat risk—include an approximate scope expectation as a **soft review hint** (never a hard binary LOC gate). Keep track-specific numeric thresholds in `spec.md` + the executable evaluator rather than duplicating them across `ACTIVE.md` and `plan.md`.
