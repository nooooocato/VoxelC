package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.world.BackgroundSectionPacker;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import net.minecraft.core.SectionPos;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.meshing.GreedyMesher;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.meshing.VoxelCoords;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Owns dual-budget section drain/upload throttling and CPU-side {@link ByteBuffer} packing
 * for {@link VmaRegionArena} section uploads.
 */
final class SectionUploadController {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    static final long DEFAULT_UPLOAD_TIME_BUDGET_NANOS = 2_000_000L;
    static final double DEFAULT_STAGING_WATERMARK_RATIO = 0.75;

    private final ByteBuffer occupancyScratch =
            ByteBuffer.allocate(VoxelCoords.OCCUPANCY_WORDS * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer lightGridScratch =
            ByteBuffer.allocate(VoxelCoords.PADDED_VOLUME).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer biomePaletteScratch =
            ByteBuffer.allocate(256 * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private final SectionCompileHooks sectionCompileHooks;
    private boolean loggedFirstSectionUpload;

    SectionUploadController() {
        this(new SectionCompileHooks());
    }

    SectionUploadController(SectionCompileHooks sectionCompileHooks) {
        this.sectionCompileHooks = sectionCompileHooks;
    }

    void resetFirstUploadLog() {
        loggedFirstSectionUpload = false;
    }

    /**
     * Drains up to {@code maxUploads} completed section extractions from {@code coordinator} using
     * a dual budget ({@code 2.0 ms} frame time + {@code 75%} staging slab watermark, with at least
     * 1 section guaranteed) and uploads them into {@link VmaRegionArena}.
     *
     * @return {@code true} if at least one section was uploaded
     */
    boolean drainAndUploadSections(
            VmaRegionArena arena,
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            long frameIndex,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            boolean hasLastCamera,
            float[] lastFrustumPlanes,
            double lastCamX,
            double lastCamY,
            double lastCamZ) {
        if (arena == null || runtime == null) {
            return false;
        }
        int camSecX = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16) : 0;
        int camSecZ = camFrame != null ? Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16) : 0;
        long stagingWatermarkBytes = (long) (runtime.stagingSlabCapacityBytes() * DEFAULT_STAGING_WATERMARK_RATIO);
        long stagingCapacityBytes = runtime.stagingSlabCapacityBytes();

        boolean[] anyAdmitted = {false};
        int uploadedCount = drainWithDualBudget(
                coordinator,
                maxUploads,
                DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                stagingWatermarkBytes,
                stagingCapacityBytes,
                runtime::stagingSlabUsedBytes,
                System::nanoTime,
                sec -> {
                    if (uploadCompletedSection(
                            arena, sec, camSecX, camSecZ, frameIndex,
                            hasLastCamera, lastFrustumPlanes, lastCamX, lastCamY, lastCamZ)) {
                        anyAdmitted[0] = true;
                    }
                });

        if (!loggedFirstSectionUpload && anyAdmitted[0] && arena.residentCount() > 0) {
            loggedFirstSectionUpload = true;
            LOGGER.info("VoxelC uploaded first {} sections (total resident={}, allocatedQuadSlots={}).",
                    uploadedCount, arena.residentCount(), arena.allocatedVoxelQuadSlots());
        }
        return anyAdmitted[0];
    }

    static int drainWithDualBudget(
            TerrainCoordinator coordinator,
            int maxUploads,
            long timeBudgetNanos,
            long stagingWatermarkBytes,
            LongSupplier stagingUsedBytesSupplier,
            LongSupplier nanoTimeSupplier,
            Consumer<TerrainCoordinator.CompletedSection> uploader) {
        return drainWithDualBudget(
                coordinator, maxUploads, timeBudgetNanos, stagingWatermarkBytes,
                0L, stagingUsedBytesSupplier, nanoTimeSupplier, uploader);
    }

    static int drainWithDualBudget(
            TerrainCoordinator coordinator,
            int maxUploads,
            long timeBudgetNanos,
            long stagingWatermarkBytes,
            long hardStagingCapacityBytes,
            LongSupplier stagingUsedBytesSupplier,
            LongSupplier nanoTimeSupplier,
            Consumer<TerrainCoordinator.CompletedSection> uploader) {
        long startNanos = nanoTimeSupplier.getAsLong();
        int uploaded = 0;

        // Synchronous player edits / piston compileSync queue drains unconditionally per frame,
        // bounded only by the hard 100% staging capacity guard (never split by 2ms budget).
        TerrainCoordinator.CompletedSection syncItem;
        while ((syncItem = coordinator.pollSyncUpload()) != null) {
            if (hardStagingCapacityBytes > 0L
                    && uploaded >= 1
                    && stagingUsedBytesSupplier.getAsLong() >= hardStagingCapacityBytes) {
                break;
            }
            uploader.accept(syncItem);
            uploaded++;
        }

        TerrainCoordinator.CompletedSection prio;
        while ((prio = coordinator.pollPriorityUpload()) != null) {
            if (uploaded >= 1
                    && ((nanoTimeSupplier.getAsLong() - startNanos) >= timeBudgetNanos
                    || stagingUsedBytesSupplier.getAsLong() >= stagingWatermarkBytes)) {
                break;
            }
            uploader.accept(prio);
            uploaded++;
        }
        int bgUploaded = 0;
        while (bgUploaded < maxUploads) {
            if (uploaded >= 1
                    && ((nanoTimeSupplier.getAsLong() - startNanos) >= timeBudgetNanos
                    || stagingUsedBytesSupplier.getAsLong() >= stagingWatermarkBytes)) {
                break;
            }
            TerrainCoordinator.CompletedSection bg = coordinator.pollBackgroundUpload();
            if (bg == null) {
                break;
            }
            uploader.accept(bg);
            uploaded++;
            bgUploaded++;
        }
        coordinator.pumpQueuedSections();
        return uploaded;
    }

    private boolean uploadCompletedSection(
            VmaRegionArena arena,
            TerrainCoordinator.CompletedSection sec,
            int camSecX,
            int camSecZ,
            long frameIndex,
            boolean hasLastCamera,
            float[] lastFrustumPlanes,
            double lastCamX,
            double lastCamY,
            double lastCamZ) {
        BackgroundSectionPacker.PackedSectionPayload packed = sec.packed();
        ByteBuffer voxelBuf;
        int voxelQuadCount;
        ByteBuffer generalBuf;
        ByteBuffer sidecarBuf;
        int generalQuadCount;
        ByteBuffer occBuf;
        ByteBuffer lightBuf;
        ByteBuffer biomeBuf;
        boolean hasTranslucent;
        short visibilityMask;
        SectionMetaLayout.Stream1Bounds stream1Bounds;
        SectionMetaLayout.Stream0LayoutHints stream0Hints;

        if (packed != null) {
            voxelQuadCount = packed.voxelQuadCount();
            voxelBuf = ByteBuffer.wrap(packed.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN);
            generalQuadCount = packed.generalQuadCount();
            generalBuf = ByteBuffer.wrap(packed.generalQuads()).order(ByteOrder.LITTLE_ENDIAN);
            sidecarBuf = ByteBuffer.wrap(packed.generalLodSidecars()).order(ByteOrder.LITTLE_ENDIAN);
            occBuf = ByteBuffer.wrap(packed.occupancy()).order(ByteOrder.LITTLE_ENDIAN);
            lightBuf = ByteBuffer.wrap(packed.lightGrid()).order(ByteOrder.LITTLE_ENDIAN);
            biomeBuf = ByteBuffer.wrap(packed.biomePalette(), 0, packed.biomePaletteBytes())
                    .order(ByteOrder.LITTLE_ENDIAN);
            hasTranslucent = packed.hasTranslucent();
            visibilityMask = packed.visibilityMask();
            stream1Bounds = packed.stream1Bounds();
            stream0Hints = packed.stream0Hints();
        } else {
            SubchunkExtractor.ExtractedSection ext = sec.extracted();
            SectionSnapshot snap = ext.snapshot();
            GreedyMesher.MeshResult mesh = GreedyMesher.mesh(snap);
            List<QuadData> voxelQuads = mesh.quads();
            List<GeneralQuadLayout.GeneralQuad> generalQuads = ext.stream1Quads();
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> generalSidecars = ext.stream1LodSidecars();
            voxelQuadCount = voxelQuads.size();
            voxelBuf = packVoxelQuads(voxelQuads);
            generalQuadCount = generalQuads.size();
            generalBuf = packGeneralQuads(generalQuads);
            sidecarBuf = packGeneralLodSidecars(generalSidecars, generalQuadCount);
            occBuf = packOccupancy(mesh.occupancyBitmap());
            byte[] lightBytes = snap.lightGrid();
            lightBuf = packLightGrid(lightBytes);
            biomeBuf = packBiomePalette(snap.biomePalette());
            hasTranslucent = generalQuads.stream()
                    .anyMatch(q -> GeneralQuadLayout.renderLayer(q.packedMeta()) == GeneralQuadLayout.LAYER_TRANSLUCENT);
            visibilityMask = SectionVisibilityBuilder.build(snap.solidOpaque(), snap.solidVoxelCount());
            stream1Bounds = SectionMetaLayout.computeSortedBounds(
                    generalQuads, generalSidecars, MicroLodGsonLoader.shared().activeTable()::survivalBucket);
            stream0Hints = SectionMetaLayout.Stream0LayoutHints.of(
                    mesh.dirEnds(),
                    SectionMetaLayout.detectUniformLight(lightBytes));
        }

        VmaRegionArena.SectionKey sectionKey =
                new VmaRegionArena.SectionKey(sec.sectionX(), sec.sectionY(), sec.sectionZ());
        boolean hasRenderableQuads = voxelQuadCount > 0 || generalQuadCount > 0;
        if (sectionCompileHooks != null) {
            sectionCompileHooks.markSectionNonEmpty(
                    SectionPos.asLong(sec.sectionX(), sec.sectionY(), sec.sectionZ()),
                    hasRenderableQuads);
        }
        if (!hasRenderableQuads) {
            // 0-quad sections (pure air or completely buried solid rock) need zero GPU sectionSlots
            // and zero PCIe staging bandwidth; opaque occluders are kept in VmaRegionArena's CPU set.
            arena.recordEmptySection(sectionKey, visibilityMask);
            return false;
        }

        return arena.uploadSection(
                sectionKey,
                voxelBuf, voxelQuadCount,
                generalBuf, sidecarBuf, generalQuadCount,
                occBuf,
                lightBuf,
                biomeBuf,
                hasTranslucent,
                frameIndex,
                key -> !hasLastCamera || SectionFrustumCuller.intersectsSection(
                        lastFrustumPlanes, key.sx(), key.sy(), key.sz(), lastCamX, lastCamY, lastCamZ),
                key -> chebyshevDistXz(key, camSecX, camSecZ),
                visibilityMask,
                stream1Bounds,
                stream0Hints
        ) != null;
    }

    static int chebyshevDistXz(VmaRegionArena.SectionKey key, int camSecX, int camSecZ) {
        return Math.max(Math.abs(key.sx() - camSecX), Math.abs(key.sz() - camSecZ));
    }

    static ByteBuffer packVoxelQuads(List<QuadData> quads) {
        if (quads.isEmpty()) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer buf = ByteBuffer.allocate(quads.size() * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quads.size(); i++) {
            quads.get(i).writeTo(buf, i * QuadData.BYTE_SIZE);
        }
        buf.position(0).limit(quads.size() * QuadData.BYTE_SIZE);
        return buf;
    }

    static ByteBuffer packGeneralQuads(List<GeneralQuadLayout.GeneralQuad> quads) {
        if (quads.isEmpty()) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer buf = ByteBuffer.allocate(quads.size() * GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.writeTo(quads.get(i), buf, i * GeneralQuadLayout.BYTE_SIZE);
        }
        buf.position(0).limit(quads.size() * GeneralQuadLayout.BYTE_SIZE);
        return buf;
    }

    static ByteBuffer packGeneralLodSidecars(
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            int generalQuadCount
    ) {
        if (generalQuadCount <= 0) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer buf = ByteBuffer.allocate(generalQuadCount * StaticGeneralLodSidecarLayout.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < generalQuadCount; i++) {
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar =
                    sidecars != null && i < sidecars.size()
                            ? sidecars.get(i)
                            : StaticGeneralLodSidecarLayout.EMPTY;
            StaticGeneralLodSidecarLayout.writeTo(
                    sidecar, buf, i * StaticGeneralLodSidecarLayout.BYTE_SIZE);
        }
        buf.position(0).limit(generalQuadCount * StaticGeneralLodSidecarLayout.BYTE_SIZE);
        return buf;
    }

    ByteBuffer packOccupancy(long[] words) {
        occupancyScratch.clear();
        for (int i = 0; i < VoxelCoords.OCCUPANCY_WORDS; i++) {
            occupancyScratch.putLong(i * Long.BYTES, words[i]);
        }
        occupancyScratch.position(0).limit(VoxelCoords.OCCUPANCY_WORDS * Long.BYTES);
        return occupancyScratch;
    }

    ByteBuffer packLightGrid(byte[] lightGrid) {
        lightGridScratch.clear();
        lightGridScratch.put(lightGrid, 0, VoxelCoords.PADDED_VOLUME);
        lightGridScratch.position(0).limit(VoxelCoords.PADDED_VOLUME);
        return lightGridScratch;
    }

    static int effectiveBiomePaletteCount(int[] palette) {
        return BackgroundSectionPacker.effectiveBiomePaletteCount(palette);
    }

    ByteBuffer packBiomePalette(int[] palette) {
        biomePaletteScratch.clear();
        int count = effectiveBiomePaletteCount(palette);
        for (int i = 0; i < count; i++) {
            biomePaletteScratch.putInt(i * Integer.BYTES, palette[i]);
        }
        biomePaletteScratch.position(0).limit(count * Integer.BYTES);
        return biomePaletteScratch;
    }
}
