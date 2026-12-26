package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.capture.ImageRoiAndGridComposer;
import dev.voxelc.debug.core.capture.PassArtifactDecoder;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import javax.imageio.ImageIO;
import net.minecraft.client.Minecraft;

/**
 * Single- and multi-view {@link DebugViewMode} exporter covering all enabled modes in {@link
 * DebugViewMode#values()}. Temporarily switches view mode on the client thread, captures top-left
 * PNGs plus a labeled {@code views_grid.png} contact sheet, and always restores the original mode.
 */
final class ClientDebugViewExporter {

    private static final String VALID_VIEW_NAMES = buildValidViewNames();

    private final VoxelCControlController controlController;
    private final SteadyFrameCoordinator steadyCoordinator;
    private final CaptureDirectoryManager captureDirectoryManager;
    private final VvlErrorTracker vvlTracker;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;

    ClientDebugViewExporter(
            VoxelCControlController controlController,
            SteadyFrameCoordinator steadyCoordinator,
            CaptureDirectoryManager captureDirectoryManager,
            VvlErrorTracker vvlTracker,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier) {
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.steadyCoordinator = Objects.requireNonNull(steadyCoordinator, "steadyCoordinator");
        this.captureDirectoryManager =
                Objects.requireNonNull(captureDirectoryManager, "captureDirectoryManager");
        this.vvlTracker = Objects.requireNonNull(vvlTracker, "vvlTracker");
        this.coordinatorSupplier =
                Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
    }

    /**
     * Parses a single mode, comma-separated list, or {@code "all"} into ordered enabled {@link
     * DebugViewMode}s.
     */
    static List<DebugViewMode> parseRequestedViews(String rawSpec) {
        if (rawSpec == null || rawSpec.isBlank() || "all".equalsIgnoreCase(rawSpec.trim())) {
            List<DebugViewMode> all = new ArrayList<>();
            for (DebugViewMode m : DebugViewMode.values()) {
                if (m.isEnabled()) {
                    all.add(m);
                }
            }
            return all;
        }
        Set<DebugViewMode> ordered = new LinkedHashSet<>();
        for (String token : rawSpec.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            DebugViewMode mode =
                    DebugViewMode.fromNameIgnoreCase(trimmed)
                            .orElseThrow(() ->
                                    new IllegalArgumentException(
                                            "Unknown DebugViewMode '"
                                                    + trimmed
                                                    + "' (valid: "
                                                    + VALID_VIEW_NAMES
                                                    + ")"));
            if (!mode.isEnabled()) {
                throw new IllegalArgumentException(
                        "DebugViewMode.OFF cannot be captured via debug view export");
            }
            ordered.add(mode);
        }
        if (ordered.isEmpty()) {
            throw new IllegalArgumentException("No DebugViewMode specified");
        }
        return List.copyOf(ordered);
    }

    private static String buildValidViewNames() {
        StringBuilder sb = new StringBuilder("all");
        for (DebugViewMode mode : DebugViewMode.values()) {
            if (mode.isEnabled()) {
                sb.append(", ").append(mode.name().toLowerCase(Locale.ROOT));
            }
        }
        return sb.toString();
    }

    /**
     * Executes single- or multi-view capture, writes PNGs + grid, and restores the prior view mode.
     */
    CompletableFuture<String> exportViews(JsonObject req) {
        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return CompletableFuture.completedFuture(
                    errorJson("GPU_SESSION_NOT_READY", "GpuRenderSession is not initialized yet"));
        }
        String rawSpec =
                req.has("view") && !req.get("view").isJsonNull()
                        ? req.get("view").getAsString()
                        : (req.has("views") && !req.get("views").isJsonNull()
                                ? req.get("views").getAsString()
                                : "all");
        List<DebugViewMode> modes;
        try {
            modes = parseRequestedViews(rawSpec);
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(
                    errorJson("INVALID_VIEW_MODE", ex.getMessage()));
        }
        String label =
                req.has("label") && !req.get("label").isJsonNull()
                        ? req.get("label").getAsString()
                        : (modes.size() == 1
                                ? "view_" + modes.getFirst().name().toLowerCase(Locale.ROOT)
                                : "debug_views");
        boolean includeHand = req.has("includeHand") && req.get("includeHand").getAsBoolean();
        boolean withRuler = req.has("ruler") && req.get("ruler").getAsBoolean();
        int zoom = req.has("zoom") ? req.get("zoom").getAsInt() : 0;
        ImageRoiAndGridComposer.RoiRect roi;
        try {
            roi =
                    (req.has("roi")
                                    && !req.get("roi").isJsonNull()
                                    && !req.get("roi").getAsString().isBlank())
                            ? ImageRoiAndGridComposer.RoiRect.parse(req.get("roi").getAsString())
                            : null;
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(errorJson("INVALID_ROI", ex.getMessage()));
        }

        vvlTracker.pollLogFile();
        int vvlCheckpoint = vvlTracker.totalErrorCount();
        DebugViewMode prevMode = controlController.viewMode();
        Map<DebugViewMode, CaptureSnapshot> captured = new LinkedHashMap<>();

        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (DebugViewMode mode : modes) {
            chain =
                    chain.thenComposeAsync(_ -> switchModeAndSettleAsync(mode))
                            .thenCompose(_ ->
                                    coordinator.armCapture(
                                            CaptureRequest.summary(
                                                    "view_" + mode.name().toLowerCase(Locale.ROOT),
                                                    includeHand)))
                            .thenAccept(snap -> captured.put(mode, snap));
        }

        return chain.whenCompleteAsync(
                        (_, _) -> restoreMode(prevMode), ClientCaptureService.IO_EXECUTOR)
                .thenApplyAsync(
                        _ ->
                                writeViewArtifacts(
                                        label,
                                        includeHand,
                                        roi,
                                        zoom,
                                        withRuler,
                                        modes,
                                        captured,
                                        vvlCheckpoint),
                        ClientCaptureService.IO_EXECUTOR)
                .exceptionally(ex -> errorJson("VIEW_EXPORT_FAILED", unwrapMessage(ex)));
    }

    private CompletableFuture<Void> switchModeAndSettleAsync(DebugViewMode mode) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            controlController.setViewMode(mode);
            return CompletableFuture.completedFuture(null);
        }
        return switchModeAndSettleAsync(mode, mc::execute);
    }

    CompletableFuture<Void> switchModeAndSettleAsync(DebugViewMode mode, Executor clientExecutor) {
        boolean frozen = controlController.streamingFreezeState().isFrozen();
        CompletableFuture<Void> switched = new CompletableFuture<>();
        clientExecutor.execute(() -> {
            try {
                if (controlController.viewMode() != mode) {
                    controlController.setViewMode(mode);
                }
                steadyCoordinator.markWorldMutated();
                switched.complete(null);
            } catch (Throwable t) {
                switched.completeExceptionally(t);
            }
        });
        return switched.thenCompose(_ -> steadyCoordinator.awaitSteadyFrame(2, false, frozen))
                .thenAccept(outcome -> {
                    if (!outcome.ok()) {
                        throw new IllegalStateException(
                                "Steady frame wait failed for view "
                                        + mode
                                        + ": "
                                        + outcome.error());
                    }
                });
    }

    private void restoreMode(DebugViewMode prevMode) {
        Minecraft mc = safeMinecraft();
        Runnable restore =
                () -> {
                    if (controlController.viewMode() != prevMode) {
                        controlController.setViewMode(prevMode);
                        steadyCoordinator.markWorldMutated();
                    }
                };
        if (mc != null) {
            mc.execute(restore);
        } else {
            restore.run();
        }
    }

    private String writeViewArtifacts(
            String label,
            boolean includeHand,
            ImageRoiAndGridComposer.RoiRect roi,
            int zoom,
            boolean withRuler,
            List<DebugViewMode> modes,
            Map<DebugViewMode, CaptureSnapshot> captured,
            int vvlCheckpoint) {
        try {
            Path outDir = captureDirectoryManager.allocateCaptureDirectory(label);
            Files.createDirectories(outDir);
            List<Path> written = new ArrayList<>();
            Map<String, BufferedImage> gridInputs = new LinkedHashMap<>();
            Map<String, BufferedImage> roiGridInputs = new LinkedHashMap<>();
            JsonArray viewsArr = new JsonArray();

            for (DebugViewMode mode : modes) {
                CaptureSnapshot snap = captured.get(mode);
                if (snap == null) {
                    continue;
                }
                BufferedImage img =
                        PassArtifactDecoder.decodeCompositedColorImage(snap, includeHand);
                if (img == null) {
                    continue;
                }
                String fileName = "view_" + mode.name().toLowerCase(Locale.ROOT) + ".png";
                Path pngPath = outDir.resolve(fileName);
                BufferedImage toSave =
                        withRuler ? ImageRoiAndGridComposer.addCoordinateRuler(img, 0) : img;
                ImageIO.write(toSave, "png", pngPath.toFile());
                written.add(pngPath);
                gridInputs.put(mode.displayLabel() + " (" + mode.name() + ")", img);
                if (roi != null) {
                    BufferedImage cropped =
                            ImageRoiAndGridComposer.cropAndZoom(img, roi, zoom, true, true);
                    Path roiPath =
                            outDir.resolve("roi_" + mode.name().toLowerCase(Locale.ROOT) + ".png");
                    ImageIO.write(cropped, "png", roiPath.toFile());
                    written.add(roiPath);
                    roiGridInputs.put(mode.name() + " ROI", cropped);
                }
                viewsArr.add(mode.name());
            }

            Path gridPath = null;
            if (gridInputs.size() > 1) {
                BufferedImage grid = PassArtifactDecoder.composeViewGrid(gridInputs, withRuler);
                gridPath = outDir.resolve("views_grid.png");
                ImageIO.write(grid, "png", gridPath.toFile());
                written.add(gridPath);
            }
            Path roiGridPath = null;
            if (roiGridInputs.size() > 1) {
                BufferedImage roiGrid = PassArtifactDecoder.composeViewGrid(roiGridInputs, false);
                roiGridPath = outDir.resolve("views_roi_grid.png");
                ImageIO.write(roiGrid, "png", roiGridPath.toFile());
                written.add(roiGridPath);
            }

            vvlTracker.pollLogFile();
            List<String> newVvl = vvlTracker.errorsSince(vvlCheckpoint);
            JsonObject out = new JsonObject();
            out.addProperty("ok", newVvl.isEmpty() && !written.isEmpty());
            out.addProperty("mode", "views");
            out.addProperty("label", label);
            out.addProperty("outputDir", outDir.toString());
            if (gridPath != null) {
                out.addProperty("gridPath", gridPath.toString());
            }
            if (roiGridPath != null) {
                out.addProperty("roiGridPath", roiGridPath.toString());
            }
            out.add("views", viewsArr);
            JsonArray files = new JsonArray();
            for (Path p : written) {
                files.add(p.toString());
            }
            out.add("writtenFiles", files);
            JsonArray vvlArr = new JsonArray();
            for (String err : newVvl) {
                vvlArr.add(err);
            }
            out.add("newVvlErrors", vvlArr);
            return out.toString();
        } catch (IOException ex) {
            return errorJson("VIEW_EXPORT_IO_ERROR", ex.getMessage());
        }
    }
}
