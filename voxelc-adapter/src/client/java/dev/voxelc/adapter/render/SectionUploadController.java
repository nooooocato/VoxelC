package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns dual-budget section drain/upload throttling and unconditional {@code syncPendingUploads}
 * draining for {@link VmaRegionArena} section uploads, reusing {@link BackgroundSectionPacker}
 * whenever an unpackaged {@link TerrainCoordinator.CompletedSection} arrives.
 */
final class SectionUploadController {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    static final long DEFAULT_UPLOAD_TIME_BUDGET_NANOS = 350_000L;
    static final double DEFAULT_STAGING_WATERMARK_RATIO = 0.75;
    static final int MIN_UPLOADS_BEFORE_TIME_BUDGET = 2;

    /**
     * Callback notifying Minecraft's renderer to retire {@code TransientBlock}s replaced by a
     * compiled section.
     */
    @FunctionalInterface
    interface TransientBlockRemovalNotifier {
        void removeTransientBlocksInSection(long sectionNode, long compileStartNanos);
    }

    /** Callback notifying {@code CowSectionStreamDriver} of the real GPU upload/empty outcome. */
    @FunctionalInterface
    interface SectionUploadOutcomeListener {
        void onSectionUploadOutcome(
                int sx, int sy, int sz, byte lodLevel, boolean uploaded, boolean empty);
    }

    /**
     * Predicate checking whether chunk column {@code (chunkX, chunkZ)} is currently live-loaded in
     * Vanilla.
     */
    @FunctionalInterface
    interface LiveChunkLoadedChecker {
        boolean isLiveChunkLoaded(int chunkX, int chunkZ);
    }

    private final SectionCompileHooks sectionCompileHooks;
    private final TransientBlockRemovalNotifier transientBlockRemovalNotifier;
    private volatile SectionUploadOutcomeListener uploadOutcomeListener;
    private volatile LiveChunkLoadedChecker liveChunkLoadedChecker = (_, _) -> true;
    private boolean loggedFirstSectionUpload;
    private long failedUploadCount;

    SectionUploadController() {
        this(new SectionCompileHooks(), SectionUploadController::removeLiveTransientBlocks);
    }

    SectionUploadController(SectionCompileHooks sectionCompileHooks) {
        this(sectionCompileHooks, SectionUploadController::removeLiveTransientBlocks);
    }

    SectionUploadController(
            SectionCompileHooks sectionCompileHooks,
            TransientBlockRemovalNotifier transientBlockRemovalNotifier) {
        this.sectionCompileHooks = sectionCompileHooks;
        this.transientBlockRemovalNotifier =
                Objects.requireNonNull(
                        transientBlockRemovalNotifier, "transientBlockRemovalNotifier");
    }

    private static void removeLiveTransientBlocks(long sectionNode, long compileStartNanos) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.levelRenderer != null) {
                mc.levelRenderer.removeTransientBlocksInSection(sectionNode, compileStartNanos);
            }
        } catch (Throwable _) {
            // Headless unit test without live Minecraft client/LevelRenderer.
        }
    }

    void setUploadOutcomeListener(SectionUploadOutcomeListener listener) {
        this.uploadOutcomeListener = listener;
    }

    void setLiveChunkLoadedChecker(LiveChunkLoadedChecker checker) {
        this.liveChunkLoadedChecker = checker != null ? checker : (_, _) -> true;
    }

    void resetFirstUploadLog() {
        loggedFirstSectionUpload = false;
    }

    /**
     * Drains synchronous edits unconditionally plus priority/background uploads under a dual budget
     * ({@code 2.0 ms} frame time + {@code 75%} staging slab watermark) into {@link VmaRegionArena}
     * using the current frame's camera and frustum planes from {@code ctx}.
     *
     * @return {@code true} if at least one section was uploaded
     */
    boolean drainAndUploadSections(
            VmaRegionArena arena,
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx) {
        long stagingCapacityBytes = runtime != null ? runtime.stagingSlabCapacityBytes() : 0L;
        long stagingWatermarkBytes =
                (long) (stagingCapacityBytes * DEFAULT_STAGING_WATERMARK_RATIO);
        return drainAndUploadSections(
                arena,
                runtime,
                coordinator,
                maxUploads,
                ctx,
                DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                stagingWatermarkBytes);
    }

    boolean drainAndUploadSections(
            VmaRegionArena arena,
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx,
            long uploadTimeBudgetNanos,
            long lod0StagingWatermarkBytes) {
        if (arena == null || runtime == null || ctx == null) {
            return false;
        }
        RenderpearlCameraExtractor.CapturedCameraFrame camFrame = ctx.cameraFrame();
        boolean hasFrustum = camFrame != null && ctx.hasFrustumPlanes();
        float[] frustumPlanes = ctx.frustumPlanes();
        double camX = camFrame != null ? camFrame.camPosX() : 0.0;
        double camY = camFrame != null ? camFrame.camPosY() : 0.0;
        double camZ = camFrame != null ? camFrame.camPosZ() : 0.0;
        int camSecX = camFrame != null ? Math.floorDiv((int) Math.floor(camX), 16) : 0;
        int camSecZ = camFrame != null ? Math.floorDiv((int) Math.floor(camZ), 16) : 0;
        long frameIndex = ctx.frameIndex();
        long stagingCapacityBytes = runtime.stagingSlabCapacityBytes();
        long effectiveTimeBudgetNanos =
                uploadTimeBudgetNanos > 0L
                        ? uploadTimeBudgetNanos
                        : DEFAULT_UPLOAD_TIME_BUDGET_NANOS;
        long stagingWatermarkBytes =
                lod0StagingWatermarkBytes > 0L
                        ? Math.min(lod0StagingWatermarkBytes, stagingCapacityBytes)
                        : (long) (stagingCapacityBytes * DEFAULT_STAGING_WATERMARK_RATIO);

        boolean[] anyAdmitted = {false};
        // Even while Schmidt-trigger admission pause is active, keep draining a bounded slice so
        // empty tombstones, DIRTY_LIGHT updates, and visible in-frustum LOD 0 sections never stall
        // behind a full 128-item pendingUpload queue (VmaRegionArena still rejects non-urgent
        // items).
        int bgBudget = arena.isAdmissionPaused() ? Math.min(16, maxUploads) : maxUploads;
        int minUploads =
                (uploadTimeBudgetNanos > 0L
                                && uploadTimeBudgetNanos
                                        <= WorldStreamingStage1Coordinator
                                                .STAGE1_UPLOAD_BUDGET_CAP_NANOS)
                        ? 1
                        : MIN_UPLOADS_BEFORE_TIME_BUDGET;
        int uploadedCount =
                drainWithDualBudget(
                        coordinator,
                        bgBudget,
                        effectiveTimeBudgetNanos,
                        stagingWatermarkBytes,
                        stagingCapacityBytes,
                        runtime::stagingSlabUsedBytes,
                        System::nanoTime,
                        () -> false,
                        minUploads,
                        sec -> {
                            if (uploadCompletedSection(
                                    arena,
                                    sec,
                                    camSecX,
                                    camSecZ,
                                    frameIndex,
                                    hasFrustum,
                                    frustumPlanes,
                                    camX,
                                    camY,
                                    camZ)) {
                                anyAdmitted[0] = true;
                            }
                        });

        if (!loggedFirstSectionUpload && anyAdmitted[0] && arena.residentCount() > 0) {
            loggedFirstSectionUpload = true;
            LOGGER.info(
                    "VoxelC uploaded first {} sections (total resident={}, allocatedQuadSlots={}).",
                    uploadedCount,
                    arena.residentCount(),
                    arena.allocatedVoxelQuadSlots());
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
                coordinator,
                maxUploads,
                timeBudgetNanos,
                stagingWatermarkBytes,
                0L,
                stagingUsedBytesSupplier,
                nanoTimeSupplier,
                uploader);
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
        return drainWithDualBudget(
                coordinator,
                maxUploads,
                timeBudgetNanos,
                stagingWatermarkBytes,
                hardStagingCapacityBytes,
                stagingUsedBytesSupplier,
                nanoTimeSupplier,
                () -> false,
                uploader);
    }

    static int drainWithDualBudget(
            TerrainCoordinator coordinator,
            int maxUploads,
            long timeBudgetNanos,
            long stagingWatermarkBytes,
            long hardStagingCapacityBytes,
            LongSupplier stagingUsedBytesSupplier,
            LongSupplier nanoTimeSupplier,
            BooleanSupplier stopBackgroundUploads,
            Consumer<TerrainCoordinator.CompletedSection> uploader) {
        return drainWithDualBudget(
                coordinator,
                maxUploads,
                timeBudgetNanos,
                stagingWatermarkBytes,
                hardStagingCapacityBytes,
                stagingUsedBytesSupplier,
                nanoTimeSupplier,
                stopBackgroundUploads,
                1,
                uploader);
    }

    static int drainWithDualBudget(
            TerrainCoordinator coordinator,
            int maxUploads,
            long timeBudgetNanos,
            long stagingWatermarkBytes,
            long hardStagingCapacityBytes,
            LongSupplier stagingUsedBytesSupplier,
            LongSupplier nanoTimeSupplier,
            BooleanSupplier stopBackgroundUploads,
            int minUploadsBeforeTimeBudget,
            Consumer<TerrainCoordinator.CompletedSection> uploader) {
        long startNanos = nanoTimeSupplier.getAsLong();
        int minTimeUploads = Math.max(1, minUploadsBeforeTimeBudget);
        int uploaded = 0;

        while (true) {
            if (hardStagingCapacityBytes > 0L
                    && uploaded >= 1
                    && stagingUsedBytesSupplier.getAsLong() >= hardStagingCapacityBytes) {
                break;
            }
            TerrainCoordinator.CompletedSection syncItem = coordinator.pollSyncUpload();
            if (syncItem == null) {
                break;
            }
            uploader.accept(syncItem);
            uploaded++;
        }

        while (true) {
            if ((uploaded >= minTimeUploads
                            && (nanoTimeSupplier.getAsLong() - startNanos) >= timeBudgetNanos)
                    || (uploaded >= 1
                            && stagingUsedBytesSupplier.getAsLong() >= stagingWatermarkBytes)) {
                break;
            }
            TerrainCoordinator.CompletedSection prio = coordinator.pollPriorityUpload();
            if (prio == null) {
                break;
            }
            uploader.accept(prio);
            uploaded++;
        }
        int bgUploaded = 0;
        while (bgUploaded < maxUploads) {
            if (stopBackgroundUploads != null && stopBackgroundUploads.getAsBoolean()) {
                break;
            }
            if ((uploaded >= minTimeUploads
                            && (nanoTimeSupplier.getAsLong() - startNanos) >= timeBudgetNanos)
                    || (uploaded >= 1
                            && stagingUsedBytesSupplier.getAsLong() >= stagingWatermarkBytes)) {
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

    boolean uploadCompletedSectionForTest(
            VmaRegionArena arena,
            TerrainCoordinator.CompletedSection sec,
            int camSecX,
            int camSecZ,
            long frameIndex) {
        return uploadCompletedSection(
                arena, sec, camSecX, camSecZ, frameIndex, false, null, 0, 0, 0);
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
        PackedSectionPayload packed =
                sec.packed() != null
                        ? sec.packed()
                        : SectionPayloadPacker.packDirect(
                                sec.extracted().snapshot(),
                                sec.extracted().stream1().quads(),
                                true);
        int voxelQuadCount = packed.voxelQuadCount();
        ByteBuffer voxelBuf = ByteBuffer.wrap(packed.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN);
        int generalQuadCount = packed.generalQuadCount();
        ByteBuffer generalBuf =
                ByteBuffer.wrap(packed.generalQuads()).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lightBuf = ByteBuffer.wrap(packed.lightGrid()).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer biomeBuf =
                ByteBuffer.wrap(packed.biomePalette(), 0, packed.biomePaletteBytes())
                        .order(ByteOrder.LITTLE_ENDIAN);
        boolean hasTranslucent = packed.hasTranslucent();
        short visibilityMask = packed.visibilityMask();

        VmaRegionArena.SectionKey sectionKey =
                new VmaRegionArena.SectionKey(sec.sectionX(), sec.sectionY(), sec.sectionZ());
        long sectionNode = SectionPos.asLong(sec.sectionX(), sec.sectionY(), sec.sectionZ());
        long compileStartNanos = sec.compileStartNanos();
        // Never commit a late-arriving in-flight LOD 0 upload for a chunk that has already unloaded
        // from ClientChunkCache (prevents stale LOD 0 slots stranding past RD+2).
        if (packed.lodLevel() == 0
                && !liveChunkLoadedChecker.isLiveChunkLoaded(sec.sectionX(), sec.sectionZ())) {
            notifyUploadOutcome(
                    sec.sectionX(), sec.sectionY(), sec.sectionZ(), (byte) 0, false, false);
            return false;
        }
        // Single GPU writer per tier: SectionUploadController uploads strictly L0_LIVE sections;
        // NestedMonotoneResidencyController owns 100% of horizon (L1_1M / L1_2M / SUPER) residency.
        if (packed.lodLevel() > 0) {
            notifyUploadOutcome(
                    sec.sectionX(),
                    sec.sectionY(),
                    sec.sectionZ(),
                    (byte) packed.lodLevel(),
                    false,
                    true);
            return false;
        }
        if (packed.lightOnly()) {
            SectionMetaLayout.LightUniformity uniformity =
                    SectionMetaLayout.detectUniformLight(packed.lightGrid());
            int chebDist = chebyshevDistXz(sectionKey, camSecX, camSecZ);
            boolean updated =
                    arena.updateSectionLighting(
                            sectionKey, lightBuf, uniformity, frameIndex, chebDist);
            notifyUploadOutcome(
                    sec.sectionX(),
                    sec.sectionY(),
                    sec.sectionZ(),
                    (byte) packed.lodLevel(),
                    updated,
                    false);
            return updated;
        }
        boolean hasRenderableQuads = voxelQuadCount > 0 || generalQuadCount > 0;
        if (sectionCompileHooks != null) {
            sectionCompileHooks.recordTrackedSectionY(sec.sectionY());
        }
        if (!hasRenderableQuads) {
            arena.recordEmptySection(sectionKey, visibilityMask);
            notifyUploadOutcome(
                    sec.sectionX(),
                    sec.sectionY(),
                    sec.sectionZ(),
                    (byte) packed.lodLevel(),
                    false,
                    true);
            if (compileStartNanos > 0L) {
                transientBlockRemovalNotifier.removeTransientBlocksInSection(
                        sectionNode, compileStartNanos);
            }
            return false;
        }

        boolean uploaded =
                arena.uploadSection(
                                SectionUploadPayload.builder(
                                                sectionKey,
                                                frameIndex,
                                                key ->
                                                        !hasLastCamera
                                                                || SectionFrustumCuller
                                                                        .intersectsSection(
                                                                                lastFrustumPlanes,
                                                                                key.sx(),
                                                                                key.sy(),
                                                                                key.sz(),
                                                                                lastCamX,
                                                                                lastCamY,
                                                                                lastCamZ),
                                                key -> chebyshevDistXz(key, camSecX, camSecZ))
                                        .voxelQuads(voxelBuf, voxelQuadCount)
                                        .generalQuads(generalBuf, generalQuadCount)
                                        .lightGrid(lightBuf)
                                        .biomePalette(biomeBuf)
                                        .hasTranslucent(hasTranslucent)
                                        .visibilityMask(visibilityMask)
                                        .stream1Bounds(packed.stream1Bounds())
                                        .stream0Hints(packed.stream0Hints())
                                        .lodLevel(packed.lodLevel())
                                        .residencyTier(ResidencyTier.L0_LIVE)
                                        .build())
                        != null;
        notifyUploadOutcome(
                sec.sectionX(),
                sec.sectionY(),
                sec.sectionZ(),
                (byte) packed.lodLevel(),
                uploaded,
                false);
        if (!uploaded) {
            failedUploadCount++;
        }
        if (uploaded && compileStartNanos > 0L) {
            transientBlockRemovalNotifier.removeTransientBlocksInSection(
                    sectionNode, compileStartNanos);
        }
        return uploaded;
    }

    long failedUploadCount() {
        return failedUploadCount;
    }

    private void notifyUploadOutcome(
            int sx, int sy, int sz, byte lodLevel, boolean uploaded, boolean empty) {
        SectionUploadOutcomeListener listener = uploadOutcomeListener;
        if (listener != null) {
            listener.onSectionUploadOutcome(sx, sy, sz, lodLevel, uploaded, empty);
        }
    }

    static int chebyshevDistXz(VmaRegionArena.SectionKey key, int camSecX, int camSecZ) {
        return Math.max(Math.abs(key.sx() - camSecX), Math.abs(key.sz() - camSecZ));
    }
}
