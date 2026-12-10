---
name: voxelc-council
description: >-
  User-triggered multi-model architecture and product decision council for VoxelC.
  Orchestrates a Front-Desk Coordinator, a Round-0 Fact-Checker, 5 orthogonal
  domain seats covering all 9 VoxelC engineering/product dimensions across
  Antigravity native swarm (Carbon, Neon, Claude Opus, Hydrogen tiers), and a
  Hydrogen ADR Scribe, with adaptive Focused/Heavy sizing, shared Evidence Pack
  grounding against ./conductor/*.md, blind Round-1 posting, board-isolated
  clean-context Q&A firewall (including zero-prior blind verification), and
  3-tier decision metabolism. Activate ONLY when the user explicitly asks to
  convene the council, hold a multi-expert/multi-model debate, or invokes
  voxelc-council.
---

# VoxelC Multi-Model Architecture & Product Council (`voxelc-council`)

## 1. Scope & Non-Negotiable Guardrails

1. **Strictly User-Triggered**: Activate ONLY when the user explicitly convenes the council / expert panel (e.g., `/voxelc-council`, "开启议会", "召开专家会", "让专家讨论一下"). Never hijack normal coding or debugging requests.
2. **Repo-Read-Only Debate + Bounded Scratchpad Verification ("仓库只读 + 分级限时沙箱实证")**:
   - **Hard Repository Boundary**: During Phases 0--4, **neither Coordinator nor any worker may modify repository files or dirty `git status`**. In Phase 5, repository writes are restricted exclusively to `scribe` updating user-approved targets: `./conductor/decisions/**`, approved 1-line constitutional promotions in `./conductor/architecture-paradigms.md`, and (only when explicitly confirmed by the user) `./conductor/tracks/**`.
   - **Scratchpad Checks & Process Hygiene**: Seats are encouraged to verify precision bounds, bit-packing, fragmentation/deadlock counterexamples, caller counts, or isolated shader VGPR/`LocalMem` compiles inside an absolute `<SCRATCH_DIR>` path passed by the Coordinator.
   - **Hard Process Guardrails & Tiered Timeouts**: Every scratchpad run MUST leave **zero background processes**, and MUST NEVER run full project Gradle builds or launch the game client. Target `<= 15s` for disposable scripts/searches and `<= 45s` for isolated shader compiler (`slangc` / `ptxas` / `spirv-val`) ISA checks. Use the shell tool's native timeout parameter or PowerShell-safe timeouts (on Windows / PowerShell 7, **never** prefix commands with Linux `timeout <sec>`, which invokes interactive `timeout.exe`). Clearly separate script/compiler-verified facts from analytical runtime timing estimates, and cite the scratch file path + 1-line output.
3. **Native `swarm` Hygiene, Doorbell Discipline & Anti-Deadlock Pagination**:
   - You (the Coordinator) are authorized to call `swarm` (`models`, `title`, `add`, `model`, `status`, `kill`) and should read `swarm_pane` before spawning workers so the Swarm UI stays clear.
   - **Strict Doorbell `@` Discipline (Zero Accidental Wakeups)**: In Antigravity `/swarm`, `@name` and `@all` wake sleeping workers and consume model quota. **Workers MUST NEVER write `@other-seat` or `@all` in board posts** (refer to peers using plain backticks like `` `gpu-math` ``). Only the Coordinator uses `@seat` mentions to dispatch turns.
   - **Hard Post Line Cap (`<= 30` lines)**: Every board post must stay within `<= 30` lines. Long derivations, tables, and raw compiler/script outputs belong in `<SCRATCH_DIR>` files referenced by path.
   - **Anti-Deadlock Pagination**: If `read_board` truncates output (`read on with since=...`), keep paging (`read_board(seqs=[...])` or advancing `since`) until reading up to `head`, and pass only the highest `seq` *actually read* to `swarm_wait(since=...)`.
4. **Single Point of Human Contact & Gate Honesty**:
   - You are the **Front-Desk Chief of Staff (`前台主理人`)**. The user only talks to you. You scope briefs, enforce round caps, filter repetitive noise, preserve sharp dissent verbatim, and manage Phase-4 Q&A behind the scenes.
   - Never recommend starting a downstream feature track as if a prior track passed when its exit gate remains unchecked; carry unresolved sign-off gates forward explicitly.

---

## 2. Standing Roster (9 VoxelC Dimensions -> 5 Orthogonal Domain Seats + 2 Utilities)

Read [references/seat-charters.md](references/seat-charters.md) for model-matching chains, `<COMMON_WORKER_RULES>`, `<CLEAN_ROOM_RULES>`, and full seat brief templates:

| Seat Name | Role Type | Covered VoxelC Dimensions | Default Model Profile | Core Mandate |
| :--- | :--- | :--- | :--- | :--- |
| **`fact-checker`** | Round-0 Utility | Repo & `./conductor/*.md` Grounding + Ledger Scan | `Carbon Medium` *(fallback `Neon Med`)* | Extracts literal facts from code, `./conductor/{tech-stack,architecture-paradigms,product,product-guidelines}.md`, and `ACTIVE.md` into `<SCRATCH_DIR>/council-evidence.md`. Sleeps during debate unless summoned for fact arbitration. |
| **`arch-agent`** | Domain Seat 1 | **(2) Architecture & Paradigms + (7) Agent Velocity/DX** | `Carbon High` | Module boundaries, classpath reuse, data-plane closure, split/merge timing, `Zero Architectural Bonsai`, edit blast radius, and L0/L1 testability. |
| **`ds-algo`** | Domain Seat 2 | **(9) Spatial Trees, Allocators, Eviction & Complexity** | `Neon High` / `Neon Extra` | Arena/VRAM allocator fragmentation, eviction/admission deadlock & priority-inversion proofs, multi-res spatial cut-set invariants, and streaming feedback fidelity. |
| **`gpu-math`** | Domain Seat 3 | **(3) GPU Silicon/SASS + (4) Rendering & Numerical Math** | `Neon Extra` / `Neon High` | `vkCmd*` & downstream silicon (native ALU vs emulation/CAS spin-loops, LDS bank width, VGPR/occupancy cliffs) + numerical precision & optical stability. |
| **`host-perf`** | Domain Seat 4 | **(8) Host CPU/Cache, JVM/Concurrency, Disk/PCIe I/O & Harness** | `Claude Opus High` *(save: `Opus Med`)* | Upstream of `vkQueueSubmit`: Render-Thread p99, CPU cache & SoA vs pointer-chasing layout, JVM/GC, global thread census, lock-free I/O, PCIe DMZ, and benchmark harness isolation. |
| **`product-dx`** | Domain Seat 5 | **(1) Product Roadmap + (5) Player UX + (6) ShaderPack DX** | `Claude Opus Medium` *(roadmap/SPI: `High`)* | Outside-in human & ecosystem advocate: player `1% low` FPS/VRAM/load-exit/visuals, roadmap staging, and ShaderPack Slang SPI freedom (enforces mandatory dual-lens split on pipeline/SPI topics). |
| **`scribe`** | Phase-5 Utility | Post-Decision Metabolism & Ledger Execution | `Hydrogen High` / `Hydrogen Medium` | Spawned ONLY after user ruling to execute confirmed writes to `conductor/decisions/**`, 1-line promotions in `architecture-paradigms.md`, and confirmed `conductor/tracks/**` syncs. |

---

## 3. End-to-End Council Execution Protocol

### Phase 0 — Model Discovery, Gear Selection & Alignment (`ask_question`)

1. Call `swarm(action="models", all=True)` and map seats to live catalog models per [references/seat-charters.md](references/seat-charters.md). Prepare an absolute scratchpad directory `<SCRATCH_DIR>` for this session.
2. Select the recommended Council Gear:
   - **Heavy Gear (All 5 Domain Seats, recommended max $X = 2$ cross-rounds)**: Default for cross-module architecture, streaming/allocators, rendering pipeline designs, roadmap trade-offs, or heavy multi-constraint bugs. *(Escape Hatch: if the session is dedicated specifically to designing/overhauling a third-party ShaderPack SPI contract, you may offer splitting `product-dx` into separate `product-player` and `shaderpack-dx` seats.)*
   - **Focused Gear (2--3 Domain Seats, recommended max $X = 1$ cross-round)**: For localized single-subsystem, pure-shader, or narrow container issues. (Unspawned dimensions still receive a 1-line Coordinator sanity check in Phase 3 via the Evidence Pack.)
3. Unless the user already specified both round cap $X$ and skip-confirmation intent, call `ask_question` **before spawning workers** (and **STOP** to await reply) to confirm:
   - Max cross-debate rounds $X$ (`1` / `2 (Recommended)` / `3`),
   - **Heavy** vs **Focused** roster + matched model table.

### Phase 1 — Round 0 Shared Evidence Pack & Scaled Metabolism Scan (`fact-checker` First)

1. Name the board via `swarm(action="title", title="VoxelC Council: <Topic>")`.
2. Spawn `fact-checker` (`workspace="inherit"`), passing absolute `<SCRATCH_DIR>` and `<EVIDENCE_PACK_PATH>`. Wait for it to write the Evidence Pack and post its `<= 25`-line **Round-0 Grounding Summary**:
   - **Single-Source Conductor & Code Slice**: Extracts exact touched classes/shaders, relevant rules/baselines from `./conductor/{tech-stack,architecture-paradigms,product,product-guidelines}.md`, available module dependencies, data-plane caller counts, and freshness of any cited benchmark verdicts into `<EVIDENCE_PACK_PATH>` so domain seats do not redundantly re-scan the repository.
   - **Scaled 3-State Scan of `./conductor/decisions/ACTIVE.md`**:
     - *Every session*: Flag any entry touching `<TOPIC>` whose assumption/metric broke (`[KILL_SWITCH_HIT]`) or that overlaps/contains stale milestones (`[PARTIALLY_STALE]`).
     - *Heavy Gear sessions OR whenever `ACTIVE.md` has `>= 10` entries*: Audit ALL entries in `ACTIVE.md` to also flag rules 100% merged on `main`, documented in `architecture-paradigms.md`, and mechanically enforced by CI (`[GRADUATED_TO_CI]`).

### Phase 2 — Blind Round 1 (Parallel) & Targeted Cross-Debate (Rounds $2 \dots X$)

1. **Unanchored Blind Round 1**:
   - Spawn the confirmed domain seats **in parallel in one turn** (`workspace="inherit"`), passing `<TOPIC>`, the Round-0 summary, `<SCRATCH_DIR>`, and `<EVIDENCE_PACK_PATH>`.
   - **Hard Blind-First-Post Rule**: Every seat reads `<EVIDENCE_PACK_PATH>` first and **MUST publish its Round-1 post (`<= 30` lines) BEFORE calling `read_board`**.
   - **Low-Noise Exit**: If a spawned seat verifies its dimensions are unaffected, it posts `[本维度无冲突]` + 1-sentence reason and sleeps for the remainder of the session (`0` further tokens). If Focused Gear Round 1 uncovers an unexpected spill-over into an omitted dimension, spawn that missing seat immediately for Round 2.
2. **Targeted Cross-Examination (Rounds $2 \dots X$)**:
   - If Round 1 converges cleanly with no hidden trade-offs, stop early and move to Phase 3.
   - Otherwise, post a targeted Round $r$ moderator prompt explicitly `@mention`ing **only the clashing seats** (plus `@fact-checker` only if a code/count claim requires verification). Unmentioned seats stay asleep in `Waiting` and MUST NOT chime in.
   - **Moderator Sanity Lenses *(apply contextually where relevant)***:
     - *Anti-Additive-Creep*: Challenge "stack everyone's wish-list" compromises — ask what layer/hook can be cut, deferred to its real track, or solved with an existing classpath dependency / paradigm.
     - *Empirical Claims over Guesses*: Encourage scratchpad verification (`<= 15s` scripts, `<= 45s` isolated shader compiles) for decisive bit-packing/fragmentation bounds, caller counts, or shader register claims; never turn raw LOC estimates into hard binary gates; mark uncalibrated host/FPS numbers `Provisional` until measured on a validation-free baseline.
   - **Hard Round Cap**: Never exceed round $X$. Unresolved value trade-offs go directly to the user in Phase 3.

### Phase 3 — Anti-Sycophancy Synthesis Report ("禁止和稀泥")

Present a crisp decision report to the user:

1. **代码基线与旧决策体检 (`Grounding & Ledger Status`)**: 2--4 bullets on real repo/`./conductor/*.md` constraints + exact `[DEC-*]` IDs flagged `[KILL_SWITCH_HIT]`, `[PARTIALLY_STALE]`, or `[GRADUATED_TO_CI]`.
2. **九大维度全覆盖核验 (`9-Dimension Coverage`)**: 1 line per active seat (separating `Player UX` vs `ShaderPack DX` whenever pipeline/SPI was touched, plus 1-line Coordinator sanity check for any seat omitted in Focused Gear).
3. **核心分歧与方案权衡表 (`Option A / B / C`)**: Explicit comparison of what each option **wins** and **sacrifices** across Architecture/Agent-DX, Algorithms/Allocators/Eviction, GPU Silicon/Math, Host CPU/Cache/JVM/I/O, Player UX, and ShaderPack DX.
4. **专家尖锐原声摘录 (`Sharp Dissent Quotes` — Mandatory when dissent exists)**: Quote 1--2 sharpest warnings verbatim (attributed by seat & model) without smoothing over risks.
5. **Ruling & Handoff Prompt**: Ask the user for:
   - Their directional decision (or whether they want Phase-4 Q&A / an optional 1-shot blind stress-test `q-blind` first),
   - Explicit confirmation on any flagged `[DEC-*]` entries to archive or merge in place, AND whether to sync tactical details into a target `./conductor/tracks/<track_id>/spec.md` once settled.

### Phase 4 — Post-Decision Clean-Context Q&A Firewall (`前台上下文防火墙`)

Route post-report user questions behind the scenes using ephemeral workers with **strict board-history isolation** (`<CLEAN_ROOM_RULES>` — never `<COMMON_WORKER_RULES>`):

1. **Same Sub-Topic Follow-Up (`同题连续追问`)**: Mention the active `@q-<topic>` worker (passing the follow-up question directly in the mention post) so its derivation continues coherently without reading prior council debate history.
2. **Sub-Topic Switch (`换题干净推演` — Leave Prior `q-*` Parked in Zero-Token `Waiting`)**:
   - Leave up to 3 prior `q-*` workers parked in `Waiting` (`0` tokens; resumable via `@q-<old-topic>` if the user circles back).
   - Record current board `head` as `<SPAWN_SEQ>` and spawn a fresh `q-<new-topic>` on the best-fit high-reasoning model with `<CLEAN_ROOM_RULES>`, passing **ONLY**:
     - Objective code/baseline slices (without debate commentary),
     - `[<= 15-Line Frozen Decision Digest]` containing **all 4 mandatory fields**: `(1) Chosen Design`, `(2) Non-Negotiable Hard Budgets (VGPR/Cache/Alloc/SPI)`, `(3) Rejected Alternatives & Why`, `(4) Explicitly Deferred Scope`,
     - `[User's New Question]`.
3. **Objective Math / Hardware Limit / Stress-Testing the Ruling (`盲测白板求证`)**:
   - Spawn a fresh one-shot **`q-blind-<slug>`** (`Neon Extra` or `Carbon High`) with `<CLEAN_ROOM_RULES>`.
   - **CRITICAL ZERO-PRIOR ISOLATION**: Do **NOT** pass `<EVIDENCE_PACK_PATH>`, `ACTIVE.md` history, or any hint of what the council/user decided, and forbid reading any board post prior to its spawn! Pass ONLY raw file paths / raw struct definitions and the objective mathematical, algorithmic, or silicon problem (encouraging a scratchpad script or isolated shader compile). Compare its raw derivation against the settled plan when reporting back.
4. **Cross-Dimension Re-Collision Alert**: If a Q&A answer breaks another seat's hard budget, alert the user and offer a 1-round micro-duel between those two standing seats.

### Phase 5 — 3-Tier Decision Metabolism & Clean Shutdown

Once the user locks the decision and finishes Q&A:

1. **Pre-Scribe One-Pass Check**: If the user has not yet explicitly confirmed (a) flagged `[DEC-*]` archival/merges or (b) whether to sync into `./conductor/tracks/<track_id>/spec.md`, confirm in one concise question **before** spawning `scribe` so `scribe` executes all writes in a single pass.
2. **Lazy-Load Protocol & Scribe Execution**: Read [references/metabolism-protocol.md](references/metabolism-protocol.md) NOW, then spawn `scribe` (`Hydrogen High` / `Medium`) to execute **only user-confirmed** actions:
   - **Tier 1 (`[GRADUATED_TO_CI]`)**: Confirm/add 1-line rule in `./conductor/architecture-paradigms.md` (+ cite CI test) and archive its old `ACTIVE.md` entry to `./conductor/decisions/archive/`.
   - **Tier 2 (Active Stage Contract)**: Record/merge in `./conductor/decisions/ACTIVE.md` (`<= 15` entries, `<= 6` lines each, concrete `成立前提` & `失效/重审触发器`, zero delivery battle reports), archiving superseded `[DEC-*]` snapshots.
   - **Tier 3 (Track-Tactical)**: Sync agreed representation, reused libraries, explicit non-goals/deferred hooks, and `Provisional` performance baselines into `./conductor/tracks/<track_id>/spec.md` when confirmed.
3. **Clean Shutdown**: `kill` ALL swarm workers (standing seats, `fact-checker`, `scribe`, and all `q-*` / `q-blind-*` workers) so zero members remain active or parked.