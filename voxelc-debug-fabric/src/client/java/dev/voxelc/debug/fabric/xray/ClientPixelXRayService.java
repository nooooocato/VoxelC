package dev.voxelc.debug.fabric.xray;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.xray.MissingGeometryTracer;
import dev.voxelc.debug.core.xray.PixelXRayAnalyzer;
import dev.voxelc.debug.core.xray.PixelXRayReport;
import dev.voxelc.debug.core.xray.PixelXRaySnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;

/**
 * Live arbitrary-pixel X-ray inspection service handling {@code /api/inspect/pixel}: combines
 * N+3 async {@code VIS_BUFFER} / stage / Phase 1 &amp; 2 readback, GPU forward unpacking via
 * {@link PixelXRayAnalyzer}, long-range CPU raycast parity via {@link CpuPixelRaycastReconciler}
 * (reusing {@link CrosshairRenderInspector}), and causal tracing via {@link MissingGeometryTracer}.
 */
public final class ClientPixelXRayService {

    private final ClientFramePipeline framePipeline;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;
    private final CrosshairRenderInspector crosshairInspector;
    private final ResourcePackAssetContext assetContext;

    public ClientPixelXRayService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext assetContext) {
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.coordinatorSupplier = Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
        this.crosshairInspector = crosshairInspector;
        this.assetContext = assetContext;
    }

    /** Executes an async arbitrary-pixel X-ray inspection request from {@code /api/inspect/pixel}. */
    public CompletableFuture<String> handleInspectPixel(JsonObject req) {
        int x = req.has("x") ? req.get("x").getAsInt() : -1;
        int y = req.has("y") ? req.get("y").getAsInt() : -1;
        int[] expectedVp = parseExpectedViewport(req);
        double maxDist = req.has("maxDistance")
                ? req.get("maxDistance").getAsDouble()
                : CpuPixelRaycastReconciler.DEFAULT_MAX_DISTANCE;

        FrameContext ctx = framePipeline.frameContext();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = ctx.cameraFrame();
        if (cam == null) {
            return CompletableFuture.completedFuture(errorJson(
                    "CAMERA_FRAME_UNAVAILABLE", "No rendered world camera frame captured yet"));
        }
        int w = cam.viewportWidth();
        int h = cam.viewportHeight();
        if (expectedVp[0] > 0 && expectedVp[1] > 0 && (expectedVp[0] != w || expectedVp[1] != h)) {
            return CompletableFuture.completedFuture(errorJson(
                    "VIEWPORT_MISMATCH",
                    "Expected viewport " + expectedVp[0] + "x" + expectedVp[1] + " but live viewport is " + w + "x" + h));
        }
        if (x < 0 || x >= w || y < 0 || y >= h) {
            return CompletableFuture.completedFuture(errorJson(
                    "COORDINATE_OUT_OF_BOUNDS",
                    "Pixel (" + x + ", " + y + ") out of bounds for viewport " + w + "x" + h));
        }

        float[] camRelVp = new float[16];
        cam.camRelViewProj().get(camRelVp);
        int camSecX = Math.floorDiv((int) Math.floor(cam.camPosX()), 16);
        int camSecY = Math.floorDiv((int) Math.floor(cam.camPosY()), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(cam.camPosZ()), 16);
        float camFracX = (float) (cam.camPosX() - camSecX * 16.0);
        float camFracY = (float) (cam.camPosY() - camSecY * 16.0);
        float camFracZ = (float) (cam.camPosZ() - camSecZ * 16.0);

        CompletableFuture<CpuPixelRaycastReconciler.CpuRaycastHit> cpuFuture = runCpuRaycastAsync(
                camRelVp, cam.camPosX(), cam.camPosY(), cam.camPosZ(), w, h, x, y, maxDist);

        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return cpuFuture.thenApply(cpuHit -> buildResponseJson(
                    x, y, w, h, null, cpuHit, null, "GPU capture coordinator unavailable; CPU raycast only."));
        }

        CompletableFuture<CaptureSnapshot> gpuFuture = coordinator.armCapture(
                CaptureRequest.stageStrip("xray_" + x + "_" + y, false));

        return gpuFuture.thenCombine(cpuFuture, (snap, cpuHit) -> {
            long[] vis3x3 = extractVisWindow3x3(snap.visBufferBytes(), snap.width(), snap.height(), x, y);
            PixelXRaySnapshot.Builder sb = new PixelXRaySnapshot.Builder(snap.width(), snap.height(), camRelVp)
                    .cameraSection(camSecX, camSecY, camSecZ)
                    .cameraFrac(camFracX, camFracY, camFracZ)
                    .visWindow3x3(vis3x3);

            for (Map.Entry<CaptureStage, byte[]> e : snap.stageColors().entrySet()) {
                float[] rgba = sampleStagePixel(e.getValue(), snap.width(), x, y, snap.colorPrecision());
                if (rgba != null) {
                    sb.stageColor(e.getKey().fileStem(), rgba);
                }
            }
            PixelXRayReport gpuReport = PixelXRayAnalyzer.analyze(sb.build(), x, y, expectedVp[0], expectedVp[1]);

            MissingGeometryTracer.CausalTraceReport traceReport = null;
            if (cpuHit.kind() == CpuPixelRaycastReconciler.HitKind.BLOCK) {
                int assignedSlot = findResidentSectionSlot(cpuHit.sectionX(), cpuHit.sectionY(), cpuHit.sectionZ());
                Set<Integer> occludedSlots = decodeOccludedSlots(snap.phase1Buffers().get(EngineGraphResource.OCCLUDED_LIST));
                int expectedLayer = parseRenderLayer(cpuHit.renderLayer());
                long centerVis = vis3x3[4];
                boolean centerSky = VisBuffer64.isSkyVis(centerVis);
                traceReport = MissingGeometryTracer.trace(new MissingGeometryTracer.TraceInput(
                        x, y, x >> 5, y >> 5,
                        cpuHit.sectionX(), cpuHit.sectionY(), cpuHit.sectionZ(),
                        assignedSlot, assignedSlot >= 0,
                        assignedSlot >= 0 ? Set.of(assignedSlot) : Set.of(),
                        occludedSlots,
                        List.of(), List.of(),
                        expectedLayer,
                        gpuReport.cutoutMaskClassification(),
                        0.0f,
                        centerSky,
                        centerSky ? 0.0f : VisBuffer64.unpackRevZ(centerVis),
                        centerSky ? PrimId.EMPTY_PRIM_ID : VisBuffer64.unpackPrimId(centerVis)));
            }
            return buildResponseJson(x, y, snap.width(), snap.height(), gpuReport, cpuHit, traceReport, "");
        });
    }

    private CompletableFuture<CpuPixelRaycastReconciler.CpuRaycastHit> runCpuRaycastAsync(
            float[] camRelVp, double cx, double cy, double cz, int w, int h, int x, int y, double maxDist) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return CompletableFuture.completedFuture(
                    CpuPixelRaycastReconciler.raycastPixel(null, crosshairInspector, assetContext,
                            camRelVp, cx, cy, cz, w, h, x, y, maxDist));
        }
        return mc.submit(() -> CpuPixelRaycastReconciler.raycastPixel(
                mc, crosshairInspector, assetContext, camRelVp, cx, cy, cz, w, h, x, y, maxDist));
    }

    private int findResidentSectionSlot(int sx, int sy, int sz) {
        return framePipeline.gpuSession().findResidentSectionSlot(sx, sy, sz);
    }

    private static long[] extractVisWindow3x3(byte[] visBytes, int w, int h, int cx, int cy) {
        long[] win = new long[9];
        if (visBytes == null || visBytes.length < (long) w * h * 8L) {
            return win;
        }
        ByteBuffer buf = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int dy = -1; dy <= 1; dy++) {
            int py = Math.clamp(cy + dy, 0, h - 1);
            for (int dx = -1; dx <= 1; dx++) {
                int px = Math.clamp(cx + dx, 0, w - 1);
                win[(dy + 1) * 3 + (dx + 1)] = buf.getLong((py * w + px) * 8);
            }
        }
        return win;
    }

    private static float[] sampleStagePixel(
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
            return new float[]{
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
        return new float[]{
                (bytes[off] & 0xFF) / 255.0f,
                (bytes[off + 1] & 0xFF) / 255.0f,
                (bytes[off + 2] & 0xFF) / 255.0f,
                (bytes[off + 3] & 0xFF) / 255.0f
        };
    }

    private static Set<Integer> decodeOccludedSlots(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return Set.of();
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = Math.min(bytes.length / 4, 16_384);
        Set<Integer> out = new HashSet<>();
        for (int i = 0; i < count; i++) {
            int slot = bb.getInt(i * 4);
            if (slot >= 0 && slot < PrimId.MAX_RESIDENT_SECTIONS) {
                out.add(slot);
            }
        }
        return out;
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
            return new int[]{req.get("expectedViewportWidth").getAsInt(), req.get("expectedViewportHeight").getAsInt()};
        }
        if (req.has("expectedViewport") && !req.get("expectedViewport").isJsonNull()) {
            String[] parts = req.get("expectedViewport").getAsString().trim().toLowerCase().split("x");
            if (parts.length == 2) {
                try {
                    return new int[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
                } catch (NumberFormatException _) {
                    // Ignore malformed override
                }
            }
        }
        return new int[]{0, 0};
    }

    private static String buildResponseJson(
            int x, int y, int w, int h,
            PixelXRayReport gpu,
            CpuPixelRaycastReconciler.CpuRaycastHit cpu,
            MissingGeometryTracer.CausalTraceReport trace,
            String note) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("pixelX", x);
        out.addProperty("pixelY", y);
        out.addProperty("tileX", x >> 5);
        out.addProperty("tileY", y >> 5);
        out.addProperty("viewportWidth", w);
        out.addProperty("viewportHeight", h);
        if (!note.isEmpty()) {
            out.addProperty("note", note);
        }
        if (gpu != null) {
            JsonObject g = new JsonObject();
            g.addProperty("ok", gpu.ok());
            g.addProperty("errorCode", gpu.errorCode());
            g.addProperty("isSky", gpu.isSky());
            g.addProperty("rawVis64Hex", String.format("0x%016X", gpu.rawVis64()));
            g.addProperty("revZ", gpu.revZ());
            g.addProperty("primId", gpu.primId());
            g.addProperty("streamType", gpu.streamType());
            g.addProperty("ownerSlot", gpu.ownerSlot());
            g.addProperty("localOrDynamicIndex", gpu.localOrDynamicIndex());
            g.addProperty("planeU", gpu.planeU());
            g.addProperty("planeV", gpu.planeV());
            g.addProperty("texU", gpu.texU());
            g.addProperty("texV", gpu.texV());
            g.addProperty("materialId", gpu.materialId());
            g.addProperty("tierInfo", gpu.tierInfo());
            g.addProperty("blockLight", gpu.blockLight());
            g.addProperty("skyLight", gpu.skyLight());
            g.addProperty("cutoutMaskClassification", gpu.cutoutMaskClassification().name());
            JsonArray nb = new JsonArray();
            for (PixelXRayReport.NeighborSample n : gpu.neighborhood3x3()) {
                JsonObject item = new JsonObject();
                item.addProperty("dx", n.dx());
                item.addProperty("dy", n.dy());
                item.addProperty("isSky", n.isSky());
                item.addProperty("revZ", n.revZ());
                item.addProperty("primId", n.primId());
                nb.add(item);
            }
            g.add("neighborhood3x3", nb);
            out.add("gpu", g);
        }
        if (cpu != null) {
            JsonObject c = new JsonObject();
            c.addProperty("kind", cpu.kind().name());
            c.addProperty("distance", cpu.distance());
            c.addProperty("hitX", cpu.hitX());
            c.addProperty("hitY", cpu.hitY());
            c.addProperty("hitZ", cpu.hitZ());
            c.addProperty("blockX", cpu.blockX());
            c.addProperty("blockY", cpu.blockY());
            c.addProperty("blockZ", cpu.blockZ());
            c.addProperty("sectionX", cpu.sectionX());
            c.addProperty("sectionY", cpu.sectionY());
            c.addProperty("sectionZ", cpu.sectionZ());
            c.addProperty("hitFace", cpu.hitFace());
            c.addProperty("blockState", cpu.blockStateId());
            c.addProperty("streamRoute", cpu.streamRoute());
            c.addProperty("renderLayer", cpu.renderLayer());
            c.addProperty("expectedMaterialId", cpu.expectedMaterialId());
            c.addProperty("entityType", cpu.entityType());
            c.addProperty("entityId", cpu.entityId());
            c.addProperty("inspectorDetails", cpu.inspectorDetails());
            out.add("cpuRaycast", c);
        }
        if (trace != null) {
            JsonObject t = new JsonObject();
            t.addProperty("cause", trace.cause().name());
            t.addProperty("expectedOwnerSlot", trace.expectedOwnerSlot());
            t.addProperty("inSectionOrder", trace.inSectionOrder());
            t.addProperty("inOccludedList", trace.inOccludedList());
            t.addProperty("inPhase1TileBin", trace.inPhase1TileBin());
            t.addProperty("inPhase2TileBin", trace.inPhase2TileBin());
            t.addProperty("explanation", trace.explanation());
            out.add("causalTrace", t);
        }
        StringBuilder md = new StringBuilder();
        if (gpu != null) {
            md.append(gpu.markdownSummary());
        }
        if (trace != null) {
            md.append('\n').append(trace.markdownSummary());
        }
        out.addProperty("markdownSummary", md.toString());
        return out.toString();
    }

    private static String errorJson(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", Objects.requireNonNullElse(message, ""));
        return out.toString();
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }
}
