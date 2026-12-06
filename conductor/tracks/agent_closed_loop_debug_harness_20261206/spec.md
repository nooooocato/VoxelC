# Specification: Priority 0 — AI-Native Closed-Loop Rendering Debug, Cold-Path Pass Inspection & Headless Reproduction Harness

**Track ID:** `agent_closed_loop_debug_harness_20261206`  
**Track Type:** Feature (Developer Tooling, Observability & Automated Verification Infrastructure)  
**Priority:** **Priority 0** — Executes ahead of `stage1_tile_dispatch_and_blit_opt_20261206`, `stage2_temporal_substrate_and_light_cache_20261206`, `dual_tier_texture_contract_p0_20261204` (Phase 3/4), and `world_streaming_lod_v4_20261203`

## 1. Overview
This track establishes VoxelC's end-to-end **AI-Native Closed-Loop Debugging and Headless Reproduction Harness**, eliminating manual in-game walking, window-focus stealing, and blind shader trial-and-error during rendering pipeline development:

1. **Zero-Focus Background Client & Live Source-Tree `.slang` Hot-Reload**: Direct boot into any existing save or a built-in deterministic **Render Testbench** with `pauseOnLostFocus = false`, live disk-source `.slang` hot-reloading without restarting or running Gradle resource copies, and synchronous `awaitSteadyFrame` convergence barriers.
2. **Semantic World Puppet, Bookmarks & Reversible Tick-Trace Replay**: Deterministic camera/pose locking, integrated-server command execution, block/entity/hand manipulation backed by an automatic **Undo Snapshot Journal** (protecting user saves and guaranteeing idempotent replays), accessible via `/voxelc` commands, `F6` / `Shift+F6` keybinds, Web Inspector, and CLI.
3. **Three-Layer Diagnostic Funnel (`Macro Diff Oracle -> Meso Stage Snapshots -> Micro Pixel X-Ray`)**:
   - **Macro**: Dual-baseline automated visual & depth diffing (**Vanilla Reference Oracle** + **VoxelC Golden Snapshot Baseline**) producing 4-panel diagnostic PNGs and clustered Top-K anomaly pixel coordinates `(x, y)`.
   - **Meso**: Zero-steady-overhead cold-path pass-boundary readback (`SUMMARY`, `STAGE_STRIP`, `RAW_SLICE`) exporting pre-composite `OUT_COLOR`/`OUT_DEPTH` sequences, decoded `VIS_BUFFER` / `HIZ_PYRAMID` images, and `INDIRECT_ARGS` / setup counters.
   - **Micro**: Zero-shader-intrusion `/api/inspect/pixel` full-chain X-ray combining GPU `VisBuffer64` + Arena/Material/Mask/`LightGrid` unpacking, CPU `ModelBlockRenderer` raycast parity, and reverse causal tracing for missing/culled geometry.
4. **2-Second Headless `gpuSmoke` Reproduction (`.voxelc-repro`) & One-Command CLI (`tools/VoxelCDebugCli.java`)**: Smart-compacted frame/arena repro bundles with dual texture modes (`LOCAL_EXACT` for gitignored 1:1 triage and `SCRUBBED_CI` procedural checkerboards preserving exact `CutoutAlphaMask` silhouettes for EULA-clean Git regression tests), driven by a zero-dependency single-file CLI.

---

## 2. Functional Requirements

### FR-1: Zero-Focus Boot, Live `.slang` Source-Tree Hot-Reload & `awaitSteadyFrame` Barrier
- **Direct World Boot & Unfocused Execution (`voxelc-adapter/build.gradle` & `dev.voxelc.adapter.automation`)**:
  - Support `-Pvoxelc.world=<saveFolderName>` on `runClientWithAgent` / `runClientVvl` (forwarding `--quickPlaySingleplayer <saveFolderName>`) and `-Dvoxelc.automation=true`.
  - When automation mode is active (at boot or toggled via API), force `Minecraft.options.pauseOnLostFocus = false` and suppress pause-screen auto-opening on window deactivation so background client runs never steal OS mouse/keyboard focus.
- **Live `.slang` Source-Tree Overlay (`voxelc-shader-compiler` & `ShaderPipelineManager`)**:
  - Extend `RefuxSlangBackend` / `ClasspathSlangFileSystem` with an optional local `Path shaderSourceRoot` (wired via `-Dvoxelc.shaderSourceDir=<rootProject>/voxelc-core/src/main/resources/assets/voxelc/shaders` in Loom dev runs).
  - On `reloadShaders`, invalidate stale base-source caches when `shaderSourceRoot` is active so edits to `.slang` files on disk compile immediately within `< 1s` without restarting the client or invoking Gradle `:voxelc-core:processResources`.
  - Provide an awaitable shader reload operation returning `{ ok, shaderRecompileCount, compileDurationMs, lastError, refreshedIsaPassCount }`.
- **Pipeline Convergence Barrier (`awaitSteadyFrame`)**:
  - Block asynchronously off the render thread until: (1) `ShaderPipelineManager.pipelineState() == READY`, (2) `TerrainCoordinator` queues settle (`queuedCount == 0 && pendingUploadCount == 0 && currentEpochInFlightCount == 0`), and (3) at least `minSteadyFrames` (default `4`) consecutive active world frames complete after the last upload/mutation so Two-Phase Hi-Z and temporal rings stabilize.

### FR-2: Semantic World Puppet, Deterministic Testbench, Bookmarks & Reversible Trace Replay
- **Pure JDK 25 Automation SPI (`voxelc-api`)**:
  - Define `AutomationHostBridge` (with immutable request/result records, `AutomationHostBridge.NO_OP`, and cross-ClassLoader `ForeignAutomationHostBridge` registered in `DiagnosticsSpi`) to keep `ControlHostBridge` lean and preserve zero detached overhead.
- **Semantic Puppet Primitives (`dev.voxelc.adapter.automation`)**:
  - **Pose & Environment**: Set exact `(x, y, z, yaw, pitch, fov)` and camera perspective, lock `timeOfDay` / `weather`, and toggle deterministic tick freeze (`/tick freeze` + animation time freeze).
  - **World, Hand & Entity Actions**: Execute integrated-server commands (`/tp`, `/setblock`, `/fill`, `/summon`, `/kill`), `placeBlock`, `breakBlock`, `equipItem(itemIdOrSlot)` (exercising Stream 2 `FIRST_PERSON_HAND`), `spawnTestEntity(entityId, pos, noAi)`, and `attackEntity(entityId)` (exercising dynamic entity capture and overlay flash).
- **Non-Destructive Undo Snapshot Journal**:
  - Every `placeBlock` / `breakBlock` / tracked region mutation and every recorded trace captures pre-mutation `(BlockPos -> BlockState, BlockEntity NBT)` plus spawned entity UUIDs.
  - Replay initialization and `rollbackSession` restore all modified blocks/entities and wait for `awaitSteadyFrame`, guaranteeing zero permanent save corruption in real worlds (e.g., `生存游玩`, `随意检查`) and 100% idempotent multi-run replays.
- **Deterministic Render Testbench (`buildTestbench`)**:
  - Programmatically constructs (and can cleanly roll back via Undo Journal) a deterministic 5-station showcase arena with auto-registered bookmarks:
    1. `bench_stream0_ao_light`: Greedy-meshed solid blocks, stairs/slabs, inner/outer AO corners, and a `0..15` blocklight/skylight darkroom ramp.
    2. `bench_stream1_cutout_lod`: Stretched vertical/horizontal chains, biome-tinted leaves/grass/flowers, glass panes, fences, torches, and spore-blossom-style cutouts.
    3. `bench_translucent_layers`: Flowing/still water column over solid/cutout floor + 4-layer overlapping stained glass panes.
    4. `bench_hiz_occlusion`: Thick solid occluder wall with hidden subchunks and 1-block peepholes exercising Two-Phase Hi-Z culling and Phase-2 resurrection.
    5. `bench_stream2_dynamic_hand`: `NoAI` entities, chests/signs/banners, and held-item first-person view.
- **Three-Surface Bookmarks & Frame-Stepped Tick Traces**:
  - Unified control across Client Commands (`/voxelc bookmark ...`, `/voxelc trace ...`, `/voxelc testbench ...`), Keybinds (`F6` quick-save bookmark, `Shift+F6` toggle trace recording), and Web Inspector / HTTP API.
  - Persist bookmarks to `<gameDir>/voxelc-automation/bookmarks.json` and traces to `<gameDir>/voxelc-automation/traces/<name>.jsonl`, supporting both full-speed deterministic playback and **frame-stepped execution (`stepFrames(count)`)** for dynamic streaming/temporal debugging.

### FR-3: Dual-Baseline Visual & Depth Diff Oracle (`Vanilla Oracle` & `VoxelC Golden Baseline`)
- **Dual Ground-Truth Modes**:
  - **Vanilla Oracle Mode**: Captures exact same-tick/same-camera Vanilla color & depth vs. VoxelC `OUT_COLOR` & `OUT_DEPTH` (supporting an optional temporary `cutoutLodEnabled=false` override for strict pixel-parity verification without distant LOD divergence).
  - **VoxelC Golden Baseline Mode**: Saves and compares against named VoxelC golden snapshots (`<gameDir>/voxelc-automation/goldens/<name>/`) for A/B performance/feature regression testing (e.g., Stage-1 FP16 / Tile Classify and Stage-2 Temporal Light Cache).
- **Automated Anomaly Clustering & Composite Visualization**:
  - Output a 4-panel PNG (`Reference | Candidate | 10x Amplified Error Heatmap | Linearized Depth Diff`) using JDK `javax.imageio.ImageIO` (zero external image libraries).
  - Compute and serialize structured JSON metrics: PSNR, MAE, mismatched pixel count/ratio above configurable threshold, max depth delta, and **Top-K (default `5`) connected anomaly clusters** sorted by severity (`centerPx`, `bbox`, `pixelCount`, `maxDeltaRgb`, `meanDeltaRgb`, `maxDepthDelta`), enabling an AI Agent to pass exact anomaly coordinates directly into `/api/inspect/pixel`.

### FR-4: Cold-Path Pass-Boundary Snapshot & Tiered Buffer Readback (`dev.voxelc.core.capture`)
- **Transfer-Source Readiness & `VulkanSync2` Compliance**:
  - Include `VK_BUFFER_USAGE_TRANSFER_SRC_BIT` on `EngineGraphResource` viewport/frame-ring/arena buffers and `VK_IMAGE_USAGE_TRANSFER_SRC_BIT` on `HIZ_PYRAMID`, `CLOUD_LAYER`, and `RenderpearlResolveBridge` overlay images.
  - Implement `FrameCaptureCommandSink` decorating `RenderGraphCommandSink.onPassBoundary(passId, isStart)` strictly on frames with an armed capture request (`0 B` steady-state heap allocation, `0` production `.slang` edits, all copy barriers emitted exclusively through `VulkanSync2`).
- **Three Capture Presets & Ring Retention (`build/reports/agent-captures/`)**:
  - Automatically prune oldest scratch capture directories beyond configurable `maxRetainedCaptures` (default `20`), never pruning saved golden baselines:
    1. `SUMMARY`: 4-panel Diff PNG + Top-K anomaly JSON + decoded `SETUP_COUNT_BUF`, all `INDIRECT_ARGS` `(gx, gy, gz)` slots, `OCCLUDED_LIST` count, `DIAG_COUNTERS`, and `TILE_TOTAL_COUNTS` percentiles/heaviest tiles.
    2. `STAGE_STRIP`: `SUMMARY` + pre-composite `OUT_COLOR` / `OUT_DEPTH` sequence (`1_after_seed`, `2_after_blit_opaque`, `3_after_sky_clouds`, `4_after_translucent`, `5_after_hand`) + CPU-decoded `VIS_BUFFER` (`vis_prim.png` stream/section/quad hash visualization & `vis_depth.png` highlighting `depth==0` holes/NaNs in magenta) + `HIZ_PYRAMID` all-mip contact sheet (`hiz_mips.png`).
    3. `RAW_SLICE`: Targeted numerical JSON/binary slice readback for any `(passId, EngineGraphResource, regionOrTile)`.

### FR-5: Arbitrary-Pixel & Tile Full-Chain X-Ray Inspector (`/api/inspect/pixel`)
- **Zero `.slang` Intrusion**: Implemented purely via targeted GPU buffer/image micro-readback + Arena/Registry lookup + CPU mathematical raycast parity.
- **Forward GPU Unpack**:
  - For any `(x, y)` (and optional `3x3` neighborhood), unpack `VIS_BUFFER[x, y]` via `VisBuffer64` & `PrimId` (`revZ`, reconstructed world position, `streamType`, `ownerSlot`, `localIndex` / `dynamicIndex`), dump the exact `QuadData` or `StaticGeneralQuad` (+ `StaticGeneralLodSidecar`), `MaterialEntry`, `PackedTextureHandle`, `CutoutAlphaMask` bit at hit UV, `LightGrid` 3D values, `BiomePalette`, and per-stage pixel RGBA progression.
- **CPU Raycast Parity & Missing-Quad Reverse Causal Trace**:
  - Unproject `(x, y)` using the exact captured `FrameUniforms` camera matrices against `ClientLevel` and Vanilla `ModelBlockRenderer` to report side-by-side expected vs. actual state.
  - If the CPU ray hits a block/entity missing from `VIS_BUFFER[x, y]`, automatically trace and report where it dropped:
    1. `TerrainCoordinator` / `VmaRegionArena` residency (`ownerSlot` assigned vs. uncompiled/evicted),
    2. `SECTION_ORDER` active submission vs. `OCCLUDED_LIST` (Hi-Z Phase 1/2 culling),
    3. `RASTER_QUADS` emission & containing `32x32` tile `(tx, ty)` `TILE_COUNTS` / `TILE_QUAD_INDICES` membership,
    4. Translucent bin routing or `CutoutAlphaMask` zero-bit alpha discard vs. atlas texel alpha.

### FR-6: Smart-Compacted & EULA-Safe `.voxelc-repro` Headless Bundle (`gpuSmoke`)
- **Compact Remapped Capture**:
  - Package `U_FRAME`, `U_SHADING`, `U_SKY_CLOUD`, Stream-2 slice, and **only** the referenced `ownerSlot` sections (for a target ROI/tile or visible frustum) plus referenced `MaterialEntry` / `MaterialVariant` / `CutoutAlphaMask` records into a compact `.voxelc-repro` archive (`~100 KB – 2 MB`).
- **Dual Texture Modes**:
  - `LOCAL_EXACT` (default output to gitignored `build/repro-bundles/`): embeds exact referenced sprite/lightmap texels for 1:1 local shading reproduction.
  - `SCRUBBED_CI` (`--scrub-proprietary`): replaces proprietary Minecraft sprite texels with deterministic hash-colored procedural checkerboards while preserving exact 1-bit `CutoutAlphaMask` / alpha silhouettes, UV coordinates, geometry, AO, and `LightGrid` data so permanent regression fixtures can be legally committed under `voxelc-core/src/test/resources/` per `AGENTS.md`.
- **Headless Vulkan Replay Runner (`HeadlessReproRunner`)**:
  - Replay any `.voxelc-repro` bundle inside `voxelc-core` (`@Tag("gpu")` `gpuSmoke`) on a real Vulkan 1.2 + `VK_LAYER_KHRONOS_validation` device in `< 2s`, asserting zero VVL errors, zero VMA leaks, counter invariants, and expected pixel/VisBuffer outputs.

### FR-7: Modular Web Inspector Routes & Zero-Dependency `tools/VoxelCDebugCli.java`
- **Web Inspector HTTP Routes (`dev.voxelc.agent.inspector.automation`)**:
  - Expose `/api/automation/status`, `/api/automation/pose`, `/api/automation/command`, `/api/automation/world-action`, `/api/automation/bookmarks`, `/api/automation/traces`, `/api/automation/testbench`, `/api/automation/rollback`, `/api/capture/run`, `/api/capture/repro`, and `/api/inspect/pixel` while keeping `WebInspectorServer.java` thin and preserving strict loopback `Host`/`Origin` validation.
- **Single-File Agent CLI (`tools/VoxelCDebugCli.java`)**:
  - Dependency-free JDK 25 CLI (compiled/invoked like `tools/LiveGpuCheck.java`, plus convenient Gradle task wrappers) providing single-command composite workflows (`status`, `reload`, `goto`, `cmd`, `testbench`, `compare`, `capture`, `xray`, `trace`, `export-repro`) that handle async polling/convergence internally and emit concise Markdown + JSON reports with file paths ready for multimodal Agent inspection.

---

## 3. Non-Functional Requirements & Guardrails
- **6-Module Isolation & Zero Detached Overhead**: Pass `ArchitectureBoundaryGuardTest` across all 6 modules; zero extra threads, buffers, or allocations when `voxelc-agent` is not attached.
- **Zero Production Shader & Hot-Path Regression**: Zero edits or VGPR increases to production `.slang` compute passes (`ShaderStaticMetricsReportTest` `0/0` spills, hot passes `ptxas <= 76`); steady-state non-capture frames maintain `0 B` heap allocation (`ThreadMXBean` audit in `integrationTest`).
- **File-Size & Complexity Hygiene**: Do not bloat `ClientFramePipeline.java`, `GpuRenderSession.java`, `VoxelCClientRuntime.java`, `VmaVulkanRuntime.java`, or `WebInspectorServer.java`; keep every new class cohesive and `< 600` lines; maintain 6-module `npx jscpd < 3%`.
- **Repository Hygiene**: Add `build/repro-bundles/` and `build/reports/agent-captures/` (and run-dir `voxelc-automation/`) to `.gitignore`; `SCRUBBED_CI` bundles enforce zero proprietary texture bytes via automated test assertions.

---

## 4. Acceptance Criteria
1. Launching `runClientVvl` / `runClientWithAgent` with `-Pvoxelc.world=...` boots directly into the target world with `pauseOnLostFocus = false`; editing a `.slang` file in `voxelc-core/src/main/resources/...` and running `VoxelCDebugCli reload` recompiles from source on disk in `< 1s` and refreshes `/api/shader-isa`.
2. `VoxelCDebugCli testbench build` constructs all 5 deterministic stations, `goto <station>` converges via `awaitSteadyFrame`, and `rollback` (as well as trace replay rollback on `F6`/`Shift+F6` or `/voxelc trace`) restores pre-mutation world blocks and removes test entities with zero residual diff.
3. `VoxelCDebugCli compare --oracle vanilla` and `--oracle golden` generate 4-panel diff PNGs and accurately pinpoint Top-K synthetic/real anomaly coordinates `(x, y)`.
4. `VoxelCDebugCli capture --tier stage_strip` produces all 5 pre-composite stage PNGs, decoded `vis_prim.png`, `vis_depth.png`, `hiz_mips.png`, and counter JSON under `build/reports/agent-captures/` with `0` `VK_LAYER_KHRONOS_validation` warnings/errors and `0 B` steady-state allocation regression on normal frames.
5. `VoxelCDebugCli xray <x> <y>` returns complete GPU `VisBuffer64`/Arena/Material/LightGrid + CPU `ModelBlockRenderer` parity for visible pixels AND accurately identifies the exact drop stage (Residency / Hi-Z Occluded / Tile Bin / Cutout Mask) on a deliberately culled or masked test quad.
6. Exporting a `.voxelc-repro` bundle (`LOCAL_EXACT` and `--scrub-proprietary` `SCRUBBED_CI`) and replaying it via `HeadlessReproRunner` in `./gradlew gpuSmoke` completes in `< 2s` with `0` VVL errors, `0` VMA leaks, and verified non-proprietary procedural textures in `SCRUBBED_CI` mode.
7. `./gradlew build`, `./gradlew repoAtlas`, `./gradlew gpuSmoke`, and 6-module `npx jscpd < 3%` all pass cleanly.

---

## 5. Out of Scope
- OS-level desktop GUI mouse/keyboard simulation (`java.awt.Robot` / Win32 SendInput) or title-screen GUI button clicking.
- Permanent always-on debug `printf` or pixel-capture SSBO bindings inside production `.slang` shaders.
- Replacing Nsight Graphics / AMD RGP for hardware-level warp stall or cache hit-rate PMU counters (already covered by Tier-3 PMU triage in `AGENTS.md`).
