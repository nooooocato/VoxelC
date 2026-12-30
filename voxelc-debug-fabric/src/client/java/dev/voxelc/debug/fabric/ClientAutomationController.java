package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.render.ShaderReloadPrecheck;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.automation.AutomationHostBridge;
import dev.voxelc.api.host.HostClientPort;
import dev.voxelc.core.arena.Stream1LodClassAudit;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.debug.core.offline.VclodOfflineHttpRouter;
import dev.voxelc.debug.fabric.repro.ClientReproExportService;
import dev.voxelc.debug.fabric.xray.ClientFrameVramAuditService;
import dev.voxelc.debug.fabric.xray.ClientLodInspectService;
import dev.voxelc.debug.fabric.xray.ClientPixelXRayService;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.client.InactivityFpsLimit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaTotalStatistics;
import org.lwjgl.vulkan.VkDevice;

/**
 * Instance-scoped client automation controller implementing {@link AutomationHostBridge},
 * coordinating {@link InstanceDiscoveryManager}, {@link VvlErrorTracker}, {@link
 * SteadyFrameCoordinator}, live {@code .slang} hot-reload awaiting, and graceful shutdown.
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
    private final Path gameDir;
    private final SteadyFrameCoordinator steadyCoordinator = new SteadyFrameCoordinator();
    private final WorldPuppetController puppetController;
    private final RenderTestbenchBuilder testbenchBuilder;
    private final BookmarkStore bookmarkStore;
    private final ClientCaptureService captureService;
    private final ClientPixelXRayService pixelXRayService;
    private final ClientFrameVramAuditService frameVramAuditService;
    private final ClientReproExportService reproExportService;
    private final AutomationActionDispatcher actionDispatcher;
    private final E2aWatchdog e2aWatchdog;
    private final IdleFpsThrottle idleThrottle;
    private final InspectionFreeCamController freeCamController;
    private final ClientLodInspectService lodInspectService;
    private final FlightRecorder flightRecorder = new FlightRecorder();
    private final StwGcTelemetryTracker stwGcTracker = new StwGcTelemetryTracker();
    private final AtomicInteger pendingFramerateLimit = new AtomicInteger(-1);

    private IntegratedServer lastStabilizedAutoTestServer;
    private boolean syncValRenderDistanceApplied;
    private boolean perfDisplayOptionsApplied;
    private volatile int savedRenderDistance = -1;
    private volatile Boolean savedEnableVsync;
    private volatile Integer savedFramerateLimit;
    private volatile InactivityFpsLimit savedInactivityFpsLimit;
    private volatile boolean closed;
    private volatile boolean cachedWorldLoaded;
    private volatile boolean cachedPlayerReady;
    private volatile String cachedScreenClass;
    private volatile String cachedBlockingScreenClass;
    private volatile int cachedVanillaChunksCompiling;
    private volatile String cachedActiveWorldName = "";
    private volatile int cachedHorizonHoleCount;
    private volatile int cachedHorizonPendingNearCount;
    private volatile int cachedHorizonOverdueLod1Count;
    private volatile long cachedVmaAllocatedBytes;
    private volatile boolean cachedEnableVsync;
    private volatile int cachedMaxFps;
    private volatile boolean cachedCameraUnderSolidRoof;
    private long lastHorizonHoleScanFrame = -1L;
    private int trailSampleTick;
    private volatile boolean testbenchDiskArchiveSuspended;
    private volatile boolean testbenchHorizonConfigOverridden;
    private volatile int testbenchOrigClipmapMaxLod = -1;
    private volatile int testbenchOrigMaxFrustum = -1;

    /**
     * Creates an instance-scoped automation controller owned by {@code VoxelCClientRuntime}.
     *
     * @param bootConfig automation boot configuration
     * @param gameDir Minecraft game directory (nullable in headless unit tests)
     * @param controlController runtime control controller
     * @param terrainCoordinator VoxelC terrain coordinator
     * @param shaderManager shader pipeline manager
     * @param framePipeline client frame pipeline
     * @param hostClientPort host client port
     */
    public ClientAutomationController(
            AutomationBootConfig bootConfig,
            Path gameDir,
            VoxelCControlController controlController,
            TerrainCoordinator terrainCoordinator,
            ShaderPipelineManager shaderManager,
            ClientFramePipeline framePipeline,
            HostClientPort hostClientPort) {
        this(
                bootConfig,
                gameDir,
                controlController,
                terrainCoordinator,
                shaderManager,
                framePipeline,
                hostClientPort,
                null,
                null);
    }

    public ClientAutomationController(
            AutomationBootConfig bootConfig,
            Path gameDir,
            VoxelCControlController controlController,
            TerrainCoordinator terrainCoordinator,
            ShaderPipelineManager shaderManager,
            ClientFramePipeline framePipeline,
            HostClientPort hostClientPort,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext resourcePackAssets) {
        this(
                bootConfig,
                gameDir,
                controlController,
                terrainCoordinator,
                shaderManager,
                framePipeline,
                hostClientPort,
                crosshairInspector,
                resourcePackAssets,
                () -> System.nanoTime() / 1_000_000L);
    }

    ClientAutomationController(
            AutomationBootConfig bootConfig,
            Path gameDir,
            VoxelCControlController controlController,
            TerrainCoordinator terrainCoordinator,
            ShaderPipelineManager shaderManager,
            ClientFramePipeline framePipeline,
            HostClientPort hostClientPort,
            LongSupplier idleClockMs) {
        this(
                bootConfig,
                gameDir,
                controlController,
                terrainCoordinator,
                shaderManager,
                framePipeline,
                hostClientPort,
                null,
                null,
                idleClockMs,
                null);
    }

    ClientAutomationController(
            AutomationBootConfig bootConfig,
            Path gameDir,
            VoxelCControlController controlController,
            TerrainCoordinator terrainCoordinator,
            ShaderPipelineManager shaderManager,
            ClientFramePipeline framePipeline,
            HostClientPort hostClientPort,
            WorldPuppetController.WorldAuthorityAdapter authorityOverride) {
        this(
                bootConfig,
                gameDir,
                controlController,
                terrainCoordinator,
                shaderManager,
                framePipeline,
                hostClientPort,
                null,
                null,
                () -> System.nanoTime() / 1_000_000L,
                authorityOverride);
    }

    private ClientAutomationController(
            AutomationBootConfig bootConfig,
            Path gameDir,
            VoxelCControlController controlController,
            TerrainCoordinator terrainCoordinator,
            ShaderPipelineManager shaderManager,
            ClientFramePipeline framePipeline,
            HostClientPort hostClientPort,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext resourcePackAssets,
            LongSupplier idleClockMs) {
        this(
                bootConfig,
                gameDir,
                controlController,
                terrainCoordinator,
                shaderManager,
                framePipeline,
                hostClientPort,
                crosshairInspector,
                resourcePackAssets,
                idleClockMs,
                null);
    }

    private ClientAutomationController(
            AutomationBootConfig bootConfig,
            Path gameDir,
            VoxelCControlController controlController,
            TerrainCoordinator terrainCoordinator,
            ShaderPipelineManager shaderManager,
            ClientFramePipeline framePipeline,
            HostClientPort hostClientPort,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext resourcePackAssets,
            LongSupplier idleClockMs,
            WorldPuppetController.WorldAuthorityAdapter authorityOverride) {
        this.bootConfig = Objects.requireNonNull(bootConfig, "bootConfig");
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.terrainCoordinator = Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        this.shaderManager = Objects.requireNonNull(shaderManager, "shaderManager");
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.hostClientPort = Objects.requireNonNull(hostClientPort, "hostClientPort");
        this.gameDir = gameDir;
        this.instanceLock =
                (bootConfig.automationEnabled() && gameDir != null)
                        ? AutomationInstanceLock.acquireOrThrow(gameDir)
                        : null;
        ProcessHandle self = ProcessHandle.current();
        long startedAtMs =
                self.info()
                        .startInstant()
                        .map(Instant::toEpochMilli)
                        .orElse(System.currentTimeMillis());
        this.instanceDiscovery =
                new InstanceDiscoveryManager(
                        gameDir,
                        self.pid(),
                        startedAtMs,
                        bootConfig.javaBuildStamp(),
                        bootConfig.automationEnabled());
        this.vvlTracker =
                new VvlErrorTracker(
                        gameDir != null ? gameDir.resolve("logs").resolve("latest.log") : null);
        this.puppetController =
                new WorldPuppetController(
                        authorityOverride != null
                                ? authorityOverride
                                : new MinecraftWorldAuthorityAdapter(this.controlController));
        this.testbenchBuilder = new RenderTestbenchBuilder(this.puppetController);
        this.bookmarkStore = new BookmarkStore(gameDir);
        if (!bootConfig.isFlatPreset()) {
            this.bookmarkStore.seedMissing(AutoTestWorldCreator.defaultTerrainBookmarks());
        }
        this.captureService =
                new ClientCaptureService(
                        gameDir,
                        this.controlController,
                        this.framePipeline,
                        this.steadyCoordinator,
                        this.vvlTracker);
        this.pixelXRayService =
                new ClientPixelXRayService(
                        this.framePipeline,
                        this.captureService::captureCoordinator,
                        crosshairInspector,
                        resourcePackAssets,
                        this.captureService.directoryManager());
        this.frameVramAuditService =
                new ClientFrameVramAuditService(
                        this.framePipeline, this.captureService::captureCoordinator);
        this.captureService.setDiagnosticCollaborators(
                this::statusJson, () -> this.pixelXRayService);
        this.captureService.setAutomationHost(this);
        this.reproExportService =
                new ClientReproExportService(
                        gameDir,
                        this.framePipeline,
                        this.captureService::captureCoordinator,
                        resourcePackAssets);
        this.actionDispatcher = new AutomationActionDispatcher(this);
        this.freeCamController =
                new InspectionFreeCamController(this.controlController, this.framePipeline);
        this.lodInspectService =
                new ClientLodInspectService(
                        this.framePipeline,
                        this.controlController,
                        this.freeCamController::isActive);
        this.pixelXRayService.setLodInspectService(this.lodInspectService);
        this.lodInspectService.setCenterPixelXRayRunner(() -> {
            JsonObject req = new JsonObject();
            req.addProperty("center", true);
            return this.pixelXRayService.handleInspectPixel(req);
        });
        this.idleThrottle =
                IdleFpsThrottle.fromBootConfig(
                        bootConfig,
                        Objects.requireNonNull(idleClockMs, "idleClockMs"),
                        this::onIdleThrottleTargetChanged);
        this.e2aWatchdog = E2aWatchdog.fromBootConfig(bootConfig, this::requestGracefulShutdown);
        this.e2aWatchdog.start();
    }

    /**
     * @return immutable automation boot configuration.
     */
    public AutomationBootConfig bootConfig() {
        return bootConfig;
    }

    /**
     * @return steady-frame convergence coordinator.
     */
    public SteadyFrameCoordinator steadyCoordinator() {
        return steadyCoordinator;
    }

    /**
     * @return VVL and render error tracker.
     */
    public VvlErrorTracker vvlTracker() {
        return vvlTracker;
    }

    /**
     * @return singleplayer world puppet &amp; undo rollback controller.
     */
    public WorldPuppetController puppetController() {
        return puppetController;
    }

    /**
     * @return deterministic 5-station render testbench builder.
     */
    public RenderTestbenchBuilder testbenchBuilder() {
        return testbenchBuilder;
    }

    /**
     * @return cold-path capture and visual diff service.
     */
    public ClientCaptureService captureService() {
        return captureService;
    }

    /**
     * @return zero-intrusion arbitrary-pixel X-ray inspection service.
     */
    public ClientPixelXRayService pixelXRayService() {
        return pixelXRayService;
    }

    /**
     * @return single-frame VRAM + full-screen {@code VIS_BUFFER} + transition-band audit service.
     */
    public ClientFrameVramAuditService frameVramAuditService() {
        return frameVramAuditService;
    }

    /**
     * @return compact headless {@code .voxelc-repro} bundle export service.
     */
    public ClientReproExportService reproExportService() {
        return reproExportService;
    }

    /**
     * @return detached FreeCam + Freeze + RenderDebugFilter controller.
     */
    public InspectionFreeCamController freeCamController() {
        return freeCamController;
    }

    /**
     * @return live 4-layer LOD/Quadtree inspection &amp; crosshair X-ray service.
     */
    public ClientLodInspectService lodInspectService() {
        return lodInspectService;
    }

    /** Triggers 4-layer crosshair LOD X-Ray inspection ({@code [} hotkey). */
    public void triggerCrosshairLodXRay(Minecraft mc) {
        lodInspectService.triggerCrosshairXRay(mc);
    }

    /**
     * Executes an offline {@code .vclod5} inspection request asynchronously for {@code
     * /api/offline/*}.
     */
    public CompletableFuture<String> handleOfflineInspectAsync(JsonObject req) {
        String op =
                req != null && req.has("op") && !req.get("op").isJsonNull()
                        ? req.get("op").getAsString()
                        : "summary";
        Path defaultRoot = gameDir != null ? gameDir.resolve("cache/voxelc/lod") : null;
        return CompletableFuture.supplyAsync(
                () -> VclodOfflineHttpRouter.handleOfflineRequest(op, req, defaultRoot));
    }

    /**
     * @return persistent scene bookmark store.
     */
    public BookmarkStore bookmarkStore() {
        return bookmarkStore;
    }

    /** Saves the current player pose as a named bookmark on the Minecraft render thread. */
    public CompletableFuture<String> saveCurrentBookmarkAsync(String name) {
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.isSameThread()) {
            return CompletableFuture.completedFuture(saveCurrentBookmark(mc, name));
        }
        return mc.submit(() -> saveCurrentBookmark(mc, name));
    }

    /**
     * Serializes a mutating in-game {@code /voxelc} client command through {@link
     * StatefulActionMutex}.
     */
    CompletableFuture<String> runCommandMutationAsync(
            String actionName, Supplier<CompletableFuture<String>> task) {
        if (closed) {
            return CompletableFuture.completedFuture("VoxelC automation unavailable");
        }
        idleThrottle.touchActivity();
        return actionDispatcher.submitClientCommandAsync(actionName, task);
    }

    /**
     * Saves the current camera pose and inspection state (anchor, Freeze, FreeCam, filter) as a
     * named bookmark.
     */
    public String saveCurrentBookmark(Minecraft mc, String name) {
        if (mc == null || mc.player == null) {
            return "Cannot save bookmark: no player in world";
        }
        var p = mc.player;
        double eyeOffset = p.getEyeY() - p.getY();
        return saveBookmarkWithPlayerPose(
                name,
                p.getX(),
                p.getY(),
                p.getZ(),
                p.getYRot(),
                p.getXRot(),
                eyeOffset,
                currentHeldItemId(mc));
    }

    String saveBookmarkWithPlayerPose(
            String name,
            double playerX,
            double playerY,
            double playerZ,
            float playerYaw,
            float playerPitch,
            double eyeOffset,
            String heldItemId) {
        BookmarkStore.InspectionState inspectionState =
                freeCamController.captureBookmarkInspectionState(
                        playerX, playerY, playerZ, playerYaw, playerPitch);
        PoseLockState.PoseSpec pose =
                inspectionState.freecamEnabled() && inspectionState.freecamPose() != null
                        ? PoseLockState.PoseSpec.simple(
                                inspectionState.freecamPose().x(),
                                inspectionState.freecamPose().y() - eyeOffset,
                                inspectionState.freecamPose().z(),
                                inspectionState.freecamPose().yaw(),
                                inspectionState.freecamPose().pitch())
                        : PoseLockState.PoseSpec.simple(
                                playerX, playerY, playerZ, playerYaw, playerPitch);
        String desc =
                inspectionState.freecamEnabled()
                        ? "Saved in-game (FreeCam)"
                        : (inspectionState.streamingFrozen()
                                ? "Saved in-game (Frozen)"
                                : "Saved in-game");
        bookmarkStore.put(
                new BookmarkStore.SceneBookmark(name, desc, pose, heldItemId, inspectionState));
        return String.format(
                Locale.ROOT,
                "Saved bookmark '%s' @ (%.1f, %.1f, %.1f) yaw=%.1f pitch=%.1f%s%s",
                name,
                pose.x(),
                pose.y(),
                pose.z(),
                pose.yaw(),
                pose.pitch(),
                inspectionState.streamingFrozen() ? " [Frozen]" : "",
                inspectionState.freecamEnabled() ? " [FreeCam]" : "");
    }

    /**
     * Quick-saves a timestamped bookmark on {@code F6} and notifies the player in chat + actionbar.
     */
    public void quickSaveBookmark(Minecraft mc) {
        String msg = saveCurrentBookmark(mc, "quick_" + (System.currentTimeMillis() / 1_000L));
        if (mc != null && mc.player != null) {
            Component text = Component.literal("[VoxelC] " + msg);
            mc.player.sendSystemMessage(text);
            mc.player.sendOverlayMessage(text);
        }
    }

    /**
     * Teleports and locks pose to a saved bookmark by {@code name}, restoring Freeze/FreeCam/Filter
     * state.
     */
    public String gotoBookmark(String name) {
        var found = bookmarkStore.get(name);
        if (found.isEmpty()) {
            return "Bookmark not found: " + name;
        }
        BookmarkStore.SceneBookmark bm = found.get();
        BookmarkStore.InspectionState ins = bm.inspectionState();
        WorldPuppetController.ActionOutcome res = prepareAndTeleportToBookmark(bm, ins);
        if (!res.ok()) {
            return "Failed goto '" + name + "': " + res.message();
        }
        freeCamController.applyBookmarkInspectionState(ins, bm.pose());
        return formatBookmarkGotoMessage(bm, ins);
    }

    /**
     * Asynchronously teleports to a saved bookmark, deferring {@code streamingFrozen=true} until
     * anchor chunks converge when teleporting far or starting cold (freezing immediately when
     * already loaded nearby).
     */
    public CompletableFuture<String> gotoBookmarkAsync(String name) {
        return gotoBookmarkAsync(
                name,
                () -> safeMinecraft() != null,
                this::terrainPendingCount,
                framePipeline::residentSections,
                100L,
                15_000L);
    }

    CompletableFuture<String> gotoBookmarkAsync(
            String name,
            BooleanSupplier hasLiveLoop,
            IntSupplier pendingSupplier,
            IntSupplier residentSupplier,
            long pollIntervalMs,
            long maxWaitMs) {
        var found = bookmarkStore.get(name);
        if (found.isEmpty()) {
            return CompletableFuture.completedFuture("Bookmark not found: " + name);
        }
        BookmarkStore.SceneBookmark bm = found.get();
        BookmarkStore.InspectionState ins = bm.inspectionState();
        boolean hasInspectionMode = ins != null && (ins.freecamEnabled() || ins.streamingFrozen());
        PoseLockState.PoseSpec targetPlayerPose =
                hasInspectionMode ? ins.playerAnchorPose() : bm.pose();
        boolean nearbyBefore = isPoseNearbyCurrentCamera(targetPlayerPose, 32.0);
        WorldPuppetController.ActionOutcome res = prepareAndTeleportToBookmark(bm, ins);
        if (!res.ok()) {
            return CompletableFuture.completedFuture(
                    "Failed goto '" + name + "': " + res.message());
        }
        boolean needsWarmup =
                ins != null
                        && ins.streamingFrozen()
                        && hasLiveLoop.getAsBoolean()
                        && !(nearbyBefore
                                && pendingSupplier.getAsInt() == 0
                                && residentSupplier.getAsInt() > 0
                                && !framePipeline.isHorizonNearPending());
        if (!needsWarmup) {
            freeCamController.applyBookmarkInspectionState(ins, bm.pose());
            return CompletableFuture.completedFuture(formatBookmarkGotoMessage(bm, ins));
        }
        freeCamController.applyBookmarkRenderFilter(ins);
        return CompletableFuture.supplyAsync(
                () -> {
                    long initialDelayMs = Math.min(250L, Math.max(0L, pollIntervalMs * 2L));
                    if (initialDelayMs > 0L) {
                        sleepQuietly(initialDelayMs);
                    }
                    long deadline = System.nanoTime() + Math.max(0L, maxWaitMs) * 1_000_000L;
                    while (!closed && System.nanoTime() < deadline) {
                        if (residentSupplier.getAsInt() > 0
                                && pendingSupplier.getAsInt() == 0
                                && !framePipeline.isHorizonNearPending()) {
                            break;
                        }
                        sleepQuietly(Math.max(1L, pollIntervalMs));
                    }
                    if (!closed) {
                        Minecraft mc = safeMinecraft();
                        Runnable apply =
                                () -> {
                                    if (!closed) {
                                        freeCamController.applyBookmarkInspectionState(
                                                ins, bm.pose());
                                    }
                                };
                        if (mc != null && !mc.isSameThread()) {
                            mc.submit(apply).join();
                        } else {
                            apply.run();
                        }
                    }
                    return formatBookmarkGotoMessage(bm, ins);
                },
                ClientCaptureService.IO_EXECUTOR);
    }

    private WorldPuppetController.ActionOutcome prepareAndTeleportToBookmark(
            BookmarkStore.SceneBookmark bm, BookmarkStore.InspectionState ins) {
        boolean hasInspectionMode = ins != null && (ins.freecamEnabled() || ins.streamingFrozen());
        PoseLockState.PoseSpec targetPlayerPose =
                hasInspectionMode ? ins.playerAnchorPose() : bm.pose();
        freeCamController.prepareForBookmarkGoto();
        steadyCoordinator.markWorldMutated();
        WorldPuppetController.ActionOutcome res = puppetController.applyPoseLock(targetPlayerPose);
        if (res.ok() && !bm.heldItemSpec().isBlank()) {
            puppetController.equipItem(bm.heldItemSpec());
        }
        return res;
    }

    private static String formatBookmarkGotoMessage(
            BookmarkStore.SceneBookmark bm, BookmarkStore.InspectionState ins) {
        return "Locked pose to bookmark '"
                + bm.id()
                + "'"
                + (ins != null && ins.freecamEnabled() ? " [FreeCam]" : "");
    }

    private boolean isPoseNearbyCurrentCamera(
            PoseLockState.PoseSpec target, double maxHorizontalDist) {
        if (target == null) {
            return false;
        }
        double maxSq = maxHorizontalDist * maxHorizontalDist;
        Minecraft mc = safeMinecraft();
        if (mc != null && mc.player != null) {
            double dx = mc.player.getX() - target.x();
            double dz = mc.player.getZ() - target.z();
            return (dx * dx + dz * dz) <= maxSq;
        }
        PoseLockState.PoseSpec locked = puppetController.poseLockState().activePose();
        if (locked != null) {
            double dx = locked.x() - target.x();
            double dz = locked.z() - target.z();
            return (dx * dx + dz * dz) <= maxSq;
        }
        var cam = framePipeline != null ? framePipeline.frameContext().cameraFrame() : null;
        if (cam != null) {
            double dx = cam.camPosX() - target.x();
            double dz = cam.camPosZ() - target.z();
            return (dx * dx + dz * dz) <= maxSq;
        }
        return false;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** Applies a built-in multi-scenario environment preset by {@code presetId}. */
    public String applyScenarioPreset(String presetId) {
        var found = ScenarioPresetCatalog.get(presetId);
        if (found.isEmpty()) {
            return "Unknown scenario preset: "
                    + presetId
                    + " (available: "
                    + ScenarioPresetCatalog.listIds()
                    + ")";
        }
        ScenarioPresetCatalog.ScenarioPreset preset = found.get();
        steadyCoordinator.markWorldMutated();
        WorldPuppetController.ActionOutcome res = puppetController.applyScenario(preset);
        return res.ok()
                ? "Applied scenario '" + preset.id() + "' (" + preset.description() + ")"
                : "Failed scenario '" + preset.id() + "': " + res.message();
    }

    /** Builds the 5-station testbench at default origin and registers preset bookmarks. */
    public String buildDefaultTestbenchSummary() {
        isolateTestbenchHorizon();
        boolean builtOk = false;
        try {
            RenderTestbenchBuilder.BuildResult res =
                    testbenchBuilder.buildAt(0, defaultTestbenchOriginY(), 0);
            if (!res.ok()) {
                return "Testbench build failed: " + res.error();
            }
            builtOk = true;
            bookmarkStore.registerPresets(res.bookmarks());
            steadyCoordinator.markWorldMutated();
            return "Built 5-station testbench ("
                    + res.placedBlocks()
                    + " blocks, "
                    + res.spawnedEntities()
                    + " entities, 5 bookmarks registered)";
        } finally {
            if (!builtOk) {
                restoreTestbenchHorizon();
            }
        }
    }

    /**
     * Isolates the Sky-Deck 5-station testbench from distant persisted {@code .vclod5} horizon
     * islands (such as {@code z=2512}) and suspends {@code .vclod5} archiving of temporary sky-deck
     * blocks (preventing {@code VERTICAL_STRATA_BREAK@0,16,0}) until {@code rollback} / teardown.
     */
    synchronized void isolateTestbenchHorizon() {
        if (!testbenchDiskArchiveSuspended && framePipeline != null) {
            framePipeline.streamDriver().setVclodDiskCache(null);
            testbenchDiskArchiveSuspended = true;
        }
        int origClipmapMaxLod = controlController.config().getInt(ConfigKey.CLIPMAP_MAX_LOD);
        int origMaxFrustum = controlController.config().getInt(ConfigKey.MAX_FRUSTUM_DISTANCE);
        Minecraft mc = safeMinecraft();
        int vanillaRd = mc != null && mc.options != null ? mc.options.renderDistance().get() : 8;
        int targetFrustum = Math.clamp(vanillaRd, 4, 16);
        int[] bits = new int[ConfigKey.COUNT];
        long mask = 0L;
        if (origClipmapMaxLod != 0) {
            if (!testbenchHorizonConfigOverridden) {
                testbenchOrigClipmapMaxLod = origClipmapMaxLod;
            }
            puppetController.recordConfigOverride(
                    ConfigKey.CLIPMAP_MAX_LOD.apiKey(), origClipmapMaxLod);
            bits[ConfigKey.CLIPMAP_MAX_LOD.ordinal()] = 0;
            mask |= ConfigKey.CLIPMAP_MAX_LOD.bit();
        }
        if (origMaxFrustum > targetFrustum) {
            if (!testbenchHorizonConfigOverridden) {
                testbenchOrigMaxFrustum = origMaxFrustum;
            }
            puppetController.recordConfigOverride(
                    ConfigKey.MAX_FRUSTUM_DISTANCE.apiKey(), origMaxFrustum);
            bits[ConfigKey.MAX_FRUSTUM_DISTANCE.ordinal()] = targetFrustum;
            mask |= ConfigKey.MAX_FRUSTUM_DISTANCE.bit();
        }
        if (mask != 0L) {
            testbenchHorizonConfigOverridden = true;
            controlController.applyConfigRawPatch(bits, mask);
        }
    }

    /**
     * Restores live {@code .vclod5} disk archiving and any testbench-isolated horizon config keys
     * after testbench build failure, rollback, world unload, or shutdown.
     */
    synchronized void restoreTestbenchHorizon() {
        if (testbenchDiskArchiveSuspended && framePipeline != null) {
            framePipeline.streamDriver().setVclodDiskCache(framePipeline.vclodDiskCache());
            testbenchDiskArchiveSuspended = false;
        }
        if (testbenchHorizonConfigOverridden) {
            int[] bits = new int[ConfigKey.COUNT];
            long mask = 0L;
            if (testbenchOrigClipmapMaxLod >= 0) {
                bits[ConfigKey.CLIPMAP_MAX_LOD.ordinal()] = testbenchOrigClipmapMaxLod;
                mask |= ConfigKey.CLIPMAP_MAX_LOD.bit();
            }
            if (testbenchOrigMaxFrustum >= 0) {
                bits[ConfigKey.MAX_FRUSTUM_DISTANCE.ordinal()] = testbenchOrigMaxFrustum;
                mask |= ConfigKey.MAX_FRUSTUM_DISTANCE.bit();
            }
            testbenchHorizonConfigOverridden = false;
            testbenchOrigClipmapMaxLod = -1;
            testbenchOrigMaxFrustum = -1;
            if (mask != 0L) {
                controlController.applyConfigRawPatch(bits, mask);
            }
        }
    }

    /** Rolls back all active automation mutations and returns a summary line. */
    public String rollbackSummaryText() {
        steadyCoordinator.markWorldMutated();
        WorldPuppetController.RollbackOutcome res = puppetController.rollbackAll();
        restoreTestbenchHorizon();
        return res.ok()
                ? "Rolled back "
                        + res.summary().restoredBlocks()
                        + " blocks and "
                        + res.summary().removedEntities()
                        + " entities"
                : "Rollback failed: " + res.error();
    }

    /** Advances per-render-frame probe motion &amp; re-asserts Pose Lock before world rendering. */
    public void onBeginWorldRender() {
        if (closed) {
            return;
        }
        freeCamController.onRenderFrame(safeMinecraft());
        PoseLockState poseState = puppetController.poseLockState();
        if (poseState.isMotionActive()) {
            poseState.stepRenderFrame();
            captureService.onProbeRenderFrame(safeMinecraft(), this);
        }
        puppetController.maintainPoseLockTick();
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
        if (isVvlLayerEnabled()) {
            vvlTracker.pollLogFile();
        }
        if (mc == null) {
            return;
        }
        if (bootConfig.shouldMuteMasterInMemory() && mc.getSoundManager() != null) {
            mc.getSoundManager().updateCategoryVolume(SoundSource.MASTER, 0.0f);
        }
        if (bootConfig.syncValRenderDistance() > 0
                && !syncValRenderDistanceApplied
                && mc.options != null) {
            syncValRenderDistanceApplied = true;
            savedRenderDistance = mc.options.renderDistance().get();
            mc.options.renderDistance().set(bootConfig.syncValRenderDistance());
        }
        if (bootConfig.automationEnabled() && !perfDisplayOptionsApplied && mc.options != null) {
            perfDisplayOptionsApplied = true;
            savedEnableVsync = mc.options.enableVsync().get();
            savedFramerateLimit = mc.options.framerateLimit().get();
            savedInactivityFpsLimit = mc.options.inactivityFpsLimit().get();
            mc.options.onboardAccessibility = false;
            mc.options.enableVsync().set(false);
            mc.options.framerateLimit().set(bootConfig.activeFpsTarget());
            mc.options.inactivityFpsLimit().set(InactivityFpsLimit.MINIMIZED);
            idleThrottle.touchActivity();
        }
        syncPendingFramerateOnRenderThread(mc);
        boolean wasWorldLoaded = cachedWorldLoaded;
        refreshClientSnapshot(mc);
        if (wasWorldLoaded && !cachedWorldLoaded) {
            restoreTestbenchHorizon();
        }
        String worldName = cachedActiveWorldName;
        instanceDiscovery.updateWorldName(worldName);
        if (cachedWorldLoaded && cachedPlayerReady && (++trailSampleTick % 10) == 0) {
            frameVramAuditService.recordLiveColumnTrail(mc, worldName);
        }

        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null
                && server != lastStabilizedAutoTestServer
                && AutoTestWorldCreator.isAutoTestWorldName(worldName)) {
            lastStabilizedAutoTestServer = server;
            AutoTestWorldCreator.stabilizeServerEnvironment(server);
        } else if (server == null) {
            lastStabilizedAutoTestServer = null;
        }

        steadyCoordinator.onClientStateCheck(
                cachedWorldLoaded, cachedBlockingScreenClass, hostClientPort.isWindowIconified());
        puppetController.maintainPoseLockTick();
        boolean canThrottle =
                perfDisplayOptionsApplied
                        && cachedWorldLoaded
                        && cachedPlayerReady
                        && cachedBlockingScreenClass == null
                        && !hostClientPort.isWindowIconified()
                        && !isActionOrMotionActive()
                        && !isShaderOrTerrainBusy();
        idleThrottle.evaluateTick(canThrottle);
        syncPendingFramerateOnRenderThread(mc);
        if (flightRecorder.isRecording() && mc.player != null) {
            boolean fc = freeCamController.isActive();
            double fx = fc ? freeCamController.state().x() : mc.player.getX();
            double fy = fc ? freeCamController.state().y() : mc.player.getY();
            double fz = fc ? freeCamController.state().z() : mc.player.getZ();
            float fyaw = fc ? freeCamController.state().yaw() : mc.player.getYRot();
            float fpitch = fc ? freeCamController.state().pitch() : mc.player.getXRot();
            flightRecorder.sampleIfDue(System.nanoTime() / 1_000_000L, fx, fy, fz, fyaw, fpitch);
        }
    }

    /**
     * Exact Stage-2 entry hook invoked immediately before {@code frameIntervalMs} is sampled for
     * {@code frameIndex}, keeping STW GC pause deltas strictly aligned to the same {@code
     * [Stage2_start(F-1), Stage2_start(F)]} wall-clock window as {@code frameIntervalMs[F]}.
     */
    public void onBeforeFrameIntervalSample(long frameIndex) {
        if (!closed) {
            stwGcTracker.sampleFrame(frameIndex);
        }
    }

    /**
     * Per-frame completion hook invoked at {@code onEndWorldRender} to advance dual-pipeline
     * steady-frame convergence and lazily attach the Vulkan debug messenger.
     *
     * @param mc active Minecraft client (nullable in unit tests)
     * @param vkDevice active Vulkan device (nullable)
     * @param uploadedThisFrame whether VoxelC uploaded sections during this frame
     */
    public void onWorldFrameCompleted(Minecraft mc, VkDevice vkDevice, boolean uploadedThisFrame) {
        if (closed) {
            return;
        }
        if (vkDevice != null) {
            vvlTracker.attachDebugMessengerIfSupported(vkDevice);
        }
        refreshClientSnapshot(mc);
        stwGcTracker.sampleFrameIfNotSampled(framePipeline.frameIndex());
        captureService.recordFrameUploadFlag(uploadedThisFrame);
        FrameContext ctx = framePipeline.frameContext();
        int effectiveTerrainPending =
                controlController.viewMode().isEnabled() ? terrainPendingFastCheck() : 0;
        steadyCoordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        framePipeline.frameIndex(),
                        mc == null || cachedWorldLoaded,
                        cachedBlockingScreenClass,
                        ctx.windowIconified(),
                        framePipeline.pipelineState(),
                        shaderManager.isReloadInFlight() || shaderManager.pendingShaderReload(),
                        effectiveTerrainPending,
                        cachedVanillaChunksCompiling,
                        uploadedThisFrame));
    }

    private void refreshClientSnapshot(Minecraft mc) {
        if (mc == null) {
            return;
        }
        boolean loaded = mc.level != null;
        cachedWorldLoaded = loaded;
        cachedPlayerReady = loaded && mc.player != null;
        String screen = resolveAnyScreenClass(mc);
        cachedScreenClass = screen;
        cachedBlockingScreenClass = screen;
        cachedVanillaChunksCompiling = vanillaChunksCompiling(mc);
        cachedActiveWorldName = resolveActiveWorldName(mc);
        syncPendingFramerateOnRenderThread(mc);
        if (mc.options != null) {
            cachedEnableVsync = Boolean.TRUE.equals(mc.options.enableVsync().get());
            Integer fpsVal = mc.options.framerateLimit().get();
            if (pendingFramerateLimit.get() <= 0) {
                cachedMaxFps = fpsVal != null ? fpsVal : 0;
            }
        }
        long fi = framePipeline.frameIndex();
        if (loaded) {
            cachedCameraUnderSolidRoof =
                    (framePipeline != null && framePipeline.frameContext().cameraUnderSolidRoof())
                            || isCameraUnderSolidRoof(mc);
            cachedHorizonPendingNearCount = 0;
            cachedHorizonOverdueLod1Count = 0;
            cachedHorizonHoleCount = 0;
            if (lastHorizonHoleScanFrame < 0L || (fi - lastHorizonHoleScanFrame) >= 15L) {
                lastHorizonHoleScanFrame = fi;
                VmaVulkanRuntime rt = framePipeline.gpuSession().runtime();
                if (rt != null && rt.allocatorHandle() != 0L) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        VmaTotalStatistics stats = VmaTotalStatistics.calloc(stack);
                        Vma.vmaCalculateStatistics(rt.allocatorHandle(), stats);
                        cachedVmaAllocatedBytes = stats.total().statistics().blockBytes();
                    } catch (Throwable _) {
                        // Ignore transient teardown race
                    }
                }
            }
        } else {
            cachedCameraUnderSolidRoof = false;
            cachedHorizonHoleCount = 0;
            cachedHorizonPendingNearCount = 0;
            cachedHorizonOverdueLod1Count = 0;
        }
    }

    @Override
    public String statusJson() {
        e2aWatchdog.touchActivity();
        idleThrottle.touchActivity();
        vvlTracker.pollLogFile();
        Minecraft mc = safeMinecraft();
        if (mc != null && mc.isSameThread()) {
            refreshClientSnapshot(mc);
        }
        boolean worldLoaded = cachedWorldLoaded;
        boolean playerReady = cachedPlayerReady;
        String screenClass = cachedScreenClass;
        String blockingScreen = cachedBlockingScreenClass;
        boolean iconified = hostClientPort.isWindowIconified();
        int terrainPending = terrainPendingCount();
        int vanillaPending = cachedVanillaChunksCompiling;
        ShaderPipelineManager.PipelineState pState = framePipeline.pipelineState();
        boolean ready =
                worldLoaded
                        && playerReady
                        && blockingScreen == null
                        && !iconified
                        && pState == ShaderPipelineManager.PipelineState.READY
                        && !shaderManager.isReloadInFlight()
                        && !shaderManager.pendingShaderReload()
                        && terrainPending == 0
                        && steadyCoordinator.consecutiveSteadyFrames()
                                >= SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;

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
        out.addProperty("cameraUnderSolidRoof", cachedCameraUnderSolidRoof);
        out.addProperty("viewportWidth", hostClientPort.viewportWidth());
        out.addProperty("viewportHeight", hostClientPort.viewportHeight());
        out.addProperty("windowIconified", iconified);
        var liveCam = framePipeline != null ? framePipeline.frameContext().cameraFrame() : null;
        if (liveCam != null) {
            out.addProperty("camX", Math.round(liveCam.camPosX() * 100.0) / 100.0);
            out.addProperty("camY", Math.round(liveCam.camPosY() * 100.0) / 100.0);
            out.addProperty("camZ", Math.round(liveCam.camPosZ() * 100.0) / 100.0);
            out.addProperty("lodFocalGain", Math.round(liveCam.lodFocalGain() * 1000.0) / 1000.0);
        }
        out.addProperty("pipelineState", pState.name());
        out.addProperty("shaderRecompileCount", framePipeline.shaderRecompileCount());
        out.addProperty("reloadAttemptCount", framePipeline.reloadAttemptCount());
        out.addProperty("terrainPendingCount", terrainPending);
        if (framePipeline != null) {
            var sched = framePipeline.streamDriver().scheduler();
            out.addProperty("terrainQueuedCount", terrainCoordinator.queuedCount());
            out.addProperty("terrainInFlightCount", terrainCoordinator.currentEpochInFlightCount());
            out.addProperty("terrainPendingUploadCount", terrainCoordinator.pendingUploadCount());
            out.addProperty("terrainDirtyCount", sched.residency().dirtyCount());
            out.addProperty("terrainHighPrioDirtyCount", sched.residency().highPrioDirtyCount());
            out.addProperty("horizonNearPending", framePipeline.isHorizonNearPending());
            out.addProperty(
                    "unlitLoadedColumnsCount",
                    framePipeline.streamDriver().unlitLoadedColumnCount());
            out.addProperty("pressureEvictedCount", sched.residency().pressureEvictedCount());
            out.addProperty(
                    "lod0PressureEvictionCount",
                    framePipeline.gpuSession().lod0PressureEvictionCount());
            out.addProperty(
                    "pausedAdmissionRejectCount",
                    framePipeline.gpuSession().pausedAdmissionRejectCount());
            out.addProperty("arenaPaused", framePipeline.gpuSession().isArenaAdmissionPaused());
            out.addProperty(
                    "arenaMaxPoolUtil", framePipeline.gpuSession().maxArenaPoolUtilization());
            out.addProperty(
                    "voxelPoolUtilPct", framePipeline.gpuSession().voxelPoolUtilizationPct());
            out.addProperty(
                    "generalPoolUtilPct", framePipeline.gpuSession().generalPoolUtilizationPct());
            out.addProperty(
                    "lightGridPoolUtilPct",
                    framePipeline.gpuSession().lightGridPoolUtilizationPct());
            out.addProperty(
                    "policyMaxActiveLod",
                    framePipeline.gpuSession().lodPolicyTable().maxActiveLod());
            out.addProperty("sprintFovRingChurn", framePipeline.gpuSession().sprintFovChurnCount());
            out.addProperty("arenaPools", framePipeline.gpuSession().arenaPoolSummary());
            if (liveCam != null) {
                out.add(
                        "stream1LodAudit",
                        buildStream1AuditJson(
                                liveCam.camPosX(), liveCam.camPosY(), liveCam.camPosZ()));
            }
            out.addProperty("uploadFailedCount", framePipeline.gpuSession().failedUploadCount());
            out.addProperty("frameIndex", framePipeline.frameIndex());
        }
        out.addProperty("vanillaChunksCompiling", vanillaPending);
        out.addProperty("steadyFrames", steadyCoordinator.consecutiveSteadyFrames());
        out.addProperty("vvlErrorCount", vvlTracker.voxelCErrorCount());
        out.addProperty("vvlVoxelCErrorCount", vvlTracker.voxelCErrorCount());
        out.addProperty("externalHostWarningCount", vvlTracker.externalHostWarningCount());
        out.addProperty("debugUtilsNamingActive", vvlTracker.isDebugUtilsNamingAvailable());
        out.add(
                "recentVvlErrors",
                AutomationActionDispatcher.toJsonArray(vvlTracker.recentErrors()));
        out.add(
                "externalHostWarnings",
                AutomationActionDispatcher.toJsonArray(vvlTracker.recentExternalHostWarnings()));
        out.addProperty("javaBuildStamp", bootConfig.javaBuildStamp());
        out.addProperty("activeWorldName", cachedActiveWorldName);
        out.addProperty("boundPort", instanceDiscovery.boundPort());
        out.addProperty("pid", ProcessHandle.current().pid());
        out.addProperty("startedAtEpochMs", instanceDiscovery.startedAtEpochMs());
        out.addProperty("autotestPreset", bootConfig.autotestPreset());
        out.addProperty(
                "worldSeed",
                bootConfig.isFlatPreset() ? 0L : AutoTestWorldCreator.TERRAIN_WORLD_SEED);
        out.addProperty("vvlEnabled", isVvlLayerEnabled());
        out.addProperty(
                "debugAllocatorEnabled", Boolean.getBoolean("org.lwjgl.util.DebugAllocator"));
        out.addProperty("syncValEnabled", Boolean.getBoolean("voxelc.syncVal"));
        out.addProperty("enableVsync", cachedEnableVsync);
        int pendingFps = pendingFramerateLimit.get();
        out.addProperty("maxFps", pendingFps > 0 ? pendingFps : cachedMaxFps);
        out.addProperty("idleThrottleEnabled", idleThrottle.isEnabled());
        out.addProperty("idleThrottled", idleThrottle.isThrottled());
        out.addProperty("idleThrottleFps", idleThrottle.idleFps());
        out.addProperty("idleThrottleDelayMs", idleThrottle.idleDelayMs());
        out.addProperty(
                "renderDistance",
                mc != null && mc.options != null ? mc.options.renderDistance().get() : 12);
        if (!bootConfig.e2aNonce().isEmpty()) {
            out.addProperty("e2aNonce", bootConfig.e2aNonce());
        }
        out.addProperty("busy", actionDispatcher != null && actionDispatcher.isBusy());
        out.addProperty(
                "activeAction",
                actionDispatcher != null ? actionDispatcher.activeActionName() : "");
        out.add("hostTelemetry", buildHostTelemetryJson(mc));
        return out.toString();
    }

    private JsonObject buildStream1AuditJson(double camX, double camY, double camZ) {
        int[] near = new int[Stream1LodClassAudit.CLASS_COUNT];
        int[] far = new int[Stream1LodClassAudit.CLASS_COUNT];
        framePipeline.gpuSession().collectStream1Audit(camX, camY, camZ, near, far);
        int totalNear = 0;
        int totalFar = 0;
        JsonArray nearArr = new JsonArray(Stream1LodClassAudit.CLASS_COUNT);
        JsonArray farArr = new JsonArray(Stream1LodClassAudit.CLASS_COUNT);
        for (int c = 0; c < Stream1LodClassAudit.CLASS_COUNT; c++) {
            totalNear += near[c];
            totalFar += far[c];
            nearArr.add(near[c]);
            farArr.add(far[c]);
        }
        JsonObject audit = new JsonObject();
        audit.addProperty("thresholdMeters", Stream1LodClassAudit.FAR_DISTANCE_METERS);
        audit.addProperty("leavesShell0Near", near[GeneralQuadLayout.CUTOUT_LOD_SHELL_0]);
        audit.addProperty("leavesShell0Far", far[GeneralQuadLayout.CUTOUT_LOD_SHELL_0]);
        audit.addProperty("totalNear", totalNear);
        audit.addProperty("totalFar", totalFar);
        audit.add("nearByClass", nearArr);
        audit.add("farByClass", farArr);
        return audit;
    }

    private JsonObject buildHostTelemetryJson(Minecraft mc) {
        JsonObject host = new JsonObject();
        host.addProperty("timestampNanos", System.nanoTime());
        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        host.addProperty("liveThreadCount", tmx.getThreadCount());
        long allocBytes = 0L;
        long voxelcClientAllocBytes = 0L;
        if (tmx instanceof com.sun.management.ThreadMXBean sunTmx
                && sunTmx.isThreadAllocatedMemorySupported()) {
            long[] ids = tmx.getAllThreadIds();
            long[] perThread = sunTmx.getThreadAllocatedBytes(ids);
            ThreadInfo[] infos = tmx.getThreadInfo(ids, 0);
            for (int i = 0; i < perThread.length; i++) {
                long b = perThread[i];
                if (b > 0L) {
                    allocBytes += b;
                    String name =
                            (infos != null && i < infos.length && infos[i] != null)
                                    ? infos[i].getThreadName()
                                    : null;
                    if (name != null
                            && ("Render thread".equals(name) || name.startsWith("voxelc-"))) {
                        voxelcClientAllocBytes += b;
                    }
                }
            }
        }
        host.addProperty("totalAllocatedBytes", allocBytes);
        host.addProperty("voxelcClientAllocatedBytes", voxelcClientAllocBytes);
        StwGcTelemetryTracker.Snapshot gcSnap = stwGcTracker.snapshot(32);
        host.addProperty("gcName", gcSnap.stwCollectorNames());
        host.addProperty("excludedConcurrentGcName", gcSnap.excludedConcurrentNames());
        host.addProperty("gcCollectionCount", gcSnap.stwCollectionCount());
        host.addProperty("gcCollectionTimeMs", gcSnap.stwCollectionTimeMs());
        host.addProperty("stwGcCollectionCount", gcSnap.stwCollectionCount());
        host.addProperty("stwGcCollectionTimeMs", gcSnap.stwCollectionTimeMs());
        JsonArray stwEvents = new JsonArray(gcSnap.recentPackedSlots().length);
        for (long packed : gcSnap.recentPackedSlots()) {
            JsonObject ev = new JsonObject();
            ev.addProperty("frameIndex", StwGcTelemetryTracker.unpackFrameIndex(packed));
            ev.addProperty("durationMs", StwGcTelemetryTracker.unpackDurationMs(packed));
            ev.addProperty("deltaCount", StwGcTelemetryTracker.unpackDeltaCount(packed));
            stwEvents.add(ev);
        }
        host.add("stwGcRecentEvents", stwEvents);
        host.addProperty("vramUsedBytes", cachedVmaAllocatedBytes);
        var disk = framePipeline.vclodDiskCache();
        host.addProperty("vclodBytesWritten", disk.totalBytesWritten());
        host.addProperty("vclodBytesGenerated", disk.totalBytesGenerated());
        host.addProperty("vclodDiskWrites", disk.totalDiskWrites());
        host.addProperty("vclodDirtyRegions", disk.pendingDirtyRegionCount());
        host.addProperty("vclodCoarsenBlockingPages", disk.pendingCoarsenBlockingPageCount());
        host.addProperty("horizonColumnCount", framePipeline.gpuSession().horizonActiveNodeCount());
        host.addProperty("horizonHoleCount", cachedHorizonHoleCount);
        host.addProperty("horizonPendingNearCount", cachedHorizonPendingNearCount);
        host.addProperty("horizonOverdueLod1Count", cachedHorizonOverdueLod1Count);
        host.addProperty("residentSections", framePipeline.residentSections());
        return host;
    }

    @Override
    public CompletableFuture<String> executeAsync(
            String action, String requestJson, long timeoutMs) {
        if (closed) {
            return NO_OP_FUTURE;
        }
        e2aWatchdog.touchActivity();
        idleThrottle.touchActivity();
        return actionDispatcher.dispatch(action, requestJson, timeoutMs);
    }

    int defaultTestbenchOriginY() {
        boolean isFlat =
                bootConfig.isFlatPreset()
                        || AutomationBootConfig.AUTOTEST_FLAT_WORLD_NAME.equals(
                                cachedActiveWorldName);
        return AutoTestWorldCreator.defaultTestbenchOriginY(isFlat);
    }

    IdleFpsThrottle idleThrottleForTesting() {
        return idleThrottle;
    }

    InstanceDiscoveryManager instanceDiscovery() {
        return instanceDiscovery;
    }

    ShaderPipelineManager shaderManager() {
        return shaderManager;
    }

    int currentTerrainPendingCount() {
        return terrainPendingCount();
    }

    boolean isTerrainReadyForTakeover() {
        return framePipeline.isTerrainReadyForTakeover();
    }

    boolean isStreamingFrozen() {
        return controlController.streamingFreezeState().isFrozen();
    }

    FlightRecorder flightRecorder() {
        return flightRecorder;
    }

    String activeWorldName() {
        return cachedActiveWorldName;
    }

    Path flightsDir() {
        Path base = gameDir != null ? gameDir : Path.of(".");
        return base.resolve("voxelc-automation").resolve("flights");
    }

    String stopFlightRecording() {
        try {
            return flightRecorder.stop(flightsDir());
        } catch (java.io.IOException ex) {
            return "Failed stopping flight recording: " + ex.getMessage();
        }
    }

    String listFlightRecordings() {
        try {
            return "Flights: " + FlightRecorder.list(flightsDir());
        } catch (java.io.IOException ex) {
            return "Failed listing flights: " + ex.getMessage();
        }
    }

    ShaderReloadPrecheck buildReloadPrecheck() {
        Minecraft mc = safeMinecraft();
        if (mc != null && mc.isSameThread()) {
            refreshClientSnapshot(mc);
        }
        return new ShaderReloadPrecheck(
                mc == null || cachedWorldLoaded,
                cachedBlockingScreenClass,
                hostClientPort.isWindowIconified(),
                controlController.viewMode().isEnabled());
    }

    void requestGracefulShutdown() {
        idleThrottle.reset();
        pendingFramerateLimit.set(-1);
        puppetController.unlockPose();
        Minecraft mc = safeMinecraft();
        instanceDiscovery.markShuttingDown();
        if (mc != null) {
            mc.execute(() -> {
                restoreSavedDisplayOptions(mc);
                mc.stop();
            });
        }
    }

    private void restoreSavedDisplayOptions(Minecraft mc) {
        if (mc == null || mc.options == null) {
            return;
        }
        int restoreRd = savedRenderDistance;
        Boolean restoreVsync = savedEnableVsync;
        Integer restoreMaxFps = savedFramerateLimit;
        InactivityFpsLimit restoreInactivity = savedInactivityFpsLimit;
        savedRenderDistance = -1;
        savedEnableVsync = null;
        savedFramerateLimit = null;
        savedInactivityFpsLimit = null;
        if (restoreRd > 0) {
            mc.options.renderDistance().set(restoreRd);
        }
        if (restoreVsync != null) {
            mc.options.enableVsync().set(restoreVsync);
        }
        if (restoreMaxFps != null) {
            mc.options.framerateLimit().set(restoreMaxFps);
        }
        if (restoreInactivity != null) {
            mc.options.inactivityFpsLimit().set(restoreInactivity);
        }
    }

    private void onIdleThrottleTargetChanged(int targetFps) {
        if (closed) {
            return;
        }
        pendingFramerateLimit.set(targetFps);
        cachedMaxFps = targetFps;
        Minecraft mc = safeMinecraft();
        if (mc != null) {
            if (mc.isSameThread()) {
                syncPendingFramerateOnRenderThread(mc);
            } else {
                mc.execute(() -> syncPendingFramerateOnRenderThread(mc));
            }
        }
    }

    private void syncPendingFramerateOnRenderThread(Minecraft mc) {
        if (closed || !perfDisplayOptionsApplied || mc == null || mc.options == null) {
            return;
        }
        int target = pendingFramerateLimit.get();
        if (target > 0) {
            mc.options.framerateLimit().set(target);
            cachedMaxFps = target;
            pendingFramerateLimit.compareAndSet(target, -1);
        }
    }

    private boolean isActionOrMotionActive() {
        return (actionDispatcher != null && actionDispatcher.isBusy())
                || puppetController.poseLockState().isMotionActive();
    }

    private boolean isShaderOrTerrainBusy() {
        return shaderManager.isReloadInFlight()
                || shaderManager.pendingShaderReload()
                || cachedVanillaChunksCompiling > 0
                || terrainPendingFastCheck() > 0;
    }

    private static boolean isVvlLayerEnabled() {
        String layers = System.getenv("VK_INSTANCE_LAYERS");
        return layers != null && layers.contains("VK_LAYER_KHRONOS_validation");
    }

    private static String currentHeldItemId(Minecraft mc) {
        if (mc == null || mc.player == null) {
            return "minecraft:air";
        }
        ItemStack stack = mc.player.getMainHandItem();
        return stack.isEmpty()
                ? "minecraft:air"
                : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    private int terrainPendingFastCheck() {
        int active =
                terrainCoordinator.queuedCount()
                        + terrainCoordinator.pendingUploadCount()
                        + terrainCoordinator.currentEpochInFlightCount();
        if (active > 0) {
            return active;
        }
        return (framePipeline != null && framePipeline.streamDriver().scheduler().hasInRangeDirty())
                ? 1
                : 0;
    }

    private int terrainPendingCount() {
        int schedulerDirty =
                framePipeline != null
                        ? framePipeline.streamDriver().scheduler().inRangeDirtyCount()
                        : 0;
        int horizonNear = (framePipeline != null && framePipeline.isHorizonNearPending()) ? 1 : 0;
        return terrainCoordinator.queuedCount()
                + terrainCoordinator.pendingUploadCount()
                + terrainCoordinator.currentEpochInFlightCount()
                + schedulerDirty
                + horizonNear;
    }

    private int vanillaChunksCompiling(Minecraft mc) {
        if (!controlController.viewMode().isEnabled()) {
            int pendingShortCircuit = framePipeline.pendingShortCircuitedVanillaSections();
            if (pendingShortCircuit > 0) {
                return pendingShortCircuit;
            }
            // After vanilla compile short-circuit ends or fallback allChanged() runs, give
            // LevelExtractor/SectionOcclusionGraph at least 6 frames to queue & upload sections.
            if (framePipeline.frameIndex() <= framePipeline.lastVanillaRedrawFrameIndex() + 6L) {
                return 1;
            }
        }
        if (mc == null || mc.level == null || mc.levelRenderer == null) {
            return 0;
        }
        SectionRenderDispatcher dispatcher = mc.levelRenderer.sectionRenderDispatcher();
        if (dispatcher != null) {
            int queue = dispatcher.getCompileQueueSize();
            if (queue > 0) {
                return queue;
            }
            if (!dispatcher.isQueueEmpty()) {
                return 1;
            }
        }
        if (!mc.levelRenderer.hasRenderedAllSections()) {
            return 1;
        }
        if (!controlController.viewMode().isEnabled()) {
            var visible = mc.levelRenderer.visibleSections();
            if (visible == null || (visible.isEmpty() && framePipeline.residentSections() > 0)) {
                return 1;
            }
            int uncompiled = 0;
            for (int i = 0; i < visible.size(); i++) {
                SectionRenderDispatcher.RenderSection sec = visible.get(i);
                if (sec != null && sec.getSectionMesh() == CompiledSectionMesh.UNCOMPILED) {
                    uncompiled++;
                }
            }
            if (uncompiled > 0) {
                return uncompiled;
            }
        }
        return 0;
    }

    private static boolean isCameraUnderSolidRoof(Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null) {
            return false;
        }
        BlockPos eyePos =
                BlockPos.containing(mc.player.getX(), mc.player.getEyeY(), mc.player.getZ());
        if (mc.level.canSeeSky(eyePos) || mc.level.getBrightness(LightLayer.SKY, eyePos) > 0) {
            return false;
        }
        int maxY = mc.level.getMaxY();
        BlockPos.MutableBlockPos cursor =
                new BlockPos.MutableBlockPos(eyePos.getX(), eyePos.getY() + 1, eyePos.getZ());
        for (int y = eyePos.getY() + 1; y < maxY; y++) {
            cursor.setY(y);
            if (!mc.level.getBlockState(cursor).isAir()) {
                return true;
            }
        }
        return false;
    }

    private static String resolveAnyScreenClass(Minecraft mc) {
        if (mc == null || mc.gui == null) {
            return null;
        }
        Screen screen = mc.gui.screen();
        return screen != null ? screen.getClass().getName() : null;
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

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            restoreTestbenchHorizon();
            freeCamController.disable();
            idleThrottle.reset();
            pendingFramerateLimit.set(-1);
            Minecraft mc = safeMinecraft();
            if (mc != null && mc.isSameThread()) {
                restoreSavedDisplayOptions(mc);
            }
            e2aWatchdog.close();
            puppetController.unlockPose();
            steadyCoordinator.close();
            instanceDiscovery.close();
            if (instanceLock != null) {
                instanceLock.close();
            }
            vvlTracker.close();
        }
    }
}
