---
name: voxelc-council
description: >-
  User-triggered multi-model architecture and product decision council for VoxelC.
  Orchestrates a Front-Desk Coordinator, a Round-0 Fact-Checker, a default 3-seat
  Whole-Brain + Red-Team roster (or optional Focused/Deep-5 specialist gear) across
  Antigravity native swarm (Carbon, Neon, Claude Opus, Hydrogen tiers), and a
  Hydrogen ADR Scribe, with shared Evidence Pack grounding against ./conductor/*.md,
  neutral topic framing, blind Round-1 posting, board-isolated clean-context Q&A
  firewall (including zero-board blind verification), and 3-tier decision metabolism.
  Activate ONLY when the user explicitly asks to convene the council, hold a
  multi-expert/multi-model debate, or invokes voxelc-council. In this workspace,
  supersedes generic conductor-council (do not load both).
---

# VoxelC Multi-Model Architecture & Product Council (`voxelc-council`)

## 1. Scope & Hard Invariants

1. **Strictly User-Triggered**: Activate ONLY when the user explicitly convenes the council (e.g., `/voxelc-council`, "开启议会", "召开专家会", "让专家讨论一下"). Never hijack routine coding or debugging tasks.
2. **Repo-Read-Only Debate + Out-of-Repo Scratchpad ("仓库只读 + 仓外沙箱实证")**:
   - **Hard Repository Boundary**: During Phases 0--4, neither Coordinator nor any worker may modify, create, or delete files inside the git repository or dirty `git status`. In Phase 5, writes are restricted strictly to `scribe` updating user-approved targets (`./conductor/decisions/**`, approved 1-line promotions in `./conductor/architecture-paradigms.md`, and explicitly confirmed `./conductor/tracks/**`).
   - **Out-of-Repo `<SCRATCH_DIR>` & Seat-Prefixed Files**: Create `<SCRATCH_DIR>` outside the git repo (e.g., OS temp dir `/tmp/voxelc-council-<id>` on POSIX or `$env:TEMP\voxelc-council-<id>` on Windows). Every worker prefixes scratch files with its own worker name (e.g., `red-team-sim.py`, `solver-pragmatic-isa.slang`) to avoid parallel file-lock/overwrite collisions.
   - **Process & Timeout Safety**: Leave **zero** background processes; never run full Gradle builds or launch Minecraft during debate. Use native tool timeouts or shell-appropriate timeouts (target `<= 15s` for scripts/searches, `<= 45s` for isolated `slangc`/`ptxas`/`spirv-val` checks; on Windows, never invoke Linux `timeout <sec>` which launches interactive `timeout.exe`). Separate empirically verified results from analytical estimates and cite scratch file paths.
3. **Native `/swarm` Hygiene, Doorbell Discipline & Pagination**:
   - Coordinator is authorized to call `swarm` (`models`, `title`, `add`, `model`, `status`, `kill`) and loads `swarm_pane` before spawning workers.
   - **Strict Doorbell `@` Discipline**: `@name` and `@all` wake sleeping (`0`-token) workers. Workers NEVER write `@other-seat` or `@all` in board posts (use plain backticks like `` `red-team` ``). Only Coordinator uses `@seat` mentions to dispatch turns.
   - **Concise Posts & Anti-Deadlock Pagination**: Keep board posts compact (`<= 30` lines, or `<= 40` lines ONLY when an active Phase-0 docket has `>= 4` axes; put derivations/tables/outputs in `<SCRATCH_DIR>`). If `read_board` truncates, keep paging until `head`; workers pass only the highest `seq` actually read to `swarm_wait(since=..., mentions_only=True)` (Coordinator receives worker replies reactively, never blocking on `mentions_only=True`).
4. **Single Point of Human Contact, Neutral Framing & Gate Honesty**:
   - Coordinator is the sole human interface (`前台主理人`).
   - Reframe user prompts into **neutral engineering trade-off questions** so blind Round-1 seats do not echo prompt bias.
   - Never treat an unchecked prior track gate as passed; carry unresolved gates forward explicitly.

---

## 2. Council Gears & Roster (Verbs Over Costumes — Zero Artificial Blindfolds)

Read [references/seat-charters.md](references/seat-charters.md) for model-matching chains, the shared **VoxelC Full-Stack Checklist**, rule blocks, and brief templates.

### Default Gear: **Whole-Brain 3-Seat (`Whole-Brain`, Recommended)**
Every seat sees the full VoxelC stack (Architecture/Agent-DX, Control Plane/Scheduling, Algorithms/Allocators, GPU Silicon/Temporal Signal, Host CPU/Pacing/I/O, End-Player UX/Lifecycle & ShaderPack SPI) with **zero "stay in your lane" blindfolds**, enabling cross-layer co-design differentiated by **action mandate (verb)**:

| Seat Name | Role Type | Default Model Profile | Action Mandate (Verb) |
| :--- | :--- | :--- | :--- |
| **`fact-checker`** | Round-0 Utility | `Carbon Medium` *(fallback `Neon Med`)* | Extracts **opinion-free** literal codebase & `./conductor/*.md` facts into `<SCRATCH_DIR>/fact-checker-evidence.md` + 3-state `ACTIVE.md` scan. Sleeps unless summoned for fact arbitration. |
| **`solver-pragmatic`** | Whole-Brain 1 | `Neon Extra` / `Neon High` | **Build the cleanest cross-layer grounded solution** reusing current codebase/classpath libraries and established paradigms; verify key byte/register/complexity bounds in `<SCRATCH_DIR>`. |
| **`solver-ambitious`** | Whole-Brain 2 | `Claude Opus High` | **Challenge hidden premises for 10× leverage** — ask which assumption or whole layer can be deleted, fused, or redesigned across Java + Slang + I/O without breaking core player/ShaderPack invariants. |
| **`red-team`** | Adversarial Falsifier | `Carbon High` | **Break both proposals empirically** (never advocates a pet solution): write counterexample scripts, probe control-loop/scheduling oscillation and eviction deadlocks, VGPR/LocalMem/cross-vendor cliffs, pacing/GC/PCIe spikes, **and explicitly audit Player UX (`1% low` / VRAM / lifecycle chaos) and ShaderPack SPI lock-in**. |
| **`scribe`** | Phase-5 Utility | `Hydrogen High` / `Medium` | Spawned ONLY after user ruling to execute confirmed writes to `conductor/decisions/**`, 1-line `architecture-paradigms.md` promotions, and confirmed track syncs. |

### Optional Specialist Gears *(offer when topic warrants)*
- **Focused Specialist (2--3 seats)**: Narrow single-subsystem, pure-shader, or ShaderPack-SPI-only deep dive (pick from `arch-agent`, `ds-algo`, `gpu-math`, `host-perf`, `product-dx` in `seat-charters.md`).
- **Deep-5 Specialist (5 seats)**: Legacy 5-seat orthogonal audit when the user explicitly requests separate domain verdicts across all full-stack axes.

---

## 3. End-to-End Council Execution Protocol

### Phase 0 — Model Discovery, Gear Selection & Alignment (`ask_question`)

1. Call `swarm(action="models", all=True)` and map seats per [references/seat-charters.md](references/seat-charters.md). Create out-of-repo `<SCRATCH_DIR>`.
2. Choose recommended gear (`Whole-Brain 3-Seat` by default, max $X = 2$ cross-rounds; `Focused` max $X = 1$ for narrow probes).
3. **Conditional Lossless Docket & Spine Triage** *(ONLY when `<TOPIC>` spans `>= 3` separable sub-questions/subsystems; skip cleanly on 1--2 axis topics)*:
   - Group the prompt losslessly into **`<= 5--6` neutral axes (`A1..An`)** (bucket raw `REQ-*` lists under axes; never enumerate 10+ granular checkboxes).
   - When `> 4` axes exist, recommend **Coupled Spine First (Recommended)** (`<= 4` coupled axes active for full Whole-Brain depth; remaining orthogonal axes explicitly marked `[PARKED -> Phase-4 q-* / Follow-Up]`) vs. **Full Docket** (`X = 3` or `Deep-5`). Embed the confirmed `A1..An` docket (active + parked) in `<TOPIC>`.
4. **Fast-Path vs Pre-Flight Confirmation**:
   - *Fast-Path*: If the user explicitly asked for a quick/direct run on a clear topic with a stated gear or round cap, launch immediately (echoing matched roster + any `A1..An` docket in 2--4 lines).
   - *Standard*: Otherwise, call **one** `ask_question` **before spawning workers** (and **STOP** to await reply) to confirm gear (`Whole-Brain 3-Seat (Recommended)` / `Focused` / `Deep-5`), max cross-debate rounds $X$ (`1` / `2 (Recommended)` / `3`), matched models, and (when triggered) the `A1..An` active/parked docket.

### Phase 1 — Round 0 Opinion-Free Evidence Pack & Metabolism Scan (`fact-checker` First)

1. Name the board via `swarm(action="title", title="VoxelC Council: <Neutral Topic>")`.
2. Spawn `fact-checker` (`workspace="inherit"`) with neutral `<TOPIC>`, `<SCRATCH_DIR>`, and `<EVIDENCE_PACK_PATH>` (`<SCRATCH_DIR>/fact-checker-evidence.md`). Wait for its `<= 25`-line **Round-0 Grounding Summary**:
   - **Fact-Only Slice**: Exact touched classes/shaders, relevant `./conductor/{tech-stack,architecture-paradigms,product,product-guidelines}.md` baselines, module classpath libraries, data-plane caller counts, and benchmark verdict freshness (**zero design recommendations**). When `<TOPIC>` carries an `A1..An` docket, inspect **active** axes only under `## Ai` headers (marking time-boxed gaps `[UNINSPECTED]` and skipping `[PARKED]` axes UNLESS code inspection hits direct coupling—flag `[COUPLED-WITH-Ai]` so Coordinator can pull it active before Round 1), and format the `<= 25`-line summary as a **neutral 1--2 line/active-axis index** (zero editorial Top-N ranking).
   - **3-State `ACTIVE.md` Scan** *(list only flagged IDs + count of clean entries)*:
     - *Every session*: Flag topic-relevant `[KILL_SWITCH_HIT]` or `[PARTIALLY_STALE]` entries.
     - *Whole-Brain / Deep-5 OR `ACTIVE.md >= 10` entries*: Audit ALL entries to also flag `[GRADUATED_TO_CI]`.

### Phase 2 — Blind Round 1 (Parallel) & Targeted Cross-Examination (Rounds $2 \dots X$)

1. **Unanchored Blind Round 1**:
   - Spawn confirmed seats **in parallel in one turn** (`workspace="inherit"`), passing neutral `<TOPIC>`, Round-0 summary, `<SCRATCH_DIR>`, and `<EVIDENCE_PACK_PATH>`.
   - **Hard Blind-First-Post, No-Silent-Drop & Sleep-Seq Rule**: Every seat reads `<EVIDENCE_PACK_PATH>` first, **posts its Round-1 verdict (`<= 30` lines; `<= 40` lines ONLY for `>= 4`-axis dockets) BEFORE calling `read_board`**, and sleeps via `swarm_wait(since=<own_round1_post_seq>, mentions_only=True)`. When an `A1..An` docket exists, solving seats (`solver-*` / specialist seats; `red-team` exempt) must account for every active `Ai` via a dense stance or explicit tag.
   - In `Whole-Brain` gear, `red-team` runs blind in Round 1 on the **problem space itself** (surfacing worst-case failure modes, counterexamples, hardware cliffs, and Player/ShaderPack lock-in hazards before seeing the solvers' proposals), then directly stress-tests both proposals in Round 2.
2. **Targeted Cross-Examination & Docket Audit (Rounds $2 \dots X$)**:
   - **Coordinator Post-R1 Docket Audit**: Before drafting Round 2 (or skipping to Phase 3), check every active `A1..An` against Round-1 solver posts; if both solvers missed an active `Ai`, either inject it into the Round-2 prompt or flag it `[UNADDRESSED -> Phase-4 q-<axis>]`. In Round 2+, seats may inspect specific `<SCRATCH_DIR>` paths/sections explicitly cited in peer Round-1 posts or Coordinator's prompt (never blanket-scan `<SCRATCH_DIR>`).
   - If Round 1 converges cleanly with no hidden tension, zero unaddressed active axes, AND satisfies `red-team`'s Round-1 invariants with no net-new mechanism needing a Round-2 `red-team` check, skip directly to Phase 3.
   - Otherwise, post a neutral Round $r$ moderator prompt `@mention`ing **only the seats needed for the clash** (plus `@fact-checker` only for factual verification). **CRITICAL SEQ-BRIDGE RULE**: Because blind Round-1 seats slept from their own post `seq`, always list the exact `#seq` numbers of all peer posts they must inspect so awakened seats fetch them directly via `read_board(seqs=[...])`. Unmentioned seats stay asleep (`0` tokens).
   - **Moderator Lenses**: Guard against additive wish-list creep (prefer deleting/simplifying over stacking layers); when control loops or stateful queues are involved, prefer unifying scattered controllers/watermarks over stacking another local cap or cooldown; demand scratchpad verification for decisive bounds or register claims; mark uncalibrated runtime estimates `Provisional`.
   - Never exceed round $X$; surface unresolved value trade-offs directly to the user in Phase 3.

### Phase 3 — Anti-Sycophancy Synthesis Report ("禁止和稀泥")

Inspect any `<SCRATCH_DIR>` sections cited by winning or contested posts so exact tables/bounds are preserved, then present a crisp decision report:

1. **代码基线与旧决策体检 (`Grounding & Ledger Status`)**: Key repo/`./conductor/*.md` facts + exact `[DEC-*]` IDs flagged `[KILL_SWITCH_HIT]`, `[PARTIALLY_STALE]`, or `[GRADUATED_TO_CI]`.
2. **全栈与议题覆盖核验 (`Full-Stack & Docket Audit`)**: Confirm all hard invariants hold, summarize only the design lenses touched by `<TOPIC>` (skip untouched lenses cleanly without filler), and expose any genuine Player-vs-ShaderPack tension openly. When Phase 0 created an `A1..An` docket, include a compact **Docket Coverage Ledger** (1 line/axis: `Decided` / `Open Trade-Off` / `Parked -> Phase-4 q-* or Follow-Up` / `Unaddressed` — never fabricate shallow filler for `Parked`/`Unaddressed` axes).
3. **方案权衡对比表 (`Pragmatic vs. Ambitious / Hybrid Options`)**: Clear table of what each option wins, sacrifices, and requires—explicitly noting **what old branch/watermark is deleted** to pay for new complexity (or `N/A (greenfield)` if genuinely net-new; push back if a variant stacks `> 3` new exemption branches or watermarks).
4. **红队/异议尖锐原声摘录 (`Sharp Dissent Quotes`)**: Verbatim quote of the 1--2 sharpest falsification warnings (attributed by seat & model), never smoothed over.
5. **Ruling, Scope-Split Gate & Handoff Prompt**: If the recommended direction spans `>= 4` independent subsystems or `> 20` requirements, explicitly propose splitting execution into 2--3 independently reviewable sub-tracks (or bounded phases with `<= 2`-subsystem tasks and mid-track review gates) instead of one monolithic track. Ask the user for their directional call (or Phase-4 `q-<axis>` / one-shot `q-blind` verification for any open, parked, or unaddressed axes first), confirmation on any flagged `[DEC-*]` cleanups, and whether to sync settled tactics into `./conductor/tracks/<track_id>/spec.md`.

### Phase 4 — Clean-Context Q&A Firewall (`前台上下文防火墙`)

Answer simple terminology/restatement questions directly. Route **new derivations, edge cases, stress-tests, or parked/unaddressed `A1..An` axes** through clean-room workers (`<CLEAN_ROOM_RULES>`):

1. **Same Sub-Topic Follow-Up**: Mention active `@q-<topic>` with the follow-up embedded directly in your prompt.
2. **Sub-Topic Switch**: Leave up to 3 prior `q-*` workers parked in `0`-token `Waiting` and spawn a fresh `q-<new-topic>` with ONLY objective code/baseline slices, a `<= 15`-line Context Digest — **4-Field Frozen Digest** post-ruling (`1. Chosen Design`, `2. Non-Negotiable Hard Budgets`, `3. Rejected Alternatives & Why`, `4. Explicitly Deferred Scope`) OR **Candidate Inspection Digest** pre-ruling (`1. Candidate Option`, `2. Hard Budgets & Repo Constraints`, `3. Open Trade-Off Question`) — and `[User's New Question]`.
3. **Objective Math / Hardware Limit Stress-Test (`q-blind-<slug>`)**: One-shot worker with **zero `read_board` access, no Evidence Pack, no `ACTIVE.md`, and zero hint of council preference** — pass only raw file paths / struct definitions and the objective problem.
4. **Re-Collision Alert**: If a Q&A answer breaches a core invariant, alert the user and offer a 1-round micro-check with `red-team` or the relevant seat.

### Phase 5 — 3-Tier Decision Metabolism, Integrity Check & Clean Shutdown

1. **One-Pass Pre-Scribe Confirmation**: Confirm flagged `[DEC-*]` archival/merges and any target `spec.md` writes (paired with `plan.md` updates when tasks/gates change, plus `metadata.json` `governing_decisions` if altered) in one concise question before spawning `scribe` (skip re-asking if already explicitly confirmed in Phase 3 without Phase-4 changes; if zero repo writes are needed, skip Step 2 directly to Step 3).
2. **Lazy-Load & Execute**: Read [references/metabolism-protocol.md](references/metabolism-protocol.md) now, then spawn `scribe` (`Hydrogen High`/`Medium`) with `<METABOLISM_PROTOCOL_PATH>` and any adopted `<SCRATCH_DIR>` paths/tables needed for exact `spec.md` numbers to execute ONLY user-confirmed writes (Tier 1 CI-graduated 1-liners, Tier 2 `ACTIVE.md <= 15` entries, Tier 3 confirmed track `spec.md` writes paired with `plan.md` tasks/gates without rewriting `[x]`/`[checkpoint]` history).
3. **Integrity & Shutdown**: Run read-only `git status --short` to verify zero stray edits outside approved `./conductor/**` paths, then `kill` ALL swarm workers so zero members remain active or parked.
