---
name: voxelc-council
description: >-
  User-triggered multi-model architecture and product decision council for VoxelC.
  Orchestrates a Front-Desk Coordinator, a Round-0 Fact-Checker, 5 orthogonal
  domain seats covering all 9 VoxelC engineering/product dimensions across
  Antigravity native swarm (Carbon, Neon, Claude Opus, Hydrogen tiers), and a
  Hydrogen ADR Scribe, with adaptive Focused/Heavy sizing, shared Evidence Pack
  grounding against ./conductor/*.md, blind Round-1 posting, clean-context Q&A
  firewall (including blind math/hardware verification), and 3-tier decision
  metabolism. Activate ONLY when the user explicitly asks to convene the council,
  hold a multi-expert/multi-model debate, or invokes voxelc-council.
---

# VoxelC Multi-Model Architecture & Product Council (`voxelc-council`)

## 1. Scope & Non-Negotiable Guardrails

1. **Strictly User-Triggered**: Activate ONLY when the user explicitly convenes the council / expert panel (e.g., `/voxelc-council`, "开启议会", "召开专家会", "让专家讨论一下"). Never hijack normal coding or debugging requests.
2. **Repo-Read-Only Debate + Bounded Scratchpad Verification ("仓库只读 + 限时沙箱实证")**:
   - **Hard Repository Boundary**: During Phases 0--4, **neither Coordinator nor any worker may modify repository files or dirty `git status`**. In Phase 5, repository writes are restricted exclusively to `scribe` updating user-approved decision/handoff targets: `./conductor/decisions/**`, approved 1-line constitutional promotions in `./conductor/architecture-paradigms.md`, and (only when explicitly requested by the user) `./conductor/tracks/**`.
   - **Bounded Scratchpad Checks**: Seats are encouraged to verify precision bounds, bit-packing, fragmentation/deadlock counterexamples, caller counts, or isolated shader VGPR/`LocalMem` compiles in the session scratch directory (or OS temp) rather than relying on mental math.
   - **Hard Execution Limits**: Every scratchpad command MUST enforce a `<= 15s` timeout, leave zero background processes, and NEVER trigger full project Gradle builds or game launches. Clearly separate empirically verified facts (math/counts/compiler ISA) from analytical runtime timing estimates, and cite the scratch file path + 1-line output.
3. **Native `swarm` Hygiene, Doorbell Discipline & Anti-Deadlock Pagination**:
   - You (the Coordinator) are authorized to call `swarm` (`models`, `title`, `add`, `model`, `status`, `kill`) and should read `swarm_pane` before spawning workers so the Swarm UI stays clear.
   - **Strict Doorbell `@` Discipline (Zero Accidental Wakeups)**: In Antigravity `/swarm`, `@name` and `@all` wake sleeping workers and burn model quota. **Workers MUST NEVER write `@other-seat` or `@all` in board posts** (refer to peers using plain backticks like `` `gpu-math` ``). Only the Coordinator uses `@seat` mentions to dispatch turns.
   - **Hard Post Length Cap (`<= 30` lines / `<= 450` words)**: Every board post must stay within `<= 30` lines. Long derivations, tables, and script outputs belong in `<scratch>/` files referenced by path.
   - **Anti-Deadlock Pagination**: If `read_board` truncates output (`read on with since=...`), keep paging (`read_board(seqs=[...])` or advancing `since`) until reading up to `head`, and pass only the highest `seq` *actually read* to `swarm_wait(since=...)`.
4. **Single Point of Human Contact & Gate Honesty**:
   - You are the **Front-Desk Chief of Staff (`前台主理人`)**. The user only talks to you. You scope briefs, enforce round caps, filter repetitive noise, preserve sharp dissent verbatim, and manage Phase-4 Q&A behind the scenes.
   - Never recommend starting a downstream feature track as if a prior track passed when its exit gate remains unchecked; carry unresolved sign-off gates forward explicitly.

---

## 2. Standing Roster (9 VoxelC Dimensions -> 5 Orthogonal Domain Seats + 2 Utilities)

Read [references/seat-charters.md](references/seat-charters.md) for model-matching chains, `<COMMON_WORKER_RULES>`, and full seat brief templates:

| Seat Name | Role Type | Covered VoxelC Dimensions | Default Model Profile | Core Mandate |
| :--- | :--- | :--- | :--- | :--- |
| **`fact-checker`** | Round-0 Utility | Repo & `./conductor/*.md` Grounding + Ledger Scan | `Neon Medium` / `Carbon Medium` | Extracts relevant facts from code, `./conductor/{tech-stack,architecture-paradigms,product,product-guidelines}.md`, and `ACTIVE.md` into `<scratch>/council-evidence.md`. Sleeps during debate unless summoned for fact arbitration. |
| **`arch-agent`** | Domain Seat 1 | **(2) Architecture & Paradigms + (7) Agent Velocity/DX** | `Carbon High` | Module boundaries, classpath reuse, data-plane closure, split/merge timing, `Zero Architectural Bonsai`, edit blast radius, and L0/L1 testability. |
| **`ds-algo`** | Domain Seat 2 | **(9) Spatial Trees, Allocators, Eviction & Complexity** | `Neon High` / `Neon Extra` | Arena/VRAM allocator fragmentation, eviction/admission deadlock & priority-inversion proofs, multi-res spatial cut-set invariants, and streaming feedback fidelity. |
| **`gpu-math`** | Domain Seat 3 | **(3) GPU Silicon/SASS + (4) Rendering & Numerical Math** | `Neon Extra` / `Neon High` | `vkCmd*` & downstream silicon (native ALU vs emulation/CAS spin-loops, LDS bank width, VGPR/occupancy cliffs) + numerical precision & optical stability. |
| **`host-perf`** | Domain Seat 4 | **(8) Host CPU/Cache, JVM/Concurrency, Disk/PCIe I/O & Harness** | `Claude Opus High` *(save: `Opus Med`)* | Upstream of `vkQueueSubmit`: Render-Thread p99, CPU cache & SoA vs pointer-chasing layout, JVM/GC, global thread census, lock-free I/O, PCIe DMZ, and benchmark harness isolation. |
| **`product-dx`** | Domain Seat 5 | **(1) Product Roadmap + (5) Player UX + (6) ShaderPack DX** | `Claude Opus Medium` *(roadmap/SPI: `High`)* | Outside-in human & ecosystem advocate: player `1% low` FPS/VRAM/load-exit/visual value, roadmap staging, and ShaderPack author Slang SPI ergonomics & creative freedom. |
| **`scribe`** | Phase-5 Utility | Post-Decision Metabolism & Ledger Execution | `Hydrogen High` / `Hydrogen Medium` | Spawned ONLY after user ruling to execute approved writes to `conductor/decisions/**`, 1-line promotions in `architecture-paradigms.md`, or `conductor/tracks/**`. |

---

## 3. End-to-End Council Execution Protocol

### Phase 0 — Model Discovery, Gear Selection & Alignment (`ask_question`)

1. Call `swarm(action="models", all=True)` and map seats to live catalog models per [references/seat-charters.md](references/seat-charters.md).
2. Select the recommended Council Gear:
   - **Heavy Gear (All 5 Domain Seats, recommended max $X = 2$ cross-rounds)**: Default for cross-module architecture, streaming/allocators, rendering pipeline designs, roadmap trade-offs, or heavy multi-constraint bugs.
   - **Focused Gear (2--3 Domain Seats, recommended max $X = 1$ cross-round)**: For localized single-subsystem, pure-shader, or narrow container issues. (Unspawned dimensions still receive a 1-line Coordinator sanity check in Phase 3 via the Evidence Pack.)
3. Unless the user already specified both round cap $X$ and fast/skip-confirmation intent, call `ask_question` **before spawning workers** (and **STOP** to await reply) to confirm:
   - Max cross-debate rounds $X$ (`1` / `2 (Recommended)` / `3`),
   - **Heavy (5 seats)** vs **Focused (2--3 seats)** roster + matched model table.

### Phase 1 — Round 0 Shared Evidence Pack & Scaled Metabolism Scan (`fact-checker` First)

1. Name the board via `swarm(action="title", title="VoxelC Council: <Topic>")`.
2. Spawn `fact-checker` (`workspace="inherit"`). Wait for it to write `<scratch>/council-evidence.md` and post its `<= 25`-line **Round-0 Grounding Summary**:
   - **Single-Source Conductor & Code Slice**: Extracts exact touched classes/shaders, relevant rules/baselines from `./conductor/{tech-stack,architecture-paradigms,product,product-guidelines}.md`, available module dependencies, data-plane caller counts, and freshness of any cited benchmark verdicts into `<scratch>/council-evidence.md` so domain seats do not redundantly re-scan the repository.
   - **Scaled 3-State Scan of `./conductor/decisions/ACTIVE.md`**:
     - *Every session*: Flag any entry touching `<TOPIC>` whose assumption/metric broke (`[KILL_SWITCH_HIT]`) or that overlaps/contains stale milestones (`[PARTIALLY_STALE]`).
     - *Heavy Gear sessions OR whenever `ACTIVE.md` has `>= 10` entries*: Audit ALL entries in `ACTIVE.md` to also flag rules 100% merged on `main`, documented in `architecture-paradigms.md`, and mechanically enforced by CI (`[GRADUATED_TO_CI]`).

### Phase 2 — Blind Round 1 (Parallel) & Targeted Cross-Debate (Rounds $2 \dots X$)

1. **Unanchored Blind Round 1**:
   - Spawn the confirmed domain seats (all 5 in Heavy Gear, or 2--3 in Focused Gear) **in parallel in one turn** (`workspace="inherit"`), passing `<TOPIC>`, the Round-0 summary, and `<scratch>/council-evidence.md`.
   - **Hard Blind-First-Post Rule**: Every seat reads `<scratch>/council-evidence.md` first and **MUST publish its Round-1 post (`<= 30` lines) BEFORE calling `read_board`**.
   - **Low-Noise Exit**: If a spawned seat verifies its dimensions are unaffected, it posts `[本维度无冲突]` + 1-sentence reason and sleeps for the remainder of the session (`0` further tokens). If Focused Gear Round 1 uncovers an unexpected spill-over into an omitted dimension, spawn that missing seat immediately for Round 2.
2. **Targeted Cross-Examination (Rounds $2 \dots X$)**:
   - If Round 1 converges cleanly with no hidden trade-offs, stop early and move to Phase 3.
   - Otherwise, post a targeted Round $r$ moderator prompt explicitly `@mention`ing **only the clashing seats** (plus `@fact-checker` only if a code/count claim requires verification). Unmentioned seats stay asleep in `Waiting` and MUST NOT chime in.
   - **Moderator Sanity Lenses *(apply contextually where relevant)***:
     - *Anti-Additive-Creep*: Challenge "stack everyone's wish-list" compromises — ask what layer/hook can be cut, deferred to its real track, or solved with an existing classpath dependency / paradigm.
     - *Empirical Claims over Guesses*: Require scratchpad verification (`<= 15s`) for decisive bit-packing/fragmentation bounds, caller counts, or shader register claims; never turn raw LOC estimates into hard binary gates; mark uncalibrated host/FPS numbers `Provisional` until measured on a validation-free baseline.
   - **Hard Round Cap**: Never exceed round $X$. Unresolved value trade-offs go directly to the user in Phase 3.

### Phase 3 — Anti-Sycophancy Synthesis Report ("禁止和稀泥")

Present a crisp decision report to the user:

1. **代码基线与旧决策体检 (`Grounding & Ledger Status`)**: 2--4 bullets on real repo/`./conductor/*.md` constraints + exact `[DEC-*]` IDs flagged `[KILL_SWITCH_HIT]`, `[PARTIALLY_STALE]`, or `[GRADUATED_TO_CI]`.
2. **九大维度全覆盖核验 (`9-Dimension Coverage`)**: 1 line per active seat (plus 1-line Coordinator sanity check for any seat omitted in Focused Gear so zero blind spots exist).
3. **核心分歧与方案权衡表 (`Option A / B / C`)**: Explicit comparison of what each option **wins** and **sacrifices** across Architecture/Agent-DX, Algorithms/Allocators/Eviction, GPU Silicon/Math, Host CPU/Cache/JVM/I/O, and Product/Player/ShaderPack-DX.
4. **专家尖锐原声摘录 (`Sharp Dissent Quotes` — Mandatory when dissent exists)**: Quote 1--2 sharpest warnings verbatim (attributed by seat & model) without smoothing over risks.
5. Ask for the user's ruling (or Q&A exploration) — **and explicitly ask confirmation for any `[DEC-*]` entries proposed for archival or in-place merge**. *(On high-stakes architectural choices where consensus looked suspiciously smooth, offer an optional 1-shot blind stress-test `q-blind`.)*

### Phase 4 — Post-Decision Clean-Context Q&A Firewall (`前台上下文防火墙`)

Route post-report user questions behind the scenes using ephemeral workers while keeping debate transcripts out of Q&A context:

1. **Same Sub-Topic Follow-Up (`同题连续追问`)**: Mention the active `@q-<topic>` worker to continue its derivation coherently.
2. **Sub-Topic Switch (`换题干净推演` — Leave Prior `q-*` Parked in Zero-Token `Waiting`)**:
   - Do NOT eagerly `kill` prior `q-*` workers (they consume `0` tokens while `Waiting` and can be resumed via `@q-<old-topic>` if the user circles back; keep up to 3 parked).
   - Spawn a fresh `q-<new-topic>` worker on the best-fit high-reasoning model, passing **ONLY**:
     - `<scratch>/council-evidence.md` (relevant slices),
     - `[<= 15-Line Frozen Decision Digest]` containing **all 4 mandatory fields**: `(1) Chosen Design`, `(2) Non-Negotiable Hard Budgets (VGPR/Cache/Alloc/SPI)`, `(3) Rejected Alternatives & Why`, `(4) Explicitly Deferred Scope`,
     - `[User's New Question]`.
3. **Objective Math / Hardware Limit / Stress-Testing the Ruling (`盲测白板求证`)**:
   - Spawn a fresh one-shot **`q-blind-<slug>`** (`Neon Extra` or `Carbon High`).
   - **CRITICAL**: Strip ALL mention of what the council or user decided! Present only the raw mathematical, algorithmic, or silicon problem and encourage a `<= 15s` scratchpad verification script/compile. Compare its raw derivation against the settled plan when reporting back.
4. **Cross-Dimension Re-Collision Alert**: If a Q&A answer breaks another seat's hard budget, alert the user and offer a 1-round micro-duel between those two standing seats.

### Phase 5 — 3-Tier Decision Metabolism & Clean Shutdown

Once the user locks the decision and finishes Q&A:

1. **Lazy-Load Protocol**: Read [references/metabolism-protocol.md](references/metabolism-protocol.md) NOW, then spawn `scribe` (`Hydrogen High` / `Medium`) to execute **only user-confirmed** ledger & handoff updates:
   - **Tier 1 (`[GRADUATED_TO_CI]`)**: Confirm/add 1-line rule in `./conductor/architecture-paradigms.md` (+ cite CI test) and archive its old `ACTIVE.md` entry to `./conductor/decisions/archive/`.
   - **Tier 2 (Active Stage Contract)**: Record/merge in `./conductor/decisions/ACTIVE.md` (`<= 15` entries, `<= 6` lines each, concrete `成立前提` & `失效/重审触发器`, zero delivery battle reports), archiving superseded `[DEC-*]` snapshots.
   - **Tier 3 (Track-Tactical)**: Sync agreed representation, reused libraries, explicit non-goals/deferred hooks, and `Provisional` performance baselines into `./conductor/tracks/<track_id>/spec.md` **only if the user confirms track sync**.
2. **Clean Shutdown**: `kill` ALL swarm workers (standing seats, `fact-checker`, `scribe`, and all `q-*` / `q-blind-*` workers) so zero members remain active or parked.