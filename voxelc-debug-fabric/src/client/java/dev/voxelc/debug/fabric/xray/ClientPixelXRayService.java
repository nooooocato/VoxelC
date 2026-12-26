package dev.voxelc.debug.fabric.xray;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.runOnRenderThreadAsync;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonObject;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.xray.GpuScreenHomographyMath;
import dev.voxelc.debug.core.xray.MissingGeometryTracer;
import dev.voxelc.debug.core.xray.PixelXRayAnalyzer;
import dev.voxelc.debug.core.xray.PixelXRayReport;
import dev.voxelc.debug.core.xray.PixelXRaySnapshot;
import dev.voxelc.debug.fabric.support.DebugFabricServiceSupport;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live arbitrary-pixel X-ray inspection service handling {@code /api/inspect/pixel}: performs
 * 2-stage N+3 async GPU readback ({@code VIS_BUFFER} + {@code U_FRAME} + {@code SECTION_ORDER} +
 * stages, followed by targeted ~7 KiB Arena/Dynamic slice readback for the exact hit {@code
 * primId}), decodes all fields via {@link PixelXRayAnalyzer}, runs long-range CPU raycast parity
 * via {@link CpuPixelRaycastReconciler}, and executes causal tracing via {@link
 * MissingGeometryTracer}.
 */
public final class ClientPixelXRayService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ClientPixelXRayService.class);
    static final String SLICE_U_FRAME = "uFrame";
    static final String SLICE_SECTION_ORDER = "sectionOrder";

    private final ClientFramePipeline framePipeline;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;
    private final CrosshairRenderInspector crosshairInspector;
    private final ResourcePackAssetContext assetContext;
    private final CaptureDirectoryManager captureDirectoryManager;
    private volatile ClientLodInspectService lodInspectService;

    public ClientPixelXRayService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext assetContext) {
        this(framePipeline, coordinatorSupplier, crosshairInspector, assetContext, null);
    }

    public ClientPixelXRayService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext assetContext,
            CaptureDirectoryManager captureDirectoryManager) {
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.coordinatorSupplier =
                Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
        this.crosshairInspector = crosshairInspector;
        this.assetContext = assetContext;
        this.captureDirectoryManager = captureDirectoryManager;
    }

    /** Attaches optional 4-layer {@code lodContext} &amp; SKY-ray diagnostic enricher. */
    public void setLodInspectService(ClientLodInspectService lodInspectService) {
        this.lodInspectService = lodInspectService;
    }

    /**
     * Executes an async arbitrary-pixel X-ray inspection request from {@code /api/inspect/pixel}.
     */
    public CompletableFuture<String> handleInspectPixel(JsonObject req) {
        boolean center = req.has("center") && req.get("center").getAsBoolean();
        boolean exportPatch = req.has("patch") && req.get("patch").getAsBoolean();
        boolean gpuOnly =
                (req.has("gpuOnly") && req.get("gpuOnly").getAsBoolean())
                        || (req.has("skipCpuRaycast") && req.get("skipCpuRaycast").getAsBoolean());
        int rawX = req.has("x") && !req.get("x").isJsonNull() ? req.get("x").getAsInt() : -1;
        int rawY = req.has("y") && !req.get("y").isJsonNull() ? req.get("y").getAsInt() : -1;
        int[] expectedVp = parseExpectedViewport(req);
        double maxDist =
                req.has("maxDistance")
                        ? req.get("maxDistance").getAsDouble()
                        : CpuPixelRaycastReconciler.DEFAULT_MAX_DISTANCE;

        FrameContext ctx = framePipeline.frameContext();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = ctx.cameraFrame();
        if (cam == null) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "CAMERA_FRAME_UNAVAILABLE",
                            "No rendered world camera frame captured yet"));
        }
        int w = cam.viewportWidth();
        int h = cam.viewportHeight();
        if (expectedVp[0] > 0 && expectedVp[1] > 0 && (expectedVp[0] != w || expectedVp[1] != h)) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "VIEWPORT_MISMATCH",
                            "Expected viewport "
                                    + expectedVp[0]
                                    + "x"
                                    + expectedVp[1]
                                    + " but live viewport is "
                                    + w
                                    + "x"
                                    + h));
        }

        float[] fallbackVpMat = new float[16];
        cam.camRelViewProj().get(fallbackVpMat);
        int fallbackSecX = Math.floorDiv((int) Math.floor(cam.camPosX()), 16);
        int fallbackSecY = Math.floorDiv((int) Math.floor(cam.camPosY()), 16);
        int fallbackSecZ = Math.floorDiv((int) Math.floor(cam.camPosZ()), 16);
        float fallbackFracX = (float) (cam.camPosX() - fallbackSecX * 16.0);
        float fallbackFracY = (float) (cam.camPosY() - fallbackSecY * 16.0);
        float fallbackFracZ = (float) (cam.camPosZ() - fallbackSecZ * 16.0);

        if (req.has("pixels") && !req.get("pixels").isJsonNull()) {
            if (!req.get("pixels").isJsonArray()) {
                return CompletableFuture.completedFuture(
                        errorJson("INVALID_BATCH_PIXELS", "Field 'pixels' must be a JSON array"));
            }
            List<PixelXRayBatchHelper.PixelCoord> batchCoords;
            try {
                batchCoords = PixelXRayBatchHelper.parseBatchCoords(req.getAsJsonArray("pixels"));
            } catch (IllegalArgumentException ex) {
                return CompletableFuture.completedFuture(
                        errorJson("INVALID_BATCH_PIXELS", ex.getMessage()));
            }
            return PixelXRayBatchHelper.executeBatch(
                            batchCoords,
                            w,
                            h,
                            expectedVp,
                            fallbackVpMat,
                            fallbackSecX,
                            fallbackSecY,
                            fallbackSecZ,
                            fallbackFracX,
                            fallbackFracY,
                            fallbackFracZ,
                            framePipeline,
                            assetContext,
                            coordinatorSupplier.get(),
                            this::captureTextureDimsSnapshot,
                            DebugFabricServiceSupport::runOnRenderThreadAsync)
                    .exceptionally(ex -> errorJson("XRAY_FAILED", unwrapMessage(ex)));
        }

        int x = (center || (rawX < 0 && rawY < 0)) ? (w / 2) : rawX;
        int y = (center || (rawX < 0 && rawY < 0)) ? (h / 2) : rawY;
        if (x < 0 || x >= w || y < 0 || y >= h) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "COORDINATE_OUT_OF_BOUNDS",
                            "Pixel ("
                                    + x
                                    + ", "
                                    + y
                                    + ") out of bounds for viewport "
                                    + w
                                    + "x"
                                    + h));
        }

        // Convert top-left screen pixel Y (0=top, h-1=bottom) to VoxelC/Renderpearl bottom-up GPU
        // row
        int gpuY = h - 1 - y;

        CompletableFuture<CpuPixelRaycastReconciler.CpuRaycastHit> cpuFuture =
                gpuOnly
                        ? CompletableFuture.completedFuture(null)
                        : runCpuRaycastAsync(
                                fallbackVpMat,
                                cam.camPosX(),
                                cam.camPosY(),
                                cam.camPosZ(),
                                w,
                                h,
                                x,
                                gpuY,
                                maxDist);

        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return cpuFuture.thenApply(cpuHit ->
                    PixelXRayJsonFormatter.buildResponseJson(
                            x,
                            y,
                            gpuY,
                            w,
                            h,
                            null,
                            cpuHit,
                            null,
                            "GPU capture coordinator unavailable; CPU raycast only.",
                            null));
        }

        // Pass A: capture VIS_BUFFER + stages + OCCLUDED_LIST + exact GPU U_FRAME (336B) +
        // SECTION_ORDER.
        int activeMaxSlots =
                Math.clamp(
                        framePipeline.gpuSession().maxResidentSections(),
                        PrimId.MAX_RESIDENT_SECTIONS,
                        PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
        CaptureRequest passAReq =
                CaptureRequest.stageStripWithSlices(
                        "xray_p1_" + x + "_" + y,
                        false,
                        List.of(
                                new CaptureRequest.BufferSliceSpec(
                                        SLICE_U_FRAME,
                                        EngineGraphResource.U_FRAME,
                                        0L,
                                        FrameUniformsLayout.BYTE_SIZE),
                                new CaptureRequest.BufferSliceSpec(
                                        SLICE_SECTION_ORDER,
                                        EngineGraphResource.SECTION_ORDER,
                                        0L,
                                        activeMaxSlots * 4)));

        return coordinator
                .armCapture(passAReq)
                .thenComposeAsync(snapA -> {
                    int snapGpuY = snapA.height() - 1 - y;
                    if (x < 0 || x >= snapA.width() || snapGpuY < 0 || snapGpuY >= snapA.height()) {
                        return CompletableFuture.completedFuture(
                                errorJson(
                                        "VIEWPORT_RESIZED_DURING_CAPTURE",
                                        "Pixel ("
                                                + x
                                                + ", "
                                                + y
                                                + ") out of bounds for captured viewport "
                                                + snapA.width()
                                                + "x"
                                                + snapA.height()));
                    }
                    long[] vis3x3 =
                            extractVisWindow3x3(
                                    snapA.visBufferBytes(),
                                    snapA.width(),
                                    snapA.height(),
                                    x,
                                    snapGpuY);
                    long centerVis = vis3x3[4];
                    if (VisBuffer64.isSkyVis(centerVis)) {
                        return cpuFuture.thenCompose(cpuHit ->
                                resolveAssignedSlotAsync(cpuHit)
                                        .thenApply(assignedSlot ->
                                                finalizeReport(
                                                        x,
                                                        y,
                                                        snapGpuY,
                                                        expectedVp,
                                                        snapA,
                                                        null,
                                                        vis3x3,
                                                        assignedSlot,
                                                        TextureDimsSnapshot.EMPTY,
                                                        fallbackVpMat,
                                                        fallbackSecX,
                                                        fallbackSecY,
                                                        fallbackSecZ,
                                                        fallbackFracX,
                                                        fallbackFracY,
                                                        fallbackFracZ,
                                                        cpuHit,
                                                        exportPatch)));
                    }

                    // Pass B: marshal ArenaResidentTracker + texture dimension lookup onto render
                    // thread, then read ~7 KiB GPU slices.
                    return runOnRenderThreadAsync(
                                    () -> {
                                        Map<String, CaptureRequest.BufferSliceSpec> slices =
                                                new LinkedHashMap<>();
                                        PixelXRayBatchHelper.collectKeyedArenaSlices(
                                                slices, centerVis, framePipeline);
                                        return new TargetedPassBPlan(
                                                List.copyOf(slices.values()),
                                                captureTextureDimsSnapshot());
                                    })
                            .thenCompose(plan -> {
                                if (plan.slices().isEmpty()) {
                                    return cpuFuture.thenCompose(cpuHit ->
                                            resolveAssignedSlotAsync(cpuHit)
                                                    .thenApply(assignedSlot ->
                                                            finalizeReport(
                                                                    x,
                                                                    y,
                                                                    snapGpuY,
                                                                    expectedVp,
                                                                    snapA,
                                                                    null,
                                                                    vis3x3,
                                                                    assignedSlot,
                                                                    plan.textureDims(),
                                                                    fallbackVpMat,
                                                                    fallbackSecX,
                                                                    fallbackSecY,
                                                                    fallbackSecZ,
                                                                    fallbackFracX,
                                                                    fallbackFracY,
                                                                    fallbackFracZ,
                                                                    cpuHit,
                                                                    exportPatch)));
                                }
                                CaptureRequest passBReq =
                                        CaptureRequest.multiSlices(
                                                "xray_p2_" + x + "_" + y,
                                                "present_transition",
                                                plan.slices());
                                return coordinator
                                        .armCapture(passBReq)
                                        .thenCombine(cpuFuture, PassBAndCpu::new)
                                        .thenCompose(pair ->
                                                resolveAssignedSlotAsync(pair.cpuHit())
                                                        .thenApply(assignedSlot ->
                                                                finalizeReport(
                                                                        x,
                                                                        y,
                                                                        snapGpuY,
                                                                        expectedVp,
                                                                        snapA,
                                                                        pair.snapB(),
                                                                        vis3x3,
                                                                        assignedSlot,
                                                                        plan.textureDims(),
                                                                        fallbackVpMat,
                                                                        fallbackSecX,
                                                                        fallbackSecY,
                                                                        fallbackSecZ,
                                                                        fallbackFracX,
                                                                        fallbackFracY,
                                                                        fallbackFracZ,
                                                                        pair.cpuHit(),
                                                                        exportPatch)));
                            });
                })
                .exceptionally(ex -> errorJson("XRAY_FAILED", unwrapMessage(ex)));
    }

    private record PassBAndCpu(
            CaptureSnapshot snapB, CpuPixelRaycastReconciler.CpuRaycastHit cpuHit) {}

    private record TargetedPassBPlan(
            List<CaptureRequest.BufferSliceSpec> slices, TextureDimsSnapshot textureDims) {}

    record TextureDimsSnapshot(
            PixelXRaySnapshot.TextureDims blockAtlas,
            Map<Integer, PixelXRaySnapshot.TextureDims> tierAColorPools) {
        static final TextureDimsSnapshot EMPTY = new TextureDimsSnapshot(null, Map.of());
    }

    private TextureDimsSnapshot captureTextureDimsSnapshot() {
        PixelXRaySnapshot.TextureDims atlasDims = null;
        Minecraft mc = safeMinecraft();
        if (mc != null && mc.getTextureManager() != null) {
            try {
                AbstractTexture atlas =
                        mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
                GpuTexture gpuTex = atlas != null ? atlas.getTexture() : null;
                if (gpuTex != null
                        && gpuTex.getWidth(0) > 0
                        && gpuTex.getHeight(0) > 0
                        && gpuTex.getMipLevels() > 0) {
                    atlasDims =
                            new PixelXRaySnapshot.TextureDims(
                                    gpuTex.getWidth(0), gpuTex.getHeight(0), gpuTex.getMipLevels());
                }
            } catch (RuntimeException ex) {
                LOGGER.debug(
                        "Ignoring block atlas lookup during texture reload: {}", ex.getMessage());
            }
        }
        Map<Integer, PixelXRaySnapshot.TextureDims> pools = new LinkedHashMap<>();
        Map<Integer, int[]> rawPools =
                framePipeline.gpuSession().snapshotTierAColorPoolDimensions();
        for (Map.Entry<Integer, int[]> e : rawPools.entrySet()) {
            int[] d = e.getValue();
            if (d != null && d.length >= 3 && d[0] > 0 && d[1] > 0 && d[2] > 0) {
                pools.put(e.getKey(), new PixelXRaySnapshot.TextureDims(d[0], d[1], d[2]));
            }
        }
        return new TextureDimsSnapshot(atlasDims, Map.copyOf(pools));
    }

    private CompletableFuture<Integer> resolveAssignedSlotAsync(
            CpuPixelRaycastReconciler.CpuRaycastHit cpuHit) {
        if (cpuHit == null || cpuHit.kind() != CpuPixelRaycastReconciler.HitKind.BLOCK) {
            return CompletableFuture.completedFuture(-1);
        }
        return runOnRenderThreadAsync(() ->
                framePipeline
                        .gpuSession()
                        .findResidentSectionSlot(
                                cpuHit.sectionX(), cpuHit.sectionY(), cpuHit.sectionZ()));
    }

    private String finalizeReport(
            int x,
            int screenY,
            int gpuY,
            int[] expectedVp,
            CaptureSnapshot snapA,
            CaptureSnapshot snapB,
            long[] vis3x3,
            int assignedSlot,
            TextureDimsSnapshot textureDims,
            float[] fallbackVpMat,
            int fallbackSecX,
            int fallbackSecY,
            int fallbackSecZ,
            float fallbackFracX,
            float fallbackFracY,
            float fallbackFracZ,
            CpuPixelRaycastReconciler.CpuRaycastHit cpuHit,
            boolean exportPatch) {
        float[] vpMat = fallbackVpMat;
        int camSecX = fallbackSecX;
        int camSecY = fallbackSecY;
        int camSecZ = fallbackSecZ;
        float camFracX = fallbackFracX;
        float camFracY = fallbackFracY;
        float camFracZ = fallbackFracZ;
        int activeSectionSlots = 0;

        byte[] uFrameBytes = snapA.extraSlice(SLICE_U_FRAME);
        if (uFrameBytes != null && uFrameBytes.length >= FrameUniformsLayout.BYTE_SIZE) {
            ByteBuffer fb = ByteBuffer.wrap(uFrameBytes).order(ByteOrder.LITTLE_ENDIAN);
            vpMat = new float[16];
            for (int i = 0; i < 16; i++) {
                vpMat[i] = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4);
            }
            camSecX = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS);
            camSecY = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 4);
            camSecZ = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 8);
            activeSectionSlots = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12);
            camFracX = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST);
            camFracY = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 4);
            camFracZ = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 8);
        }

        PixelXRaySnapshot.Builder sb =
                new PixelXRaySnapshot.Builder(snapA.width(), snapA.height(), vpMat)
                        .cameraSection(camSecX, camSecY, camSecZ)
                        .cameraFrac(camFracX, camFracY, camFracZ)
                        .visWindow3x3(vis3x3);
        if (textureDims != null) {
            if (textureDims.blockAtlas() != null) {
                sb.blockAtlasDims(textureDims.blockAtlas());
            }
            for (Map.Entry<Integer, PixelXRaySnapshot.TextureDims> e :
                    textureDims.tierAColorPools().entrySet()) {
                sb.tierAColorPoolDims(e.getKey(), e.getValue());
            }
        }

        for (Map.Entry<CaptureStage, byte[]> e : snapA.stageColors().entrySet()) {
            float[] rgba =
                    sampleStagePixel(e.getValue(), snapA.width(), x, gpuY, snapA.colorPrecision());
            if (rgba != null) {
                sb.stageColor(e.getKey().fileStem(), rgba);
            }
        }

        long centerVis = vis3x3[4];
        if (snapB != null && !VisBuffer64.isSkyVis(centerVis)) {
            PixelXRayBatchHelper.populateKeyedArenaSlices(
                    sb, centerVis, snapB, framePipeline, assetContext);
        }

        PixelXRayReport gpuReport =
                PixelXRayAnalyzer.analyze(sb.build(), x, gpuY, expectedVp[0], expectedVp[1]);

        MissingGeometryTracer.CausalTraceReport traceReport = null;
        if (cpuHit != null && cpuHit.kind() == CpuPixelRaycastReconciler.HitKind.BLOCK) {
            byte[] secOrderBytes = snapA.extraSlice(SLICE_SECTION_ORDER);
            Set<Integer> submittedSlots =
                    secOrderBytes != null
                            ? decodeSlotSet(
                                    secOrderBytes,
                                    activeSectionSlots > 0
                                            ? activeSectionSlots
                                            : PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS)
                            : (assignedSlot >= 0 ? Set.of(assignedSlot) : Set.of());
            Set<Integer> occludedSlots =
                    decodeSlotSet(
                            snapA.phase1Buffers().get(EngineGraphResource.OCCLUDED_LIST),
                            PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
            int expectedLayer = parseRenderLayer(cpuHit.renderLayer());
            boolean centerSky = VisBuffer64.isSkyVis(centerVis);
            float expectedRevZ =
                    projectExpectedRevZ(
                            vpMat,
                            camSecX,
                            camSecY,
                            camSecZ,
                            camFracX,
                            camFracY,
                            camFracZ,
                            cpuHit.hitX(),
                            cpuHit.hitY(),
                            cpuHit.hitZ());
            traceReport =
                    MissingGeometryTracer.trace(
                            new MissingGeometryTracer.TraceInput(
                                    x,
                                    screenY,
                                    x >> 5,
                                    gpuY >> 5,
                                    cpuHit.sectionX(),
                                    cpuHit.sectionY(),
                                    cpuHit.sectionZ(),
                                    assignedSlot,
                                    assignedSlot >= 0,
                                    submittedSlots,
                                    occludedSlots,
                                    List.of(),
                                    List.of(),
                                    expectedLayer,
                                    gpuReport.cutoutMaskClassification(),
                                    expectedRevZ,
                                    centerSky,
                                    centerSky ? 0.0f : VisBuffer64.unpackRevZ(centerVis),
                                    centerSky
                                            ? PrimId.EMPTY_VIS_PAYLOAD_40
                                            : VisBuffer64.unpackPayload40(centerVis)));
        }
        Path patchPath =
                exportPatch
                        ? PixelXRayJsonFormatter.writeContextPatch(
                                snapA, x, screenY, captureDirectoryManager)
                        : null;
        JsonObject lodContext =
                resolvePixelLodContextSafe(
                        gpuReport,
                        cpuHit,
                        vpMat,
                        camSecX * 16.0 + camFracX,
                        camSecY * 16.0 + camFracY,
                        camSecZ * 16.0 + camFracZ,
                        snapA.width(),
                        snapA.height(),
                        x,
                        gpuY);
        return PixelXRayJsonFormatter.buildResponseJson(
                x,
                screenY,
                gpuY,
                snapA.width(),
                snapA.height(),
                gpuReport,
                cpuHit,
                traceReport,
                "",
                patchPath,
                lodContext);
    }

    private JsonObject resolvePixelLodContextSafe(
            PixelXRayReport gpu,
            CpuPixelRaycastReconciler.CpuRaycastHit cpuHit,
            float[] vpMat,
            double camX,
            double camY,
            double camZ,
            int w,
            int h,
            int x,
            int gpuY) {
        ClientLodInspectService svc = lodInspectService;
        if (svc == null) {
            return null;
        }
        boolean isSky = gpu == null || gpu.isSky();
        int targetBx;
        int targetBz;
        GpuScreenHomographyMath.Ray3D ray = null;
        if (!isSky && Double.isFinite(gpu.worldX()) && Double.isFinite(gpu.worldZ())) {
            targetBx = (int) Math.floor(gpu.worldX());
            targetBz = (int) Math.floor(gpu.worldZ());
        } else if (cpuHit != null && cpuHit.kind() == CpuPixelRaycastReconciler.HitKind.BLOCK) {
            targetBx = cpuHit.blockX();
            targetBz = cpuHit.blockZ();
        } else {
            targetBx = (int) Math.floor(camX);
            targetBz = (int) Math.floor(camZ);
        }
        if (isSky && vpMat != null && vpMat.length >= 16 && w > 0 && h > 0) {
            ray = GpuScreenHomographyMath.unprojectPixelRay(vpMat, w, h, x, gpuY);
        }
        final int bx = targetBx;
        final int bz = targetBz;
        final GpuScreenHomographyMath.Ray3D finalRay = ray;
        try {
            return runOnRenderThreadAsync(() ->
                            svc.buildPixelLodContextOnRenderThread(
                                    bx,
                                    bz,
                                    isSky,
                                    camX,
                                    camY,
                                    camZ,
                                    finalRay,
                                    CpuPixelRaycastReconciler.DEFAULT_MAX_DISTANCE))
                    .join();
        } catch (RuntimeException ex) {
            LOGGER.warn(
                    "Failed to resolve pixel lodContext at ({}, {}): {}", bx, bz, ex.getMessage());
            return null;
        }
    }

    static PixelXRaySnapshot.GeneralQuadInfo decodeGeneralQuad(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        GeneralQuadLayout.GeneralQuad gq = GeneralQuadLayout.readFrom(bb, 0);
        return new PixelXRaySnapshot.GeneralQuadInfo(
                gq.originX(),
                gq.originY(),
                gq.originZ(),
                gq.edgeUX(),
                gq.edgeUY(),
                gq.edgeUZ(),
                gq.edgeVX(),
                gq.edgeVY(),
                gq.edgeVZ(),
                gq.uvOriginU(),
                gq.uvOriginV(),
                gq.uvAxisUU(),
                gq.uvAxisUV(),
                gq.uvAxisVU(),
                gq.uvAxisVV(),
                gq.packedMeta(),
                gq.packedColor(),
                gq.packedLight(),
                gq.bakedShadeOrAux(),
                gq.auxFlags());
    }

    private CompletableFuture<CpuPixelRaycastReconciler.CpuRaycastHit> runCpuRaycastAsync(
            float[] camRelVp,
            double cx,
            double cy,
            double cz,
            int w,
            int h,
            int x,
            int y,
            double maxDist) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return CompletableFuture.completedFuture(
                    CpuPixelRaycastReconciler.raycastPixel(
                            null,
                            crosshairInspector,
                            assetContext,
                            camRelVp,
                            cx,
                            cy,
                            cz,
                            w,
                            h,
                            x,
                            y,
                            maxDist));
        }
        return mc.submit(() ->
                CpuPixelRaycastReconciler.raycastPixel(
                        mc,
                        crosshairInspector,
                        assetContext,
                        camRelVp,
                        cx,
                        cy,
                        cz,
                        w,
                        h,
                        x,
                        y,
                        maxDist));
    }

    static long[] extractVisWindow3x3(byte[] visBytes, int w, int h, int cx, int cy) {
        long[] win = new long[9];
        if (visBytes == null || visBytes.length < VisBuffer64.BYTE_SIZE) {
            return win;
        }
        ByteBuffer buf = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        int maxEntries = visBytes.length / VisBuffer64.BYTE_SIZE;
        long tilesX = (w + 31L) >>> 5;
        long tilesY = (h + 31L) >>> 5;
        boolean swizzled = visBytes.length >= tilesX * tilesY * 1024L * VisBuffer64.BYTE_SIZE;
        // Screen-space dy (-1 = up -> gpuY + 1, +1 = down -> gpuY - 1)
        for (int dy = -1; dy <= 1; dy++) {
            int py = Math.clamp(cy - dy, 0, h - 1);
            for (int dx = -1; dx <= 1; dx++) {
                int px = Math.clamp(cx + dx, 0, w - 1);
                int idx = swizzled ? VisBuffer64.tileSubblockIndex(px, py, w) : (py * w + px);
                if (idx >= 0 && idx < maxEntries) {
                    win[(dy + 1) * 3 + (dx + 1)] = buf.getLong(idx * VisBuffer64.BYTE_SIZE);
                }
            }
        }
        return win;
    }

    static float[] sampleStagePixel(
            byte[] bytes, int w, int x, int y, ComputeOutputTarget.ColorPrecision precision) {
        if (bytes == null) {
            return null;
        }
        int idx = y * w + x;
        if (precision == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F) {
            int off = idx * 8;
            if (off + 8 > bytes.length) {
                return null;
            }
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            return new float[] {
                Float.float16ToFloat(bb.getShort(off)),
                Float.float16ToFloat(bb.getShort(off + 2)),
                Float.float16ToFloat(bb.getShort(off + 4)),
                Float.float16ToFloat(bb.getShort(off + 6))
            };
        }
        int off = idx * 4;
        if (off + 4 > bytes.length) {
            return null;
        }
        return new float[] {
            (bytes[off] & 0xFF) / 255.0f,
            (bytes[off + 1] & 0xFF) / 255.0f,
            (bytes[off + 2] & 0xFF) / 255.0f,
            (bytes[off + 3] & 0xFF) / 255.0f
        };
    }

    private static Set<Integer> decodeSlotSet(byte[] bytes, int maxEntries) {
        if (bytes == null || bytes.length < 4 || maxEntries <= 0) {
            return Set.of();
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count =
                Math.min(
                        bytes.length / 4,
                        Math.min(maxEntries, PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS));
        Set<Integer> out = new HashSet<>();
        for (int i = 0; i < count; i++) {
            int slot = bb.getInt(i * 4);
            if (slot >= 0 && slot < PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS) {
                out.add(slot);
            }
        }
        return out;
    }

    private static float projectExpectedRevZ(
            float[] vpMat,
            int camSecX,
            int camSecY,
            int camSecZ,
            float camFracX,
            float camFracY,
            float camFracZ,
            double worldX,
            double worldY,
            double worldZ) {
        if (vpMat == null || vpMat.length < 16) {
            return 0.0f;
        }
        float rx = (float) (worldX - (camSecX * 16.0 + camFracX));
        float ry = (float) (worldY - (camSecY * 16.0 + camFracY));
        float rz = (float) (worldZ - (camSecZ * 16.0 + camFracZ));
        float clipZ = vpMat[2] * rx + vpMat[6] * ry + vpMat[10] * rz + vpMat[14];
        float clipW = vpMat[3] * rx + vpMat[7] * ry + vpMat[11] * rz + vpMat[15];
        if (!Float.isFinite(clipW) || clipW <= 1e-6f) {
            return 0.0f;
        }
        return Math.clamp(clipZ / clipW, 0.0f, 1.0f);
    }

    private static int parseRenderLayer(String layer) {
        if ("CUTOUT".equalsIgnoreCase(layer)) {
            return GeneralQuadLayout.LAYER_CUTOUT;
        }
        if ("TRANSLUCENT".equalsIgnoreCase(layer)) {
            return GeneralQuadLayout.LAYER_TRANSLUCENT;
        }
        return GeneralQuadLayout.LAYER_OPAQUE;
    }

    private static int[] parseExpectedViewport(JsonObject req) {
        if (req.has("expectedViewportWidth") && req.has("expectedViewportHeight")) {
            return new int[] {
                req.get("expectedViewportWidth").getAsInt(),
                req.get("expectedViewportHeight").getAsInt()
            };
        }
        if (req.has("expectedViewport") && !req.get("expectedViewport").isJsonNull()) {
            String[] parts =
                    req.get("expectedViewport")
                            .getAsString()
                            .trim()
                            .toLowerCase(Locale.ROOT)
                            .split("x");
            if (parts.length == 2) {
                try {
                    return new int[] {
                        Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())
                    };
                } catch (NumberFormatException _) {
                    // Ignore malformed override
                }
            }
        }
        return new int[] {0, 0};
    }
}
