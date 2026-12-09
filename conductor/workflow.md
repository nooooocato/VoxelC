# Project Workflow

## Guiding Principles

1.  **The Plan is the Source of Truth:** All work must be tracked in `plan.md`. Any reordering or insertion of tracks in `conductor/tracks.md` ahead of an active `[DEC-*]` roadmap order MUST cite an explicit decision entry in `conductor/decisions/ACTIVE.md`.
2.  **The Tech Stack is Deliberate:** Changes to the tech stack must be
    documented in `tech-stack.md` *before* implementation
3.  **Test-Driven Development:** Write unit tests before implementing
    functionality
4.  **High Code Coverage:** Aim for >80% code coverage for all modules
5.  **User Experience First:** Every decision should prioritize user experience
6.  **Non-Interactive & CI-Aware:** Prefer non-interactive commands. Use
    `CI=true` for watch-mode tools (tests, linters) to ensure single execution.
7.  **Dynamic Global Context & Invariants Over Line Caps:** Before starting a
    new track, major refactor, or `conductor-review`, refresh `./gradlew repoAtlas`
    (incremental; `UP-TO-DATE` when unchanged) and consult `build/reports/atlas/index.md`.
    Do not split cohesive classes or shaders solely to shrink file length; files
    `>= 800` lines are surfaced in `build/reports/atlas/large-files.md` as a soft
    warning for `conductor-review`.

## Task Workflow

All tasks follow a strict lifecycle:

### Standard Task Workflow

1.  **Select Task:** Choose the next available task from `plan.md` in sequential
    order (for cross-module or unfamiliar areas, consult
    `build/reports/atlas/index.md` for hotspots, co-change pairs, and GPU ABI
    mappings).

2.  **Mark In Progress:** Before beginning work, edit `plan.md` and change the
    task from `[ ]` to `[~]`

3.  **Write Failing Tests (Red Phase):**

    -   Create a new test file for the feature or bug fix (untagged tests default
        to L0 `fastTest`; tag shader/ABI/boundary tests `@Tag("contract")` and
        multi-component/zero-alloc tests `@Tag("integration")`).
    -   Write one or more unit tests that clearly define the expected behavior
        and acceptance criteria for the task.
    -   **CRITICAL:** Run the matching test tier (`./gradlew fastTest` for pure
        Java, or `./gradlew contractTest` / `integrationTest`) and confirm that
        they fail as expected. This is the "Red" phase of TDD. Do not proceed
        until you have failing tests.

4.  **Implement to Pass Tests (Green Phase):**

    -   Write the minimum amount of application code necessary to make the
        failing tests pass.
    -   Run the matching test tier (`./gradlew fastTest`, `contractTest`, or
        `integrationTest`) and confirm that all tests now pass. This is the
        "Green" phase.

5.  **Refactor (Optional but Recommended):**

    -   With the safety of passing tests, refactor the implementation code and
        the test code to improve clarity, remove duplication, and enhance
        performance without changing the external behavior.
    -   Rerun tests to ensure they still pass after refactoring.

6.  **Verify Tiered Gates & Duplication:** Run change-scoped verification during
    daily iteration (`./gradlew :<affected-module>:fastTest` for pure Java edits)
    and full tiered gates before committing: `./gradlew build` (runs L0 `fastTest`,
    L1 `contractTest`, and L2 `integrationTest` without double-running `test` or
    observational PMD) + 8-module `npx jscpd` (`< 3%`). Target: >80% coverage for
    new domain/core logic.

7.  **Document Deviations:** If implementation differs from tech stack:

    -   **STOP** implementation
    -   Update `tech-stack.md` with new design
    -   Add dated note explaining the change
    -   Resume implementation

8.  **Commit Code Changes:**

    -   Stage all code changes related to the task.
    -   Propose a clear, concise commit message e.g, `feat(ui): Create basic
        HTML structure for calculator`.
    -   Perform the commit.

9.  **Attach Task Summary with Git Notes:**

    -   **Step 9.1: Get Commit Hash:** Obtain the hash of the *just-completed
        commit* (`git log -1 --format="%H"`).
    -   **Step 9.2: Draft Note Content:** Create a detailed summary for the
        completed task. This should include the task name, a summary of changes,
        a list of all created/modified files, and the core "why" for the change.
    -   **Step 9.3: Attach Note:** Use the `git notes` command to attach the
        summary to the commit. `bash # The note content from the previous step
        is passed via the -m flag. git notes add -m "<note content>"
        <commit_hash>`

10. **Get and Record Task Commit SHA:**

    -   **Step 10.1: Update Plan:** Read `plan.md`, find the line for the
        completed task, update its status from `[~]` to `[x]`, and append the
        first 7 characters of the *just-completed commit's* commit hash.
    -   **Step 10.2: Write Plan:** Write the updated content back to `plan.md`.

11. **Commit Plan Update:**

    -   **Action:** Stage the modified `plan.md` file.
    -   **Action:** Commit this change with a descriptive message (e.g.,
        `conductor(plan): Mark task 'Create user model' as complete`).

### Task Correction & Plan Amendment Workflows

When an implemented task or phase requires corrections, amendments, or additions, follow these standard workflows to maintain plan integrity and avoid untracked code drift:

1.  **In-Flight Refinements:** If minor gaps are found while a task is actively
    in-progress (`[~]`), make the adjustments directly in the active
    implementation stream and ensure passing tests before committing.
2.  **Code Review Corrections (`conductor-review`):** If issues are identified
    during or after a code review, instruct the agent to review your changes
    (e.g., *"run a review"* or triggering the action manually in compatible
    clients). During review, refresh `./gradlew repoAtlas` and inspect
    `build/reports/atlas/large-files.md` (`>= 800` lines soft review flag),
    `arch-cycles.md`, and PMD 7 complexity hotspots. The review agent will
    automatically append a `Review Fixes` phase to `plan.md` so that
    correction tasks are formally tracked and checkpointed.
3.  **Logical State Reversions (`conductor-revert`):** If a task implementation
    is fundamentally flawed or needs to be redone, instruct the agent to revert
    the changes (e.g., *"revert the last task"* or triggering the action
    manually in compatible clients). This safely rolls back associated git
    commits and resets the task state in `plan.md` back to pending `[ ]` to
    allow a clean restart.

### Phase Completion Verification and Checkpointing Protocol

**Trigger:** This protocol is executed immediately after a task is completed
that also concludes a phase in `plan.md`.

1.  **Announce Protocol Start:** Inform the user that the phase is complete and
    the verification and checkpointing protocol has begun.

2.  **Ensure Test Coverage for Phase Changes:**

    -   **Step 2.1: Determine Phase Scope:** To identify the files changed in
        this phase, you must first find the starting point. Read `plan.md` to
        find the Git commit SHA of the *previous* phase's checkpoint. If no
        previous checkpoint exists, the scope is all changes since the first
        commit.
    -   **Step 2.2: List Changed Files:** Execute `git diff --name-only
        <previous_checkpoint_sha> HEAD` to get a precise list of all files
        modified during this phase.
    -   **Step 2.3: Verify and Create Tests:** For each file in the list:
        -   **CRITICAL:** First, check its extension. Exclude non-code files
            (e.g., `.json`, `.md`, `.yaml`).
        -   For each remaining code file, verify a corresponding test file
            exists.
        -   If a test file is missing, you **must** create one. Before writing
            the test, **first, analyze other test files in the repository to
            determine the correct naming convention and testing style.** The new
            tests **must** validate the functionality described in this phase's
            tasks (`plan.md`).

3.  **Execute Automated Tests with Proactive Debugging:**

    -   Before execution, you **must** announce the exact shell command you will
        use to run the tests.
    -   **Example Announcement:** "I will now run the automated test suite to
        verify the phase. **Command:** `./gradlew build` (plus `./gradlew repoAtlas`
        on phase checkpoints / `conductor-review`, and `./gradlew gpuSmoke` for
        Vulkan/shader phases)"
    -   Execute the announced command.
    -   If tests fail, you **must** inform the user and begin debugging. You may
        attempt to propose a fix a **maximum of two times**. If the tests still
        fail after your second proposed fix, you **must stop**, report the
        persistent failure, and ask the user for guidance.

4.  **Execute Independent Agentic Verification (E2A):**

    -   Delegate phase verification to an **independent, clean-context subagent**
        (passing only `spec.md`, `plan.md`, the phase `git diff`, and relevant
        project skills—without implementation commentary, to avoid confirmation
        bias). Balance **hard invariants** with **proportionate guidance**:
    -   **Hard Invariants (Non-Negotiable):**
        -   **Subagent Capability Match:** Never delegate **Headless GPU (`gpuSmoke`)**
            or **Live Client (`runClientVvl` / `runClientSyncVal`)** tiers to a
            read-only `research` subagent (which cannot execute shell commands or
            launch Vulkan clients); those tiers **must** use an execution-capable
            `self` subagent. Read-only `research` remains permitted **only** for
            pure-Java/API/doc static audits where no Gradle/GPU run is needed.
        -   **No Silent Downgrade or Prose-Only Sign-Off:** Never silently downgrade
            a runtime rendering, shader, streaming, LOD, lifecycle, or sync-barrier
            phase to unit-test/static-only checks (only an explicit user waiver or
            a verified host-environment block with concrete error output may waive
            a live lane). Every E2A pass must cite concrete artifacts generated in
            the current run (`gpu-smoke-report.md`, `agent_summary.json` /
            `diff_report.json` / `live-gpu-check.md`, and machine-written
            `e2a_verdict.json` from `tools/ProbeCommand.java` echoing the
            orchestrator's `-Dvoxelc.e2a.nonce` with `teardownVerified: true`).
        -   **SyncVal Physical Isolation:** Never turn Vulkan Synchronization
            Validation (`validate_sync`) on inside 60Hz motion-sweep or performance
            runs (`runClientVvl` / `runClientWithAgent`), because its 5–20× CPU
            slowdown invalidates frame pacing and sweep physics; run SyncVal
            strictly in `gpuSmoke` (Lane 1) and dedicated `runClientSyncVal`
            (Lane 3, capture OFF).
        -   **Guaranteed Anti-Zombie Teardown (Windows 11):** Any live client
            launched during E2A (`IsDaemon: true`) **must** be torn down in an
            unconditional cleanup path on pass, failure, or timeout
            (`VoxelCDebugCli shutdown` + daemon task termination; never blindly
            kill unverified PIDs).
    -   **Guided Verification Lanes (Default Baseline — Proportionate to Change Surface):**
        -   Consult `java tools/VoxelCDebugCli.java e2a-plan --base <sha>` first
            as the deterministic lane classifier (`T-A` / `T-B` / `T-C`). If a diff
            touches a sensitive file strictly for comments/Javadoc/tests with zero
            runtime semantic impact, state that scope rationale explicitly rather
            than running a redundant client boot.
        -   **Pure Java / API / Compiler / Docs Audit:** Verify acceptance criteria,
            boundary invariants, and `fastTest` / `contractTest` reports against
            `spec.md` and `plan.md` (`research` or `self`).
        -   **Headless GPU / Core Vulkan / Shader Change (`Lane 1`, `T-A`):** Run
            `.\gradlew gpuSmoke` (always-on SyncVal + unfenced 3-frame World+Hand
            burst) via `self` and verify `voxelc-core/build/reports/gpu-smoke-report.md`
            (`0` VVL/SyncVal errors, `0` VMA residual allocations, `0/0` shader spills).
        -   **Live Rendering / Streaming / LOD / Lifecycle Change (`Lane 2`, `T-B`):** Run
            closed-loop live verification via `self` following
            `.agents/skills/voxelc-render-debug/SKILL.md` (`runClientVvl`, SyncVal
            OFF, targeting `<= 90–120 s` at `720p` on warm `i7-8700 + GTX 1070`
            and reusing one live client across checks/`reload` retries): use static
            `diagnose` / `compare --baseline vanilla` / `xray` for static material,
            lighting, or model edits, and run temporal `probe` (burst flicker +
            yaw sweep on persisted 3D `voxelc_autotest_terrain`) / `e2a-run`
            (emitting nonce-signed `e2a_verdict.json`) whenever streaming, Clipmap
            LOD, Hi-Z, temporal history, or async upload/reload changes.
        -   **Sync / Barrier / RenderGraph / Transfer / Ring Change (`Lane 3`, `T-C`):**
            Run dedicated `.\gradlew :voxelc-adapter:runClientSyncVal` (`640x360`,
            8 chunks, submit-time SyncVal, capture OFF, `VoxelC::*`-scoped) to verify
            `0` inter-frame/intra-queue `SYNC-*` hazards without perturbing Lane-2
            60Hz motion timing.
    -   If E2A verification finds defects, fix and re-verify (maximum **2**
        attempts); if it still fails or live verification is blocked by the host
        environment, **stop** and report the evidence to the user.

5.  **Propose Track E2E Verification Checklist & Await Explicit User Feedback (Final Phase Only):**

    -   **Intermediate Phases (pending phases remain in `plan.md`):** Once Step 4
        E2A passes, **do NOT pause for manual user confirmation**—proceed
        directly to Step 6 so work advances continuously across phases.
    -   **Final Phase of the Track (no pending phases remain in `plan.md`):**
        -   **CRITICAL:** To generate the checklist, first analyze `product.md`,
            `product-guidelines.md`, `spec.md`, and `plan.md` to determine the
            **user-facing goals** of the completed track across all phases.
        -   You **must** present a concise rollup of all phases' E2A results and
            generate a step-by-step **Track E2E Verification Checklist** that
            walks the user through verifying the entire track in one session,
            including any necessary commands and specific, expected outcomes.
        -   The checklist you present to the user **must** follow this format:

            **For a Live Rendering / Vulkan Track:**
            ```markdown
            All automated tests and phase E2A checks have passed. For Track E2E verification, please follow these steps:

            **Track E2E Verification Steps:**
            1. **Launch the client with agent & VVL:** `.\gradlew :voxelc-adapter:runClientVvl` (or `runClientWithAgent`)
            2. **Pull live telemetry & driver ISA:** `.\gradlew liveGpuCheck` (or open `http://127.0.0.1:26300`)
            3. **Exercise track user-facing flows:** <specific in-game actions / hotkeys / scenarios>
            4. **Confirm that you see:** Zero VVL errors, `0` register spills across passes in `build/reports/live-gpu-check.md`, and <specific expected visual & performance outcomes>.
            ```

            **For a Headless GPU / Compiler / Core Track:**
            ```markdown
            All automated tests and phase E2A checks have passed. For Track E2E verification, please follow these steps:

            **Track E2E Verification Steps:**
            1. **Run headless Vulkan smoke (if GPU code changed):** `.\gradlew gpuSmoke`
            2. **Inspect the generated smoke & atlas reports:** `voxelc-core/build/reports/gpu-smoke-report.md` and `build/reports/atlas/index.md`
            3. **Confirm that you see:** `VVL: ACTIVE (errors=0)`, VMA residual allocations `0`, `0/0` shader spills, and <specific track acceptance outcomes>.
            ```

        -   After presenting the detailed checklist, ask the user for confirmation:
            "**Does this meet your expectations? Please confirm with yes or provide
            feedback on what needs to be changed.**"
        -   **PAUSE** and await the user's response. Do not proceed without an
            explicit yes or confirmation.

6.  **Identify Target Commit for Report:**

    -   Do NOT create a new empty commit for checkpointing.
    -   Identify the hash of the last functional commit made during this phase. This will be the target for the verification report.

7.  **Attach Auditable Verification Report using Git Notes:**

    -   **Step 7.1: Draft Note Content:** Create a detailed verification report
        including the automated test command, the independent E2A verification
        summary (citing fresh artifact paths—and `e2a_verdict.json` SHA/nonce once
        `P3.1` lands—plus any explicit scope rationale if a lane was not needed),
        and (on the final phase) the Track E2E checklist and user's confirmation.
    -   **Step 7.2: Attach Note:** Use the `git notes` command to attach the full report to the target commit identified in step 6.

8.  **Get and Record Phase Checkpoint SHA:**

    -   **Step 8.1: Get Commit Hash:** Obtain the hash of the *just-created
        checkpoint commit* (`git log -1 --format="%H"`).
    -   **Step 8.2: Update Plan:** Read `plan.md`, find the heading for the
        completed phase, and append the first 7 characters of the commit hash in
        the format `[checkpoint: <sha>]`.
    -   **Step 8.3: Write Plan:** Write the updated content back to `plan.md`.

9.  **Commit Plan Update:**

    -   **Action:** Stage the modified `plan.md` file.
    -   **Action:** Commit this change with a descriptive message following the
        format `conductor(plan): Mark phase '<PHASE NAME>' as complete`.

10. **Announce Completion:** Inform the user that the phase is complete and the
    checkpoint has been created, with the detailed verification report attached
    as a git note.

### Quality Gates

Before marking any task complete, verify:

-   [ ] All tests pass
-   [ ] Code coverage meets requirements (>80%)
-   [ ] Code follows project's code style guidelines (as defined in
    `code_styleguides/`)
-   [ ] All public functions/methods are documented (e.g., docstrings, JSDoc,
    GoDoc)
-   [ ] Type safety is enforced (e.g., type hints, TypeScript types, Go types)
-   [ ] No linting or static analysis errors (`ArchitectureBoundaryGuardTest`,
        `ShaderStaticMetricsReportTest`, 8-module `jscpd < 3%`)
-   [ ] Dynamic Repo Atlas (`.\gradlew repoAtlas`) reviewed for `>= 800`-line
        soft warnings (`large-files.md`), package cycles, and complexity hotspots
-   [ ] Real-GPU L3 smoke (`.\gradlew gpuSmoke`) and/or `runClientVvl` +
        `liveGpuCheck` passed when Vulkan/shader/lifecycle code changed
-   [ ] Documentation updated if needed
-   [ ] No security vulnerabilities introduced

## Development Commands

> **Note:** Slang shaders (`.slang`) follow the `slang-shader-engineer` skill conventions. CI runs GPU-free headless tests; real-GPU rendering validation is performed locally via `runClient`.

### Setup

```powershell
# Verify Gradle wrapper and toolchain (Java 25 auto-provisioned via foojay)
.\gradlew --version
```

### Daily Development (5-Tier Verification `L0`–`L4`)

```powershell
# Daily pure-Java edit loop (2-5s)
.\gradlew :<affected-module>:fastTest

# L0: Fast pure-Java unit loop across all modules (excludes Slang compile, integration, gpu, atlas)
.\gradlew fastTest

# L1: Cross-boundary SPIR-V 1.5, Binding + field Offset ABI, static metrics & module guard
# (uses shared L1/L2 test shader cache under .gradle/voxelc-test-shader-cache; pass -Dvoxelc.test.shaderCache=false to force cold compile)
.\gradlew contractTest

# L2: Integration tests + ThreadMXBean 0 B heap alloc + LWJGL DebugAllocator
.\gradlew integrationTest

# L3: Headless real-GPU Vulkan smoke (VVL + live driver ISA + VMA zero-leak)
.\gradlew gpuSmoke

# L3 (Live — Core VVL, SyncVal OFF for 60Hz visual/temporal sweeps): Launch MC 26.3 Vulkan client, then pull check
.\gradlew :voxelc-adapter:runClientVvl
.\gradlew liveGpuCheck

# L3 (Live SyncVal — P3.1+, Capture OFF, for RenderGraph/VulkanSync2/transferQueue/ring barrier changes):
# .\gradlew :voxelc-adapter:runClientSyncVal

# L4: Refresh incremental Dynamic Repo Atlas (new tracks, major refactors, conductor-review)
.\gradlew repoAtlas
```

### Before Committing

```powershell
# 1. Eight-module code duplication gate across Java & Slang (< 3%; feeds Repo Atlas)
npx jscpd voxelc-api voxelc-texture voxelc-shader-compiler voxelc-core voxelc-adapter voxelc-agent voxelc-debug-core voxelc-debug-fabric --format java,hlsl --formats-exts "java:java;hlsl:slang,hlsl" --min-lines 10 --min-tokens 50 --threshold 3 --reporters console,json --output build/reports/jscpd

# 2. Full GPU-free build (aggregates L0 fastTest + L1 contractTest + L2 integrationTest; no double-run)
.\gradlew build
```

## Testing Requirements

### Unit Testing (`L0: fastTest`)

-   Every module must have corresponding tests.
-   Untagged tests default to `L0` (`.\gradlew fastTest`); keep them fast and
    shader-compile-free (use `StubShaderCompilerBackend` for pure-Java pipeline
    state-machine or telemetry tests).
-   Use appropriate test setup/teardown mechanisms (e.g., fixtures,
    beforeEach/afterEach).
-   Mock external dependencies.
-   Test both success and failure cases.

### Contract & ABI Testing (`L1: contractTest`)

-   Tag Slang → SPIR-V, descriptor/field-offset parity, static shader budget,
    and module-boundary tests with `@Tag("contract")`.
-   Use `SharedTestShaderCompiler.backend()` (never direct `new RefuxSlangBackend()`
    outside `voxelc-shader-compiler` or `SlangCompilerDiskCacheTest`) so tests share
    the L1/L2 cache under `.gradle/voxelc-test-shader-cache`.
-   Verify `OpMemberDecorate Offset` + `ArrayStride` parity
    (`ShaderStructLayoutParityTest`) and `0/0` register spills
    (`ShaderStaticMetricsReportTest`).

### Integration & Memory Testing (`L2: integrationTest`)

-   Tag multi-component pipelines, smoke suites, and allocation audits with
    `@Tag("integration")`.
-   Enforce steady-state `0 B` heap allocation via `AllocationAssertions`
    (`ThreadMXBean`) on hot paths (`RenderGraphExecutor`, `VmaRegionArena`,
    `FrameTelemetryRing`).
-   Run under `-Dorg.lwjgl.util.DebugAllocator=true` to catch native off-heap
    leaks.

### Real-GPU & Dynamic Atlas (`L3: gpuSmoke` / `L4: repoAtlas`)

-   Tag local headless Vulkan device tests with `@Tag("gpu")` (`.\gradlew gpuSmoke`,
    excluded from CI `build`) and verify `VK_LAYER_KHRONOS_validation` `0` errors
    and `0` VMA residual allocations.
-   Use `@Tag("atlas")` only for `.\gradlew repoAtlas` observational exporters.

## Code Review Process

### Self-Review Checklist

Before requesting review:

1.  **Functionality**

    -   Feature works as specified
    -   Edge cases handled
    -   Error messages are user-friendly

2.  **Code Quality**

    -   Follows style guide
    -   DRY principle applied (`jscpd < 3%`)
    -   Clear variable/function names
    -   Appropriate comments
    -   Inspected `build/reports/atlas/index.md` (`large-files.md` `>= 800` soft
        flag, `arch-cycles.md`, PMD 7 complexity hotspots)

3.  **Testing**

    -   Unit tests comprehensive (`fastTest`)
    -   Contract & integration tests pass (`contractTest`, `integrationTest`)
    -   Coverage adequate (>80%)

4.  **Security & Boundary Integrity**

    -   No hardcoded secrets or machine-local paths (`JAVA_HOME`, etc.)
    -   Input validation / buffer bounds present on FFM & binary codecs
    -   8-module isolation and `VulkanSync2` ownership intact

5.  **Performance & Memory**

    -   Zero-allocation steady-state hot paths verified (`ThreadMXBean`)
    -   Native off-heap & VMA zero-leak verified (`DebugAllocator`, `gpuSmoke`)
    -   Shader `0/0` register spills and VGPR budgets respected

## Commit Guidelines

### Message Format

```
<type>(<scope>): <description>

[optional body]

[optional footer]
```

### Types

-   `feat`: New feature
-   `fix`: Bug fix
-   `docs`: Documentation only
-   `style`: Formatting, missing semicolons, etc.
-   `refactor`: Code change that neither fixes a bug nor adds a feature
-   `test`: Adding missing tests
-   `chore`: Maintenance tasks

### Examples

```bash
git commit -m "feat(core): add RenderGraph pass hook"
git commit -m "fix(shader): resolve SPIR-V std430 stride alignment"
git commit -m "test(core): add zero-alloc RenderGraph audit"
git commit -m "refactor(adapter): extract HostGraphicsPort boundary"
```

## Definition of Done

A task is complete when:

1.  All code implemented to specification
2.  Unit tests written and passing
3.  Code coverage meets project requirements
4.  Documentation complete (if applicable)
5.  Code passes all configured linting and static analysis checks
6.  Passes `build` + 8-module `jscpd < 3%` (plus `repoAtlas` for track/review checkpoints, and `gpuSmoke` /
    `liveGpuCheck` when GPU/shader code changed)
7.  Implementation notes added to `plan.md`
8.  Changes committed with proper message
9.  Git note with task summary attached to the commit

## Emergency Procedures

### Critical Bug in Production

1.  Create hotfix branch from main
2.  Write failing test for bug
3.  Implement minimal fix
4.  Verify with `fastTest` / `contractTest` / `gpuSmoke` as appropriate
5.  Deploy immediately
6.  Document in plan.md

### Data Loss

1.  Stop all write operations
2.  Restore from latest backup
3.  Verify data integrity
4.  Document incident
5.  Update backup procedures

### Security Breach

1.  Rotate all secrets immediately
2.  Review access logs
3.  Patch vulnerability
4.  Notify affected users (if any)
5.  Document and update security procedures

## Deployment Workflow

### Pre-Deployment Checklist

-   [ ] All tests passing
-   [ ] Coverage >80%
-   [ ] No linting errors
-   [ ] Native & VMA zero-leak checks (`DebugAllocator` / `gpuSmoke`) pass
-   [ ] Environment / toolchain properties verified
-   [ ] Binary GPU struct ABI parity (`ShaderStructLayoutParityTest`) green
-   [ ] Backup created

### Deployment Steps

1.  Merge feature branch to main
2.  Tag release with version
3.  Push to deployment service
4.  Verify `.\gradlew build` and `.\gradlew repoAtlas` (plus `gpuSmoke` / `liveGpuCheck`) pass
5.  Verify deployment
6.  Test critical paths
7.  Monitor for errors

### Post-Deployment

1.  Monitor analytics
2.  Check error logs
3.  Gather user feedback
4.  Plan next iteration

## Continuous Improvement

-   Review workflow weekly
-   Update based on pain points
-   Document lessons learned
-   Optimize for user happiness
-   Keep things simple and maintainable
