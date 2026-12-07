package dev.voxelc.debug.fabric;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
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
import dev.voxelc.debug.core.capture.PassArtifactDecoder;
import dev.voxelc.debug.core.capture.VisualDiffOracle;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/**
 * Orchestrates cold-path frame captures ({@code SUMMARY} / {@code STAGE_STRIP} / {@code RAW_SLICE})
 * and dual-oracle visual/depth comparisons ({@code golden} / {@code vanilla}) with
 * {@link SteadyFrameCoordinator} dual-queue convergence and bounded scratch ring retention.
 */
public final class ClientCaptureService {

    private final VoxelCControlController controlController;
    private final ClientFramePipeline framePipeline;
    private final SteadyFrameCoordinator steadyCoordinator;
    private final VvlErrorTracker vvlTracker;
    private final CaptureDirectoryManager captureDirectoryManager;
    private final GoldenBaselineStore goldenStore;
    private final ClientDebugViewExporter debugViewExporter;
    private final Path capturesRoot;
    private volatile FrameCaptureCoordinator captureCoordinator;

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
        this.goldenStore = new GoldenBaselineStore(base.resolve("voxelc-automation").resolve("goldens"));
        this.debugViewExporter = new ClientDebugViewExporter(
                this.controlController, this.steadyCoordinator,
                this.captureDirectoryManager, this.vvlTracker, () -> this.captureCoordinator);
        this.framePipeline.gpuSession().setFrameLifecycleHook(new GpuFrameLifecycleHook() {
            @Override
            public void onGpuInitialized(VmaVulkanRuntime runtime) {
                if (captureCoordinator == null && runtime != null) {
                    captureCoordinator = FrameCaptureCoordinator.forVmaAllocator(runtime.allocatorHandle());
                }
            }

            @Override
            public void onBeforeWorldFrame(long frameIndex, VkCommandBuffer cmd, VmaVulkanRuntime runtime,
                    ViewportSizing sizing, ComputeOutputTarget target) {
                FrameCaptureCoordinator c = captureCoordinator;
                if (c != null) {
                    c.pollCompleted(frameIndex);
                    c.beginWorldFrame(frameIndex, cmd, runtime, sizing, target);
                }
            }

            @Override
            public void onAfterWorldFrame(long frameIndex, VmaVulkanRuntime runtime) {
                FrameCaptureCoordinator c = captureCoordinator;
                if (c != null) {
                    c.endWorldFrame(frameIndex, runtime);
                }
            }

            @Override
            public void onBeforeHandSubFrame(long frameIndex, VkCommandBuffer cmd, VmaVulkanRuntime runtime,
                    ViewportSizing sizing, ComputeOutputTarget target) {
                FrameCaptureCoordinator c = captureCoordinator;
                if (c != null) {
                    c.beginHandSubFrame(frameIndex, cmd, runtime, sizing, target);
                }
            }

            @Override
            public void onAfterHandSubFrame(long frameIndex, VmaVulkanRuntime runtime) {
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

    /** Returns the live {@link FrameCaptureCoordinator}, or {@code null} before GPU initialization. */
    public FrameCaptureCoordinator captureCoordinator() {
        return captureCoordinator;
    }

    /** Dispatches pass capture, DebugView export, sub-pass GPU profiling, or dual-oracle comparison from {@code /api/capture/run}. */
    public CompletableFuture<String> handleCaptureRun(JsonObject req) {
        String mode = req.has("mode") && !req.get("mode").isJsonNull() ? req.get("mode").getAsString() : "capture";
        if ("compare".equalsIgnoreCase(mode) || req.has("oracle")) {
            return runCompare(req);
        }
        if ("views".equalsIgnoreCase(mode) || req.has("view") || req.has("views")) {
            return debugViewExporter.exportViews(req);
        }
        if ("profile-passes".equalsIgnoreCase(mode) || "profile_passes".equalsIgnoreCase(mode)) {
            return runPassProfile(req);
        }
        return runPassCapture(req);
    }

    /** Captures a lightweight cold-path frame returning full World + Hand per-pass GPU timestamps (ms). */
    public CompletableFuture<String> runPassProfile(JsonObject req) {
        FrameCaptureCoordinator coordinator = this.captureCoordinator;
        if (coordinator == null) {
            return CompletableFuture.completedFuture(errorJson("GPU_SESSION_NOT_READY",
                    "GpuRenderSession is not initialized yet"));
        }
        boolean includeHand = !req.has("includeHand") || req.get("includeHand").getAsBoolean();
        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        return coordinator.armCapture(CaptureRequest.summary("profile_passes", includeHand))
                .thenApplyAsync(snap -> formatPassProfileJson(snap, vvlCheckpoint))
                .exceptionally(ex -> errorJson("PROFILE_FAILED", unwrapMessage(ex)));
    }

    private String formatPassProfileJson(CaptureSnapshot snap, int vvlCheckpoint) {
        vvlTracker.pollLogFile();
        List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);
        JsonObject out = new JsonObject();
        out.addProperty("ok", newVvl.isEmpty());
        out.addProperty("mode", "profile-passes");
        out.addProperty("captureFrameIndex", snap.captureFrameIndex());
        out.addProperty("width", snap.width());
        out.addProperty("height", snap.height());
        out.addProperty("phase2Executed", snap.phase2Executed());
        out.addProperty("handCaptured", snap.handCaptured());
        JsonObject worldObj = new JsonObject();
        double worldTotal = 0.0;
        for (var e : snap.worldSubPassTimingsMs().entrySet()) {
            worldObj.addProperty(e.getKey(), Math.round(e.getValue() * 10_000.0) / 10_000.0);
            worldTotal += e.getValue();
        }
        JsonObject handObj = new JsonObject();
        double handTotal = 0.0;
        for (var e : snap.handSubPassTimingsMs().entrySet()) {
            handObj.addProperty(e.getKey(), Math.round(e.getValue() * 10_000.0) / 10_000.0);
            handTotal += e.getValue();
        }
        out.addProperty("worldTotalMs", Math.round(worldTotal * 10_000.0) / 10_000.0);
        out.addProperty("handTotalMs", Math.round(handTotal * 10_000.0) / 10_000.0);
        out.add("worldSubPassTimingsMs", worldObj);
        out.add("handSubPassTimingsMs", handObj);
        out.add("newVvlErrors", toJsonArray(newVvl));
        return out.toString();
    }

    /** Executes an async N+3 pass capture and writes decoded PNG/JSON artifacts off the render thread. */
    public CompletableFuture<String> runPassCapture(JsonObject req) {
        FrameCaptureCoordinator coordinator = this.captureCoordinator;
        if (coordinator == null) {
            return CompletableFuture.completedFuture(errorJson("GPU_SESSION_NOT_READY",
                    "GpuRenderSession is not initialized yet"));
        }
        CaptureRequest captureReq;
        try {
            captureReq = parseCaptureRequest(req);
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(errorJson("INVALID_CAPTURE_REQUEST", ex.getMessage()));
        }

        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        boolean awaitSteady = !req.has("awaitSteady") || req.get("awaitSteady").getAsBoolean();
        int minFrames = req.has("minSteadyFrames")
                ? Math.max(1, req.get("minSteadyFrames").getAsInt())
                : SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;

        CompletableFuture<Void> readyFuture = awaitSteady
                ? steadyCoordinator.awaitSteadyFrame(minFrames, false).thenAccept(outcome -> {
                    if (!outcome.ok()) {
                        throw new IllegalStateException("Steady frame wait failed: " + outcome.error());
                    }
                })
                : CompletableFuture.completedFuture(null);

        return readyFuture
                .thenCompose(_ -> coordinator.armCapture(captureReq))
                .thenApplyAsync(snapshot -> writeCaptureResponse(snapshot, vvlCheckpoint))
                .exceptionally(ex -> errorJson("CAPTURE_FAILED", unwrapMessage(ex)));
    }

    /** Executes a {@code golden}, {@code save-golden}, or {@code vanilla} visual/depth diff comparison. */
    public CompletableFuture<String> runCompare(JsonObject req) {
        FrameCaptureCoordinator coordinator = this.captureCoordinator;
        if (coordinator == null) {
            return CompletableFuture.completedFuture(errorJson("GPU_SESSION_NOT_READY",
                    "GpuRenderSession is not initialized yet"));
        }
        String oracle = req.has("oracle") ? req.get("oracle").getAsString().toLowerCase(Locale.ROOT) : "golden";
        String name = req.has("name") ? req.get("name").getAsString() : "default";
        boolean includeHand = req.has("includeHand")
                ? req.get("includeHand").getAsBoolean()
                : "vanilla".equals(oracle);
        int minFrames = req.has("minSteadyFrames")
                ? Math.max(1, req.get("minSteadyFrames").getAsInt())
                : SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;

        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();

        return steadyCoordinator.awaitSteadyFrame(minFrames, false)
                .thenCompose(outcome -> {
                    if (!outcome.ok()) {
                        return CompletableFuture.failedFuture(
                                new IllegalStateException("Steady frame convergence failed: " + outcome.error()));
                    }
                    return coordinator.armCapture(CaptureRequest.summary("compare_" + oracle + "_" + name, includeHand));
                })
                .thenComposeAsync(snapshot -> {
                    if (!"vanilla".equals(oracle)) {
                        return CompletableFuture.completedFuture(
                                finishCompare(oracle, name, includeHand, snapshot, null, vvlCheckpoint));
                    }
                    return captureLiveVanillaColorReferenceAsync(minFrames)
                            .thenApplyAsync(vanillaRefImg ->
                                    finishCompare(oracle, name, includeHand, snapshot, vanillaRefImg, vvlCheckpoint));
                })
                .exceptionally(ex -> errorJson("COMPARE_FAILED", unwrapMessage(ex)));
    }

    private String writeCaptureResponse(CaptureSnapshot snapshot, int vvlCheckpoint) {
        try {
            PassArtifactDecoder.ArtifactManifest manifest =
                    FrameCaptureCoordinator.writeArtifactsToDirectory(snapshot, captureDirectoryManager);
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
            JsonArray files = new JsonArray();
            for (Path p : manifest.writtenFiles()) {
                files.add(p.toString());
            }
            out.add("writtenFiles", files);
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        } catch (IOException ex) {
            return errorJson("CAPTURE_IO_ERROR", ex.getMessage());
        }
    }

    private CompletableFuture<BufferedImage> captureLiveVanillaColorReferenceAsync(int minFrames) {
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.gameRenderer == null || mc.gameRenderer.mainRenderTarget() == null) {
            return CompletableFuture.completedFuture(null);
        }
        DebugViewMode prevMode = controlController.viewMode();
        CompletableFuture<Void> switched = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                if (prevMode != DebugViewMode.OFF) {
                    controlController.setViewMode(DebugViewMode.OFF);
                }
                steadyCoordinator.markWorldMutated();
                switched.complete(null);
            } catch (Throwable t) {
                switched.completeExceptionally(t);
            }
        });
        return switched
                .thenCompose(_ -> steadyCoordinator.awaitSteadyFrame(Math.max(3, minFrames), true))
                .thenCompose(outcome -> {
                    CompletableFuture<BufferedImage> imgFuture = new CompletableFuture<>();
                    mc.execute(() -> {
                        try {
                            RenderTarget target = mc.gameRenderer.mainRenderTarget();
                            if (target == null) {
                                restoreMode(prevMode);
                                imgFuture.complete(null);
                                return;
                            }
                            Screenshot.takeScreenshot(target, nativeImage -> {
                                try (nativeImage) {
                                    imgFuture.complete(nativeImageToBufferedImage(nativeImage));
                                } catch (Throwable t) {
                                    imgFuture.completeExceptionally(t);
                                } finally {
                                    mc.execute(() -> restoreMode(prevMode));
                                }
                            });
                        } catch (Throwable t) {
                            restoreMode(prevMode);
                            imgFuture.completeExceptionally(t);
                        }
                    });
                    return imgFuture;
                })
                .whenComplete((_, err) -> {
                    if (err != null) {
                        mc.execute(() -> restoreMode(prevMode));
                    }
                });
    }

    private void restoreMode(DebugViewMode prevMode) {
        if (controlController.viewMode() != prevMode) {
            controlController.setViewMode(prevMode);
            steadyCoordinator.markWorldMutated();
        }
    }

    private static BufferedImage nativeImageToBufferedImage(NativeImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                out.setRGB(x, y, img.getPixel(x, y));
            }
        }
        return out;
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }

    private String finishCompare(
            String oracle,
            String name,
            boolean includeHand,
            CaptureSnapshot candidateSnap,
            BufferedImage liveVanillaColor,
            int vvlCheckpoint) {
        try {
            BufferedImage candColor = PassArtifactDecoder.decodeCompositedColorImage(candidateSnap, includeHand);
            if (candColor == null) {
                return errorJson("CANDIDATE_IMAGE_MISSING", "Candidate color capture was empty");
            }
            byte[] depthBytes = candidateSnap.stageDepth(CaptureStage.AFTER_TRANSLUCENT);
            if (depthBytes == null && includeHand) {
                depthBytes = candidateSnap.stageDepth(CaptureStage.AFTER_HAND);
            }
            float[] candDepth = decodeFloatArrayTopLeft(depthBytes, candidateSnap.width(), candidateSnap.height());

            if ("save-golden".equals(oracle) || "save_golden".equals(oracle)) {
                Path savedDir = goldenStore.save(name, candColor, candDepth);
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("oracle", "save-golden");
                out.addProperty("name", name);
                out.addProperty("goldenDir", savedDir.toString());
                out.addProperty("hasDepth", candDepth != null);
                return out.toString();
            }

            BufferedImage refColor;
            float[] refDepth;
            String refLabel;
            String depthFallbackReason = "";

            if ("golden".equals(oracle)) {
                GoldenBaselineStore.GoldenBaseline golden = goldenStore.load(name);
                if (golden == null) {
                    return errorJson("GOLDEN_NOT_FOUND", "No saved golden baseline named '" + name + "'");
                }
                refColor = golden.color();
                refDepth = golden.depth();
                refLabel = "Golden:" + golden.name();
                if (refDepth == null) {
                    depthFallbackReason = "Saved golden baseline '" + name + "' has no depth.bin";
                }
            } else if ("vanilla".equals(oracle)) {
                VanillaDepthTransferBridge.DepthTransferAvailability probe = probeLiveVanillaDepth();
                refLabel = "Vanilla";
                depthFallbackReason = probe.available() ? "" : probe.fallbackReason();
                byte[] seedColorBytes = candidateSnap.stageColor(CaptureStage.AFTER_SEED);
                if (liveVanillaColor != null) {
                    refColor = liveVanillaColor;
                    refDepth = null;
                    depthFallbackReason = "Live pure-Vanilla color reference captured via Screenshot.takeScreenshot (OFF mode)";
                } else if (seedColorBytes != null && probe.available()) {
                    refColor = PassArtifactDecoder.decodeColorImage(
                            seedColorBytes, candidateSnap.width(), candidateSnap.height(), candidateSnap.colorPrecision());
                    refDepth = decodeFloatArrayTopLeft(
                            candidateSnap.stageDepth(CaptureStage.AFTER_SEED),
                            candidateSnap.width(), candidateSnap.height());
                } else {
                    GoldenBaselineStore.GoldenBaseline vanillaRef = goldenStore.load("vanilla_" + name);
                    if (vanillaRef == null) {
                        return errorJson("VANILLA_REFERENCE_UNAVAILABLE",
                                "Vanilla comparison requires live Minecraft RenderTarget, SEED_VANILLA_SOLID, or saved vanilla_"
                                        + name + " reference (" + depthFallbackReason + ")");
                    }
                    refColor = vanillaRef.color();
                    refDepth = probe.available() ? vanillaRef.depth() : null;
                }
            } else {
                return errorJson("UNKNOWN_ORACLE", "Unsupported oracle: " + oracle + " (expected golden|save-golden|vanilla)");
            }

            VisualDiffOracle.DiffInput diffInput = new VisualDiffOracle.DiffInput(
                    candColor, refColor, candDepth, refDepth,
                    "VoxelC", refLabel, 8, 0.002f, 5, depthFallbackReason);
            VisualDiffOracle.DiffReport report = VisualDiffOracle.compare(diffInput);
            Path outDir = captureDirectoryManager.allocateCaptureDirectory("compare_" + oracle + "_" + name);
            VisualDiffOracle.DiffArtifactFiles files = VisualDiffOracle.writeArtifacts(diffInput, report, outDir);

            vvlTracker.pollLogFile();
            List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);

            JsonObject out = new JsonObject();
            out.addProperty("ok", newVvl.isEmpty());
            out.addProperty("oracle", oracle);
            out.addProperty("name", name);
            out.addProperty("outputDir", outDir.toString());
            out.addProperty("composite2x2Path", files.composite2x2Path().toString());
            out.addProperty("reportJsonPath", files.reportJsonPath().toString());
            JsonArray crops = new JsonArray();
            for (Path crop : files.zoomedCropPaths()) {
                crops.add(crop.toString());
            }
            out.add("zoomedCropPaths", crops);
            out.addProperty("psnrDb", Double.isFinite(report.psnrDb()) ? report.psnrDb() : 99.99);
            out.addProperty("mae", report.mae());
            out.addProperty("mismatchedColorPixels", report.mismatchedColorPixels());
            out.addProperty("depthDiffAvailable", report.depthDiffAvailable());
            out.addProperty("depthFallbackReason", report.depthFallbackReason());
            out.addProperty("mismatchedDepthPixels", report.mismatchedDepthPixels());
            out.addProperty("depthInversionPixels", report.depthInversionPixels());
            out.addProperty("clusterCount", report.topClusters().size());
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        } catch (IOException | IllegalArgumentException ex) {
            return errorJson("COMPARE_FAILED", ex.getMessage());
        }
    }

    private VanillaDepthTransferBridge.DepthTransferAvailability probeLiveVanillaDepth() {
        try {
            Minecraft mc = Minecraft.getInstance();
            RenderTarget mainTarget = (mc != null && mc.gameRenderer != null)
                    ? mc.gameRenderer.mainRenderTarget()
                    : null;
            return VanillaDepthTransferBridge.probeMainTarget(mainTarget);
        } catch (Throwable t) {
            return VanillaDepthTransferBridge.DepthTransferAvailability.unavailable(
                    "Minecraft RenderTarget unavailable in current environment: " + t.getMessage());
        }
    }

    private static CaptureRequest parseCaptureRequest(JsonObject req) {
        String presetStr = req.has("preset") ? req.get("preset").getAsString()
                : (req.has("tier") ? req.get("tier").getAsString() : "SUMMARY");
        CapturePreset preset = CapturePreset.valueOf(presetStr.trim().toUpperCase(Locale.ROOT));
        String label = req.has("label") ? req.get("label").getAsString() : preset.name().toLowerCase(Locale.ROOT);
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

    /** Decodes raw bottom-up GPU {@code R32_SFLOAT} depth bytes into top-left row order matching PNGs. */
    private static float[] decodeFloatArrayTopLeft(byte[] bytes, int width, int height) {
        if (bytes == null || bytes.length < Float.BYTES || width <= 0 || height <= 0) {
            return null;
        }
        int count = Math.min(width * height, bytes.length / Float.BYTES);
        float[] out = new float[width * height];
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            int x = i % width;
            int gpuY = i / width;
            int imgY = height - 1 - gpuY;
            out[imgY * width + x] = bb.getFloat(i * Float.BYTES);
        }
        return out;
    }

    private static Path resolveCapturesRoot(Path gameDir) {
        Path normalized = gameDir.toAbsolutePath().normalize();
        // If running inside voxelc-adapter/run, place artifacts in repo-root build/reports/agent-captures
        if (normalized.getFileName() != null && "run".equalsIgnoreCase(normalized.getFileName().toString())
                && normalized.getParent() != null
                && "voxelc-adapter".equalsIgnoreCase(normalized.getParent().getFileName().toString())
                && normalized.getParent().getParent() != null) {
            return normalized.getParent().getParent().resolve("build").resolve("reports").resolve("agent-captures");
        }
        return normalized.resolve("build").resolve("reports").resolve("agent-captures");
    }

    private static String errorJson(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", message == null ? "" : message);
        return out.toString();
    }

    private static JsonArray toJsonArray(List<String> items) {
        JsonArray arr = new JsonArray();
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }

    private static String unwrapMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null && cur instanceof java.util.concurrent.CompletionException) {
            cur = cur.getCause();
        }
        return cur.getMessage() != null ? cur.getMessage() : cur.toString();
    }

    /** Returns the active {@link DebugViewMode} from {@link VoxelCControlController}. */
    DebugViewMode activeViewMode() {
        return controlController.viewMode();
    }
}
