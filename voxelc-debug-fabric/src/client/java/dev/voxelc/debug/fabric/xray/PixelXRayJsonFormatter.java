package dev.voxelc.debug.fabric.xray;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.capture.ImageRoiAndGridComposer;
import dev.voxelc.debug.core.capture.PassArtifactDecoder;
import dev.voxelc.debug.core.xray.MissingGeometryTracer;
import dev.voxelc.debug.core.xray.PixelXRayReport;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * Formats {@link ClientPixelXRayService} JSON responses, distills compact X-ray summaries for
 * inline embedding inside {@code diff_report.json} and {@code diagnose}, and writes optional {@code
 * Shaded | VisPrim} 8x nearest-neighbor visual context patches around inspected pixels.
 */
public final class PixelXRayJsonFormatter {

    private PixelXRayJsonFormatter() {}

    /**
     * Writes an 8x zoomed {@code Shaded | VisPrim} side-by-side 32x32 context patch centered on
     * {@code (x, screenY)}.
     */
    public static Path writeContextPatch(
            CaptureSnapshot snap, int x, int screenY, CaptureDirectoryManager dirManager) {
        if (snap == null || dirManager == null) {
            return null;
        }
        try {
            BufferedImage shaded = PassArtifactDecoder.decodeCompositedColorImage(snap, false);
            if (shaded == null && snap.stageColor(CaptureStage.AFTER_TRANSLUCENT) != null) {
                shaded =
                        PassArtifactDecoder.decodeColorImage(
                                snap.stageColor(CaptureStage.AFTER_TRANSLUCENT),
                                snap.width(),
                                snap.height(),
                                snap.colorPrecision());
            }
            BufferedImage visPrim =
                    (snap.visBufferBytes() != null && snap.visBufferBytes().length > 0)
                            ? PassArtifactDecoder.decodeVisPrimImage(
                                    snap.visBufferBytes(), snap.width(), snap.height())
                            : null;
            if (shaded == null && visPrim == null) {
                return null;
            }
            int win = 32;
            ImageRoiAndGridComposer.RoiRect roi =
                    new ImageRoiAndGridComposer.RoiRect(
                            Math.max(0, x - win / 2), Math.max(0, screenY - win / 2), win, win);
            BufferedImage left =
                    shaded != null
                            ? ImageRoiAndGridComposer.cropAndZoom(shaded, roi, 8, true, true)
                            : null;
            BufferedImage right =
                    visPrim != null
                            ? ImageRoiAndGridComposer.cropAndZoom(visPrim, roi, 8, true, true)
                            : null;
            BufferedImage pair =
                    (left != null && right != null)
                            ? ImageRoiAndGridComposer.composeSideBySidePair(
                                    "Shaded @ (" + x + "," + screenY + ")", left,
                                    "VisPrim @ (" + x + "," + screenY + ")", right)
                            : (left != null ? left : right);
            Path outDir = dirManager.allocateCaptureDirectory("xray_patch_" + x + "_" + screenY);
            Files.createDirectories(outDir);
            Path png = outDir.resolve("xray_patch_" + x + "_" + screenY + ".png");
            ImageIO.write(pair, "png", png.toFile());
            return png;
        } catch (IOException _) {
            return null;
        }
    }

    /** Builds the full JSON response for {@code /api/inspect/pixel}. */
    public static String buildResponseJson(
            int x,
            int screenY,
            int gpuY,
            int w,
            int h,
            PixelXRayReport gpu,
            CpuPixelRaycastReconciler.CpuRaycastHit cpu,
            MissingGeometryTracer.CausalTraceReport trace,
            String note,
            Path patchPath) {
        return buildResponseJson(x, screenY, gpuY, w, h, gpu, cpu, trace, note, patchPath, null);
    }

    /**
     * Builds the full JSON response for {@code /api/inspect/pixel} with optional 4-layer {@code
     * lodContext}.
     */
    public static String buildResponseJson(
            int x,
            int screenY,
            int gpuY,
            int w,
            int h,
            PixelXRayReport gpu,
            CpuPixelRaycastReconciler.CpuRaycastHit cpu,
            MissingGeometryTracer.CausalTraceReport trace,
            String note,
            Path patchPath,
            JsonObject lodContext) {
        return buildResponseObject(
                        x, screenY, gpuY, w, h, gpu, cpu, trace, note, patchPath, lodContext)
                .toString();
    }

    /**
     * Builds the full JSON object for {@code /api/inspect/pixel} without serializing to a string.
     */
    public static JsonObject buildResponseObject(
            int x,
            int screenY,
            int gpuY,
            int w,
            int h,
            PixelXRayReport gpu,
            CpuPixelRaycastReconciler.CpuRaycastHit cpu,
            MissingGeometryTracer.CausalTraceReport trace,
            String note,
            Path patchPath,
            JsonObject lodContext) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("pixelX", x);
        out.addProperty("pixelY", screenY);
        out.addProperty("gpuPixelY", gpuY);
        out.addProperty("tileX", x >> 5);
        out.addProperty("tileY", gpuY >> 5);
        out.addProperty("viewportWidth", w);
        out.addProperty("viewportHeight", h);
        if (patchPath != null) {
            out.addProperty("patchPath", patchPath.toString());
        }
        if (note != null && !note.isEmpty()) {
            out.addProperty("note", note);
        }
        if (gpu != null) {
            out.add("gpu", buildGpuJson(gpu));
        }
        if (cpu != null) {
            out.add("cpuRaycast", buildCpuJson(cpu));
        }
        if (trace != null) {
            out.add("causalTrace", buildTraceJson(trace));
        }
        if (lodContext != null) {
            out.add("lodContext", lodContext);
        }
        StringBuilder md = new StringBuilder();
        if (gpu != null) {
            md.append(gpu.markdownSummary());
        }
        if (trace != null) {
            md.append('\n').append(trace.markdownSummary());
        }
        out.addProperty("markdownSummary", md.toString());
        return out;
    }

    /**
     * Distills a full {@code /api/inspect/pixel} JSON payload into a compact ~250-byte summary
     * suitable for inlining into {@code diff_report.json} ({@code topClusters[].xraySummary}) or
     * {@code diagnose} reports.
     */
    public static String extractCompactSummaryJson(String fullXRayJson) {
        JsonObject sum = extractCompactSummary(fullXRayJson);
        return sum != null ? sum.toString() : null;
    }

    /**
     * Distills a full {@code /api/inspect/pixel} JSON payload into a compact summary {@link
     * JsonObject}.
     */
    public static JsonObject extractCompactSummary(String fullXRayJson) {
        if (fullXRayJson == null || fullXRayJson.isBlank()) {
            return null;
        }
        try {
            JsonObject full = JsonParser.parseString(fullXRayJson).getAsJsonObject();
            if (!full.has("ok") || !full.get("ok").getAsBoolean()) {
                return null;
            }
            JsonObject sum = new JsonObject();
            if (full.has("pixelX") && full.has("pixelY")) {
                sum.addProperty("pixelX", full.get("pixelX").getAsInt());
                sum.addProperty("pixelY", full.get("pixelY").getAsInt());
            }
            if (full.has("gpu") && full.get("gpu").isJsonObject()) {
                JsonObject g = full.getAsJsonObject("gpu");
                sum.addProperty("gpuIsSky", g.has("isSky") && g.get("isSky").getAsBoolean());
                if (g.has("streamType")) {
                    sum.addProperty("gpuStreamType", g.get("streamType").getAsInt());
                }
                if (g.has("materialId")) {
                    sum.addProperty("gpuMaterialId", g.get("materialId").getAsInt());
                }
                if (g.has("revZ")) {
                    sum.addProperty(
                            "gpuRevZ",
                            Math.round(g.get("revZ").getAsDouble() * 100_000.0) / 100_000.0);
                }
                if (g.has("cutoutMaskClassification")) {
                    sum.addProperty("cutoutClass", g.get("cutoutMaskClassification").getAsString());
                }
                if (g.has("stageColors")) {
                    sum.add("stageColors", g.get("stageColors"));
                }
            }
            if (full.has("cpuRaycast") && full.get("cpuRaycast").isJsonObject()) {
                JsonObject c = full.getAsJsonObject("cpuRaycast");
                if (c.has("kind")) {
                    sum.addProperty("cpuKind", c.get("kind").getAsString());
                }
                if (c.has("blockState")) {
                    sum.addProperty("cpuBlockState", c.get("blockState").getAsString());
                }
                if (c.has("streamRoute")) {
                    sum.addProperty("cpuStreamRoute", c.get("streamRoute").getAsString());
                }
                if (c.has("renderLayer")) {
                    sum.addProperty("cpuRenderLayer", c.get("renderLayer").getAsString());
                }
            }
            if (full.has("causalTrace") && full.get("causalTrace").isJsonObject()) {
                JsonObject t = full.getAsJsonObject("causalTrace");
                if (t.has("cause")) {
                    sum.addProperty("rootCause", t.get("cause").getAsString());
                }
            }
            return sum;
        } catch (RuntimeException _) {
            return null;
        }
    }

    private static JsonObject buildGpuJson(PixelXRayReport gpu) {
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
        g.addProperty("sectionX", gpu.sectionX());
        g.addProperty("sectionY", gpu.sectionY());
        g.addProperty("sectionZ", gpu.sectionZ());
        g.addProperty("worldX", gpu.worldX());
        g.addProperty("worldY", gpu.worldY());
        g.addProperty("worldZ", gpu.worldZ());
        g.addProperty("planeU", gpu.planeU());
        g.addProperty("planeV", gpu.planeV());
        g.addProperty("texU", gpu.texU());
        g.addProperty("texV", gpu.texV());
        g.addProperty("materialId", gpu.materialId());
        g.addProperty("variantIndex", gpu.variantIndex());
        g.addProperty("tintType", gpu.tintType());
        g.addProperty("biomeTintArgbHex", String.format("0x%08X", gpu.biomeTintArgb()));
        g.addProperty("tierInfo", gpu.tierInfo());
        g.addProperty("blockLight", gpu.blockLight());
        g.addProperty("skyLight", gpu.skyLight());
        g.addProperty("renderLayer", gpu.renderLayer());
        g.addProperty("lodProfileId", gpu.lodProfileId());
        g.addProperty("cutoutMaskClassification", gpu.cutoutMaskClassification().name());
        g.add("lodProbe", buildLodProbeJson(gpu.lodProbe()));
        JsonObject stages = new JsonObject();
        for (Map.Entry<String, float[]> e : gpu.stageColors().entrySet()) {
            JsonArray rgba = new JsonArray();
            for (float c : e.getValue()) {
                rgba.add(c);
            }
            stages.add(e.getKey(), rgba);
        }
        g.add("stageColors", stages);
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
        return g;
    }

    private static JsonObject buildLodProbeJson(PixelXRayReport.LodProbe probe) {
        PixelXRayReport.LodProbe lp = probe != null ? probe : PixelXRayReport.LodProbe.NONE;
        JsonObject obj = new JsonObject();
        if (Float.isFinite(lp.computedMipLod())) {
            obj.addProperty("computedMipLod", lp.computedMipLod());
        } else {
            obj.add("computedMipLod", JsonNull.INSTANCE);
        }
        obj.addProperty("mipCount", lp.mipCount());
        obj.addProperty("texelWidth", lp.texelWidth());
        obj.addProperty("texelHeight", lp.texelHeight());
        obj.addProperty("mipBand", lp.mipBand());
        obj.addProperty("clipmapLod", lp.clipmapLod());
        return obj;
    }

    private static JsonObject buildCpuJson(CpuPixelRaycastReconciler.CpuRaycastHit cpu) {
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
        return c;
    }

    private static JsonObject buildTraceJson(MissingGeometryTracer.CausalTraceReport trace) {
        JsonObject t = new JsonObject();
        t.addProperty("cause", trace.cause().name());
        t.addProperty("expectedOwnerSlot", trace.expectedOwnerSlot());
        t.addProperty("inSectionOrder", trace.inSectionOrder());
        t.addProperty("inOccludedList", trace.inOccludedList());
        t.addProperty("inPhase1TileBin", trace.inPhase1TileBin());
        t.addProperty("inPhase2TileBin", trace.inPhase2TileBin());
        t.addProperty("explanation", trace.explanation());
        return t;
    }
}
