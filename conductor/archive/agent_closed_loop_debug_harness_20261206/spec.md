# Specification: Priority 0 — AI-Native Closed-Loop Rendering Debug, Cold-Path Pass Inspection & Headless Reproduction Harness

**Track ID:** `agent_closed_loop_debug_harness_20261206`  
**Track Type:** Feature (Developer Tooling, Observability & Automated Verification Infrastructure)  
**Priority:** **Priority 0** — Executes ahead of `stage1_tile_dispatch_and_blit_opt_20261206`, `stage2_temporal_substrate_and_light_cache_20261206`, `dual_tier_texture_contract_p0_20261204` (Phase 3/4), and `world_streaming_lod_v4_20261203`

## 1. Overview
This track establishes VoxelC's end-to-end, **out-of-the-box AI-Native Closed-Loop Debugging and Headless Reproduction Harness**, eliminating manual in-game walking, OS focus/mouse hijacking, blind shader trial-and-error, and silent validation/stale-bytecode traps during rendering pipeline development:

1. **True Unobtrusive Background Client, Auto-Created Test World & Live `.slang` Hot-Reload**: Zero-focus/zero-mouse-grab/muted in-memory background execution (never mutating `options.txt`), built-in zero-dependency pure-ASCII superflat test world (`voxelc_autotest`) alongside direct existing-save boot, `instance.json` anti-crosstalk port discovery, live disk-source `.slang` hot-reloading unified on `-Dvoxelc.shaderDir` that awaits real PSO swap + refreshed `/api/shader-isa`, first-class VVL error capture, stale-Java detection, and dual-pipeline (`TerrainCoordinator` + Vanilla chunk dispatcher) `awaitSteadyFrame` convergence.
2. **Semantic World Puppet, Hardened Undo Snapshot Journal & Reversible Tick-Trace Replay**: Deterministic camera/pose locking (freezing `bobView`, `fovEffectScale`, `partialTick` interpolation, cloud/animation time, and mouse drift), `IntegratedServer` level-4 mutations (hard-blocked on multiplayer servers), full-state rollback (blocks, BlockEntity NBT, spawned entities, player pose/gamemode/flight/hotbar/camera/FOV, world time/weather/tick-freeze, and config overrides), deterministic 5-station **Render Testbench**, and three-surface bookmarks/traces (`/voxelc`, `F6`/`Shift+F6`, HTTP/CLI).
3. **Three-Layer Diagnostic Funnel (`Macro Diff Oracle -> Meso Stage Snapshots -> Micro Pixel X-Ray`)**:
   - **Macro**: Dual-baseline automated visual & depth diffing (**Vanilla Reference Oracle** with cold-path depth extraction to `R32_SFLOAT` + **VoxelC Golden Snapshot Baseline**) producing multimodal-friendly **`2x2` composite PNGs**, **`8x` nearest-neighbor zoomed anomaly crops** with pixel-grid coordinates, and Top-K clustered `(x, y)` coordinates in unified top-left `(0, 0)` screen space.
   - **Meso**: Zero-steady-overhead cold-path pass-boundary readback (`SUMMARY`, `STAGE_STRIP`, `RAW_SLICE`) driven through `RuntimeResourceStateTracker` + `VulkanSync2`, spanning World + Hand via a single-frame `CaptureSession`, sampling Phase 1 before `phase2_transfer` overwrites `TILE_COUNTS`/`INDIRECT_ARGS`, and completing asynchronously on N+3 frame-in-flight polling (zero mid-recording `vkDeviceWaitIdle`).
   - **Micro**: Zero-shader-intrusion `/api/inspect/pixel` full-chain X-ray combining GPU `VisBuffer64` + Arena/Material/Mask/`LightGrid` unpacking with exact GPU-parity `invViewProj` ray-quad UV reconstruction, CPU `ModelBlockRenderer` parity, and reverse causal tracing for missing/culled geometry.
4. **2-Second Headless `gpuSmoke` Reproduction (`.voxelc-repro`), Out-of-the-Box CLI (`tools/VoxelCDebugCli.java`) & Project Skill**: Compact remapped frame/arena repro bundles with EULA-clean `SCRUBBED_CI` procedural textures (plus optional CPU-asset/blit-bridged `LOCAL_EXACT` textures), single-command blocking `wait-ready` / `restart` / `shutdown` lifecycle control, and an on-demand Antigravity workspace skill (`.agents/skills/voxelc-render-debug/SKILL.md`).

---

## 2. Functional Requirements

### FR-1: True Unobtrusive Background Boot, Instance Discovery, Live `.slang` Reload, VVL Capture & `awaitSteadyFrame`
- **Zero-Focus, Zero-Mouse-Grab, Muted Background Client (`voxelc-adapter/build.gradle` & `dev.voxelc.adapter.automation`)**:
  - Support `-Pvoxelc.world=<saveFolderName>` (forwarding `--quickPlaySingleplayer <saveFolderName>`), `-Pvoxelc.autoWorld=true` (default when `-Dvoxelc.automation=true` and no explicit world is specified), `-Dvoxelc.automation=true`, and `-Dvoxelc.automationSize=1280x720` on `runClientWithAgent` / `runClientVvl`.
  - Under `-Dvoxelc.automation=true`, apply **strictly in-memory overrides** (never saving back to pollute user `options.txt`):
    1. Apply SDL3 non-activating window hints (`SDL_HINT_WINDOW_ACTIVATE_WHEN_SHOWN=0`, `SDL_HINT_WINDOW_ACTIVATE_WHEN_RAISED=0`, `SDL_HINT_VIDEO_MINIMIZE_ON_FOCUS_LOSS=0`, `SDL_HINT_MOUSE_AUTO_CAPTURE=0`) and keep a visible, taskbar-listed, user-closable `[VoxelC Automation]` window with a fixed non-minimized viewport (default `1280x720`, never setting `SDL_WINDOW_NOT_FOCUSABLE`/`SDL_WINDOW_HIDDEN`), preventing OS focus theft and `0x0` iconified render short-circuit deadlocks while remaining inspectable and closable via the OS taskbar / `X` button.
    2. Intercept `MouseHandler.grabMouse()` via Mixin so entering a world or closing a screen **never** captures or warps the user's physical OS mouse cursor.
    3. Mute game audio in memory (`SoundSource.MASTER = 0.0f`).
    4. Suppress `pauseIfInactive()` in memory without mutating `options.txt`.
    5. **Strict Single-Instance Guardrail (`automation.lock`)**: Acquire an OS-kernel exclusive `FileLock` on `<gameDir>/voxelc-automation/automation.lock` before Vulkan/window initialization so at most **one** automation client can run at any time (immediately failing fast with existing PID/port details on duplicate launches, while OS kernel release + dead-PID `instance.json` cleanup guarantees zero stale-lock deadlocks after crashes or `Ctrl+C`).
  - **Built-In Auto-Created Test World (`voxelc_autotest`)**:
    - When `-Dvoxelc.automation=true` boots with auto-world mode and `saves/voxelc_autotest` does not yet exist, automatically generate and enter a pure-ASCII superflat Creative world (`voxelc_autotest`: `doMobSpawning=false`, `doDaylightCycle=false`, `doWeatherCycle=false`, noon/clear, zero upgrade/backup prompt, zero Windows `cmd.exe` non-ASCII quoting issues, zero risk to user saves).
- **Instance Discovery, Stale-Java Detection & Lifecycle Control**:
  - On `WebInspectorServer` startup, write `<gameDir>/voxelc-automation/instance.json` containing `{ pid, port, startedAtEpochMs, javaBuildStamp, automationMode, worldName }` and remove it cleanly on shutdown. Prevents silent crosstalk when port `26300` is occupied and `WebInspectorServer` falls back to an ephemeral port (`0`).
  - Expose `/api/automation/status` returning `{ ready, currentScreenClass, worldLoaded, playerReady, viewportWidth, viewportHeight, windowIconified, pipelineState, shaderRecompileCount, terrainPendingCount, vanillaChunksCompiling, vvlErrorCount, recentVvlErrors, javaBuildStamp, activeWorldName, boundPort, pid }`.
  - Expose `/api/automation/shutdown` for graceful client exit (`mc.stop()`), ensuring `session.lock` and `instance.json` release cleanly.
- **First-Class `VK_LAYER_KHRONOS_validation` Error Capture**:
  - Capture validation errors/warnings and uncaught render exceptions via a lightweight Vulkan debug messenger hook (when `VK_EXT_debug_utils` is active) complemented by an incremental byte-offset scanner on `<gameDir>/logs/latest.log` in `VoxelCDebugCli`.
  - Every `wait-ready`, `reload`, `compare`, `capture`, and `xray` command reports `newVvlErrors` and fails non-zero (printing the exact `VUID-...` / exception lines) whenever any new VVL error occurs.
- **Unified `-Dvoxelc.shaderDir` Live `.slang` Hot-Reload & Full PSO/ISA Await**:
  - Reuse the existing `-Dvoxelc.shaderDir` property and auto-discovery in `ClasspathSlangFileSystem` (do **not** introduce a duplicate `-Dvoxelc.shaderSourceDir` property); inject `-Dvoxelc.shaderDir=<rootProject>/voxelc-core/src/main/resources/assets/voxelc/shaders` explicitly in Loom `clientWithAgent` / `clientVvl` runs.
  - Add `RefuxSlangBackend.invalidateSourceCaches()` for reused compiler instances (e.g., tests or persistent backends).
  - Add an awaitable reload entry point on `ShaderPipelineManager` + `GpuRenderSession` that:
    1. Only increments `shaderRecompileCount` on **successful swap** (or exposes separate `reloadAttemptCount` vs `shaderRecompileCount`),
    2. Fails fast with an explicit diagnostic error if the client cannot run world frames (`currentScreenClass != null` or `windowIconified`),
    3. Completes **only after** `GpuRenderSession.ensureReady(...)` swaps `VulkanComputePipelineSet` on the render thread AND `PipelineExecutableInspector` finishes publishing refreshed `/api/shader-isa` reports, returning `{ ok, shaderRecompileCount, compileDurationMs, lastError, refreshedIsaPassCount, newVvlErrors }`.
- **Dual-Pipeline Convergence Barrier (`awaitSteadyFrame`)**:
  - Block asynchronously on an HTTP virtual thread (never blocking the Minecraft render thread) until:
    1. `ShaderPipelineManager.pipelineState() == READY` and no reload/swap is in flight,
    2. `TerrainCoordinator` queues settle (`queuedCount == 0 && pendingUploadCount == 0 && currentEpochInFlightCount == 0`),
    3. When Vanilla rendering or Diff Compare is active (`!wasVanillaCompileShortCircuited`), Minecraft's Vanilla section compile queue (`LevelRenderer` / `SectionRenderDispatcher`) also settles,
    4. At least `minSteadyFrames` (default `4`) consecutive active world frames complete after the last upload/mutation so Two-Phase Hi-Z and temporal rings stabilize.

### FR-2: Pure-JDK JSON Automation SPI, Semantic World Puppet, Hardened Undo Journal, Testbench & Traces
- **Thin Cross-ClassLoader Automation SPI (`voxelc-api`)**:
  - Define `AutomationHostBridge` in `dev.voxelc.api.automation` using **only `java.base` types** (JSON `String` request/response payloads, primitives, `CompletableFuture<String>` / timeout parameters, `AutomationHostBridge.NO_OP`, and a compact `< 100`-line `ForeignAutomationHostBridge` registered in `DiagnosticsSpi`). Eliminates fragile multi-DTO reflective codecs across App/Bootstrap vs. Fabric `KnotClassLoader` while preserving zero detached overhead.
- **Semantic Puppet Primitives & Deterministic Frame Lock (`dev.voxelc.adapter.automation`)**:
  - **Pose & Determinism Lock**: Set exact `(x, y, z, yaw, pitch, fov)` and camera perspective, lock `timeOfDay` / `weather` / `/tick freeze`, and while Pose Lock is active suppress client-side inter-frame jitter in memory: `bobView = false`, `fovEffectScale = 0`, zero residual `partialTick` motion (`xo=x, yo=y, zo=z, xRotO=xRot, yRotO=yRot`), frozen cloud/animation `elapsedSeconds`, and blocked accidental mouse camera deltas.
  - **Server-Authoritative World, Hand & Entity Actions**: Execute mutations via `Minecraft.getSingleplayerServer()` (`IntegratedServer`) with **level-4 `CommandSourceStack`** (working reliably even in Survival worlds with `allowCommands = false`), and **hard-reject** world-mutating actions on multiplayer servers (`getSingleplayerServer() == null`). Support server commands (`/tp`, `/setblock`, `/fill`, `/summon`, `/kill`), `placeBlock`, `breakBlock`, `equipItem(itemIdOrSlot)`, `spawnTestEntity(entityId, pos, noAi)`, and `attackEntity(entityId)`.
- **Full-State Non-Destructive `UndoSnapshotJournal`**:
  - Record and idempotently restore in reverse order:
    1. Pre-mutation `(BlockPos -> BlockState, BlockEntity NBT)` (always keeping the earliest original state on repeated edits to the same coordinate),
    2. Spawned test entity UUIDs (removed on rollback),
    3. Pre-session **player state** (position, rotation, gamemode, `mayfly`/`flying`/`invulnerable`, selected hotbar slot + modified inventory slot items, camera perspective, FOV),
    4. Pre-session **world & engine state** (`dayTime`, rain/thunder weather, `doDaylightCycle`, `doWeatherCycle`, tick-freeze state, and any temporary `VoxelCConfig` overrides such as `cutoutLodEnabled`).
  - Wait for `awaitSteadyFrame` after rollback so multi-run replays are 100% idempotent and real saves (e.g., `生存游玩`, `随意检查`) suffer zero permanent mutation.
- **Deterministic 5-Station Render Testbench (`buildTestbench`)**:
  - Force-load target chunks on `IntegratedServer`, engage tick-freeze before placing fluids (using `Block.UPDATE_CLIENTS` to prevent water spread outside the undo box; clearing fluids first during rollback), construct an enclosed darkroom ceiling for Station 1, and auto-register 5 preset bookmarks:
    1. `bench_stream0_ao_light`: Greedy-meshed solid blocks, stairs/slabs, inner/outer AO corners, and an enclosed `0..15` blocklight/skylight darkroom ramp.
    2. `bench_stream1_cutout_lod`: Stretched vertical/horizontal chains, biome-tinted leaves/grass/flowers, glass panes, fences, torches, and spore-blossom-style cutouts.
    3. `bench_translucent_layers`: Still/flowing water column (placed frozen with no neighbor spread) over solid/cutout floor + 4-layer overlapping stained glass panes.
    4. `bench_hiz_occlusion`: Thick solid occluder wall with hidden subchunks and 1-block peepholes exercising Two-Phase Hi-Z culling and Phase-2 resurrection.
    5. `bench_stream2_dynamic_hand`: `NoAI` entities, chests/signs/banners, and held-item first-person view.
- **Three-Surface Bookmarks & Frame-Stepped Tick Traces**:
  - Unified control across Fabric Client Commands (`/voxelc bookmark ...`, `/voxelc trace ...`, `/voxelc testbench ...`, `/voxelc rollback`), Keybinds (`F6` quick-save bookmark, `Shift+F6` toggle trace recording), and Web Inspector / HTTP API.
  - Persist bookmarks to `<gameDir>/voxelc-automation/bookmarks.json` and traces to `<gameDir>/voxelc-automation/traces/<name>.jsonl`, supporting full-speed deterministic playback and **frame-stepped execution (`stepFrames(count)`)**.

### FR-3: Dual-Baseline Visual & Depth Diff Oracle (`Vanilla Oracle` & `VoxelC Golden Baseline`)
- **Dual Ground-Truth Modes**:
  - **Vanilla Oracle Mode**: Switches cleanly into comparison capture, waits via `awaitSteadyFrame` for **both** VoxelC `TerrainCoordinator` AND Vanilla chunk compilation (`allChanged()`) to converge, and captures same-frame Vanilla color & depth vs. VoxelC `OUT_COLOR` & `OUT_DEPTH` (before `resolveDiffToMainTarget` overwrites `mainTarget`), with optional temporary `cutoutLodEnabled=false` override (auto-restored via `UndoSnapshotJournal`).
  - **Safe Vanilla Depth Extraction**: Because Renderpearl's `mainTarget.getDepthTexture()` may be `D24_UNORM_S8_UINT` / `D32_SFLOAT_S8_UINT` and lack `USAGE_COPY_SRC`, extract Vanilla depth into an internal `R32_SFLOAT` `TRANSFER_SRC` image via a cold-path depth-sampling bridge (reusing `RenderpearlResolveOverlayCopier`'s proven `mainTarget` depth-sampling barrier contract), degrading gracefully to color-only diff with an explicit flag (`depthDiffAvailable: false`) if host depth sampling is unavailable.
  - **VoxelC Golden Baseline Mode**: Saves and compares against named VoxelC golden snapshots (`<gameDir>/voxelc-automation/goldens/<name>/`) for A/B regression testing (e.g., Stage 1 FP16 / Tile Classify and Stage 2 Temporal Light Cache).
- **Multimodal-Friendly `2x2` Visualization, `8x` Anomaly Crops & Unified Coordinate Contract**:
  - Enforce **top-left `(0, 0)` pixel coordinates** (`pixel center = (x + 0.5, y + 0.5)`) across all images, clusters, and `/api/inspect/pixel`, recording `viewportWidth x viewportHeight` in every artifact.
  - Output a **`2x2` grid PNG** (`Top-Left: Reference | Top-Right: Candidate | Bottom-Left: 10x Amplified Error Heatmap | Bottom-Right: Linearized Depth Diff`) via JDK `javax.imageio.ImageIO` (avoiding `4x1` ultra-wide strips that multimodal vision models downscale into blur).
  - Automatically emit **`256x256` `8x` nearest-neighbor zoomed crop PNGs** (side-by-side Reference vs. Candidate + pixel grid & `(x, y)` crosshair label) for the Top-2 anomaly clusters so 1-pixel cracks, AO seams, and cutout fringes are immediately legible to multimodal Agents.
  - Serialize structured JSON metrics: PSNR, MAE, mismatched pixel count/ratio, max depth delta, `depthDiffAvailable`, `viewportWidth`, `viewportHeight`, and **Top-K (default `5`) connected anomaly clusters** (`centerPx`, `bbox`, `pixelCount`, `maxDeltaRgb`, `meanDeltaRgb`, `maxDepthDelta`).

### FR-4: Cold-Path Pass-Boundary Snapshot & Async Frame-Synced Readback (`dev.voxelc.core.capture`)
- **Complete `TRANSFER_SRC` Readiness**:
  - Add `VK_BUFFER_USAGE_TRANSFER_SRC_BIT` to:
    1. `EngineGraphResource` viewport & frame-ring SSBOs (`VIS_BUFFER`, `INDIRECT_ARGS`, `TILE_COUNTS`, `TILE_TOTAL_COUNTS`, `TILE_QUAD_INDICES`, `RASTER_QUADS`, `OCCLUDED_LIST`, etc.),
    2. `VmaBufferFactory.STORAGE_USAGE_FLAGS` (all 11 persistent Arena pools),
    3. `VulkanDynamicQuadRing` (Stream 2 dynamic buffers).
  - Add `GpuTexture.USAGE_COPY_SRC` to `RenderpearlResolveBridge` direct-write `overlayColorTex` / `overlayDepthTex` (`HIZ_PYRAMID`, `CLOUD_LAYER`, and internal fallback overlay images in `VmaVulkanRuntime.createImageWithViews` already include `VK_IMAGE_USAGE_TRANSFER_SRC_BIT`).
- **`RuntimeResourceStateTracker`-Safe `FrameCaptureCommandSink` & N+3 Async Completion**:
  - Extend `RenderGraphCommandSink.onPassBoundary` (or pass a cold-path `PassBoundaryCaptureHook` receiving `VkCommandBuffer`, `RuntimeResourceStateTracker`, and `ResourceHandleTable`) so armed captures query the exact live `currentImageLayout` / stage / access, emit `TRANSFER_READ` and restore barriers strictly via `VulkanSync2`, and leave normal non-capture frames at **`0 B` heap allocation** and **`0` production `.slang` edits**.
  - **Unified Single-Frame `CaptureSession` Across World + Hand**: Coordinate `executeWorldFrame` and `executeHandSubFrame` under one armed `CaptureSession` so `1_after_seed`..`4_after_translucent` (World) and `5_after_hand` (Hand) copy cleanly into isolated staging slices before Hand reuses `OUT_COLOR`/`OUT_DEPTH`/`VIS_BUFFER`.
  - **Phase 1 vs. Phase 2 Separate Sampling**: Because `performPhase2Transfers()` zeroes `TILE_COUNTS` Bin 0 and overwrites 5 `INDIRECT_ARGS` slots in-place, capture Phase 1 counters/tile-counts/indirect-args strictly after `phase1_tile_scatter` (before `phase2_transfer`), and capture Phase 2 separately after `phase2_tile_scatter` when Phase 2 runs.
  - **Zero-Stall Async Readback Completion**: Never call `vkDeviceWaitIdle` mid-command-buffer recording. Track armed capture submissions by `frameIndex` and decode/write Staging buffers on CPU only after `currentFrameIndex >= captureFrameIndex + 3` (matching `VoxelCGpuTelemetry`'s safe frame-in-flight contract, with deferred VMA Staging release via `DeferredCloseQueue`), completing the awaiting `CompletableFuture` cleanly.
- **Three Capture Presets & Ring Retention (`build/reports/agent-captures/`)**:
  - Automatically prune oldest scratch capture directories beyond configurable `maxRetainedCaptures` (default `20`), never pruning saved golden baselines:
    1. `SUMMARY`: `2x2` Diff PNG + `8x` zoomed anomaly crops + Top-K anomaly JSON + Phase 1 & Phase 2 decoded `SETUP_COUNT_BUF`, `INDIRECT_ARGS` `(gx, gy, gz)`, `OCCLUDED_LIST` count, `DIAG_COUNTERS`, and `TILE_TOTAL_COUNTS` percentiles/heaviest tiles.
    2. `STAGE_STRIP`: `SUMMARY` + pre-composite `OUT_COLOR` / `OUT_DEPTH` sequence (`1_after_seed`, `2_after_blit_opaque`, `3_after_sky_clouds`, `4_after_translucent`, `5_after_hand`) + CPU-decoded `VIS_BUFFER` (`vis_prim.png` & `vis_depth.png` highlighting `depth==0`/NaNs in magenta) + `HIZ_PYRAMID` all-mip contact sheet (`hiz_mips.png`).
    3. `RAW_SLICE`: Targeted numerical JSON/binary slice readback for any `(passId, EngineGraphResource, regionOrTile)`.

### FR-5: Arbitrary-Pixel & Tile Full-Chain X-Ray Inspector (`/api/inspect/pixel`)
- **Zero `.slang` Intrusion & Strict Coordinate Validation**:
  - Accept top-left `(x, y)` (and optional `3x3` neighborhood + optional `expectedViewport` assertion) and perform targeted GPU micro-readback (async N+3 completion) + Arena/Registry lookup + CPU mathematical raycast parity.
- **Forward GPU Unpack with Exact GPU-Parity UV Reconstruction**:
  - Unpack `VIS_BUFFER[x, y]` via `VisBuffer64` & `PrimId` (`revZ`, reconstructed world position, `streamType`, `ownerSlot`, `localIndex` / `dynamicIndex`).
  - Read back the targeted `ownerSlot` slice (from GPU Arena/Dynamic ring via `TRANSFER_SRC`) and dump the exact `QuadData` / `StaticGeneralQuad` (+ `StaticGeneralLodSidecar`) / Stream 2 `DynamicQuad`, `MaterialEntry`, `MaterialVariant`, `PackedTextureHandle`, `LightGrid` 3D values, `BiomePalette`, and per-stage pixel RGBA progression.
  - Because `VisBuffer64` does not store UV, reconstruct hit UV on CPU using the **exact same `invViewProj` + `(x + 0.5, y + 0.5)` ray-quad plane intersection / perspective-correct barycentric equations** as `BLIT_VOXEL` / `BLIT_GENERAL`, verify `CutoutAlphaMask` bit at hit UV, and lock this math down with a dedicated GPU-vs-CPU numerical parity test.
- **CPU Raycast Parity & Phase-Aware Reverse Causal Trace**:
  - Unproject `(x, y)` using captured `FrameUniforms` camera matrices across long-range `ClientLevel` blocks (`Level.clip` + `ModelBlockRenderer` quad intersection) and entities (`ProjectileUtil`), reporting expected vs. actual side-by-side.
  - If CPU ray hits geometry missing from `VIS_BUFFER[x, y]`, trace across Phase 1 & Phase 2 snapshots to pinpoint the exact drop stage:
    1. `TerrainCoordinator` / `VmaRegionArena` residency (`ownerSlot` assigned vs. uncompiled/evicted),
    2. `SECTION_ORDER` active submission vs. `OCCLUDED_LIST` (Hi-Z Phase 1/2 culling),
    3. `RASTER_QUADS` emission & containing `32x32` tile `(tx, ty)` Phase 1 / Phase 2 `TILE_COUNTS` & `TILE_QUAD_INDICES` membership,
    4. Translucent bin routing or `CutoutAlphaMask` zero-bit alpha discard.

### FR-6: Smart-Compacted & EULA-Safe `.voxelc-repro` Headless Bundle (`gpuSmoke`)
- **Compact Remapped Capture & Deterministic Hi-Z State**:
  - Package `U_FRAME`, `U_SHADING`, `U_SKY_CLOUD`, Stream-2 slice, Hi-Z initialization metadata (explicit `hiZMode=0` single-frame mode or 2-frame warmup / serialized `HIZ_PYRAMID` mip-0 state so Two-Phase Hi-Z matches live behavior), and **only** the referenced `ownerSlot` sections (for a target ROI/tile or visible frustum) plus remapped `MaterialEntry` / `MaterialVariant` / `CutoutAlphaMask` records into a compact `.voxelc-repro` archive (`~100 KB – 2 MB`).
- **Dual Texture Modes (No Illegal Non-`TRANSFER_SRC` External Copies)**:
  - **`SCRUBBED_CI` (Primary / In-Track Default for Regression Suites)**: Replaces proprietary Minecraft sprite texels with deterministic hash-colored procedural checkerboards while preserving exact 1-bit `CutoutAlphaMask` / translucent alpha values, UV bounds, geometry, AO, and `LightGrid` data so fixtures can be legally committed under `voxelc-core/src/test/resources/` per `AGENTS.md`.
  - **`LOCAL_EXACT` (Optional Local Triage to gitignored `build/repro-bundles/`)**: Reads sprite/lightmap pixels safely from CPU-side assets (`SpriteContents` / `NativeImage` where available) or via an optional sampled blit into a `TRANSFER_SRC` staging image—never issuing raw `vkCmdCopyImageToBuffer` on Renderpearl external images lacking `TRANSFER_SRC_BIT`.
- **Headless Vulkan Replay Runner (`HeadlessReproRunner`)**:
  - Replay any `.voxelc-repro` bundle inside `voxelc-core` (`@Tag("gpu")` `gpuSmoke`) on a real Vulkan 1.2 + `VK_LAYER_KHRONOS_validation` device in `< 2s`, asserting `0` VVL errors, `0` VMA leaks, counter invariants, and expected pixel/VisBuffer outputs.

### FR-7: Modular Web Inspector Routes, Out-of-the-Box CLI (`tools/VoxelCDebugCli.java`) & Project Skill
- **Web Inspector HTTP Routes & Async Threading Contract (`dev.voxelc.agent.inspector.automation`)**:
  - Expose `/api/automation/status`, `/api/automation/shutdown`, `/api/automation/pose`, `/api/automation/command`, `/api/automation/world-action`, `/api/automation/bookmarks`, `/api/automation/traces`, `/api/automation/testbench`, `/api/automation/rollback`, `/api/capture/run`, `/api/capture/repro`, and `/api/inspect/pixel` while keeping `WebInspectorServer.java` thin and preserving strict loopback `Host`/`Origin` validation.
  - Allow route-scoped limits for `/api/automation/*` and `/api/capture/*` (`256 KiB` body cap, configurable `30–60s` async timeout on HTTP virtual threads, while keeping `/api/config` and `/api/actions` at strict `4 KiB` / `10s`). Marshal mutations strictly onto `mc.execute(...)` (render thread) or `server.execute(...)` (integrated server thread) and await futures off-thread (zero render-thread blocking).
- **Single-File Out-of-the-Box Agent CLI (`tools/VoxelCDebugCli.java`)**:
  - Dependency-free JDK 25 CLI (invocable directly via `java tools/VoxelCDebugCli.java ...` or cached compiled class to avoid 2–4s Gradle overhead per call, plus optional Gradle wrapper tasks):
    - **Auto-discovery & Safety**: Automatically reads `<gameDir>/voxelc-automation/instance.json` for live port/PID (with `--port` override), checks `javaBuildStamp` against local `src/**/*.java` mtimes and emits a bold `[STALE_JAVA_RUNTIME]` warning if Java sources changed after boot, and incrementally scans `logs/latest.log` + `/api/automation/status` for VVL/render errors on every command.
    - **Full Closed-Loop Subcommands**: `wait-ready` (single blocking command waiting for boot -> HTTP -> world -> shaders READY -> steady frame; fast-fails with log tail if crashed or stuck on `TitleScreen`/`BackupConfirmScreen`/`DeathScreen`), `status`, `shutdown`, `restart` (saves pose -> graceful stop -> builds -> relaunches -> `wait-ready` -> restores pose), `reload`, `goto`, `cmd`, `testbench`, `compare`, `capture`, `xray`, `trace`, `export-repro`, and self-documenting `--help`.
- **On-Demand Antigravity Skill (`.agents/skills/voxelc-render-debug/SKILL.md`)**:
  - Keep `AGENTS.md` concise (~5 trigger lines pointing to the skill) and package the complete Agent closed-loop SOP (`launch/wait-ready -> testbench -> compare (2x2 + 8x crops) -> capture (stage_strip) -> xray -> edit .slang/.java -> reload/restart -> export-repro`) in `.agents/skills/voxelc-render-debug/SKILL.md` so any new Agent session is immediately productive out of the box with zero context bloat.

### FR-8: Dev-Only Dual-Module Separation (`voxelc-debug-core` + `voxelc-debug-fabric`) & Zero-Bloat Production Release
- **Zero Release Artifact Contamination**:
  - Production `voxelc.jar` (built from `voxelc-adapter` bundling `voxelc-api`, `voxelc-shader-compiler`, `voxelc-core`) MUST contain **0 bytes** of the debug/automation/capture/X-ray/repro harness (`dev.voxelc.debug.*`, `java.awt`/`ImageIO` decoders, level-4 world puppetry, testbench builders, or automation Mixins).
- **Minimal Zero-Overhead Infrastructure Seams (Consume, Never Reinvent)**:
  - `voxelc-api`: Retains only pure `java.base` `AutomationHostBridge` (`NO_OP` zero-alloc default) and `DiagnosticsSpi` port/host hooks.
  - `voxelc-core`: Retains only minimal zero-alloc hooks (`PassBoundaryCaptureHook`, `RuntimeResourceStateTracker` readback Sync2 barrier helpers, and buffer `TRANSFER_SRC` flags). Moves all `capture` / `VisualDiffOracle` / `PixelXRayAnalyzer` / `MissingGeometryTracer` / `ReproBundleWriter` / `HeadlessReproRunner` into **`voxelc-debug-core`** (pure JDK 25 + LWJGL Vulkan/VMA, zero Minecraft/Fabric/Loom dependency).
  - `voxelc-adapter`: Retains reusable engine/host infrastructure (`ShaderReloadPrecheck`/`ShaderReloadOutcome`/`ShaderHotReloadTracker`, `VanillaDepthTransferBridge` confined to `dev.voxelc.adapter.backend.vulkan`, `CrosshairRenderInspector` shared formatting, `ClientFramePipeline.setElapsedSecondsFilter`, and a minimal `VoxelCDebugExtension` / `VoxelCDebugRuntimeContext` SPI discovered via Fabric custom entrypoint `voxelc-debug`, defaulting to zero-alloc `NO_OP` when absent; `RenderpearlResolveBridge` `USAGE_COPY_SRC` enabled only when debug harness is active). Moves all automation controllers, puppetry, testbench, bookmarks, traces, `/voxelc` commands, `F6` keybinds, and the 4 automation Mixins into **`voxelc-debug-fabric`** (dev-only Fabric Companion Mod with its own `fabric.mod.json` + `voxelc-debug.mixins.json`, loaded only by `runClientWithAgent` / `runClientVvl` or `-PwithDebugHarness=true`).
  - `voxelc-debug-fabric` MUST strictly consume `voxelc-adapter` and `voxelc-api` infrastructure (zero `com.mojang.renderpearl.backend.vulkan.*` imports, zero duplicate Renderpearl wrappers or parallel shader reloaders).

### FR-9: First-Class Multi-Scenario Environment Matrix (Dimension, Biome, Time, Weather, Immersion, Effects)
- **Full-Dimension & Environment Coverage**:
  - Extend `PoseSpec`, `BookmarkStore`, `WorldPuppetController`, and `UndoSnapshotJournal` with optional, backward-compatible scenario fields:
    1. **`dimension`**: `minecraft:overworld`, `minecraft:the_nether`, `minecraft:the_end` — cross-dimension authoritative teleport, waiting out `ReceivingLevelScreen` & `GpuRenderSession.resetWorld()` in `SteadyFrameCoordinator`, and full dimension restoration on `rollback`.
    2. **`biome`**: level-4 `/fillbiome` override around camera chunks (e.g. `minecraft:swamp`, `minecraft:snowy_taiga`, `minecraft:cherry_grove`, `minecraft:warm_ocean`, `minecraft:pale_garden`) + client chunk-color refresh, capturing & restoring original biomes in `UndoSnapshotJournal`.
    3. **`timeOfDay`**: fix `dayTime` capture (`level.getDayTime()`) and exact restoration on `rollback`.
    4. **`weather`**: `clear` / `rain` / `thunder` with immediate client/server `rainLevel` / `thunderLevel` synchronization so rain/thunder fog & sky darkening are deterministic even under `/tick freeze`.
    5. **`immersion` & `statusEffects`**: `none` / `water` / `lava` / `powder_snow` (controlled non-spreading fluid pocket around camera eye position journaled in Undo, plus deterministic underwater `waterVisionTime` lock) and optional status effects (`night_vision`, `conduit_power`, `blindness`, `darkness`) restored cleanly on `rollback`.
- **Built-in Standard Scenario Presets**:
  - Ship 8 one-command deterministic scenario presets (`overworld_noon`, `overworld_sunset_rain`, `overworld_midnight_thunder`, `underwater_ocean`, `swamp_tint`, `snowy_taiga`, `nether_fog`, `end_sky`) accessible via `/voxelc scenario <preset>`, HTTP `/api/automation/pose` & `/api/automation/scenario`, and `VoxelCDebugCli`.

---

## 3. Non-Functional Requirements & Guardrails
- **6-Module Isolation & Zero Detached Overhead**: Pass `ArchitectureBoundaryGuardTest` across all 6 modules; zero extra threads, buffers, or allocations when `voxelc-agent` is not attached.
- **Zero Production Shader & Hot-Path Regression**: Zero edits or VGPR increases to production `.slang` compute passes (`ShaderStaticMetricsReportTest` `0/0` spills, hot passes `ptxas <= 76`); steady-state non-capture frames maintain `0 B` heap allocation (`ThreadMXBean` audit in `integrationTest`).
- **File-Size & Complexity Hygiene**: Do not bloat `ClientFramePipeline.java` (currently 977 lines), `GpuRenderSession.java` (805 lines), `VoxelCClientRuntime.java` (707 lines), `VmaVulkanRuntime.java` (707 lines), `RenderpearlResolveBridge.java` (654 lines), or `WebInspectorServer.java`; wire automation/capture via thin observer/hook interfaces; keep every new class single-purpose and cohesive (no hard line-count cap; `>= 800` lines surfaced as a soft review warning in `build/reports/atlas/large-files.md`); maintain 6-module `npx jscpd < 3%`.
- **Repository & User-Environment Hygiene**: Add `build/reports/agent-captures/`, `build/repro-bundles/`, and `voxelc-adapter/run/voxelc-automation/` to `.gitignore`; never write automation overrides back into user `options.txt`; `SCRUBBED_CI` bundles enforce zero proprietary texture bytes via automated test assertions.

---

## 4. Acceptance Criteria
1. Launching `runClientVvl` / `runClientWithAgent` with `-Dvoxelc.automation=true` (with zero pre-existing saves) auto-creates and boots into `voxelc_autotest` without stealing OS focus, without grabbing the physical mouse cursor, muted in memory (leaving `options.txt` untouched), writes `instance.json`, and `VoxelCDebugCli wait-ready --timeout 90` returns exit code `0`.
2. Editing a `.slang` file in `voxelc-core/src/main/resources/assets/voxelc/shaders/` and running `VoxelCDebugCli reload` recompiles via `-Dvoxelc.shaderDir` in `< 1s`, waits until `GpuRenderSession` swaps the new PSO, returns refreshed `/api/shader-isa` counts and `0` new VVL errors; editing a `.java` file triggers `[STALE_JAVA_RUNTIME]` warning in CLI until `restart`.
3. `VoxelCDebugCli testbench build` constructs all 5 deterministic stations (enclosed Station 1 darkroom, frozen non-spreading Station 3 fluids) under `IntegratedServer` level-4 authority (and rejects multiplayer servers), `goto <station>` converges with jitter-free Pose Lock, and `rollback` restores blocks, entities, player state, world time/weather, and config overrides with zero residual diff.
4. `VoxelCDebugCli compare --oracle vanilla` (waiting for both VoxelC & Vanilla chunk compilation and extracting Vanilla depth safely to `R32_SFLOAT`) and `--oracle golden` generate `2x2` diff PNGs + `8x` zoomed anomaly crops and accurately pinpoint Top-K anomaly `(x, y)` coordinates in top-left screen space.
5. `VoxelCDebugCli capture --tier stage_strip` completes via N+3 async frame readback across World + Hand, sampling Phase 1 before `phase2_transfer`, producing all 5 pre-composite stage PNGs, `vis_prim.png`, `vis_depth.png`, `hiz_mips.png`, and counter JSON with `0` `VK_LAYER_KHRONOS_validation` errors and `0 B` steady-state heap allocation on normal frames.
6. `VoxelCDebugCli xray <x> <y>` returns complete GPU `VisBuffer64`/Arena/Material/LightGrid + exact GPU-parity UV/`CutoutAlphaMask` bit + CPU `ModelBlockRenderer` parity for visible pixels AND accurately identifies the exact drop stage (Residency / Hi-Z Occluded / Phase 1 or 2 Tile Bin / Cutout Mask) on deliberately culled or masked test quads.
7. Exporting a `.voxelc-repro` bundle (`SCRUBBED_CI` and optional `LOCAL_EXACT`) and replaying it via `HeadlessReproRunner` in `./gradlew gpuSmoke` completes in `< 2s` with `0` VVL errors, `0` VMA leaks, deterministic Hi-Z handling, and verified non-proprietary procedural textures in `SCRUBBED_CI` mode.
8. `.agents/skills/voxelc-render-debug/SKILL.md` is installed and validated; `./gradlew build`, `./gradlew repoAtlas`, `./gradlew gpuSmoke`, and 6-module `npx jscpd < 3%` all pass cleanly.

---

## 5. Out of Scope
- OS-level desktop GUI mouse/keyboard simulation (`java.awt.Robot` / Win32 SendInput) or title-screen GUI button clicking.
- Permanent always-on debug `printf` or pixel-capture SSBO bindings inside production `.slang` shaders.
- Replacing Nsight Graphics / AMD RGP for hardware-level warp stall or cache hit-rate PMU counters (already covered by Tier-3 PMU triage in `AGENTS.md`).
