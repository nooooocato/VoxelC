package dev.voxelc.debug.fabric.xray;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.runOnRenderThreadAsync;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.render.GpuRenderSession;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.streaming.StreamingFreezeState;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.debug.core.lod.MacroElevationExtractor;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.ColumnProfile;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.RamDiskLayerState;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.RamDiskSectionEntry;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.SkyRayColumnDiagnostic;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.TelemetryWorldView;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.VanillaLayerState;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.VanillaSectionEntry;
import dev.voxelc.debug.core.lod.QuadtreeTelemetrySnapshotter.VramSectionEntry;
import dev.voxelc.debug.core.probe.RadialLoadOrderOracle;
import dev.voxelc.debug.core.xray.GpuScreenHomographyMath;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.PyramidResidencyCache;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Live 4-layer LOD/Quadtree inspection &amp; crosshair X-ray broadcast service handling {@code
 * /api/inspect/column}, {@code /api/inspect/lod-map}, {@code /api/inspect/xray-latest}, and {@code
 * lodContext} enrichment inside {@link ClientPixelXRayService}.
 */
public final class ClientLodInspectService {

    private static final double DEFAULT_CROSSHAIR_DISTANCE = 256.0;

    private final ClientFramePipeline framePipeline;
    private final VoxelCControlController controlController;
    private final BooleanSupplier freeCamActiveSupplier;
    private final AtomicReference<String> latestCrosshairBroadcastJson = new AtomicReference<>();
    private final RadialLoadOrderOracle.SessionTracker radialLoadTracker =
            new RadialLoadOrderOracle.SessionTracker();
    private volatile Supplier<CompletableFuture<String>> centerPixelXRayRunner;

    public ClientLodInspectService(
            ClientFramePipeline framePipeline,
            VoxelCControlController controlController,
            BooleanSupplier freeCamActiveSupplier) {
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.freeCamActiveSupplier =
                freeCamActiveSupplier != null ? freeCamActiveSupplier : () -> false;
    }

    /**
     * Wires optional GPU center-pixel X-Ray supplier so {@code [} hotkey resolves distant {@code
     * LOD 1..4}.
     */
    public void setCenterPixelXRayRunner(Supplier<CompletableFuture<String>> runner) {
        this.centerPixelXRayRunner = runner;
    }

    /** Handles {@code GET/POST /api/inspect/column?cx=&cz=}. */
    public CompletableFuture<String> handleInspectColumn(JsonObject req) {
        return runOnRenderThreadAsync(() -> inspectColumnOnRenderThread(req))
                .exceptionally(ex -> errorJson("COLUMN_INSPECT_FAILED", unwrapMessage(ex)));
    }

    /** Handles {@code GET/POST /api/inspect/lod-map?centerCx=&centerCz=&radius=}. */
    public CompletableFuture<String> handleInspectLodMap(JsonObject req) {
        return runOnRenderThreadAsync(() -> inspectLodMapOnRenderThread(req))
                .exceptionally(ex -> errorJson("LOD_MAP_FAILED", unwrapMessage(ex)));
    }

    /**
     * Handles {@code GET /api/inspect/xray-latest} returning last hotkey/crosshair 4-layer
     * broadcast.
     */
    public CompletableFuture<String> handleInspectXrayLatest() {
        String latest = latestCrosshairBroadcastJson.get();
        if (latest == null) {
            return CompletableFuture.completedFuture("{\"ok\":true,\"hasLatest\":false}");
        }
        return CompletableFuture.completedFuture(latest);
    }

    /** Builds {@code lodContext} (and SKY ray diagnosis when GPU hit sky) on the render thread. */
    public JsonObject buildPixelLodContextOnRenderThread(
            int targetBlockX,
            int targetBlockZ,
            boolean isSky,
            double camWorldX,
            double camWorldY,
            double camWorldZ,
            GpuScreenHomographyMath.Ray3D rayOrNull,
            double maxDistance) {
        SnapshotState snap = captureSnapshotState(false);
        int cx = Math.floorDiv(targetBlockX, 16);
        int cz = Math.floorDiv(targetBlockZ, 16);
        SkyRayColumnDiagnostic skyDiag = null;
        if (isSky && rayOrNull != null) {
            skyDiag =
                    QuadtreeTelemetrySnapshotter.diagnoseSkyRay(
                            camWorldX,
                            camWorldY,
                            camWorldZ,
                            rayOrNull.dirX(),
                            rayOrNull.dirY(),
                            rayOrNull.dirZ(),
                            maxDistance > 0.0 ? maxDistance : DEFAULT_CROSSHAIR_DISTANCE,
                            snap.ringRadii(),
                            snap.worldView());
            if (skyDiag != null && !skyDiag.traversedColumns().isEmpty()) {
                cx = skyDiag.firstFailingCx();
                cz = skyDiag.firstFailingCz();
            }
        }
        return QuadtreeTelemetrySnapshotter.buildLodContextJson(
                cx,
                cz,
                snap.ringCenterX(),
                snap.ringCenterZ(),
                snap.ringRadii(),
                snap.worldView(),
                skyDiag);
    }

    /**
     * Triggers an interactive crosshair 4-layer LOD X-Ray inspection ({@code [} dev hotkey):
     * prefers GPU {@code VisBuffer64} center-pixel X-Ray (resolves distant {@code LOD 0..4} +
     * {@code diagnoseSkyRay}) and falls back cleanly to a 64 m Vanilla clip when GPU capture is
     * absent.
     */
    public void triggerCrosshairXRay(Minecraft mc) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        Supplier<CompletableFuture<String>> gpuRunner = this.centerPixelXRayRunner;
        if (gpuRunner != null) {
            CompletableFuture<String> fut;
            try {
                fut = gpuRunner.get();
            } catch (RuntimeException _) {
                fut = null;
            }
            if (fut != null) {
                fut.whenComplete((rawJson, ex) ->
                        mc.execute(() -> {
                            if (ex != null || !publishGpuCrosshairXRay(mc, rawJson)) {
                                triggerCrosshairXRayFallback(mc);
                            }
                        }));
                return;
            }
        }
        triggerCrosshairXRayFallback(mc);
    }

    private boolean publishGpuCrosshairXRay(Minecraft mc, String rawJson) {
        if (mc.player == null || rawJson == null || rawJson.isBlank()) {
            return false;
        }
        try {
            JsonObject root = JsonParser.parseString(rawJson).getAsJsonObject();
            if (!root.has("ok") || !root.get("ok").getAsBoolean()) {
                return false;
            }
            JsonObject gpu =
                    root.has("gpu") && root.get("gpu").isJsonObject()
                            ? root.getAsJsonObject("gpu")
                            : null;
            JsonObject lodCtx =
                    root.has("lodContext") && root.get("lodContext").isJsonObject()
                            ? root.getAsJsonObject("lodContext")
                            : null;
            if (lodCtx == null) {
                return false;
            }
            boolean isSky = gpu != null && gpu.has("isSky") && gpu.get("isSky").getAsBoolean();
            int cx = parseIntOr(lodCtx, "cx", 0);
            int cz = parseIntOr(lodCtx, "cz", 0);
            int targetSy = 4;
            if (gpu != null && gpu.has("worldY") && gpu.get("worldY").isJsonPrimitive()) {
                targetSy = Math.floorDiv((int) Math.floor(gpu.get("worldY").getAsDouble()), 16);
            }
            SnapshotState snap = captureSnapshotState(false);
            ColumnProfile col =
                    QuadtreeTelemetrySnapshotter.assembleColumnProfile(
                            cx,
                            cz,
                            snap.ringCenterX(),
                            snap.ringCenterZ(),
                            snap.ringRadii(),
                            snap.worldView());
            String baseSummary =
                    QuadtreeTelemetrySnapshotter.formatCrosshairXRaySummary(col, targetSy);
            StringBuilder chat = new StringBuilder(baseSummary);
            if (gpu != null && !isSky) {
                int hitLod = parseIntOr(gpu, "clipmapLod", -1);
                if (hitLod >= 0) {
                    chat.append(" hit=L").append(hitLod);
                }
                if (gpu.has("worldY") && gpu.get("worldY").isJsonPrimitive()) {
                    chat.append(
                            String.format(Locale.ROOT, " y=%.2f", gpu.get("worldY").getAsDouble()));
                }
            } else if (isSky
                    && lodCtx.has("skyRayDiagnosis")
                    && lodCtx.get("skyRayDiagnosis").isJsonObject()) {
                JsonObject sky = lodCtx.getAsJsonObject("skyRayDiagnosis");
                String diag = sky.has("diagnosis") ? sky.get("diagnosis").getAsString() : "SKY";
                chat.append(" skyDiag=").append(diag);
            }

            JsonObject broadcast = QuadtreeTelemetrySnapshotter.toColumnProfileJsonObject(col);
            broadcast.addProperty("hasLatest", true);
            broadcast.addProperty("source", "gpu_visbuffer");
            broadcast.addProperty("targetSy", targetSy);
            broadcast.addProperty("summary", chat.toString());
            if (lodCtx.has("skyRayDiagnosis")) {
                broadcast.add("skyRayDiagnosis", lodCtx.get("skyRayDiagnosis"));
            }
            broadcast.addProperty("timestampMs", System.currentTimeMillis());
            latestCrosshairBroadcastJson.set(broadcast.toString());
            mc.player.sendSystemMessage(Component.literal("[VoxelC 4L-XRay] " + chat));
            return true;
        } catch (RuntimeException _) {
            return false;
        }
    }

    private void triggerCrosshairXRayFallback(Minecraft mc) {
        if (mc.player == null || mc.level == null) {
            return;
        }
        int targetCx;
        int targetCz;
        int targetSy;
        HitResult hit = mc.hitResult;
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            targetCx = pos.getX() >> 4;
            targetCz = pos.getZ() >> 4;
            targetSy = pos.getY() >> 4;
        } else {
            Vec3 eye = mc.player.getEyePosition(1.0f);
            Vec3 look = mc.player.getViewVector(1.0f);
            HitResult extended =
                    mc.level.clip(
                            new ClipContext(
                                    eye,
                                    eye.add(look.scale(64.0)),
                                    ClipContext.Block.OUTLINE,
                                    ClipContext.Fluid.ANY,
                                    mc.player));
            if (extended instanceof BlockHitResult extBlock
                    && extended.getType() == HitResult.Type.BLOCK) {
                BlockPos pos = extBlock.getBlockPos();
                targetCx = pos.getX() >> 4;
                targetCz = pos.getZ() >> 4;
                targetSy = pos.getY() >> 4;
            } else {
                double probeDist = 48.0;
                double px = eye.x + look.x * probeDist;
                double py = eye.y + look.y * probeDist;
                double pz = eye.z + look.z * probeDist;
                targetCx = Math.floorDiv((int) Math.floor(px), 16);
                targetCz = Math.floorDiv((int) Math.floor(pz), 16);
                targetSy = Math.floorDiv((int) Math.floor(py), 16);
            }
        }
        SnapshotState snap = captureSnapshotState(false);
        ColumnProfile col =
                QuadtreeTelemetrySnapshotter.assembleColumnProfile(
                        targetCx,
                        targetCz,
                        snap.ringCenterX(),
                        snap.ringCenterZ(),
                        snap.ringRadii(),
                        snap.worldView());
        String chatSummary = QuadtreeTelemetrySnapshotter.formatCrosshairXRaySummary(col, targetSy);
        String vanillaDetail = controlController.inspectCrosshair();

        JsonObject broadcast = QuadtreeTelemetrySnapshotter.toColumnProfileJsonObject(col);
        broadcast.addProperty("hasLatest", true);
        broadcast.addProperty("source", "vanilla_clip_fallback");
        broadcast.addProperty("targetSy", targetSy);
        broadcast.addProperty("summary", chatSummary);
        if (vanillaDetail != null && !vanillaDetail.isBlank()) {
            broadcast.addProperty("vanillaInspectorSummary", vanillaDetail);
        }
        broadcast.addProperty("timestampMs", System.currentTimeMillis());
        latestCrosshairBroadcastJson.set(broadcast.toString());

        mc.player.sendSystemMessage(Component.literal("[VoxelC 4L-XRay] " + chatSummary));
    }

    private String inspectColumnOnRenderThread(JsonObject req) {
        SnapshotState snap = captureSnapshotState(false);
        int defaultCx = Math.floorDiv((int) Math.floor(snap.camX()), 16);
        int defaultCz = Math.floorDiv((int) Math.floor(snap.camZ()), 16);
        int cx = parseIntOr(req, "cx", defaultCx);
        int cz = parseIntOr(req, "cz", defaultCz);
        ColumnProfile col =
                QuadtreeTelemetrySnapshotter.assembleColumnProfile(
                        cx,
                        cz,
                        snap.ringCenterX(),
                        snap.ringCenterZ(),
                        snap.ringRadii(),
                        snap.worldView());
        return QuadtreeTelemetrySnapshotter.toColumnProfileJson(col);
    }

    private String inspectLodMapOnRenderThread(JsonObject req) {
        SnapshotState snap = captureSnapshotState(true);
        int defaultCenterCx = Math.floorDiv((int) Math.floor(snap.ringCenterX()), 16);
        int defaultCenterCz = Math.floorDiv((int) Math.floor(snap.ringCenterZ()), 16);
        int centerCx = parseIntOr(req, "centerCx", defaultCenterCx);
        int centerCz = parseIntOr(req, "centerCz", defaultCenterCz);
        int radius = parseIntOr(req, "radius", 24);
        boolean freeCam = freeCamActiveSupplier.getAsBoolean();
        String baseJson =
                QuadtreeTelemetrySnapshotter.buildLodMapJson(
                        centerCx,
                        centerCz,
                        radius,
                        snap.ringCenterX(),
                        snap.ringCenterZ(),
                        snap.frozen(),
                        freeCam,
                        snap.camX(),
                        snap.camY(),
                        snap.camZ(),
                        snap.ringRadii(),
                        snap.r0XzBlocks(),
                        snap.worldView());
        boolean trackRadial = parseBoolOr(req, "trackRadial", false);
        boolean resetRadial = parseBoolOr(req, "resetRadial", false);
        if (!trackRadial && !resetRadial) {
            return baseJson;
        }
        int clampedRadius =
                Math.clamp(radius, 1, QuadtreeTelemetrySnapshotter.MAX_MAP_RADIUS_CHUNKS);
        List<RadialLoadOrderOracle.ChunkCoord> residentL0 = new ArrayList<>();
        for (int cz = centerCz - clampedRadius; cz <= centerCz + clampedRadius; cz++) {
            for (int cx = centerCx - clampedRadius; cx <= centerCx + clampedRadius; cx++) {
                for (VramSectionEntry v : snap.worldView().collectColumnVramSections(cx, cz)) {
                    if (v.active() && v.lod() == 0) {
                        residentL0.add(new RadialLoadOrderOracle.ChunkCoord(cx, cz));
                        break;
                    }
                }
            }
        }
        RadialLoadOrderOracle.Report radial =
                radialLoadTracker.recordSnapshot(
                        centerCx, centerCz, clampedRadius, residentL0, resetRadial);
        JsonObject root = JsonParser.parseString(baseJson).getAsJsonObject();
        root.add("radialLoadOrder", radial.toJsonObject());
        return root.toString();
    }

    private record SnapshotState(
            double camX,
            double camY,
            double camZ,
            double ringCenterX,
            double ringCenterZ,
            boolean frozen,
            float[] ringRadii,
            double r0XzBlocks,
            TelemetryWorldView worldView) {}

    private SnapshotState captureSnapshotState(boolean indexAllVramSlots) {
        FrameContext ctx = framePipeline.frameContext();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = ctx.cameraFrame();
        Minecraft mc = safeMinecraft();
        double camX =
                cam != null
                        ? cam.camPosX()
                        : (mc != null && mc.player != null ? mc.player.getX() : 0.0);
        double camY =
                cam != null
                        ? cam.camPosY()
                        : (mc != null && mc.player != null ? mc.player.getY() : 64.0);
        double camZ =
                cam != null
                        ? cam.camPosZ()
                        : (mc != null && mc.player != null ? mc.player.getZ() : 0.0);

        StreamingFreezeState freezeState = controlController.streamingFreezeState();
        boolean frozen = freezeState != null && freezeState.isFrozen();
        double ringCenterX = frozen ? freezeState.originX() : camX;
        double ringCenterZ = frozen ? freezeState.originZ() : camZ;

        GpuRenderSession gpuSession = framePipeline.gpuSession();
        float[] ringRadii = new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
        gpuSession.copyBaselineRingRadiiBlocks(ringRadii);
        int rdChunks =
                (mc != null && mc.options != null)
                        ? Math.max(2, mc.options.getEffectiveRenderDistance())
                        : 12;
        double r0Xz = rdChunks * 16.0 + 16.0;

        TelemetryWorldView worldView =
                new LiveTelemetryWorldView(
                        mc != null ? mc.level : null,
                        gpuSession,
                        framePipeline.vclodDiskCache(),
                        framePipeline.streamDriver().scheduler().residency(),
                        gpuSession.activeMaxLod(),
                        indexAllVramSlots);
        return new SnapshotState(
                camX, camY, camZ, ringCenterX, ringCenterZ, frozen, ringRadii, r0Xz, worldView);
    }

    private static final class LiveTelemetryWorldView implements TelemetryWorldView {
        private final ClientLevel level;
        private final GpuRenderSession gpuSession;
        private final PyramidResidencyCache residencyCache;
        private final VclodRegionDiskCache diskCache;
        private final WorldSectionResidencyTable residency;
        private final int maxActiveLod;
        private final Map<Long, List<VramSectionEntry>> vramByColumn;
        private final List<VclodCodec.RegionEntry> diskScratch = new ArrayList<>(16);

        private LiveTelemetryWorldView(
                ClientLevel level,
                GpuRenderSession gpuSession,
                VclodRegionDiskCache diskCache,
                WorldSectionResidencyTable residency,
                int maxActiveLod,
                boolean indexAllVramSlots) {
            this.level = level;
            this.gpuSession = gpuSession;
            this.residencyCache = gpuSession.horizonResidencyCache();
            this.diskCache = diskCache;
            this.residency = residency;
            this.maxActiveLod = maxActiveLod;
            this.vramByColumn = indexAllVramSlots ? buildVramColumnIndex(gpuSession) : null;
        }

        private static Map<Long, List<VramSectionEntry>> buildVramColumnIndex(
                GpuRenderSession session) {
            Map<Long, List<VramSectionEntry>> index = new LinkedHashMap<>();
            session.forEachActivePrimarySlot(slot -> {
                if (session.isSlotHidden(slot)) {
                    return;
                }
                VmaRegionArena.ResidentSection rs = session.residentSectionAtSlot(slot);
                SectionMetaLayout.SectionMeta meta = session.sectionMetaAtSlot(slot);
                if (rs == null || meta == null) {
                    return;
                }
                int lodAndFlags = meta.lodAndFlags();
                int shift = SectionMetaLayout.unpackNodeShift(lodAndFlags);
                int ox = rs.key().sx();
                int oz = rs.key().sz();
                int span = 1 << shift;
                VramSectionEntry entry = toVramEntry(slot, rs, meta);
                for (int dz = 0; dz < span; dz++) {
                    for (int dx = 0; dx < span; dx++) {
                        long colKey = VclodRegionDiskCache.packRegionKey(ox + dx, oz + dz);
                        index.computeIfAbsent(colKey, _ -> new ArrayList<>(4)).add(entry);
                    }
                }
            });
            return index;
        }

        private static VramSectionEntry toVramEntry(
                int slot, VmaRegionArena.ResidentSection rs, SectionMetaLayout.SectionMeta meta) {
            int lodAndFlags = meta.lodAndFlags();
            int uLight = meta.uniformLightAndReserved();
            return new VramSectionEntry(
                    slot,
                    SectionMetaLayout.unpackLod(lodAndFlags),
                    SectionMetaLayout.unpackNodeShift(lodAndFlags),
                    rs.key().sx(),
                    rs.key().sy(),
                    rs.key().sz(),
                    SectionMetaLayout.isActive(lodAndFlags),
                    SectionMetaLayout.isFine1mCells(lodAndFlags),
                    rs.voxelQuadCount(),
                    rs.generalQuadCount(),
                    SectionMetaLayout.hasUniformLight(lodAndFlags),
                    SectionMetaLayout.unpackUniformSkyLight(uLight),
                    SectionMetaLayout.unpackUniformBlockLight(uLight));
        }

        @Override
        public List<PyramidResidencyCache.NodeSnapshot> collectColumnResidencyPath(int cx, int cz) {
            if (residencyCache == null) {
                return List.of();
            }
            return residencyCache.inspectActiveNodesInColumn(cx, cz);
        }

        @Override
        public List<PyramidResidencyCache.NodeSnapshot> collectAllResidentNodes() {
            return residencyCache != null ? residencyCache.inspectAllResidentNodes() : List.of();
        }

        @Override
        public List<VramSectionEntry> collectColumnVramSections(int cx, int cz) {
            if (vramByColumn != null) {
                return vramByColumn.getOrDefault(
                        VclodRegionDiskCache.packRegionKey(cx, cz), List.of());
            }
            List<VramSectionEntry> found = new ArrayList<>();
            gpuSession.forEachActivePrimarySlot(slot -> {
                if (gpuSession.isSlotHidden(slot)) {
                    return;
                }
                VmaRegionArena.ResidentSection rs = gpuSession.residentSectionAtSlot(slot);
                SectionMetaLayout.SectionMeta meta = gpuSession.sectionMetaAtSlot(slot);
                if (rs == null || meta == null) {
                    return;
                }
                int shift = SectionMetaLayout.unpackNodeShift(meta.lodAndFlags());
                int span = 1 << shift;
                int ox = rs.key().sx();
                int oz = rs.key().sz();
                if (cx >= ox && cx < ox + span && cz >= oz && cz < oz + span) {
                    found.add(toVramEntry(slot, rs, meta));
                }
            });
            return found;
        }

        @Override
        public RamDiskLayerState readColumnRamDiskState(int cx, int cz) {
            if (diskCache == null) {
                return RamDiskLayerState.EMPTY;
            }
            int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
            int px = rx >> 1;
            int pz = rz >> 1;
            boolean ramRes = diskCache.isRegionLoadedInRam(rx, rz);
            boolean ramLod1 = diskCache.hasLod1RegionData(rx, rz);
            boolean diskPersisted = diskCache.hasPersistedRegion(rx, rz);
            boolean dirty = diskCache.isRegionDirty(rx, rz);
            boolean rollupPending = diskCache.isPageRollupPending(px, pz);

            List<RamDiskSectionEntry> secEntries = new ArrayList<>();
            if (ramRes) {
                int count =
                        diskCache.collectLoadedColumnBestLodEntries(
                                cx, cz, (byte) 1, 4, diskScratch);
                for (int i = 0; i < count; i++) {
                    VclodCodec.RegionEntry e = diskScratch.get(i);
                    int sy = PackedNodeKey.originSectionY(e.sectionKey());
                    int lod = e.lodLevel() & 0xFF;
                    MacroElevationExtractor.ElevationSummary elev =
                            MacroElevationExtractor.extractFromRegionEntry(e, cx, cz);
                    int sky = (e.uniformLight() >> 4) & 0xF;
                    secEntries.add(
                            new RamDiskSectionEntry(
                                    sy,
                                    lod,
                                    1 << lod,
                                    e.fine1m(),
                                    elev.topSurfaceY(),
                                    elev.topWaterY(),
                                    sky));
                }
            }
            return new RamDiskLayerState(
                    ramRes, ramLod1, diskPersisted, dirty, rollupPending, secEntries);
        }

        @Override
        public VanillaLayerState readColumnVanillaState(int cx, int cz) {
            if (level == null) {
                return VanillaLayerState.UNLOADED;
            }
            LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
            int minSy = level.getMinSectionY();
            int maxSy = level.getMaxSectionY() - 1;
            if (chunk == null) {
                return new VanillaLayerState(false, false, minSy, maxSy, List.of());
            }
            LevelLightEngine light = level.getLightEngine();
            boolean lightReady =
                    light == null || light.lightOnInColumn(SectionPos.getZeroNode(cx, cz));
            LevelChunkSection[] sections = chunk.getSections();
            List<VanillaSectionEntry> secList = new ArrayList<>(sections.length);
            for (int i = sections.length - 1; i >= 0; i--) {
                int sy = minSy + i;
                LevelChunkSection sec = sections[i];
                boolean onlyAir = sec == null || sec.hasOnlyAir();
                String resName =
                        residency != null
                                ? residency.state(PackedNodeKey.packLod0(cx, sy, cz)).name()
                                : "UNKNOWN";
                int sky =
                        light != null
                                ? light.getLayerListener(LightLayer.SKY)
                                        .getLightValue(SectionPos.of(cx, sy, cz).center())
                                : 15;
                secList.add(
                        new VanillaSectionEntry(sy, onlyAir, resName, sky, Double.NaN, Double.NaN));
            }
            return new VanillaLayerState(true, lightReady, minSy, maxSy, secList);
        }

        @Override
        public boolean overlapsLod0(int cx, int cz) {
            boolean hasLod0 = false;
            boolean hasHorizon = false;
            for (VramSectionEntry v : collectColumnVramSections(cx, cz)) {
                if (!v.active()) {
                    continue;
                }
                if (v.lod() == 0) {
                    hasLod0 = true;
                } else {
                    hasHorizon = true;
                }
            }
            return hasLod0 && hasHorizon;
        }

        @Override
        public int maxActiveLod() {
            return maxActiveLod;
        }
    }

    private static boolean parseBoolOr(JsonObject req, String key, boolean fallback) {
        if (req == null || !req.has(key) || req.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = req.get(key);
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()) {
            return el.getAsBoolean();
        }
        String s = el.getAsString().trim();
        return s.isEmpty() ? fallback : Boolean.parseBoolean(s);
    }

    private static int parseIntOr(JsonObject req, String key, int fallback) {
        if (req == null || !req.has(key) || req.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = req.get(key);
        try {
            if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
                return el.getAsInt();
            }
            String s = el.getAsString().trim();
            return s.isEmpty() ? fallback : Integer.parseInt(s);
        } catch (NumberFormatException _) {
            throw new IllegalArgumentException(
                    String.format(Locale.ROOT, "Invalid integer field '%s': %s", key, el));
        }
    }
}
