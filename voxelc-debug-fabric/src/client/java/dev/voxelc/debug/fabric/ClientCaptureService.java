package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.decodeFloatArrayTopLeft;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.resolveCapturesRoot;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.toJsonArray;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.backend.vulkan.VanillaDepthTransferBridge;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.GpuFrameLifecycleHook;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.capture.ImageRoiAndGridComposer;
import dev.voxelc.debug.core.capture.PassArtifactDecoder;
import dev.voxelc.debug.core.capture.TemporalBurstRecorder;
import dev.voxelc.debug.core.capture.VisualDiffOracle;
import dev.voxelc.debug.core.probe.ProbeSpec;
import dev.voxelc.debug.core.probe.TemporalOscilloscope;
import dev.voxelc.debug.fabric.xray.ClientPixelXRayService;
import dev.voxelc.debug.fabric.xray.PixelXRayJsonFormatter;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import javax.imageio.ImageIO;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Orchestrates cold-path frame captures ({@code SUMMARY} / {@code STAGE_STRIP} / {@code RAW_SLICE})
 * and dual-oracle visual/depth comparisons ({@code golden} / {@code vanilla}) with {@link
 * SteadyFrameCoordinator} dual-queue convergence and bounded scratch ring retention.
 */
public final class ClientCaptureService {

    /**
     * Shared daemon virtual-thread executor for blocking PNG/ZIP/JSON artifact I/O (avoids
     * ForkJoinPool starvation).
     */
    static final Executor IO_EXECUTOR =
            Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("voxelc-debug-io-", 0).factory());

    private final VoxelCControlController controlController;
    private final ClientFramePipeline framePipeline;
    private final SteadyFrameCoordinator steadyCoordinator;
    private final VvlErrorTracker vvlTracker;
    private final CaptureDirectoryManager captureDirectoryManager;
    private final GoldenBaselineStore goldenStore;
    private final ClientDebugViewExporter debugViewExporter;
    private final ClientPassProfiler passProfiler;
    private final ClientVanillaReferenceCapturer vanillaCapturer;
    private final ClientWatchService watchService;
    private volatile ClientDiagnosticBundleService diagnosticBundleService;
    private volatile Supplier<ClientPixelXRayService> xraySupplier;
    private final Path capturesRoot;
    private final boolean syncValCaptureDisabled =
            Boolean.getBoolean("voxelc.syncVal.captureDisabled");
    private volatile FrameCaptureCoordinator captureCoordinator;
    private volatile ViewportSizing lastSizing;
    private volatile ComputeOutputTarget lastTarget;
    private volatile boolean lastUploadedThisFrame;
    private volatile ProbeSpec pendingTriggerSpec;
    private volatile boolean triggerFired;
    private volatile ClientAutomationController activeProbeHost;

    public ClientCaptureService(
            Path gameDir,
            VoxelCControlController controlController,
            ClientFramePipeline framePipeline,
            SteadyFrameCoordinator steadyCoordinator,
            VvlErrorTracker vvlTracker) {
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.steadyCoordinator = Objects.requireNonNull(steadyCoordinator, "steadyCoordinator");
        this.vvlTracker = Objects.requireNonNull(vvlTracker, "vvlTracker");
        Path base = gameDir != null ? gameDir : Path.of(".");
        this.capturesRoot = resolveCapturesRoot(base);
        this.captureDirectoryManager = new CaptureDirectoryManager(this.capturesRoot);
        this.goldenStore =
                new GoldenBaselineStore(base.resolve("voxelc-automation").resolve("goldens"));
        this.debugViewExporter =
                new ClientDebugViewExporter(
                        this.controlController,
                        this.steadyCoordinator,
                        this.captureDirectoryManager,
                        this.vvlTracker,
                        () -> this.captureCoordinator);
        this.passProfiler = new ClientPassProfiler(this.vvlTracker, () -> this.captureCoordinator);
        this.vanillaCapturer =
                new ClientVanillaReferenceCapturer(this.controlController, this.steadyCoordinator);
        this.watchService =
                new ClientWatchService(
                        this.controlController,
                        this.framePipeline,
                        this.captureDirectoryManager,
                        () -> this.captureCoordinator);
        this.framePipeline
                .gpuSession()
                .setFrameLifecycleHook(
                        new GpuFrameLifecycleHook() {
                            @Override
                            public void onGpuInitialized(VmaVulkanRuntime runtime) {
                                if (runtime != null) {
                                    vvlTracker.attachDebugMessengerIfSupported(runtime.device());
                                    if (!syncValCaptureDisabled && captureCoordinator == null) {
                                        captureCoordinator =
                                                FrameCaptureCoordinator.forVmaAllocator(
                                                        runtime.allocatorHandle());
                                        watchService.onGpuInitialized(captureCoordinator);
                                    }
                                }
                            }

                            @Override
                            public void onBeforeWorldFrame(
                                    long frameIndex,
                                    VkCommandBuffer cmd,
                                    VmaVulkanRuntime runtime,
                                    ViewportSizing sizing,
                                    ComputeOutputTarget target) {
                                lastSizing = sizing;
                                lastTarget = target;
                                FrameCaptureCoordinator c = captureCoordinator;
                                if (c != null) {
                                    c.pollCompleted(frameIndex);
                                    c.beginWorldFrame(
                                            frameIndex,
                                            cmd,
                                            runtime,
                                            sizing,
                                            target,
                                            ClientCaptureService.this::snapshotBurstTelemetry);
                                }
                            }

                            @Override
                            public void onAfterWorldFrame(
                                    long frameIndex, VmaVulkanRuntime runtime) {
                                FrameCaptureCoordinator c = captureCoordinator;
                                if (c != null) {
                                    c.endWorldFrame(frameIndex, runtime);
                                }
                            }

                            @Override
                            public void onBeforeHandSubFrame(
                                    long frameIndex,
                                    VkCommandBuffer cmd,
                                    VmaVulkanRuntime runtime,
                                    ViewportSizing sizing,
                                    ComputeOutputTarget target) {
                                FrameCaptureCoordinator c = captureCoordinator;
                                if (c != null) {
                                    c.beginHandSubFrame(frameIndex, cmd, runtime, sizing, target);
                                }
                            }

                            @Override
                            public void onAfterHandSubFrame(
                                    long frameIndex, VmaVulkanRuntime runtime) {
                                FrameCaptureCoordinator c = captureCoordinator;
                                if (c != null) {
                                    c.endHandSubFrame(frameIndex, runtime);
                                }
                            }

                            @Override
                            public void close() {
                                FrameCaptureCoordinator c = captureCoordinator;
                                captureCoordinator = null;
                                if (c != null) {
                                    c.close();
                                }
                            }
                        });
    }

    public CaptureDirectoryManager directoryManager() {
        return captureDirectoryManager;
    }

    public GoldenBaselineStore goldenStore() {
        return goldenStore;
    }

    /**
     * Returns the live {@link FrameCaptureCoordinator}, or {@code null} before GPU initialization.
     */
    public FrameCaptureCoordinator captureCoordinator() {
        return captureCoordinator;
    }

    /**
     * Wires optional live status and X-ray collaborators for {@code diagnose} and {@code compare
     * --auto-xray}.
     */
    void setDiagnosticCollaborators(
            Supplier<String> statusJsonSupplier, Supplier<ClientPixelXRayService> xraySupplier) {
        this.xraySupplier = xraySupplier;
        this.diagnosticBundleService =
                new ClientDiagnosticBundleService(
                        statusJsonSupplier,
                        passProfiler,
                        captureDirectoryManager,
                        vvlTracker,
                        () -> this.captureCoordinator,
                        xraySupplier);
    }

    void setAutomationHost(ClientAutomationController host) {
        this.watchService.setAutomationHost(host);
    }

    /**
     * Dispatches pass capture, DebugView export, sub-pass GPU profiling, diagnose, watch, or
     * comparison.
     */
    public CompletableFuture<String> handleCaptureRun(JsonObject req) {
        String mode =
                req.has("mode") && !req.get("mode").isJsonNull()
                        ? req.get("mode").getAsString()
                        : "capture";
        if ("watch".equalsIgnoreCase(mode)) {
            return watchService.handleWatch(req);
        }
        if ("compare".equalsIgnoreCase(mode) || req.has("oracle")) {
            return runCompare(req);
        }
        if ("views".equalsIgnoreCase(mode) || req.has("view") || req.has("views")) {
            return debugViewExporter.exportViews(req);
        }
        if ("profile-passes".equalsIgnoreCase(mode) || "profile_passes".equalsIgnoreCase(mode)) {
            return passProfiler.runPassProfile(req);
        }
        if ("diagnose".equalsIgnoreCase(mode)) {
            ClientDiagnosticBundleService diag = this.diagnosticBundleService;
            return diag != null
                    ? diag.runDiagnose(req)
                    : CompletableFuture.completedFuture(
                            errorJson("DIAGNOSE_UNAVAILABLE", "Diagnostic service not wired"));
        }
        return runPassCapture(req);
    }

    /**
     * Executes an async N+3 pass capture and writes decoded PNG/JSON artifacts off the render
     * thread.
     */
    public CompletableFuture<String> runPassCapture(JsonObject req) {
        if (syncValCaptureDisabled) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "SYNCVAL_CAPTURE_DISABLED",
                            "Frame capture is disabled under runClientSyncVal so readback barriers never mask engine races"));
        }
        FrameCaptureCoordinator coordinator = this.captureCoordinator;
        if (coordinator == null) {
            return CompletableFuture.completedFuture(
                    errorJson("GPU_SESSION_NOT_READY", "GpuRenderSession is not initialized yet"));
        }
        CaptureRequest captureReq;
        ImageRoiAndGridComposer.RoiRect roi;
        try {
            captureReq = parseCaptureRequest(req);
            roi =
                    (req.has("roi")
                                    && !req.get("roi").isJsonNull()
                                    && !req.get("roi").getAsString().isBlank())
                            ? ImageRoiAndGridComposer.RoiRect.parse(req.get("roi").getAsString())
                            : null;
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(
                    errorJson("INVALID_CAPTURE_REQUEST", ex.getMessage()));
        }
        int zoom = req.has("zoom") ? req.get("zoom").getAsInt() : 0;
        boolean withRuler = req.has("ruler") && req.get("ruler").getAsBoolean();

        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        boolean awaitSteady = !req.has("awaitSteady") || req.get("awaitSteady").getAsBoolean();
        int minFrames =
                req.has("minSteadyFrames")
                        ? Math.max(1, req.get("minSteadyFrames").getAsInt())
                        : SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;

        boolean frozen = controlController.streamingFreezeState().isFrozen();
        CompletableFuture<Void> readyFuture =
                awaitSteady
                        ? steadyCoordinator
                                .awaitSteadyFrame(minFrames, false, frozen)
                                .thenAccept(outcome -> {
                                    if (!outcome.ok()) {
                                        throw new IllegalStateException(
                                                "Steady frame wait failed: " + outcome.error());
                                    }
                                })
                        : CompletableFuture.completedFuture(null);

        return readyFuture
                .thenCompose(_ -> coordinator.armCapture(captureReq))
                .thenApplyAsync(
                        snapshot ->
                                writeCaptureResponse(snapshot, roi, zoom, withRuler, vvlCheckpoint),
                        IO_EXECUTOR)
                .exceptionally(ex -> errorJson("CAPTURE_FAILED", unwrapMessage(ex)));
    }

    /**
     * Executes a {@code golden}, {@code save-golden}, or {@code vanilla} visual/depth diff
     * comparison.
     */
    public CompletableFuture<String> runCompare(JsonObject req) {
        FrameCaptureCoordinator coordinator = this.captureCoordinator;
        if (coordinator == null) {
            return CompletableFuture.completedFuture(
                    errorJson("GPU_SESSION_NOT_READY", "GpuRenderSession is not initialized yet"));
        }
        String oracle =
                req.has("oracle")
                        ? req.get("oracle").getAsString().toLowerCase(Locale.ROOT)
                        : "golden";
        String name = req.has("name") ? req.get("name").getAsString() : "default";
        boolean includeHand =
                req.has("includeHand")
                        ? req.get("includeHand").getAsBoolean()
                        : "vanilla".equals(oracle);
        boolean autoXRay =
                (!req.has("autoXRay") || req.get("autoXRay").getAsBoolean())
                        && !"save-golden".equals(oracle)
                        && !"save_golden".equals(oracle);
        int minFrames =
                req.has("minSteadyFrames")
                        ? Math.max(1, req.get("minSteadyFrames").getAsInt())
                        : SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;

        boolean settleSteady =
                !"none"
                        .equalsIgnoreCase(
                                req.has("settle") && !req.get("settle").isJsonNull()
                                        ? req.get("settle").getAsString().trim()
                                        : "steady");
        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();

        boolean frozen = controlController.streamingFreezeState().isFrozen();
        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> readyFuture =
                settleSteady
                        ? steadyCoordinator.awaitSteadyFrame(minFrames, false, frozen)
                        : CompletableFuture.completedFuture(
                                new SteadyFrameCoordinator.SteadyFrameOutcome(
                                        true, framePipeline.frameIndex(), 0, ""));
        return readyFuture
                .thenCompose(outcome -> {
                    if (!outcome.ok()) {
                        return CompletableFuture.failedFuture(
                                new IllegalStateException(
                                        "Steady frame convergence failed: " + outcome.error()));
                    }
                    return coordinator.armCapture(
                            CaptureRequest.summary("compare_" + oracle + "_" + name, includeHand));
                })
                .thenComposeAsync(
                        snapshot -> {
                            if (!"vanilla".equals(oracle)) {
                                return finishCompareAsync(
                                        oracle,
                                        name,
                                        includeHand,
                                        autoXRay,
                                        false,
                                        snapshot,
                                        null,
                                        vvlCheckpoint);
                            }
                            return vanillaCapturer
                                    .captureLiveVanillaColorReferenceAsync(minFrames)
                                    .thenComposeAsync(
                                            vanillaRefImg ->
                                                    finishCompareAsync(
                                                            oracle,
                                                            name,
                                                            includeHand,
                                                            autoXRay,
                                                            true,
                                                            snapshot,
                                                            vanillaRefImg,
                                                            vvlCheckpoint),
                                            IO_EXECUTOR);
                        },
                        IO_EXECUTOR)
                .exceptionally(ex -> errorJson("COMPARE_FAILED", unwrapMessage(ex)));
    }

    private String writeCaptureResponse(
            CaptureSnapshot snapshot,
            ImageRoiAndGridComposer.RoiRect roi,
            int zoom,
            boolean withRuler,
            int vvlCheckpoint) {
        try {
            PassArtifactDecoder.ArtifactManifest manifest =
                    FrameCaptureCoordinator.writeArtifactsToDirectory(
                            snapshot, captureDirectoryManager);
            List<Path> written = new ArrayList<>(manifest.writtenFiles());
            Path roiPath = null;
            Path ruledPath = null;
            BufferedImage composited =
                    (roi != null || withRuler)
                            ? PassArtifactDecoder.decodeCompositedColorImage(
                                    snapshot, snapshot.handCaptured())
                            : null;
            if (composited != null && roi != null) {
                BufferedImage crop =
                        ImageRoiAndGridComposer.cropAndZoom(composited, roi, zoom, true, true);
                roiPath = manifest.outputDir().resolve("roi_crop.png");
                ImageIO.write(crop, "png", roiPath.toFile());
                written.add(roiPath);
            }
            if (composited != null && withRuler) {
                BufferedImage ruled = ImageRoiAndGridComposer.addCoordinateRuler(composited, 0);
                ruledPath = manifest.outputDir().resolve("4_after_translucent_ruled.png");
                ImageIO.write(ruled, "png", ruledPath.toFile());
                written.add(ruledPath);
            }
            vvlTracker.pollLogFile();
            List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);
            JsonObject out = new JsonObject();
            out.addProperty("ok", newVvl.isEmpty());
            out.addProperty("preset", snapshot.preset().name());
            out.addProperty("label", snapshot.label());
            out.addProperty("captureFrameIndex", snapshot.captureFrameIndex());
            out.addProperty("width", snapshot.width());
            out.addProperty("height", snapshot.height());
            out.addProperty("phase2Executed", snapshot.phase2Executed());
            out.addProperty("handCaptured", snapshot.handCaptured());
            out.addProperty("outputDir", manifest.outputDir().toString());
            if (roiPath != null) {
                out.addProperty("roiCropPath", roiPath.toString());
            }
            if (ruledPath != null) {
                out.addProperty("ruledImagePath", ruledPath.toString());
            }
            JsonArray files = new JsonArray();
            for (Path p : written) {
                files.add(p.toString());
            }
            out.add("writtenFiles", files);
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        } catch (IOException ex) {
            return errorJson("CAPTURE_IO_ERROR", ex.getMessage());
        }
    }

    private CompletableFuture<String> finishCompareAsync(
            String oracle,
            String name,
            boolean includeHand,
            boolean autoXRay,
            boolean switchedModeForVanilla,
            CaptureSnapshot candidateSnap,
            BufferedImage liveVanillaColor,
            int vvlCheckpoint) {
        try {
            BufferedImage candColor =
                    PassArtifactDecoder.decodeCompositedColorImage(candidateSnap, includeHand);
            if (candColor == null) {
                return CompletableFuture.completedFuture(
                        errorJson("CANDIDATE_IMAGE_MISSING", "Candidate color capture was empty"));
            }
            byte[] depthBytes = candidateSnap.stageDepth(CaptureStage.AFTER_TRANSLUCENT);
            if (depthBytes == null && includeHand) {
                depthBytes = candidateSnap.stageDepth(CaptureStage.AFTER_HAND);
            }
            float[] candDepth =
                    decodeFloatArrayTopLeft(
                            depthBytes, candidateSnap.width(), candidateSnap.height());

            if ("save-golden".equals(oracle) || "save_golden".equals(oracle)) {
                Path savedDir = goldenStore.save(name, candColor, candDepth);
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("oracle", "save-golden");
                out.addProperty("name", name);
                out.addProperty("goldenDir", savedDir.toString());
                out.addProperty("hasDepth", candDepth != null);
                return CompletableFuture.completedFuture(out.toString());
            }

            BufferedImage refColor;
            float[] refDepth;
            String refLabel;
            String depthFallbackReason = "";

            if ("golden".equals(oracle)) {
                GoldenBaselineStore.GoldenBaseline golden = goldenStore.load(name);
                if (golden == null) {
                    return CompletableFuture.completedFuture(
                            errorJson(
                                    "GOLDEN_NOT_FOUND",
                                    "No saved golden baseline named '" + name + "'"));
                }
                refColor = golden.color();
                refDepth = golden.depth();
                refLabel = "Golden:" + golden.name();
                if (refDepth == null) {
                    depthFallbackReason = "Saved golden baseline '" + name + "' has no depth.bin";
                }
            } else if ("vanilla".equals(oracle)) {
                VanillaDepthTransferBridge.DepthTransferAvailability probe =
                        vanillaCapturer.probeLiveVanillaDepth();
                refLabel = "Vanilla";
                depthFallbackReason = probe.available() ? "" : probe.fallbackReason();
                byte[] seedColorBytes = candidateSnap.stageColor(CaptureStage.AFTER_SEED);
                if (liveVanillaColor != null) {
                    refColor = liveVanillaColor;
                    refDepth = null;
                    depthFallbackReason =
                            "Live pure-Vanilla color reference captured via Screenshot.takeScreenshot (OFF mode)";
                } else if (seedColorBytes != null && probe.available()) {
                    refColor =
                            PassArtifactDecoder.decodeColorImage(
                                    seedColorBytes,
                                    candidateSnap.width(),
                                    candidateSnap.height(),
                                    candidateSnap.colorPrecision());
                    refDepth =
                            decodeFloatArrayTopLeft(
                                    candidateSnap.stageDepth(CaptureStage.AFTER_SEED),
                                    candidateSnap.width(),
                                    candidateSnap.height());
                } else {
                    GoldenBaselineStore.GoldenBaseline vanillaRef =
                            goldenStore.load("vanilla_" + name);
                    if (vanillaRef == null) {
                        return CompletableFuture.completedFuture(
                                errorJson(
                                        "VANILLA_REFERENCE_UNAVAILABLE",
                                        "Vanilla comparison requires live Minecraft RenderTarget, SEED_VANILLA_SOLID, or saved vanilla_"
                                                + name
                                                + " reference ("
                                                + depthFallbackReason
                                                + ")"));
                    }
                    refColor = vanillaRef.color();
                    refDepth = probe.available() ? vanillaRef.depth() : null;
                }
            } else {
                return CompletableFuture.completedFuture(
                        errorJson(
                                "UNKNOWN_ORACLE",
                                "Unsupported oracle: "
                                        + oracle
                                        + " (expected golden|save-golden|vanilla)"));
            }

            VisualDiffOracle.DiffInput diffInput =
                    new VisualDiffOracle.DiffInput(
                            candColor,
                            refColor,
                            candDepth,
                            refDepth,
                            "VoxelC",
                            refLabel,
                            8,
                            0.002f,
                            5,
                            depthFallbackReason);
            VisualDiffOracle.DiffReport report = VisualDiffOracle.compare(diffInput);

            CompletableFuture<Map<Integer, String>> xrayFuture =
                    collectTopClusterXRayAsync(autoXRay, switchedModeForVanilla, report);
            return xrayFuture.thenApplyAsync(
                    clusterXRayMap ->
                            writeCompareArtifacts(
                                    oracle, name, diffInput, report, clusterXRayMap, vvlCheckpoint),
                    IO_EXECUTOR);
        } catch (IOException | IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(errorJson("COMPARE_FAILED", ex.getMessage()));
        }
    }

    private CompletableFuture<Map<Integer, String>> collectTopClusterXRayAsync(
            boolean autoXRay, boolean switchedModeForVanilla, VisualDiffOracle.DiffReport report) {
        ClientPixelXRayService xray = xraySupplier != null ? xraySupplier.get() : null;
        if (!autoXRay || xray == null || report.topClusters().isEmpty()) {
            return CompletableFuture.completedFuture(Map.of());
        }
        int limit = Math.min(2, report.topClusters().size());
        Map<Integer, String> results = new LinkedHashMap<>();
        CompletableFuture<Void> ready =
                switchedModeForVanilla
                        ? steadyCoordinator.awaitSteadyFrame(2, false).thenAccept(_ -> {})
                        : CompletableFuture.completedFuture(null);
        for (int i = 0; i < limit; i++) {
            VisualDiffOracle.AnomalyCluster c = report.topClusters().get(i);
            ready =
                    ready.thenComposeAsync(
                                    _ -> {
                                        JsonObject req = new JsonObject();
                                        req.addProperty("x", c.centroidX());
                                        req.addProperty("y", c.centroidY());
                                        return xray.handleInspectPixel(req).exceptionally(_ -> "");
                                    })
                            .thenAccept(json -> {
                                String compact =
                                        PixelXRayJsonFormatter.extractCompactSummaryJson(json);
                                if (compact != null) {
                                    results.put(c.rank(), compact);
                                }
                            });
        }
        return ready.thenApply(_ -> Map.copyOf(results));
    }

    private String writeCompareArtifacts(
            String oracle,
            String name,
            VisualDiffOracle.DiffInput diffInput,
            VisualDiffOracle.DiffReport report,
            Map<Integer, String> clusterXRayMap,
            int vvlCheckpoint) {
        try {
            Path outDir =
                    captureDirectoryManager.allocateCaptureDirectory(
                            "compare_" + oracle + "_" + name);
            VisualDiffOracle.DiffArtifactFiles files =
                    VisualDiffOracle.writeArtifacts(diffInput, report, outDir, clusterXRayMap);

            vvlTracker.pollLogFile();
            List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);

            JsonObject out = new JsonObject();
            out.addProperty("ok", newVvl.isEmpty());
            out.addProperty("oracle", oracle);
            out.addProperty("name", name);
            out.addProperty("outputDir", outDir.toString());
            out.addProperty("composite2x2Path", files.composite2x2Path().toString());
            out.addProperty("signedDiffPath", files.signedDiffPath().toString());
            out.addProperty("llmOverviewPath", files.llmOverviewPath().toString());
            out.addProperty("reportJsonPath", files.reportJsonPath().toString());
            JsonArray crops = new JsonArray();
            for (Path crop : files.zoomedCropPaths()) {
                crops.add(crop.toString());
            }
            out.add("zoomedCropPaths", crops);
            out.addProperty("psnrDb", Double.isFinite(report.psnrDb()) ? report.psnrDb() : 99.99);
            out.addProperty("mae", report.mae());
            out.addProperty("meanSignedLumaDelta", report.meanSignedLumaDelta());
            out.addProperty("brighterPixels", report.brighterPixels());
            out.addProperty("darkerPixels", report.darkerPixels());
            out.addProperty("mismatchedColorPixels", report.mismatchedColorPixels());
            out.addProperty("depthDiffAvailable", report.depthDiffAvailable());
            out.addProperty("depthFallbackReason", report.depthFallbackReason());
            out.addProperty("mismatchedDepthPixels", report.mismatchedDepthPixels());
            out.addProperty("depthInversionPixels", report.depthInversionPixels());
            out.addProperty("clusterCount", report.topClusters().size());
            out.addProperty("autoXRayClusterCount", clusterXRayMap.size());
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        } catch (IOException ex) {
            return errorJson("COMPARE_FAILED", ex.getMessage());
        }
    }

    void recordFrameUploadFlag(boolean uploadedThisFrame) {
        this.lastUploadedThisFrame = uploadedThisFrame;
    }

    /** Executes optional frame-indexed {@code triggerAction} during an active temporal probe. */
    void onProbeRenderFrame(Minecraft mc, ClientAutomationController host) {
        ProbeSpec spec = pendingTriggerSpec;
        if (spec == null || triggerFired || spec.triggerAtFrame() < 0) {
            return;
        }
        int cursor = host.puppetController().poseLockState().motionFrameCursor();
        if (cursor < spec.triggerAtFrame()) {
            return;
        }
        triggerFired = true;
        String act = spec.triggerAction().toLowerCase(Locale.ROOT);
        String arg = spec.triggerArg();
        switch (act) {
            case "reload" -> host.shaderManager().reloadShadersAndAwait(host.buildReloadPrecheck());
            case "setview" -> {
                try {
                    controlController.setViewMode(
                            DebugViewMode.valueOf(arg.toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException _) {
                    // Ignore unknown debug view name in optional trigger arg
                }
            }
            case "teleport" -> {
                if (!arg.isBlank()) host.gotoBookmark(arg);
            }
            case "place", "break" -> {
                String[] parts = arg.split("\\s+");
                if (parts.length >= 3) {
                    try {
                        int x = Integer.parseInt(parts[0]),
                                y = Integer.parseInt(parts[1]),
                                z = Integer.parseInt(parts[2]);
                        String block =
                                "break".equals(act)
                                        ? "minecraft:air"
                                        : (parts.length >= 4 ? parts[3] : "minecraft:stone");
                        host.puppetController().placeBlock(x, y, z, block, false);
                    } catch (NumberFormatException _) {
                        // Ignore malformed coordinate tokens in optional trigger arg
                    }
                }
            }
            default -> {}
        }
    }

    /**
     * Executes a zero-stall {@code <= 720p} single-slab temporal burst probe ({@code POST
     * /api/capture/probe}).
     */
    public CompletableFuture<String> handleProbe(JsonObject req, ClientAutomationController host) {
        FrameCaptureCoordinator coordinator = captureCoordinator;
        ViewportSizing sizing = lastSizing;
        ComputeOutputTarget target = lastTarget;
        if (coordinator == null || sizing == null || target == null) {
            return CompletableFuture.completedFuture(
                    errorJson("CAPTURE_UNAVAILABLE", "VoxelC GPU pipeline is not yet active"));
        }
        ProbeSpec spec;
        try {
            spec = ProbeSpec.fromJson(req.toString());
            spec.validateDimensions(sizing.width(), sizing.height());
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(
                    errorJson("INVALID_PROBE_SPEC", ex.getMessage()));
        }
        CompletableFuture<Void> settleGate =
                "steady".equalsIgnoreCase(spec.settle())
                        ? steadyCoordinator
                                .awaitSteadyFrame(
                                        SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES,
                                        false,
                                        controlController.streamingFreezeState().isFrozen())
                                .thenAccept(_ -> {})
                        : CompletableFuture.completedFuture(null);
        return settleGate
                .thenCompose(_ -> startProbeBurstAsync(spec, host, coordinator, sizing, target))
                .exceptionally(ex -> errorJson("PROBE_FAILED", unwrapMessage(ex)));
    }

    private CompletableFuture<String> startProbeBurstAsync(
            ProbeSpec spec,
            ClientAutomationController host,
            FrameCaptureCoordinator coordinator,
            ViewportSizing sizing,
            ComputeOutputTarget target) {
        Minecraft mc = Minecraft.getInstance();
        DebugViewMode prevView = controlController.viewMode();
        boolean[] wasLocked = new boolean[1];
        PoseLockState poseState = host.puppetController().poseLockState();
        CompletableFuture<TemporalBurstRecorder.BurstResult> armedFuture =
                new CompletableFuture<>();
        Path outDir;
        try {
            outDir = captureDirectoryManager.allocateCaptureDirectory("probe_" + spec.label());
        } catch (IOException ex) {
            return CompletableFuture.failedFuture(ex);
        }
        mc.execute(() -> {
            try {
                try {
                    DebugViewMode reqMode = DebugViewMode.valueOf(spec.viewMode());
                    if (reqMode != prevView) controlController.setViewMode(reqMode);
                } catch (IllegalArgumentException _) {
                    // Retain current view mode when probe spec omits or uses unknown mode
                }
                wasLocked[0] = poseState.isLocked();
                PoseLockState.PoseSpec base = poseState.activePose();
                if (base == null && mc.player != null) {
                    base =
                            PoseLockState.PoseSpec.simple(
                                    mc.player.getX(),
                                    mc.player.getY(),
                                    mc.player.getZ(),
                                    mc.player.getYRot(),
                                    mc.player.getXRot());
                }
                if (base != null) {
                    poseState.startMotion(
                            base,
                            spec.yawDegPerFrame(),
                            spec.pitchDegPerFrame(),
                            spec.moveX(),
                            spec.moveY(),
                            spec.moveZ(),
                            spec.frames());
                }
                this.activeProbeHost = host;
                this.pendingTriggerSpec = spec;
                this.triggerFired = false;
                coordinator
                        .temporalBurstRecorder()
                        .startBurst(spec, sizing, target, outDir)
                        .whenComplete((res, err) -> {
                            if (err != null) armedFuture.completeExceptionally(err);
                            else armedFuture.complete(res);
                        });
            } catch (Throwable t) {
                armedFuture.completeExceptionally(t);
            }
        });
        return armedFuture
                .whenComplete((_, _) -> {
                    this.pendingTriggerSpec = null;
                    this.activeProbeHost = null;
                    poseState.stopMotion();
                    if (!wasLocked[0]) poseState.unlock();
                    mc.execute(() -> {
                        if (controlController.viewMode() != prevView)
                            controlController.setViewMode(prevView);
                    });
                })
                .thenApply(res -> formatProbeResponseJson(spec, host, outDir, res));
    }

    private TemporalOscilloscope.FrameMeta snapshotBurstTelemetry(int burstIndex, long frameIndex) {
        Minecraft mc = Minecraft.getInstance();
        long tick = mc != null && mc.level != null ? mc.level.getGameTime() : 0L;
        float yaw = 0f, pitch = 0f, fov = 70f;
        double px = 0, py = 0, pz = 0;
        var cam = framePipeline.frameContext().cameraFrame();
        if (cam != null) {
            yaw = (float) Math.toDegrees(Math.atan2(-cam.forwardX(), cam.forwardZ()));
            pitch = (float) Math.toDegrees(Math.asin(Math.clamp(-cam.forwardY(), -1.0f, 1.0f)));
            px = cam.camPosX();
            py = cam.camPosY();
            pz = cam.camPosZ();
            var vp = cam.camRelViewProj();
            double fyNorm =
                    Math.sqrt(
                            (double) vp.m01() * vp.m01()
                                    + (double) vp.m11() * vp.m11()
                                    + (double) vp.m21() * vp.m21());
            if (Double.isFinite(fyNorm) && fyNorm > 1e-4) {
                fov = (float) Math.toDegrees(2.0 * Math.atan(1.0 / fyNorm));
            }
        } else if (mc != null && mc.player != null) {
            yaw = mc.player.getYRot();
            pitch = mc.player.getXRot();
            px = mc.player.getX();
            py = mc.player.getY();
            pz = mc.player.getZ();
            if (mc.options != null) {
                fov = mc.options.fov().get();
            }
        }
        ClientAutomationController host = activeProbeHost;
        int pending = host != null ? host.currentTerrainPendingCount() : 0;
        return new TemporalOscilloscope.FrameMeta(
                frameIndex,
                tick,
                lastUploadedThisFrame,
                pending,
                yaw,
                pitch,
                fov,
                px,
                py,
                pz,
                0f,
                0f);
    }

    private String formatProbeResponseJson(
            ProbeSpec spec,
            ClientAutomationController host,
            Path outDir,
            TemporalBurstRecorder.BurstResult res) {
        vvlTracker.pollLogFile();
        TemporalOscilloscope.Report rep = res.report();
        boolean vvlClean = vvlTracker.voxelCErrorCount() == 0;
        JsonObject out = new JsonObject();
        out.addProperty("ok", rep.passed() && vvlClean);
        out.addProperty("passed", rep.passed() && vvlClean);
        out.addProperty("label", spec.label());
        out.addProperty("nonce", host.bootConfig().e2aNonce());
        out.addProperty("pid", ProcessHandle.current().pid());
        out.addProperty("startedAtEpochMs", host.instanceDiscovery().startedAtEpochMs());
        out.addProperty(
                "worldSeed",
                host.bootConfig().isFlatPreset() ? 0L : AutoTestWorldCreator.TERRAIN_WORLD_SEED);
        out.addProperty("preset", host.bootConfig().autotestPreset());
        out.addProperty("syncValEnabled", Boolean.getBoolean("voxelc.syncVal"));
        out.addProperty("debugUtilsNamingActive", vvlTracker.isDebugUtilsNamingAvailable());
        out.addProperty("vvlVoxelCErrorCount", vvlTracker.voxelCErrorCount());
        out.addProperty("externalHostWarningCount", vvlTracker.externalHostWarningCount());
        out.addProperty("frameCount", rep.frameCount());
        out.addProperty("firstFrameIndex", res.firstFrameIndex());
        out.addProperty("lastFrameIndex", res.lastFrameIndex());
        out.addProperty("width", res.width());
        out.addProperty("height", res.height());
        out.addProperty("abaFlickerCount", rep.abaFlickerCount());
        out.addProperty("rotationalHoleCount", rep.rotationalHoleCount());
        out.addProperty("flashCount", rep.flashCount());
        out.addProperty("steadyRefMae", rep.steadyRefMae());
        out.addProperty("framesToConverge", rep.framesToConverge());
        out.addProperty("statsHash", rep.statsHash());
        out.addProperty("summary", rep.summary());
        out.addProperty("outputDir", outDir.toString());
        JsonArray flaggedArr = new JsonArray();
        for (int idx : rep.flaggedFrames()) flaggedArr.add(idx);
        out.add("flaggedFrames", flaggedArr);
        JsonArray pngsArr = new JsonArray();
        for (Path p : res.exportedPngs()) pngsArr.add(p.toString());
        out.add("exportedPngs", pngsArr);
        return out.toString();
    }

    private static CaptureRequest parseCaptureRequest(JsonObject req) {
        String presetStr =
                req.has("preset")
                        ? req.get("preset").getAsString()
                        : (req.has("tier") ? req.get("tier").getAsString() : "SUMMARY");
        CapturePreset preset = CapturePreset.valueOf(presetStr.trim().toUpperCase(Locale.ROOT));
        String label =
                req.has("label")
                        ? req.get("label").getAsString()
                        : preset.name().toLowerCase(Locale.ROOT);
        boolean includeHand = !req.has("includeHand") || req.get("includeHand").getAsBoolean();
        if (preset == CapturePreset.RAW_SLICE) {
            String passId = req.has("passId") ? req.get("passId").getAsString() : "";
            String resName = req.has("resource") ? req.get("resource").getAsString() : "";
            EngineGraphResource res = resolveResource(resName);
            long offset = req.has("byteOffset") ? req.get("byteOffset").getAsLong() : 0L;
            long length = req.has("byteLength") ? req.get("byteLength").getAsLong() : 0L;
            return CaptureRequest.rawSlice(label, passId, res, offset, length);
        }
        return preset == CapturePreset.STAGE_STRIP
                ? CaptureRequest.stageStrip(label, includeHand)
                : CaptureRequest.summary(label, includeHand);
    }

    private static EngineGraphResource resolveResource(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("resource is required for RAW_SLICE");
        }
        EngineGraphResource byBinding = EngineGraphResource.fromBindingName(name);
        if (byBinding != null) {
            return byBinding;
        }
        return EngineGraphResource.valueOf(name.trim().toUpperCase(Locale.ROOT));
    }

    /** Returns the active {@link DebugViewMode} from {@link VoxelCControlController}. */
    DebugViewMode activeViewMode() {
        return controlController.viewMode();
    }
}
