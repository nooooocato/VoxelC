package dev.voxelc.debug.fabric.xray;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.runOnRenderThreadAsync;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.render.GpuRenderSession;
import dev.voxelc.adapter.render.RetainedLod0HandoffTracker;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.xray.FrameVramAuditAnalyzer;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LevelLightEngine;

/**
 * Live single-frame GPU VRAM + full-screen {@code VIS_BUFFER} + {@code R0_xz} transition-band audit
 * service backing {@code /api/inspect/frame-audit}. Captures {@code STAGE_STRIP} plus {@code
 * U_FRAME}, {@code SECTION_ORDER}, and {@code SECTION_METAS} in one cold-path N+3 frame and
 * delegates full-screen / VRAM analysis to {@link FrameVramAuditAnalyzer}.
 */
public final class ClientFrameVramAuditService {

    private static final int MAX_ACTIVE_TRAIL_COLUMNS = 8_192;
    private static final int MAX_SENTINEL_AUDIT_SLOTS = 64;
    private static final int MAX_SENTINEL_QUADS_PER_SLOT = 16;
    private static final int SENTINEL_LOD_BAND_COUNT = 4;

    private record PreparedAuditCapture(
            int maxSlots, List<CaptureRequest.BufferSliceSpec> slices) {}

    private final ClientFramePipeline framePipeline;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;
    private final LongOpenHashSet recentLiveColumnTrail = new LongOpenHashSet(1024);
    private final LongArrayFIFOQueue recentLiveColumnOrder = new LongArrayFIFOQueue(1024);
    private String lastTrailWorldName = "";
    private int lastTrailCamCx = Integer.MIN_VALUE;
    private int lastTrailCamCz = Integer.MIN_VALUE;
    private int lastTrailRd = -1;
    private int staticTrailTickSkip;

    public ClientFrameVramAuditService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier) {
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.coordinatorSupplier =
                Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
    }

    /**
     * Executes a single-frame VRAM + full-screen visibility audit for {@code
     * /api/inspect/frame-audit}.
     */
    public CompletableFuture<String> handleFrameAudit(JsonObject req) {
        FrameContext ctx = framePipeline.frameContext();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = ctx.cameraFrame();
        if (cam == null) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "CAMERA_FRAME_UNAVAILABLE",
                            "No rendered world camera frame captured yet"));
        }
        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "CAPTURE_COORDINATOR_UNAVAILABLE",
                            "GPU capture coordinator unavailable"));
        }
        String label =
                (req != null && req.has("label") && !req.get("label").isJsonNull())
                        ? req.get("label").getAsString().trim()
                        : "frame_audit";
        if (label.isEmpty()) {
            label = "frame_audit";
        }
        final String safeLabel = label;
        final boolean strict360 = parseStrict360(req);
        final boolean checkUnbakedMoats = optionalBoolean(req, "checkUnbakedMoats");
        final boolean activeFlightHandoff =
                optionalBoolean(req, "activeFlightHandoff") || checkUnbakedMoats;

        return runOnRenderThreadAsync(
                        () -> {
                            GpuRenderSession gpuSession = framePipeline.gpuSession();
                            int maxSlots =
                                    Math.clamp(
                                            Math.max(1, gpuSession.maxResidentSections()),
                                            1,
                                            PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
                            return new PreparedAuditCapture(
                                    maxSlots, buildAuditBufferSlices(gpuSession, maxSlots));
                        })
                .thenCompose(prepared -> {
                    int maxSlots = prepared.maxSlots();
                    CaptureRequest capReq =
                            CaptureRequest.stageStripWithSlices(
                                    safeLabel, false, prepared.slices());

                    AtomicReference<WorldAuditMeta> boundMeta = new AtomicReference<>();
                    FrameContext preFc = framePipeline.frameContext();
                    RenderpearlCameraExtractor.CapturedCameraFrame preCam = preFc.cameraFrame();
                    RenderpearlCameraExtractor.CapturedCameraFrame refCam =
                            preCam != null ? preCam : cam;
                    double preAnchorX =
                            preFc.streamingFrozen() ? preFc.freezeOriginX() : refCam.camPosX();
                    double preAnchorZ =
                            preFc.streamingFrozen() ? preFc.freezeOriginZ() : refCam.camPosZ();
                    Minecraft preMc = safeMinecraft();
                    int preRd =
                            (preMc != null && preMc.options != null)
                                    ? Math.max(2, preMc.options.getEffectiveRenderDistance())
                                    : 12;
                    VclodRegionDiskCache preDisk = framePipeline.vclodDiskCache();
                    return CompletableFuture.runAsync(() ->
                                    prewarmBandSuperNodePages(
                                            preDisk,
                                            Math.floorDiv((int) Math.floor(preAnchorX), 16),
                                            Math.floorDiv((int) Math.floor(preAnchorZ), 16),
                                            preRd))
                            .thenCompose(_ ->
                                    coordinator.armCapture(
                                            capReq,
                                            () -> {
                                                RenderpearlCameraExtractor.CapturedCameraFrame
                                                        liveCam =
                                                                framePipeline
                                                                        .frameContext()
                                                                        .cameraFrame();
                                                boundMeta.set(
                                                        collectWorldAuditMeta(
                                                                liveCam != null ? liveCam : cam,
                                                                maxSlots,
                                                                checkUnbakedMoats,
                                                                activeFlightHandoff));
                                            }))
                            .thenApplyAsync(snap -> {
                                WorldAuditMeta meta = boundMeta.get();
                                if (meta == null) {
                                    throw new IllegalStateException(
                                            "Audit metadata was not captured on bound GPU frame");
                                }
                                return FrameVramAuditAnalyzer.analyze(
                                        new FrameVramAuditAnalyzer.AuditInput(
                                                snap,
                                                meta.camX(),
                                                meta.camY(),
                                                meta.camZ(),
                                                meta.vanillaRdChunks(),
                                                meta.r0XzBlocks(),
                                                maxSlots,
                                                meta.columns(),
                                                meta.maxAllowedLod(),
                                                meta.lodRingRadiiBlocks(),
                                                strict360,
                                                meta.dormantHiddenSlots(),
                                                checkUnbakedMoats,
                                                activeFlightHandoff,
                                                meta.ringAnchorX(),
                                                meta.ringAnchorY(),
                                                meta.ringAnchorZ(),
                                                meta.columnScanRadius()));
                            })
                            .thenCompose(report ->
                                    runOnRenderThreadAsync(
                                            () -> formatJson(report, buildDefectDetails(report))));
                })
                .exceptionally(ex -> errorJson("FRAME_AUDIT_FAILED", unwrapMessage(ex)));
    }

    private static List<CaptureRequest.BufferSliceSpec> buildAuditBufferSlices(
            GpuRenderSession gpuSession, int maxSlots) {
        List<CaptureRequest.BufferSliceSpec> slices = new ArrayList<>(3 + MAX_SENTINEL_AUDIT_SLOTS);
        slices.add(
                new CaptureRequest.BufferSliceSpec(
                        FrameVramAuditAnalyzer.SLICE_U_FRAME,
                        EngineGraphResource.U_FRAME,
                        0L,
                        FrameUniformsLayout.BYTE_SIZE));
        slices.add(
                new CaptureRequest.BufferSliceSpec(
                        FrameVramAuditAnalyzer.SLICE_SECTION_ORDER,
                        EngineGraphResource.SECTION_ORDER,
                        0L,
                        (long) maxSlots * 4L));
        slices.add(
                new CaptureRequest.BufferSliceSpec(
                        FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                        EngineGraphResource.SECTION_METAS,
                        0L,
                        (long) maxSlots * SectionMetaLayout.BYTE_SIZE));

        IntArrayList[] byLod = new IntArrayList[SENTINEL_LOD_BAND_COUNT];
        for (int b = 0; b < SENTINEL_LOD_BAND_COUNT; b++) {
            byLod[b] = new IntArrayList(32);
        }
        for (int s = 0; s < maxSlots; s++) {
            if (!gpuSession.isSlotActive(s) || gpuSession.isSlotHidden(s)) {
                continue;
            }
            SectionMetaLayout.SectionMeta sm = gpuSession.sectionMetaAtSlot(s);
            if (sm == null || sm.voxelQuadCount() <= 0 || sm.voxelQuadOffset() < 0) {
                continue;
            }
            int flags = sm.lodAndFlags();
            if ((flags & SectionMetaLayout.FLAG_ACTIVE) == 0) {
                continue;
            }
            int lod = SectionMetaLayout.unpackLod(flags);
            if (lod >= 1) {
                byLod[Math.clamp(lod - 1, 0, SENTINEL_LOD_BAND_COUNT - 1)].add(s);
            }
        }
        int[] take = new int[SENTINEL_LOD_BAND_COUNT];
        int remaining = MAX_SENTINEL_AUDIT_SLOTS;
        while (remaining > 0) {
            boolean progressed = false;
            for (int b = 0; b < SENTINEL_LOD_BAND_COUNT && remaining > 0; b++) {
                if (take[b] < byLod[b].size()) {
                    take[b]++;
                    remaining--;
                    progressed = true;
                }
            }
            if (!progressed) {
                break;
            }
        }
        for (int b = 0; b < SENTINEL_LOD_BAND_COUNT; b++) {
            IntArrayList band = byLod[b];
            int count = take[b];
            int total = band.size();
            for (int i = 0; i < count; i++) {
                int slot = band.getInt((int) ((long) i * total / count));
                SectionMetaLayout.SectionMeta sm = gpuSession.sectionMetaAtSlot(slot);
                if (sm == null || sm.voxelQuadCount() <= 0 || sm.voxelQuadOffset() < 0) {
                    continue;
                }
                long voxelOffset = Integer.toUnsignedLong(sm.voxelQuadOffset());
                long byteLength =
                        (long) Math.min(MAX_SENTINEL_QUADS_PER_SLOT, sm.voxelQuadCount())
                                * QuadData.BYTE_SIZE;
                slices.add(
                        new CaptureRequest.BufferSliceSpec(
                                FrameVramAuditAnalyzer.SLICE_SENTINEL_QUAD_PREFIX
                                        + slot
                                        + "_"
                                        + voxelOffset,
                                EngineGraphResource.QUADS,
                                voxelOffset * QuadData.BYTE_SIZE,
                                byteLength));
            }
        }
        return slices;
    }

    /**
     * Records currently live-loaded chunk columns around the camera into the bounded active travel
     * trail.
     */
    public void recordLiveColumnTrail(Minecraft mc, String activeWorldName) {
        if (mc == null
                || mc.level == null
                || mc.player == null
                || framePipeline.frameContext().streamingFrozen()) {
            return;
        }
        String worldKey = activeWorldName != null ? activeWorldName : "";
        if (!worldKey.equals(lastTrailWorldName)) {
            recentLiveColumnTrail.clear();
            recentLiveColumnOrder.clear();
            lastTrailWorldName = worldKey;
            lastTrailCamCx = Integer.MIN_VALUE;
            lastTrailCamCz = Integer.MIN_VALUE;
            lastTrailRd = -1;
            staticTrailTickSkip = 0;
        }
        int rd =
                mc.options != null
                        ? Math.clamp(mc.options.getEffectiveRenderDistance(), 2, 32)
                        : 12;
        int camCx = Math.floorDiv((int) Math.floor(mc.player.getX()), 16);
        int camCz = Math.floorDiv((int) Math.floor(mc.player.getZ()), 16);
        if (camCx == lastTrailCamCx && camCz == lastTrailCamCz && rd == lastTrailRd) {
            if (++staticTrailTickSkip < 10) {
                return;
            }
            staticTrailTickSkip = 0;
        } else {
            lastTrailCamCx = camCx;
            lastTrailCamCz = camCz;
            lastTrailRd = rd;
            staticTrailTickSkip = 0;
        }
        ClientLevel level = mc.level;
        LevelLightEngine lightEngine = level.getLightEngine();
        var l0EmptyMask = framePipeline.streamDriver().l0EmptyMaskTable();
        int minSecY = level.getMinSectionY();
        for (int dz = -rd; dz <= rd; dz++) {
            for (int dx = -rd; dx <= rd; dx++) {
                int cx = camCx + dx;
                int cz = camCz + dz;
                if (!l0EmptyMask.isColumnLiveLoaded(cx, cz)) {
                    continue;
                }
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk != null) {
                    int topSy = findTopNonAirSectionY(chunk, minSecY);
                    boolean topL0Known =
                            topSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                                    && l0EmptyMask.isL0Known(cx, topSy, cz);
                    boolean lightReady =
                            topL0Known
                                    && (lightEngine == null
                                            || lightEngine.lightOnInColumn(
                                                    SectionPos.getZeroNode(cx, cz)))
                                    && !CowSectionStreamDriver.isColumnSkyAboveZero(level, cx, cz);
                    if (shouldRecordActiveTrailColumn(true, lightReady, topL0Known)) {
                        rememberLiveColumn(cx, cz);
                    }
                }
            }
        }
    }

    private static int findTopNonAirSectionY(LevelChunk chunk, int minSecY) {
        LevelChunkSection[] sections = chunk.getSections();
        for (int i = sections.length - 1; i >= 0; i--) {
            LevelChunkSection sec = sections[i];
            if (sec != null && !sec.hasOnlyAir()) {
                return minSecY + i;
            }
        }
        return WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
    }

    static boolean shouldRecordActiveTrailColumn(
            boolean liveLoaded, boolean lightReady, boolean topSurfaceL0Known) {
        return liveLoaded && lightReady && topSurfaceL0Known;
    }

    static void prewarmBandSuperNodePages(
            VclodRegionDiskCache diskCache, int anchorCx, int anchorCz, int rdChunks) {
        if (diskCache == null) {
            return;
        }
        int bandRadius = Math.max(2, rdChunks) + 2;
        int minPx = (anchorCx - bandRadius) >> 4;
        int maxPx = (anchorCx + bandRadius) >> 4;
        int minPz = (anchorCz - bandRadius) >> 4;
        int maxPz = (anchorCz + bandRadius) >> 4;
        for (int pz = minPz; pz <= maxPz; pz++) {
            for (int px = minPx; px <= maxPx; px++) {
                int probeCx = px << 4;
                int probeCz = pz << 4;
                if (diskCache.cachedLod2ColumnOccupancy(probeCx, probeCz) >= 0) {
                    continue;
                }
                int baseRx = px << 1;
                int baseRz = pz << 1;
                boolean anyPersisted =
                        diskCache.hasPersistedRegion(baseRx, baseRz)
                                || diskCache.hasPersistedRegion(baseRx + 1, baseRz)
                                || diskCache.hasPersistedRegion(baseRx, baseRz + 1)
                                || diskCache.hasPersistedRegion(baseRx + 1, baseRz + 1);
                if (!anyPersisted) {
                    continue;
                }
                try {
                    diskCache.loadSuperNodePageSync(2, px, pz);
                } catch (Exception _) {
                    // Best-effort read-only cache warm for deterministic audit classification
                }
            }
        }
    }

    private void rememberLiveColumn(int cx, int cz) {
        long colKey = PackedNodeKey.columnKey(0, cx, cz);
        if (recentLiveColumnTrail.add(colKey)) {
            recentLiveColumnOrder.enqueue(colKey);
            while (recentLiveColumnOrder.size() > MAX_ACTIVE_TRAIL_COLUMNS) {
                recentLiveColumnTrail.remove(recentLiveColumnOrder.dequeueLong());
            }
        }
    }

    private record WorldAuditMeta(
            double camX,
            double camY,
            double camZ,
            double ringAnchorX,
            double ringAnchorY,
            double ringAnchorZ,
            int vanillaRdChunks,
            double r0XzBlocks,
            int activeMaxSlots,
            int maxAllowedLod,
            float[] lodRingRadiiBlocks,
            boolean[] dormantHiddenSlots,
            int columnScanRadius,
            List<FrameVramAuditAnalyzer.ColumnAuditInfo> columns) {}

    private WorldAuditMeta collectWorldAuditMeta(
            RenderpearlCameraExtractor.CapturedCameraFrame cam,
            int cappedSlots,
            boolean checkUnbakedMoats,
            boolean activeFlightHandoff) {
        Minecraft mc = safeMinecraft();
        FrameContext fc = framePipeline.frameContext();
        boolean streamingFrozen = fc.streamingFrozen();
        double ringAnchorX = streamingFrozen ? fc.freezeOriginX() : cam.camPosX();
        double ringAnchorY = streamingFrozen ? fc.freezeOriginY() : cam.camPosY();
        double ringAnchorZ = streamingFrozen ? fc.freezeOriginZ() : cam.camPosZ();
        int rdChunks = 12;
        if (mc != null && mc.options != null) {
            rdChunks = Math.max(2, mc.options.getEffectiveRenderDistance());
        }
        double r0Xz = rdChunks * 16.0 + 16.0;
        boolean[] dormantHiddenSlots = new boolean[cappedSlots];
        var gpuSession = framePipeline.gpuSession();
        // Exclude both dormant hidden parents AND already-evicted slots waiting in N+3
        // deferredFreeRing
        // whose GPU SECTION_METAS entry still carries FLAG_ACTIVE until 3-frame GPU-safe zeroing
        // drains.
        for (int s = 0; s < cappedSlots; s++) {
            if (!gpuSession.isSlotActive(s) || gpuSession.isSlotHidden(s)) {
                dormantHiddenSlots[s] = true;
            }
        }
        int maxAllowedLod = gpuSession.activeMaxLod();
        float[] ringRadii = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
        gpuSession.copyBaselineRingRadiiBlocks(ringRadii);
        var streamDriver = framePipeline.streamDriver();
        var residency = streamDriver.scheduler().residency();
        var l0EmptyMask = streamDriver.l0EmptyMaskTable();
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols = new ArrayList<>();

        ClientLevel level = mc != null ? mc.level : null;
        int columnScanRadius = -1;
        if (level != null) {
            IntegratedServer server = mc.getSingleplayerServer();
            ServerLevel serverLevel = server != null ? server.getLevel(level.dimension()) : null;
            int anchorCx = Math.floorDiv((int) Math.floor(ringAnchorX), 16);
            int anchorCz = Math.floorDiv((int) Math.floor(ringAnchorZ), 16);
            int minSecY = level.getMinSectionY();
            LevelLightEngine lightEngine = level.getLightEngine();
            VclodRegionDiskCache diskCache = framePipeline.vclodDiskCache();
            List<VclodCodec.RegionEntry> scratch = new ArrayList<>(16);
            int minBand = Math.max(1, rdChunks - 2);
            int maxBand = rdChunks + 2;
            int retainMaxMargin = RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS;
            boolean activelyMoving = framePipeline.isRetainedLod0ActivelyMoving();
            int scanRadius = Math.min(rdChunks + retainMaxMargin, 44);
            int horizonScanRadius = diskCache != null ? 64 : scanRadius;
            columnScanRadius = horizonScanRadius;
            for (int dz = -scanRadius; dz <= scanRadius; dz++) {
                for (int dx = -scanRadius; dx <= scanRadius; dx++) {
                    int cx = anchorCx + dx;
                    int cz = anchorCz + dz;
                    int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                    LevelChunk chunk =
                            level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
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
                                if (topNonAirSy
                                        == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                                    topNonAirSy = sy;
                                }
                                if (residency.state(PackedNodeKey.packLod0(cx, sy, cz))
                                        == WorldSectionResidencyTable.State.EVICTED) {
                                    evictedSections++;
                                }
                            }
                        }
                        lightReady =
                                (lightEngine == null
                                                || lightEngine.lightOnInColumn(
                                                        SectionPos.getZeroNode(cx, cz)))
                                        && !CowSectionStreamDriver.isColumnSkyAboveZero(
                                                level, cx, cz);
                    }
                    boolean hasLoadedLod1 =
                            diskCache != null && diskCache.hasLoadedColumnLod1Data(cx, cz);
                    boolean hasVclod = resolveColumnHasVclod(diskCache, cx, cz, scratch);
                    boolean rawTopSurfaceL0Known =
                            topNonAirSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                                    && l0EmptyMask.isL0Known(cx, topNonAirSy, cz);
                    if (!streamingFrozen
                            && shouldRecordActiveTrailColumn(
                                    liveLoaded, lightReady, rawTopSurfaceL0Known)) {
                        rememberLiveColumn(cx, cz);
                    }
                    boolean inActiveTrail =
                            recentLiveColumnTrail.contains(PackedNodeKey.columnKey(0, cx, cz));
                    boolean waitLight = liveLoaded && streamDriver.isColumnWaitingForLight(cx, cz);
                    if (waitLight && (streamingFrozen || activeFlightHandoff)) {
                        lightReady = false;
                    }
                    boolean pendingFrozenInitialUpload = false;
                    if (streamingFrozen
                            && liveLoaded
                            && !inActiveTrail
                            && topNonAirSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                            && evictedSections == 0) {
                        long topKey = PackedNodeKey.packLod0(cx, topNonAirSy, cz);
                        WorldSectionResidencyTable.State topState = residency.state(topKey);
                        boolean hasGpu =
                                residency.hasGpuSlot(topKey)
                                        || gpuSession.findResidentSectionSlot(cx, topNonAirSy, cz)
                                                >= 0;
                        pendingFrozenInitialUpload =
                                isPendingFrozenInitialUpload(
                                        true,
                                        true,
                                        false,
                                        topNonAirSy,
                                        0,
                                        hasGpu,
                                        waitLight,
                                        topState);
                    }
                    boolean effectiveLiveLoaded = liveLoaded && !pendingFrozenInitialUpload;
                    boolean effectiveLightReady = lightReady && !pendingFrozenInitialUpload;
                    boolean effectiveInActiveTrail = inActiveTrail && !pendingFrozenInitialUpload;
                    int effectiveTopNonAirSy =
                            pendingFrozenInitialUpload
                                    ? WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                                    : topNonAirSy;
                    boolean inBand = cheb >= minBand && cheb <= maxBand;
                    boolean retainedForUnbakedHandoff =
                            isRetainedForUnbakedHandoff(
                                    activeFlightHandoff,
                                    effectiveLiveLoaded,
                                    !effectiveLiveLoaded
                                            && framePipeline.isRetainedLod0Column(cx, cz),
                                    hasLoadedLod1,
                                    activelyMoving,
                                    cheb,
                                    rdChunks);
                    boolean topSurfaceL0Known =
                            effectiveTopNonAirSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                                    && l0EmptyMask.isL0Known(cx, effectiveTopNonAirSy, cz);
                    final int colX = cx;
                    final int colZ = cz;
                    boolean serverChunkGenerated =
                            resolveServerChunkGenerated(
                                    pendingFrozenInitialUpload,
                                    effectiveLiveLoaded,
                                    hasVclod,
                                    effectiveInActiveTrail,
                                    cheb <= maxBand,
                                    serverLevel != null,
                                    () ->
                                            serverLevel
                                                            .getChunkSource()
                                                            .chunkMap
                                                            .getLatestStatus(
                                                                    ChunkPos.pack(colX, colZ))
                                                    == ChunkStatus.FULL);
                    boolean includeColumn =
                            effectiveLiveLoaded
                                    || hasVclod
                                    || effectiveInActiveTrail
                                    || retainedForUnbakedHandoff
                                    || (cheb <= maxBand
                                            && ((inBand && checkUnbakedMoats)
                                                    || !serverChunkGenerated
                                                    || streamingFrozen));
                    if (includeColumn) {
                        cols.add(
                                new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                        cx,
                                        cz,
                                        effectiveTopNonAirSy,
                                        effectiveLiveLoaded,
                                        effectiveLightReady,
                                        hasVclod,
                                        evictedSections,
                                        effectiveInActiveTrail,
                                        retainedForUnbakedHandoff,
                                        topSurfaceL0Known,
                                        serverChunkGenerated));
                    }
                }
            }
            if (diskCache != null && horizonScanRadius > scanRadius) {
                collectOuterHorizonBakedColumns(
                        diskCache,
                        anchorCx,
                        anchorCz,
                        scanRadius,
                        horizonScanRadius,
                        scratch,
                        cols);
            }
        }
        return new WorldAuditMeta(
                cam.camPosX(),
                cam.camPosY(),
                cam.camPosZ(),
                ringAnchorX,
                ringAnchorY,
                ringAnchorZ,
                rdChunks,
                r0Xz,
                cappedSlots,
                maxAllowedLod,
                ringRadii,
                dormantHiddenSlots,
                columnScanRadius,
                cols);
    }

    private void collectOuterHorizonBakedColumns(
            VclodRegionDiskCache diskCache,
            int anchorCx,
            int anchorCz,
            int innerScanRadius,
            int horizonScanRadius,
            List<VclodCodec.RegionEntry> scratch,
            List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols) {
        int minRx = (anchorCx - horizonScanRadius) >> VclodRegionDiskCache.REGION_SHIFT;
        int maxRx = (anchorCx + horizonScanRadius) >> VclodRegionDiskCache.REGION_SHIFT;
        int minRz = (anchorCz - horizonScanRadius) >> VclodRegionDiskCache.REGION_SHIFT;
        int maxRz = (anchorCz + horizonScanRadius) >> VclodRegionDiskCache.REGION_SHIFT;
        for (int rz = minRz; rz <= maxRz; rz++) {
            int baseCz = rz << VclodRegionDiskCache.REGION_SHIFT;
            for (int rx = minRx; rx <= maxRx; rx++) {
                if (!diskCache.hasRegionData(rx, rz)) {
                    continue;
                }
                int baseCx = rx << VclodRegionDiskCache.REGION_SHIFT;
                for (int lz = 0; lz < 8; lz++) {
                    int cz = baseCz + lz;
                    int adz = Math.abs(cz - anchorCz);
                    if (adz > horizonScanRadius) {
                        continue;
                    }
                    for (int lx = 0; lx < 8; lx++) {
                        int cx = baseCx + lx;
                        int cheb = Math.max(Math.abs(cx - anchorCx), adz);
                        if (cheb <= innerScanRadius || cheb > horizonScanRadius) {
                            continue;
                        }
                        if (resolveColumnHasVclod(diskCache, cx, cz, scratch)) {
                            boolean inTrail =
                                    recentLiveColumnTrail.contains(
                                            PackedNodeKey.columnKey(0, cx, cz));
                            cols.add(
                                    new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                            cx,
                                            cz,
                                            WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                            false,
                                            false,
                                            true,
                                            0,
                                            inTrail,
                                            false,
                                            false,
                                            true));
                        }
                    }
                }
            }
        }
    }

    /**
     * Classifies post-freeze-arrived live chunks whose initial GPU upload was blocked solely by
     * streaming freeze. Never masks pre-freeze {@code inActiveTrail} columns or already-{@code
     * DISPATCHED} sections.
     */
    static boolean isPendingFrozenInitialUpload(
            boolean streamingFrozen,
            boolean liveLoaded,
            boolean inActiveTrail,
            int topNonAirSy,
            int evictedSections,
            boolean hasGpu,
            boolean waitLight,
            WorldSectionResidencyTable.State topState) {
        return streamingFrozen
                && liveLoaded
                && !inActiveTrail
                && topNonAirSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                && evictedSections == 0
                && !hasGpu
                && topState != WorldSectionResidencyTable.State.DISPATCHED
                && (waitLight
                        || topState == WorldSectionResidencyTable.State.UNKNOWN
                        || topState == WorldSectionResidencyTable.State.DIRTY);
    }

    /**
     * Resolves whether the integrated server has generated column {@code (cx, cz)} to {@code
     * ChunkStatus.FULL}. Even under {@code streamingFrozen && !liveLoaded}, still queries {@code
     * isServerChunkFull} instead of hardcoding {@code false} so {@code checkUnbakedMoats} remains
     * active while frozen.
     */
    static boolean resolveServerChunkGenerated(
            boolean pendingFrozenInitialUpload,
            boolean effectiveLiveLoaded,
            boolean hasVclod,
            boolean effectiveInActiveTrail,
            boolean withinBand,
            boolean serverLevelPresent,
            BooleanSupplier isServerChunkFull) {
        if (pendingFrozenInitialUpload && !hasVclod && !effectiveInActiveTrail) {
            return false;
        }
        if (!effectiveLiveLoaded
                && !hasVclod
                && !effectiveInActiveTrail
                && withinBand
                && serverLevelPresent) {
            return isServerChunkFull.getAsBoolean();
        }
        return true;
    }

    /**
     * Wait-free check whether column {@code (cx, cz)} has renderable {@code .vclod5} data in RAM or
     * persisted on disk (including clean-RAM-evicted {@code LOD 1} quadrants and persisted {@code
     * LOD 2..4} pyramid pages).
     */
    static boolean resolveColumnHasVclod(
            VclodRegionDiskCache diskCache, int cx, int cz, List<VclodCodec.RegionEntry> scratch) {
        if (diskCache == null) {
            return false;
        }
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        if (diskCache.isRegionLoadedInRam(rx, rz)) {
            int found = diskCache.collectLoadedColumnBestLodEntries(cx, cz, (byte) 2, scratch);
            for (int i = 0; i < found; i++) {
                VclodCodec.RegionEntry e = scratch.get(i);
                if (!e.isTombstone()
                        && (e.packedVoxelQuads().length > 0 || e.macroCards16().length > 0)) {
                    return true;
                }
            }
            return diskCache.isColumnKnownBackedByLod1(cx, cz)
                    || (diskCache.hasPersistedRegion(rx, rz)
                            && !diskCache.hasLod1RegionData(rx, rz)
                            && diskCache.cachedLod2ColumnOccupancy(cx, cz) != 0);
        }
        if (diskCache.isColumnKnownBackedByLod1(cx, cz)) {
            return true;
        }
        if (!diskCache.hasPersistedRegion(rx, rz)) {
            return false;
        }
        if (!diskCache.isRegionDirty(rx, rz) && diskCache.cachedLod2ColumnOccupancy(cx, cz) == 0) {
            return false;
        }
        return !diskCache.isColumnKnownMissingLod1(cx, cz) || !diskCache.hasLod1RegionData(rx, rz);
    }

    /**
     * Determines whether an outer {@code L0_LIVE} column during active mid-flight audit ({@code
     * checkUnbakedMoats == true}) belongs to the bounded {@code L0 -> L1} handoff or C2ME
     * server-unload-lag window (strictly bounded to {@code cheb <= rdChunks +
     * MAX_RETAIN_MARGIN_CHUNKS} and always {@code false} when settled).
     */
    static boolean isRetainedForUnbakedHandoff(
            boolean checkUnbakedMoats,
            boolean liveLoaded,
            boolean isRetainedColumn,
            boolean hasVclod,
            boolean activelyMoving,
            int cheb,
            int rdChunks) {
        if (!checkUnbakedMoats) {
            return false;
        }
        int retainMaxMargin = RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS;
        if (liveLoaded) {
            return activelyMoving && cheb <= rdChunks + retainMaxMargin;
        }
        int movingWarmMargin = RetainedLod0HandoffTracker.MOVING_WARM_RETAIN_MARGIN_CHUNKS;
        return isRetainedColumn
                && ((!hasVclod && cheb <= rdChunks + retainMaxMargin)
                        || (activelyMoving && cheb <= rdChunks + movingWarmMargin));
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
            boolean skyZero =
                    CowSectionStreamDriver.isColumnSkyAboveZero(level, d.chunkX(), d.chunkZ());
            if (topSy < PackedNodeKey.MIN_NY || topSy > PackedNodeKey.MAX_NY) {
                details.add(
                        String.format(
                                Locale.ROOT,
                                "topNonAirSy=UNKNOWN waitLight=%s skyZero=%s",
                                waitLight,
                                skyZero));
                continue;
            }
            long key = PackedNodeKey.packLod0(d.chunkX(), topSy, d.chunkZ());
            int arenaSlot =
                    framePipeline
                            .gpuSession()
                            .findResidentSectionSlot(d.chunkX(), topSy, d.chunkZ());
            details.add(
                    String.format(
                            Locale.ROOT,
                            "state=%s flags=0x%X hasGpu=%s gpuSlot=%d lod=%d waitLight=%s skyZero=%s",
                            residency.state(key),
                            residency.dirtyFlagsOf(key),
                            residency.hasGpuSlot(key),
                            arenaSlot,
                            residency.residentLodOf(key),
                            waitLight,
                            skyZero));
        }
        return details;
    }

    private static String formatJson(
            FrameVramAuditAnalyzer.AuditReport r, List<String> defectDetails) {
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
        tbObj.addProperty("inFrustumMissingColumns", tb.inFrustumMissingColumns());
        tbObj.addProperty("unbakedMoatColumns", tb.unbakedMoatColumns());
        tbObj.addProperty(
                "vanillaUnloadedOrUngeneratedColumns", tb.vanillaUnloadedOrUngeneratedColumns());
        tbObj.addProperty("zeroLightSurfaceSections", tb.zeroLightSurfaceSections());
        tbObj.addProperty("unlitLiveColumns", tb.unlitLiveColumns());
        tbObj.addProperty("insideRdVramMacroColumns", tb.insideRdVramMacroColumns());
        tbObj.addProperty(
                "inFrustumInsideRdVramMacroColumns", tb.inFrustumInsideRdVramMacroColumns());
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
        trObj.addProperty(
                "submittedTranslucentSections", r.translucent().submittedTranslucentSections());
        trObj.addProperty(
                "pixelsModifiedByTranslucent", r.translucent().pixelsModifiedByTranslucent());
        out.add("translucent", trObj);

        FrameVramAuditAnalyzer.LodIntegritySummary li = r.lodIntegrity();
        JsonObject liObj = new JsonObject();
        liObj.addProperty("maxAllowedLod", li.maxAllowedLod());
        liObj.addProperty("disallowedLodSlotCount", li.disallowedLodSlotCount());
        liObj.addProperty("disallowedLodPixelCount", li.disallowedLodPixelCount());
        liObj.addProperty("outsideRdStaleLod0SlotCount", li.outsideRdStaleLod0SlotCount());
        liObj.addProperty("outsideRdStaleLod0PixelCount", li.outsideRdStaleLod0PixelCount());
        liObj.addProperty(
                "retainedUnbakedHandoffLod0SlotCount", li.retainedUnbakedHandoffLod0SlotCount());
        liObj.addProperty("mixedLodColumnCount", li.mixedLodColumnCount());
        liObj.addProperty("lodRingMismatchSlotCount", li.lodRingMismatchSlotCount());
        liObj.addProperty("insideRdEvictedSectionCount", li.insideRdEvictedSectionCount());
        liObj.addProperty("sentinelMaterialSlotCount", li.sentinelMaterialSlotCount());
        liObj.addProperty("sentinelMaterialQuadCount", li.sentinelMaterialQuadCount());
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
            o.addProperty(
                    "uniformLightHex",
                    String.format(Locale.ROOT, "0x%02X", a.uniformLightByte() & 0xFF));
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
}
