package dev.voxelc.debug.fabric.xray;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.xray.FrameVramAuditAnalyzer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LevelLightEngine;

/**
 * Live single-frame GPU VRAM + full-screen {@code VIS_BUFFER} + {@code R0_xz} transition-band audit
 * service backing {@code /api/inspect/frame-audit}. Captures {@code STAGE_STRIP} plus
 * {@code U_FRAME}, {@code SECTION_ORDER}, and {@code SECTION_METAS} in one cold-path N+3 frame
 * and delegates full-screen / VRAM analysis to {@link FrameVramAuditAnalyzer}.
 */
public final class ClientFrameVramAuditService {

    private final ClientFramePipeline framePipeline;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;

    public ClientFrameVramAuditService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier) {
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.coordinatorSupplier = Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
    }

    /** Executes a single-frame VRAM + full-screen visibility audit for {@code /api/inspect/frame-audit}. */
    public CompletableFuture<String> handleFrameAudit(JsonObject req) {
        FrameContext ctx = framePipeline.frameContext();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = ctx.cameraFrame();
        if (cam == null) {
            return CompletableFuture.completedFuture(errorJson(
                    "CAMERA_FRAME_UNAVAILABLE", "No rendered world camera frame captured yet"));
        }
        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return CompletableFuture.completedFuture(errorJson(
                    "CAPTURE_COORDINATOR_UNAVAILABLE", "GPU capture coordinator unavailable"));
        }
        String label = (req != null && req.has("label") && !req.get("label").isJsonNull())
                ? req.get("label").getAsString().trim()
                : "frame_audit";
        if (label.isEmpty()) {
            label = "frame_audit";
        }
        final String safeLabel = label;
        final boolean strict360 = parseStrict360(req);

        return runOnRenderThreadAsync(() -> collectWorldAuditMeta(cam)).thenCompose(meta -> {
            int maxSlots = Math.clamp(meta.activeMaxSlots(), 1, PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
            CaptureRequest capReq = CaptureRequest.stageStripWithSlices(
                    safeLabel, false,
                    List.of(
                            new CaptureRequest.BufferSliceSpec(
                                    FrameVramAuditAnalyzer.SLICE_U_FRAME,
                                    EngineGraphResource.U_FRAME,
                                    0L, FrameUniformsLayout.BYTE_SIZE),
                            new CaptureRequest.BufferSliceSpec(
                                    FrameVramAuditAnalyzer.SLICE_SECTION_ORDER,
                                    EngineGraphResource.SECTION_ORDER,
                                    0L, (long) maxSlots * 4L),
                            new CaptureRequest.BufferSliceSpec(
                                    FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                                    EngineGraphResource.SECTION_METAS,
                                    0L, (long) maxSlots * SectionMetaLayout.BYTE_SIZE)));

            return coordinator.armCapture(capReq).thenApplyAsync(snap -> FrameVramAuditAnalyzer.analyze(
                    new FrameVramAuditAnalyzer.AuditInput(
                            snap, meta.camX(), meta.camY(), meta.camZ(),
                            meta.vanillaRdChunks(), meta.r0XzBlocks(), maxSlots, meta.columns(),
                            meta.maxAllowedLod(), meta.lodRingRadiiBlocks(), strict360)))
                    .thenCompose(report -> runOnRenderThreadAsync(() -> formatJson(report, buildDefectDetails(report))));
        }).exceptionally(ex -> errorJson("FRAME_AUDIT_FAILED", unwrapMessage(ex)));
    }

    private record WorldAuditMeta(
            double camX,
            double camY,
            double camZ,
            int vanillaRdChunks,
            double r0XzBlocks,
            int activeMaxSlots,
            int maxAllowedLod,
            float[] lodRingRadiiBlocks,
            List<FrameVramAuditAnalyzer.ColumnAuditInfo> columns
    ) {
    }

    private WorldAuditMeta collectWorldAuditMeta(RenderpearlCameraExtractor.CapturedCameraFrame cam) {
        Minecraft mc = safeMinecraft();
        int rdChunks = 12;
        if (mc != null && mc.options != null) {
            rdChunks = Math.max(2, mc.options.getEffectiveRenderDistance());
        }
        double r0Xz = rdChunks * 16.0 + 16.0;
        int maxSlots = Math.max(1, framePipeline.gpuSession().maxResidentSections());
        var lodMgr = framePipeline.gpuSession().clipmapLodManager();
        int maxAllowedLod = lodMgr.policyTable().maxActiveLod();
        float[] ringRadii = new float[dev.voxelc.core.lod.ClipmapLodManager.CASCADE_COUNT];
        lodMgr.copyRingRadiiBlocks(ringRadii);
        var residency = framePipeline.streamDriver().scheduler().residency();
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols = new ArrayList<>();

        ClientLevel level = mc != null ? mc.level : null;
        if (level != null) {
            int camCx = Math.floorDiv((int) Math.floor(cam.camPosX()), 16);
            int camCz = Math.floorDiv((int) Math.floor(cam.camPosZ()), 16);
            int minSecY = level.getMinSectionY();
            LevelLightEngine lightEngine = level.getLightEngine();
            VclodRegionDiskCache diskCache = framePipeline.vclodDiskCache();
            List<VclodCodec.RegionEntry> scratch = new ArrayList<>(16);
            int scanRadius = Math.min(rdChunks + 2, 40);
            for (int dz = -scanRadius; dz <= scanRadius; dz++) {
                for (int dx = -scanRadius; dx <= scanRadius; dx++) {
                    int cx = camCx + dx;
                    int cz = camCz + dz;
                    LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                    boolean liveLoaded = chunk != null;
                    int topNonAirSy = WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
                    boolean lightReady = false;
                    int evictedSections = 0;
                    if (chunk != null) {
                        LevelChunkSection[] sections = chunk.getSections();
                        for (int i = sections.length - 1; i >= 0; i--) {
                            LevelChunkSection sec = sections[i];
                            if (sec != null && !sec.hasOnlyAir()) {
                                int sy = minSecY + i;
                                if (topNonAirSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                                    topNonAirSy = sy;
                                }
                                if (residency.state(PackedNodeKey.packLod0(cx, sy, cz))
                                        == WorldSectionResidencyTable.State.EVICTED) {
                                    evictedSections++;
                                }
                            }
                        }
                        lightReady = lightEngine == null
                                || lightEngine.lightOnInColumn(SectionPos.getZeroNode(cx, cz));
                    }
                    boolean hasVclod = false;
                    if (diskCache != null) {
                        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
                        int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
                        if (diskCache.isRegionLoadedInRam(rx, rz)) {
                            hasVclod = diskCache.collectLoadedColumnBestLodEntries(cx, cz, (byte) 2, scratch) > 0;
                        }
                    }
                    if (liveLoaded || hasVclod) {
                        cols.add(new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                cx, cz, topNonAirSy, liveLoaded, lightReady, hasVclod, evictedSections));
                    }
                }
            }
        }
        return new WorldAuditMeta(
                cam.camPosX(), cam.camPosY(), cam.camPosZ(), rdChunks, r0Xz,
                maxSlots, maxAllowedLod, ringRadii, cols);
    }

    private List<String> buildDefectDetails(FrameVramAuditAnalyzer.AuditReport report) {
        Minecraft mc = safeMinecraft();
        ClientLevel level = mc != null ? mc.level : null;
        var driver = framePipeline.streamDriver();
        var residency = driver.scheduler().residency();
        List<FrameVramAuditAnalyzer.ColumnDefect> defects = report.transitionBand().defects();
        int cap = Math.min(8, defects.size());
        List<String> details = new ArrayList<>(cap);
        for (int i = 0; i < cap; i++) {
            FrameVramAuditAnalyzer.ColumnDefect d = defects.get(i);
            int topSy = d.topNonAirSy();
            boolean waitLight = driver.isColumnWaitingForLight(d.chunkX(), d.chunkZ());
            boolean skyZero = CowSectionStreamDriver.isColumnSkyAboveZero(level, d.chunkX(), d.chunkZ());
            if (topSy < PackedNodeKey.MIN_NY || topSy > PackedNodeKey.MAX_NY) {
                details.add(String.format(Locale.ROOT,
                        "topNonAirSy=UNKNOWN waitLight=%s skyZero=%s", waitLight, skyZero));
                continue;
            }
            long key = PackedNodeKey.packLod0(d.chunkX(), topSy, d.chunkZ());
            int arenaSlot = framePipeline.gpuSession().findResidentSectionSlot(d.chunkX(), topSy, d.chunkZ());
            details.add(String.format(Locale.ROOT,
                    "state=%s flags=0x%X hasGpu=%s gpuSlot=%d lod=%d waitLight=%s skyZero=%s",
                    residency.state(key), residency.dirtyFlagsOf(key), residency.hasGpuSlot(key),
                    arenaSlot, residency.residentLodOf(key), waitLight, skyZero));
        }
        return details;
    }

    private static String formatJson(FrameVramAuditAnalyzer.AuditReport r, List<String> defectDetails) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("passed", r.passed());
        out.addProperty("viewportWidth", r.width());
        out.addProperty("viewportHeight", r.height());
        out.addProperty("camX", round2(r.camX()));
        out.addProperty("camY", round2(r.camY()));
        out.addProperty("camZ", round2(r.camZ()));
        out.addProperty("vanillaRdChunks", r.vanillaRdChunks());
        out.addProperty("r0XzBlocks", round2(r.r0XzBlocks()));
        out.addProperty("activeSlotsInVram", r.activeSlotsInVram());
        out.addProperty("submittedSlotCount", r.submittedSlotCount());
        out.addProperty("occludedSlotCount", r.occludedSlotCount());
        out.addProperty("renderedSectionCount", r.renderedSectionCount());
        out.addProperty("terrainPixelCount", r.terrainPixelCount());
        out.addProperty("skyPixelCount", r.skyPixelCount());
        out.addProperty("medianTerrainLuma", round4(r.medianTerrainLuma()));
        out.addProperty("insideRdMacroPixelCount", r.insideRdMacroPixelCount());
        out.add("insideRdMacroSections", formatAnomalies(r.insideRdMacroSections()));
        out.addProperty("blackSectionCount", r.blackSectionCount());
        out.add("blackSections", formatAnomalies(r.blackSections()));
        out.addProperty("interiorSkyHolePixelCount", r.interiorSkyHolePixelCount());
        out.addProperty("seamMoatSkyPixelCount", r.seamMoatSkyPixelCount());
        out.addProperty("pinholeSkyPixelCount", r.pinholeSkyPixelCount());
        out.add("holeClusters", formatHoles(r.holeClusters()));

        FrameVramAuditAnalyzer.TransitionBandSummary tb = r.transitionBand();
        JsonObject tbObj = new JsonObject();
        tbObj.addProperty("minCheb", tb.minCheb());
        tbObj.addProperty("maxCheb", tb.maxCheb());
        tbObj.addProperty("expectedColumns", tb.expectedColumns());
        tbObj.addProperty("vramLod0Columns", tb.vramLod0Columns());
        tbObj.addProperty("vramMacroColumns", tb.vramMacroColumns());
        tbObj.addProperty("missingColumns", tb.missingColumns());
        tbObj.addProperty("zeroLightSurfaceSections", tb.zeroLightSurfaceSections());
        tbObj.addProperty("unlitLiveColumns", tb.unlitLiveColumns());
        tbObj.addProperty("insideRdVramMacroColumns", tb.insideRdVramMacroColumns());
        JsonArray defectArr = new JsonArray();
        List<FrameVramAuditAnalyzer.ColumnDefect> defects = tb.defects();
        for (int i = 0; i < defects.size(); i++) {
            FrameVramAuditAnalyzer.ColumnDefect d = defects.get(i);
            JsonObject item = new JsonObject();
            item.addProperty("cx", d.chunkX());
            item.addProperty("cz", d.chunkZ());
            item.addProperty("topSy", d.topNonAirSy());
            item.addProperty("cheb", d.chebDist());
            item.addProperty("live", d.liveLoaded());
            item.addProperty("lightReady", d.lightReady());
            item.addProperty("vramLod", d.vramLod());
            item.addProperty("submitted", d.submitted());
            item.addProperty("occluded", d.occluded());
            item.addProperty("renderedPixels", d.renderedPixels());
            item.addProperty("reason", d.reason());
            if (defectDetails != null && i < defectDetails.size()) {
                item.addProperty("residencyDebug", defectDetails.get(i));
            }
            defectArr.add(item);
        }
        tbObj.add("defects", defectArr);
        out.add("transitionBand", tbObj);

        JsonObject trObj = new JsonObject();
        trObj.addProperty("vramTranslucentSections", r.translucent().vramTranslucentSections());
        trObj.addProperty("submittedTranslucentSections", r.translucent().submittedTranslucentSections());
        trObj.addProperty("pixelsModifiedByTranslucent", r.translucent().pixelsModifiedByTranslucent());
        out.add("translucent", trObj);

        FrameVramAuditAnalyzer.LodIntegritySummary li = r.lodIntegrity();
        JsonObject liObj = new JsonObject();
        liObj.addProperty("maxAllowedLod", li.maxAllowedLod());
        liObj.addProperty("disallowedLodSlotCount", li.disallowedLodSlotCount());
        liObj.addProperty("disallowedLodPixelCount", li.disallowedLodPixelCount());
        liObj.addProperty("outsideRdStaleLod0SlotCount", li.outsideRdStaleLod0SlotCount());
        liObj.addProperty("outsideRdStaleLod0PixelCount", li.outsideRdStaleLod0PixelCount());
        liObj.addProperty("mixedLodColumnCount", li.mixedLodColumnCount());
        liObj.addProperty("lodRingMismatchSlotCount", li.lodRingMismatchSlotCount());
        liObj.addProperty("insideRdEvictedSectionCount", li.insideRdEvictedSectionCount());
        liObj.add("samples", formatAnomalies(li.samples()));
        out.add("lodIntegrity", liObj);
        return out.toString();
    }

    private static JsonArray formatAnomalies(List<FrameVramAuditAnalyzer.SectionAnomaly> items) {
        JsonArray arr = new JsonArray();
        for (FrameVramAuditAnalyzer.SectionAnomaly a : items) {
            JsonObject o = new JsonObject();
            o.addProperty("slot", a.ownerSlot());
            o.addProperty("sx", a.sx());
            o.addProperty("sy", a.sy());
            o.addProperty("sz", a.sz());
            o.addProperty("lod", a.lod());
            o.addProperty("cheb", a.chebDist());
            o.addProperty("pixels", a.renderedPixels());
            o.addProperty("avgLuma", round4(a.avgLuma()));
            o.addProperty("uniformLightFlag", a.uniformLightFlag());
            o.addProperty("uniformLightHex", String.format(Locale.ROOT, "0x%02X", a.uniformLightByte() & 0xFF));
            o.addProperty("submitted", a.submitted());
            o.addProperty("occluded", a.occluded());
            o.addProperty("sampleX", a.sampleX());
            o.addProperty("sampleY", a.sampleY());
            arr.add(o);
        }
        return arr;
    }

    private static JsonArray formatHoles(List<FrameVramAuditAnalyzer.HoleCluster> items) {
        JsonArray arr = new JsonArray();
        for (FrameVramAuditAnalyzer.HoleCluster c : items) {
            JsonObject o = new JsonObject();
            o.addProperty("minX", c.minX());
            o.addProperty("minY", c.minY());
            o.addProperty("maxX", c.maxX());
            o.addProperty("maxY", c.maxY());
            o.addProperty("centerX", c.centerX());
            o.addProperty("centerY", c.centerY());
            o.addProperty("pixels", c.pixelCount());
            o.addProperty("seamMoat", c.seamMoat());
            arr.add(o);
        }
        return arr;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static <T> CompletableFuture<T> runOnRenderThreadAsync(Supplier<T> task) {
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.isSameThread()) {
            return CompletableFuture.completedFuture(task.get());
        }
        return mc.submit(task);
    }

    private static String unwrapMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur != null && cur.getMessage() != null ? cur.getMessage() : String.valueOf(cur);
    }

    private static String errorJson(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", Objects.requireNonNullElse(message, ""));
        return out.toString();
    }

    private static boolean parseStrict360(JsonObject req) {
        return optionalBoolean(req, "strict360") || optionalBoolean(req, "strict360Eviction");
    }

    private static boolean optionalBoolean(JsonObject req, String key) {
        if (req == null || !req.has(key) || req.get(key).isJsonNull()) {
            return false;
        }
        var el = req.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Field '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }
}
