package dev.voxelc.adapter.automation;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.render.ShaderReloadPrecheck;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.automation.AutomationHostBridge;
import dev.voxelc.api.host.HostClientPort;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.sounds.SoundSource;
import org.lwjgl.vulkan.VkDevice;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Instance-scoped client automation controller implementing {@link AutomationHostBridge},
 * coordinating {@link InstanceDiscoveryManager}, {@link VvlErrorTracker},
 * {@link SteadyFrameCoordinator}, live {@code .slang} hot-reload awaiting, and graceful shutdown.
 */
public final class ClientAutomationController implements AutomationHostBridge, AutoCloseable {

    private final AutomationBootConfig bootConfig;
    private final VoxelCControlController controlController;
    private final TerrainCoordinator terrainCoordinator;
    private final ShaderPipelineManager shaderManager;
    private final ClientFramePipeline framePipeline;
    private final HostClientPort hostClientPort;
    private final InstanceDiscoveryManager instanceDiscovery;
    private final AutomationInstanceLock instanceLock;
    private final VvlErrorTracker vvlTracker;
    private final SteadyFrameCoordinator steadyCoordinator = new SteadyFrameCoordinator();
    private final WorldPuppetController puppetController;
    private final RenderTestbenchBuilder testbenchBuilder;

    private IntegratedServer lastStabilizedAutoTestServer;
    private volatile boolean closed;

    /**
     * Creates an instance-scoped automation controller owned by {@code VoxelCClientRuntime}.
     *
     * @param bootConfig         automation boot configuration
     * @param gameDir            Minecraft game directory (nullable in headless unit tests)
     * @param controlController  runtime control controller
     * @param terrainCoordinator VoxelC terrain coordinator
     * @param shaderManager      shader pipeline manager
     * @param framePipeline      client frame pipeline
     * @param hostClientPort     host client port
     */
    public ClientAutomationController(
            AutomationBootConfig bootConfig,
            Path gameDir,
            VoxelCControlController controlController,
            TerrainCoordinator terrainCoordinator,
            ShaderPipelineManager shaderManager,
            ClientFramePipeline framePipeline,
            HostClientPort hostClientPort) {
        this.bootConfig = Objects.requireNonNull(bootConfig, "bootConfig");
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.terrainCoordinator = Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        this.shaderManager = Objects.requireNonNull(shaderManager, "shaderManager");
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.hostClientPort = Objects.requireNonNull(hostClientPort, "hostClientPort");
        this.instanceLock = (bootConfig.automationEnabled() && gameDir != null)
                ? AutomationInstanceLock.acquireOrThrow(gameDir)
                : null;
        long pid = ProcessHandle.current().pid();
        this.instanceDiscovery = new InstanceDiscoveryManager(
                gameDir, pid, System.currentTimeMillis(),
                bootConfig.javaBuildStamp(), bootConfig.automationEnabled());
        this.vvlTracker = new VvlErrorTracker(
                gameDir != null ? gameDir.resolve("logs").resolve("latest.log") : null);
        this.puppetController = new WorldPuppetController(
                new MinecraftWorldAuthorityAdapter(this.controlController));
        this.testbenchBuilder = new RenderTestbenchBuilder(this.puppetController);
    }

    /** @return immutable automation boot configuration. */
    public AutomationBootConfig bootConfig() {
        return bootConfig;
    }

    /** @return steady-frame convergence coordinator. */
    public SteadyFrameCoordinator steadyCoordinator() {
        return steadyCoordinator;
    }

    /** @return VVL and render error tracker. */
    public VvlErrorTracker vvlTracker() {
        return vvlTracker;
    }

    /** @return singleplayer world puppet &amp; undo rollback controller. */
    public WorldPuppetController puppetController() {
        return puppetController;
    }

    /** @return deterministic 5-station render testbench builder. */
    public RenderTestbenchBuilder testbenchBuilder() {
        return testbenchBuilder;
    }

    /** Re-asserts zero residual {@code partialTick} motion at world-render entry while Pose Lock is engaged. */
    public void onBeginWorldRender() {
        if (!closed) {
            puppetController.maintainPoseLockTick();
        }
    }

    @Override
    public boolean isAvailable() {
        return !closed;
    }

    @Override
    public void onInspectorPortChanged(int boundPort) {
        if (!closed) {
            instanceDiscovery.publishBoundPort(boundPort);
        }
    }

    /**
     * Per-tick hook applying in-memory audio mute, auto-test world rule stabilization, world-name
     * discovery updates, log VVL polling, and blocking-screen fast-fail checks.
     *
     * @param mc active Minecraft client (nullable in unit tests)
     */
    public void onClientTick(Minecraft mc) {
        if (closed) {
            return;
        }
        vvlTracker.pollLogFile();
        if (mc == null) {
            return;
        }
        if (bootConfig.shouldMuteMasterInMemory() && mc.getSoundManager() != null) {
            mc.getSoundManager().updateCategoryVolume(SoundSource.MASTER, 0.0f);
        }
        String worldName = resolveActiveWorldName(mc);
        instanceDiscovery.updateWorldName(worldName);

        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null
                && server != lastStabilizedAutoTestServer
                && AutomationBootConfig.AUTOTEST_WORLD_NAME.equals(worldName)) {
            lastStabilizedAutoTestServer = server;
            AutoTestWorldCreator.stabilizeServerEnvironment(server);
        } else if (server == null) {
            lastStabilizedAutoTestServer = null;
        }

        steadyCoordinator.onClientStateCheck(
                mc.level != null,
                resolveBlockingScreenClass(mc),
                hostClientPort.isWindowIconified());
        puppetController.maintainPoseLockTick();
    }

    /**
     * Per-frame completion hook invoked at {@code onEndWorldRender} to advance dual-pipeline
     * steady-frame convergence and lazily attach the Vulkan debug messenger.
     *
     * @param mc                active Minecraft client (nullable in unit tests)
     * @param vkDevice          active Vulkan device (nullable)
     * @param uploadedThisFrame whether VoxelC uploaded sections during this frame
     */
    public void onWorldFrameCompleted(Minecraft mc, VkDevice vkDevice, boolean uploadedThisFrame) {
        if (closed) {
            return;
        }
        if (vkDevice != null) {
            vvlTracker.attachDebugMessengerIfSupported(vkDevice);
        }
        FrameContext ctx = framePipeline.frameContext();
        steadyCoordinator.onWorldFrameCompleted(new SteadyFrameCoordinator.FrameConvergenceSample(
                framePipeline.frameIndex(),
                mc == null || mc.level != null,
                resolveBlockingScreenClass(mc),
                ctx.windowIconified(),
                framePipeline.pipelineState(),
                shaderManager.isReloadInFlight() || shaderManager.pendingShaderReload(),
                terrainPendingCount(),
                vanillaChunksCompiling(mc),
                uploadedThisFrame));
    }

    @Override
    public String statusJson() {
        vvlTracker.pollLogFile();
        Minecraft mc = safeMinecraft();
        boolean worldLoaded = mc != null && mc.level != null;
        boolean playerReady = worldLoaded && mc.player != null;
        String screenClass = resolveAnyScreenClass(mc);
        String blockingScreen = resolveBlockingScreenClass(mc);
        boolean iconified = hostClientPort.isWindowIconified();
        int terrainPending = terrainPendingCount();
        int vanillaPending = vanillaChunksCompiling(mc);
        ShaderPipelineManager.PipelineState pState = framePipeline.pipelineState();
        boolean ready = worldLoaded
                && playerReady
                && blockingScreen == null
                && !iconified
                && pState == ShaderPipelineManager.PipelineState.READY
                && !shaderManager.isReloadInFlight()
                && !shaderManager.pendingShaderReload()
                && terrainPending == 0
                && steadyCoordinator.consecutiveSteadyFrames() >= SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;

        JsonObject out = new JsonObject();
        out.addProperty("available", !closed);
        out.addProperty("ready", ready);
        if (screenClass != null) {
            out.addProperty("currentScreenClass", screenClass);
        } else {
            out.add("currentScreenClass", null);
        }
        out.addProperty("worldLoaded", worldLoaded);
        out.addProperty("playerReady", playerReady);
        out.addProperty("viewportWidth", hostClientPort.viewportWidth());
        out.addProperty("viewportHeight", hostClientPort.viewportHeight());
        out.addProperty("windowIconified", iconified);
        out.addProperty("pipelineState", pState.name());
        out.addProperty("shaderRecompileCount", framePipeline.shaderRecompileCount());
        out.addProperty("reloadAttemptCount", framePipeline.reloadAttemptCount());
        out.addProperty("terrainPendingCount", terrainPending);
        out.addProperty("vanillaChunksCompiling", vanillaPending);
        out.addProperty("steadyFrames", steadyCoordinator.consecutiveSteadyFrames());
        out.addProperty("vvlErrorCount", vvlTracker.totalErrorCount());
        out.add("recentVvlErrors", toJsonArray(vvlTracker.recentErrors()));
        out.addProperty("javaBuildStamp", bootConfig.javaBuildStamp());
        out.addProperty("activeWorldName", resolveActiveWorldName(mc));
        out.addProperty("boundPort", instanceDiscovery.boundPort());
        out.addProperty("pid", ProcessHandle.current().pid());
        return out.toString();
    }

    @Override
    public CompletableFuture<String> executeAsync(String action, String requestJson, long timeoutMs) {
        if (closed) {
            return NO_OP_FUTURE;
        }
        JsonObject req = parseJsonOrEmpty(requestJson);
        return switch (action == null ? "" : action) {
            case ACTION_STATUS -> CompletableFuture.completedFuture(statusJson());
            case ACTION_SHUTDOWN -> handleShutdown();
            case ACTION_AWAIT_STEADY_FRAME -> handleAwaitSteadyFrame(req);
            case ACTION_RELOAD_SHADERS -> handleReloadShaders();
            case ACTION_POSE -> handlePose(req);
            case ACTION_COMMAND -> handleCommand(req);
            case ACTION_WORLD_ACTION -> handleWorldAction(req);
            case ACTION_TESTBENCH -> handleTestbench(req);
            case ACTION_ROLLBACK -> handleRollback();
            default -> CompletableFuture.completedFuture(
                    errorResponse("UNSUPPORTED_ACTION", "Unknown automation action: " + action));
        };
    }

    private CompletableFuture<String> handlePose(JsonObject req) {
        if (req.has("unlock") && req.get("unlock").getAsBoolean()) {
            return CompletableFuture.completedFuture(actionOutcomeJson(puppetController.unlockPose()));
        }
        PoseLockState.PoseSpec pose = new PoseLockState.PoseSpec(
                req.has("x") ? req.get("x").getAsDouble() : 0.0,
                req.has("y") ? req.get("y").getAsDouble() : 64.0,
                req.has("z") ? req.get("z").getAsDouble() : 0.0,
                req.has("yaw") ? req.get("yaw").getAsFloat() : 0.0f,
                req.has("pitch") ? req.get("pitch").getAsFloat() : 0.0f,
                req.has("fov") && !req.get("fov").isJsonNull() ? req.get("fov").getAsInt() : 70,
                req.has("cameraType") && !req.get("cameraType").isJsonNull()
                        ? req.get("cameraType").getAsString() : "FIRST_PERSON",
                req.has("timeOfDay") && !req.get("timeOfDay").isJsonNull() ? req.get("timeOfDay").getAsLong() : null,
                req.has("weather") && !req.get("weather").isJsonNull() ? req.get("weather").getAsString() : null,
                req.has("tickFreeze") && !req.get("tickFreeze").isJsonNull() ? req.get("tickFreeze").getAsBoolean() : null,
                req.has("frozenElapsedSeconds") && !req.get("frozenElapsedSeconds").isJsonNull()
                        ? req.get("frozenElapsedSeconds").getAsFloat() : 0.0f);
        steadyCoordinator.markWorldMutated();
        return CompletableFuture.completedFuture(actionOutcomeJson(puppetController.applyPoseLock(pose)));
    }

    private CompletableFuture<String> handleCommand(JsonObject req) {
        String command = req.has("command") ? req.get("command").getAsString() : "";
        steadyCoordinator.markWorldMutated();
        return CompletableFuture.completedFuture(actionOutcomeJson(puppetController.executeServerCommand(command)));
    }

    private CompletableFuture<String> handleWorldAction(JsonObject req) {
        String type = req.has("type") ? req.get("type").getAsString() : "";
        steadyCoordinator.markWorldMutated();
        WorldPuppetController.ActionOutcome outcome = switch (type) {
            case "placeBlock" -> puppetController.placeBlock(
                    req.get("x").getAsInt(), req.get("y").getAsInt(), req.get("z").getAsInt(),
                    req.get("block").getAsString(),
                    !req.has("updateNeighbors") || req.get("updateNeighbors").getAsBoolean());
            case "breakBlock" -> puppetController.breakBlock(
                    req.get("x").getAsInt(), req.get("y").getAsInt(), req.get("z").getAsInt());
            case "equipItem" -> puppetController.equipItem(req.get("item").getAsString());
            case "spawnTestEntity" -> puppetController.spawnTestEntity(
                    req.get("entity").getAsString(),
                    req.get("x").getAsDouble(), req.get("y").getAsDouble(), req.get("z").getAsDouble(),
                    !req.has("noAi") || req.get("noAi").getAsBoolean());
            case "attackEntity" -> puppetController.attackEntity(req.get("entity").getAsString());
            default -> WorldPuppetController.ActionOutcome.error(
                    "UNKNOWN_WORLD_ACTION", "Unsupported worldAction type: " + type);
        };
        return CompletableFuture.completedFuture(actionOutcomeJson(outcome));
    }

    private CompletableFuture<String> handleTestbench(JsonObject req) {
        String subAction = req.has("action") ? req.get("action").getAsString() : "build";
        if ("rollback".equalsIgnoreCase(subAction) || "teardown".equalsIgnoreCase(subAction)) {
            return handleRollback();
        }
        int ox = req.has("originX") ? req.get("originX").getAsInt() : 0;
        int oy = req.has("originY") ? req.get("originY").getAsInt() : -60;
        int oz = req.has("originZ") ? req.get("originZ").getAsInt() : 0;
        steadyCoordinator.markWorldMutated();
        RenderTestbenchBuilder.BuildResult res = testbenchBuilder.buildAt(ox, oy, oz);
        JsonObject out = new JsonObject();
        out.addProperty("ok", res.ok());
        out.addProperty("error", res.error());
        out.addProperty("originX", res.originX());
        out.addProperty("originY", res.originY());
        out.addProperty("originZ", res.originZ());
        out.addProperty("placedBlocks", res.placedBlocks());
        out.addProperty("spawnedEntities", res.spawnedEntities());
        JsonArray bms = new JsonArray();
        for (RenderTestbenchBuilder.PresetBookmark bm : res.bookmarks()) {
            JsonObject item = new JsonObject();
            item.addProperty("id", bm.id());
            item.addProperty("description", bm.description());
            item.addProperty("heldItem", bm.heldItemSpec());
            bms.add(item);
        }
        out.add("bookmarks", bms);
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleRollback() {
        steadyCoordinator.markWorldMutated();
        WorldPuppetController.RollbackOutcome res = puppetController.rollbackAll();
        JsonObject out = new JsonObject();
        out.addProperty("ok", res.ok());
        out.addProperty("error", res.error());
        out.addProperty("restoredBlocks", res.summary().restoredBlocks());
        out.addProperty("removedEntities", res.summary().removedEntities());
        out.addProperty("restoredInventorySlots", res.summary().restoredInventorySlots());
        out.addProperty("restoredConfigKeys", res.summary().restoredConfigKeys());
        out.addProperty("restoredPlayer", res.summary().restoredPlayer());
        out.addProperty("restoredWorldEnv", res.summary().restoredWorldEnv());
        return CompletableFuture.completedFuture(out.toString());
    }

    private static String actionOutcomeJson(WorldPuppetController.ActionOutcome outcome) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", outcome.ok());
        out.addProperty("errorCode", outcome.errorCode());
        out.addProperty("message", outcome.message());
        return out.toString();
    }

    private CompletableFuture<String> handleShutdown() {
        Minecraft mc = safeMinecraft();
        instanceDiscovery.close();
        if (mc != null) {
            mc.execute(mc::stop);
        }
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("shuttingDown", true);
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleAwaitSteadyFrame(JsonObject req) {
        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        int minFrames = req.has("minSteadyFrames")
                ? Math.max(1, req.get("minSteadyFrames").getAsInt())
                : SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;
        boolean requireVanilla = req.has("includeVanillaChunks")
                ? req.get("includeVanillaChunks").getAsBoolean()
                : !framePipeline.isTerrainReadyForTakeover();

        Minecraft mc = safeMinecraft();
        String blocking = new ShaderReloadPrecheck(
                mc == null || mc.level != null,
                resolveBlockingScreenClass(mc),
                hostClientPort.isWindowIconified(),
                controlController.viewMode().isEnabled()).blockingReason();
        if (blocking != null) {
            return CompletableFuture.completedFuture(errorResponse("CLIENT_NOT_RENDERING_WORLD", blocking));
        }

        return steadyCoordinator.awaitSteadyFrame(minFrames, requireVanilla).thenApply(outcome -> {
            vvlTracker.pollLogFile();
            List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);
            boolean ok = outcome.ok() && newVvl.isEmpty();
            JsonObject out = new JsonObject();
            out.addProperty("ok", ok);
            out.addProperty("convergedFrameIndex", outcome.convergedFrameIndex());
            out.addProperty("steadyFramesObserved", outcome.steadyFramesObserved());
            out.addProperty("error", !outcome.error().isEmpty()
                    ? outcome.error()
                    : (newVvl.isEmpty() ? "" : "New VVL errors detected during steady-frame wait"));
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        });
    }

    private CompletableFuture<String> handleReloadShaders() {
        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        Minecraft mc = safeMinecraft();
        ShaderReloadPrecheck precheck = new ShaderReloadPrecheck(
                mc == null || mc.level != null,
                resolveBlockingScreenClass(mc),
                hostClientPort.isWindowIconified(),
                controlController.viewMode().isEnabled());
        return shaderManager.reloadShadersAndAwait(precheck).thenApply(outcome -> {
            vvlTracker.pollLogFile();
            List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);
            boolean ok = outcome.ok() && newVvl.isEmpty();
            String err = !outcome.lastError().isEmpty()
                    ? outcome.lastError()
                    : (newVvl.isEmpty() ? "" : "New VVL errors detected during shader hot-reload");
            JsonObject out = new JsonObject();
            out.addProperty("ok", ok);
            out.addProperty("shaderRecompileCount", outcome.shaderRecompileCount());
            out.addProperty("reloadAttemptCount", outcome.reloadAttemptCount());
            out.addProperty("compileDurationMs", outcome.compileDurationMs());
            out.addProperty("lastError", err);
            out.addProperty("refreshedIsaPassCount", outcome.refreshedIsaPassCount());
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        });
    }

    private int terrainPendingCount() {
        return terrainCoordinator.queuedCount()
                + terrainCoordinator.pendingUploadCount()
                + terrainCoordinator.currentEpochInFlightCount();
    }

    private static int vanillaChunksCompiling(Minecraft mc) {
        if (mc == null || mc.level == null || mc.levelRenderer == null) {
            return 0;
        }
        SectionRenderDispatcher dispatcher = mc.levelRenderer.sectionRenderDispatcher();
        int queue = dispatcher != null ? dispatcher.getCompileQueueSize() : 0;
        if (queue > 0) {
            return queue;
        }
        return mc.levelRenderer.hasRenderedAllSections() ? 0 : 1;
    }

    private static String resolveAnyScreenClass(Minecraft mc) {
        if (mc == null || mc.gui == null) {
            return null;
        }
        Screen screen = mc.gui.screen();
        return screen != null ? screen.getClass().getName() : null;
    }

    private static String resolveBlockingScreenClass(Minecraft mc) {
        if (mc == null || mc.gui == null) {
            return null;
        }
        Screen screen = mc.gui.screen();
        if (screen == null) {
            return null;
        }
        if (mc.level == null || mc.isPaused()) {
            return screen.getClass().getName();
        }
        return screen.getClass().getName();
    }

    private static String resolveActiveWorldName(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return "";
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null && server.getWorldData() != null) {
            return server.getWorldData().getLevelName();
        }
        return mc.level.dimension().identifier().toString();
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }

    private static JsonObject parseJsonOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            return new JsonObject();
        }
        try {
            var parsed = JsonParser.parseString(raw);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException _) {
            return new JsonObject();
        }
    }

    private static JsonArray toJsonArray(List<String> items) {
        JsonArray arr = new JsonArray();
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }

    private static String errorResponse(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", Objects.requireNonNullElse(message, ""));
        return out.toString();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            steadyCoordinator.close();
            instanceDiscovery.close();
            if (instanceLock != null) {
                instanceLock.close();
            }
            vvlTracker.close();
        }
    }
}
