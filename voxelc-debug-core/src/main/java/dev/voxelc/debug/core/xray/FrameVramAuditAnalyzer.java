package dev.voxelc.debug.core.xray;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Zero-blind-spot single-frame VRAM + full-screen {@code VIS_BUFFER} + {@code R0_xz}
 * transition-band auditor. Scans every pixel of {@code VIS_BUFFER} and {@code AFTER_TRANSLUCENT}
 * together with {@code uSectionMetas}, {@code uSectionOrder}, and {@code uOccludedList} from one
 * cold-path {@code STAGE_STRIP} capture to surface:
 *
 * <ul>
 *   <li>Inside-RD macro {@code LOD >= 1} contamination (both full-screen pixels and VRAM slots);
 *   <li>Pitch-black sunlit sections ({@code avgLuma < 0.018} and/or {@code FLAG_UNIFORM_LIGHT
 *       0x00});
 *   <li>Enclosed interior sky holes (4-connected top-sky flood-fill) and {@code LOD 0 <-> LOD >= 1}
 *       moats;
 *   <li>{@code R0_xz} transition-band ({@code cheb in [RD-2, RD+2]}) VRAM residency &amp;
 *       submission parity.
 * </ul>
 */
public final class FrameVramAuditAnalyzer {

    public static final String SLICE_U_FRAME = "uFrame";
    public static final String SLICE_SECTION_ORDER = "sectionOrder";
    public static final String SLICE_SECTION_METAS = "sectionMetas";

    private static final double DARK_PIXEL_LUMA_THRESHOLD = 0.018;
    private static final double SUNLIT_SCENE_MEDIAN_LUMA_MIN = 0.08;
    private static final int MIN_RENDERED_PIXELS_FOR_BLACK_SECTION = 16;
    private static final int MIN_INTERIOR_HOLE_CLUSTER_PIXELS = 36;
    private static final int MIN_SEAM_MOAT_CLUSTER_PIXELS = 16;
    private static final int MAX_REPORTED_SAMPLES = 16;

    private FrameVramAuditAnalyzer() {}

    /** Authoritative CPU-side column state sampled for live-loaded or known-horizon columns. */
    public record ColumnAuditInfo(
            int chunkX,
            int chunkZ,
            int topNonAirSy,
            boolean liveLoaded,
            boolean lightReady,
            boolean hasVclodData,
            int evictedSectionCount,
            boolean inActiveTrail,
            boolean retainedForUnbakedHandoff,
            boolean topSurfaceL0Known,
            boolean serverChunkGenerated) {
        /** Backwards-compatible 6-arg constructor with zero pressure-evicted sections. */
        public ColumnAuditInfo(
                int chunkX,
                int chunkZ,
                int topNonAirSy,
                boolean liveLoaded,
                boolean lightReady,
                boolean hasVclodData) {
            this(
                    chunkX,
                    chunkZ,
                    topNonAirSy,
                    liveLoaded,
                    lightReady,
                    hasVclodData,
                    0,
                    false,
                    false,
                    false,
                    true);
        }

        /** Backwards-compatible 7-arg constructor with {@code inActiveTrail = false}. */
        public ColumnAuditInfo(
                int chunkX,
                int chunkZ,
                int topNonAirSy,
                boolean liveLoaded,
                boolean lightReady,
                boolean hasVclodData,
                int evictedSectionCount) {
            this(
                    chunkX,
                    chunkZ,
                    topNonAirSy,
                    liveLoaded,
                    lightReady,
                    hasVclodData,
                    evictedSectionCount,
                    false,
                    false,
                    false,
                    true);
        }

        /**
         * Backwards-compatible 8-arg constructor with {@code retainedForUnbakedHandoff = false}.
         */
        public ColumnAuditInfo(
                int chunkX,
                int chunkZ,
                int topNonAirSy,
                boolean liveLoaded,
                boolean lightReady,
                boolean hasVclodData,
                int evictedSectionCount,
                boolean inActiveTrail) {
            this(
                    chunkX,
                    chunkZ,
                    topNonAirSy,
                    liveLoaded,
                    lightReady,
                    hasVclodData,
                    evictedSectionCount,
                    inActiveTrail,
                    false,
                    false,
                    true);
        }

        /** Backwards-compatible 9-arg constructor with {@code topSurfaceL0Known = false}. */
        public ColumnAuditInfo(
                int chunkX,
                int chunkZ,
                int topNonAirSy,
                boolean liveLoaded,
                boolean lightReady,
                boolean hasVclodData,
                int evictedSectionCount,
                boolean inActiveTrail,
                boolean retainedForUnbakedHandoff) {
            this(
                    chunkX,
                    chunkZ,
                    topNonAirSy,
                    liveLoaded,
                    lightReady,
                    hasVclodData,
                    evictedSectionCount,
                    inActiveTrail,
                    retainedForUnbakedHandoff,
                    false,
                    true);
        }

        /** Backwards-compatible 10-arg constructor with {@code serverChunkGenerated = true}. */
        public ColumnAuditInfo(
                int chunkX,
                int chunkZ,
                int topNonAirSy,
                boolean liveLoaded,
                boolean lightReady,
                boolean hasVclodData,
                int evictedSectionCount,
                boolean inActiveTrail,
                boolean retainedForUnbakedHandoff,
                boolean topSurfaceL0Known) {
            this(
                    chunkX,
                    chunkZ,
                    topNonAirSy,
                    liveLoaded,
                    lightReady,
                    hasVclodData,
                    evictedSectionCount,
                    inActiveTrail,
                    retainedForUnbakedHandoff,
                    topSurfaceL0Known,
                    true);
        }
    }

    /** Input bundle for a single-frame VRAM + full-screen visibility audit. */
    public record AuditInput(
            CaptureSnapshot snapshot,
            double camX,
            double camY,
            double camZ,
            int vanillaRdChunks,
            double r0XzBlocks,
            int activeMaxSlots,
            List<ColumnAuditInfo> columns,
            int maxAllowedLod,
            float[] lodRingRadiiBlocks,
            boolean strict360Eviction,
            boolean[] dormantHiddenSlots,
            boolean detectUnbakedMoats,
            boolean activeFlightHandoff) {
        /**
         * Backwards-compatible 13-arg constructor defaulting {@code activeFlightHandoff =
         * detectUnbakedMoats}.
         */
        public AuditInput(
                CaptureSnapshot snapshot,
                double camX,
                double camY,
                double camZ,
                int vanillaRdChunks,
                double r0XzBlocks,
                int activeMaxSlots,
                List<ColumnAuditInfo> columns,
                int maxAllowedLod,
                float[] lodRingRadiiBlocks,
                boolean strict360Eviction,
                boolean[] dormantHiddenSlots,
                boolean detectUnbakedMoats) {
            this(
                    snapshot,
                    camX,
                    camY,
                    camZ,
                    vanillaRdChunks,
                    r0XzBlocks,
                    activeMaxSlots,
                    columns,
                    maxAllowedLod,
                    lodRingRadiiBlocks,
                    strict360Eviction,
                    dormantHiddenSlots,
                    detectUnbakedMoats,
                    detectUnbakedMoats);
        }

        /**
         * Backwards-compatible 8-arg constructor without LOD policy ceiling, ring radii, or
         * strict360 checks.
         */
        public AuditInput(
                CaptureSnapshot snapshot,
                double camX,
                double camY,
                double camZ,
                int vanillaRdChunks,
                double r0XzBlocks,
                int activeMaxSlots,
                List<ColumnAuditInfo> columns) {
            this(
                    snapshot,
                    camX,
                    camY,
                    camZ,
                    vanillaRdChunks,
                    r0XzBlocks,
                    activeMaxSlots,
                    columns,
                    -1,
                    null,
                    false,
                    null,
                    false);
        }

        /**
         * Backwards-compatible 10-arg constructor with default {@code strict360Eviction = false}.
         */
        public AuditInput(
                CaptureSnapshot snapshot,
                double camX,
                double camY,
                double camZ,
                int vanillaRdChunks,
                double r0XzBlocks,
                int activeMaxSlots,
                List<ColumnAuditInfo> columns,
                int maxAllowedLod,
                float[] lodRingRadiiBlocks) {
            this(
                    snapshot,
                    camX,
                    camY,
                    camZ,
                    vanillaRdChunks,
                    r0XzBlocks,
                    activeMaxSlots,
                    columns,
                    maxAllowedLod,
                    lodRingRadiiBlocks,
                    false,
                    null,
                    false);
        }

        /**
         * Backwards-compatible 11-arg constructor with default {@code dormantHiddenSlots = null}.
         */
        public AuditInput(
                CaptureSnapshot snapshot,
                double camX,
                double camY,
                double camZ,
                int vanillaRdChunks,
                double r0XzBlocks,
                int activeMaxSlots,
                List<ColumnAuditInfo> columns,
                int maxAllowedLod,
                float[] lodRingRadiiBlocks,
                boolean strict360Eviction) {
            this(
                    snapshot,
                    camX,
                    camY,
                    camZ,
                    vanillaRdChunks,
                    r0XzBlocks,
                    activeMaxSlots,
                    columns,
                    maxAllowedLod,
                    lodRingRadiiBlocks,
                    strict360Eviction,
                    null,
                    false);
        }

        /**
         * Backwards-compatible 12-arg constructor with default {@code detectUnbakedMoats = false}.
         */
        public AuditInput(
                CaptureSnapshot snapshot,
                double camX,
                double camY,
                double camZ,
                int vanillaRdChunks,
                double r0XzBlocks,
                int activeMaxSlots,
                List<ColumnAuditInfo> columns,
                int maxAllowedLod,
                float[] lodRingRadiiBlocks,
                boolean strict360Eviction,
                boolean[] dormantHiddenSlots) {
            this(
                    snapshot,
                    camX,
                    camY,
                    camZ,
                    vanillaRdChunks,
                    r0XzBlocks,
                    activeMaxSlots,
                    columns,
                    maxAllowedLod,
                    lodRingRadiiBlocks,
                    strict360Eviction,
                    dormantHiddenSlots,
                    false);
        }

        public AuditInput {
            Objects.requireNonNull(snapshot, "snapshot");
            columns = columns != null ? List.copyOf(columns) : List.of();
            lodRingRadiiBlocks = lodRingRadiiBlocks != null ? lodRingRadiiBlocks.clone() : null;
            dormantHiddenSlots = dormantHiddenSlots != null ? dormantHiddenSlots.clone() : null;
        }
    }

    /**
     * Per-section anomaly reported from full-screen {@code VIS_BUFFER} + VRAM {@code SectionMeta}
     * scan.
     */
    public record SectionAnomaly(
            int ownerSlot,
            int sx,
            int sy,
            int sz,
            int lod,
            int chebDist,
            int renderedPixels,
            double avgLuma,
            boolean uniformLightFlag,
            int uniformLightByte,
            boolean submitted,
            boolean occluded,
            int sampleX,
            int sampleY) {}

    /**
     * Clustered contiguous interior sky hole or LOD-seam moat region with top-left screen
     * coordinates.
     */
    public record HoleCluster(
            int minX,
            int minY,
            int maxX,
            int maxY,
            int centerX,
            int centerY,
            int pixelCount,
            boolean seamMoat) {}

    /**
     * Missing or zero-light column summary within Vanilla RD or the {@code [RD-2, RD+2]} transition
     * band.
     */
    public record ColumnDefect(
            int chunkX,
            int chunkZ,
            int topNonAirSy,
            int chebDist,
            boolean liveLoaded,
            boolean lightReady,
            int vramLod,
            boolean submitted,
            boolean occluded,
            int renderedPixels,
            String reason) {}

    /** Aggregated audit metrics across the {@code cheb in [RD-2, RD+2]} transition ring. */
    public record TransitionBandSummary(
            int minCheb,
            int maxCheb,
            int expectedColumns,
            int vramLod0Columns,
            int vramMacroColumns,
            int missingColumns,
            int zeroLightSurfaceSections,
            int unlitLiveColumns,
            int insideRdVramMacroColumns,
            List<ColumnDefect> defects,
            int unbakedMoatColumns,
            int inFrustumMissingColumns,
            int inFrustumInsideRdVramMacroColumns,
            int vanillaUnloadedOrUngeneratedColumns) {
        public TransitionBandSummary(
                int minCheb,
                int maxCheb,
                int expectedColumns,
                int vramLod0Columns,
                int vramMacroColumns,
                int missingColumns,
                int zeroLightSurfaceSections,
                int unlitLiveColumns,
                int insideRdVramMacroColumns,
                List<ColumnDefect> defects) {
            this(
                    minCheb,
                    maxCheb,
                    expectedColumns,
                    vramLod0Columns,
                    vramMacroColumns,
                    missingColumns,
                    zeroLightSurfaceSections,
                    unlitLiveColumns,
                    insideRdVramMacroColumns,
                    defects,
                    0,
                    missingColumns,
                    insideRdVramMacroColumns,
                    0);
        }

        public TransitionBandSummary(
                int minCheb,
                int maxCheb,
                int expectedColumns,
                int vramLod0Columns,
                int vramMacroColumns,
                int missingColumns,
                int zeroLightSurfaceSections,
                int unlitLiveColumns,
                int insideRdVramMacroColumns,
                List<ColumnDefect> defects,
                int unbakedMoatColumns) {
            this(
                    minCheb,
                    maxCheb,
                    expectedColumns,
                    vramLod0Columns,
                    vramMacroColumns,
                    missingColumns,
                    zeroLightSurfaceSections,
                    unlitLiveColumns,
                    insideRdVramMacroColumns,
                    defects,
                    unbakedMoatColumns,
                    missingColumns,
                    insideRdVramMacroColumns,
                    0);
        }

        public TransitionBandSummary(
                int minCheb,
                int maxCheb,
                int expectedColumns,
                int vramLod0Columns,
                int vramMacroColumns,
                int missingColumns,
                int zeroLightSurfaceSections,
                int unlitLiveColumns,
                int insideRdVramMacroColumns,
                List<ColumnDefect> defects,
                int unbakedMoatColumns,
                int inFrustumMissingColumns) {
            this(
                    minCheb,
                    maxCheb,
                    expectedColumns,
                    vramLod0Columns,
                    vramMacroColumns,
                    missingColumns,
                    zeroLightSurfaceSections,
                    unlitLiveColumns,
                    insideRdVramMacroColumns,
                    defects,
                    unbakedMoatColumns,
                    inFrustumMissingColumns,
                    insideRdVramMacroColumns,
                    0);
        }

        public TransitionBandSummary(
                int minCheb,
                int maxCheb,
                int expectedColumns,
                int vramLod0Columns,
                int vramMacroColumns,
                int missingColumns,
                int zeroLightSurfaceSections,
                int unlitLiveColumns,
                int insideRdVramMacroColumns,
                List<ColumnDefect> defects,
                int unbakedMoatColumns,
                int inFrustumMissingColumns,
                int inFrustumInsideRdVramMacroColumns) {
            this(
                    minCheb,
                    maxCheb,
                    expectedColumns,
                    vramLod0Columns,
                    vramMacroColumns,
                    missingColumns,
                    zeroLightSurfaceSections,
                    unlitLiveColumns,
                    insideRdVramMacroColumns,
                    defects,
                    unbakedMoatColumns,
                    inFrustumMissingColumns,
                    inFrustumInsideRdVramMacroColumns,
                    0);
        }
    }

    /**
     * Translucent pass verification summary comparing {@code AFTER_BLIT_OPAQUE} vs {@code
     * AFTER_TRANSLUCENT}.
     */
    public record TranslucentSummary(
            int vramTranslucentSections,
            int submittedTranslucentSections,
            int pixelsModifiedByTranslucent) {}

    /** Structural LOD policy, ring-band, stale-LOD0, and inside-RD eviction integrity summary. */
    public record LodIntegritySummary(
            int maxAllowedLod,
            int disallowedLodSlotCount,
            int disallowedLodPixelCount,
            int outsideRdStaleLod0SlotCount,
            int outsideRdStaleLod0PixelCount,
            int mixedLodColumnCount,
            int lodRingMismatchSlotCount,
            int insideRdEvictedSectionCount,
            List<SectionAnomaly> samples,
            int retainedUnbakedHandoffLod0SlotCount) {
        public static final LodIntegritySummary EMPTY =
                new LodIntegritySummary(-1, 0, 0, 0, 0, 0, 0, 0, List.of(), 0);

        public LodIntegritySummary(
                int maxAllowedLod,
                int disallowedLodSlotCount,
                int disallowedLodPixelCount,
                int outsideRdStaleLod0SlotCount,
                int outsideRdStaleLod0PixelCount,
                int mixedLodColumnCount,
                int lodRingMismatchSlotCount,
                int insideRdEvictedSectionCount,
                List<SectionAnomaly> samples) {
            this(
                    maxAllowedLod,
                    disallowedLodSlotCount,
                    disallowedLodPixelCount,
                    outsideRdStaleLod0SlotCount,
                    outsideRdStaleLod0PixelCount,
                    mixedLodColumnCount,
                    lodRingMismatchSlotCount,
                    insideRdEvictedSectionCount,
                    samples,
                    0);
        }

        public boolean isClean() {
            return disallowedLodSlotCount == 0
                    && disallowedLodPixelCount == 0
                    && outsideRdStaleLod0SlotCount == 0
                    && outsideRdStaleLod0PixelCount == 0
                    && mixedLodColumnCount == 0
                    && lodRingMismatchSlotCount == 0
                    && insideRdEvictedSectionCount == 0;
        }
    }

    /** Full single-frame VRAM + screen audit report. */
    public record AuditReport(
            boolean passed,
            int width,
            int height,
            double camX,
            double camY,
            double camZ,
            int vanillaRdChunks,
            double r0XzBlocks,
            int activeSlotsInVram,
            int submittedSlotCount,
            int occludedSlotCount,
            int renderedSectionCount,
            int terrainPixelCount,
            int skyPixelCount,
            double medianTerrainLuma,
            int insideRdMacroPixelCount,
            List<SectionAnomaly> insideRdMacroSections,
            int blackSectionCount,
            List<SectionAnomaly> blackSections,
            int interiorSkyHolePixelCount,
            int seamMoatSkyPixelCount,
            int pinholeSkyPixelCount,
            List<HoleCluster> holeClusters,
            TransitionBandSummary transitionBand,
            TranslucentSummary translucent,
            LodIntegritySummary lodIntegrity) {}

    /**
     * Runs the full VRAM + full-screen {@code VIS_BUFFER} + transition-band audit on {@code input}.
     */
    public static AuditReport analyze(AuditInput input) {
        Objects.requireNonNull(input, "input");
        CaptureSnapshot snap = input.snapshot();
        int w = Math.max(1, snap.width());
        int h = Math.max(1, snap.height());
        int totalPixels = w * h;
        int camCx = Math.floorDiv((int) Math.floor(input.camX()), 16);
        int camCz = Math.floorDiv((int) Math.floor(input.camZ()), 16);
        int insideRdMaxCheb = Math.max(1, input.vanillaRdChunks() - 1);
        double insideRdMaxBlocks = insideRdMaxCheb * 16.0;

        byte[] metasBytes = snap.extraSlice(SLICE_SECTION_METAS);
        int parsedSlots =
                metasBytes != null ? (metasBytes.length / SectionMetaLayout.BYTE_SIZE) : 0;
        int slotCap =
                Math.max(
                        1,
                        Math.min(
                                Math.max(input.activeMaxSlots(), parsedSlots),
                                PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS));
        int metaSlotCount = Math.min(slotCap, parsedSlots);

        boolean[] slotActive = new boolean[slotCap];
        int[] slotSx = new int[slotCap];
        int[] slotSy = new int[slotCap];
        int[] slotSz = new int[slotCap];
        byte[] slotLod = new byte[slotCap];
        byte[] slotNodeShift = new byte[slotCap];
        boolean[] slotUniformLight = new boolean[slotCap];
        int[] slotUniformLightByte = new int[slotCap];
        boolean[] slotHasTranslucent = new boolean[slotCap];
        boolean[] dormantHidden = input.dormantHiddenSlots();

        int activeSlotsInVram = 0;
        int vramTranslucentSections = 0;
        Map<Long, Integer> sectionToSlot = new HashMap<>(Math.max(64, metaSlotCount / 2));
        Map<Long, Integer> colMaxSy = new HashMap<>(512);
        Map<Long, Integer> colMinLod = new HashMap<>(512);

        if (metasBytes != null && metaSlotCount > 0) {
            ByteBuffer mb = ByteBuffer.wrap(metasBytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int s = 0; s < metaSlotCount; s++) {
                if (dormantHidden != null && s < dormantHidden.length && dormantHidden[s]) {
                    continue;
                }
                SectionMetaLayout.SectionMeta sm =
                        SectionMetaLayout.readFrom(mb, s * SectionMetaLayout.BYTE_SIZE);
                int flags = sm.lodAndFlags();
                if ((flags & SectionMetaLayout.FLAG_ACTIVE) == 0) {
                    continue;
                }
                if (sm.voxelQuadCount() == 0 && sm.generalQuadCount() == 0) {
                    continue;
                }
                activeSlotsInVram++;
                slotActive[s] = true;
                slotSx[s] = sm.sectionX();
                slotSy[s] = sm.sectionY();
                slotSz[s] = sm.sectionZ();
                int lod = SectionMetaLayout.unpackLod(flags);
                int shift = SectionMetaLayout.unpackNodeShift(flags);
                slotLod[s] = (byte) lod;
                slotNodeShift[s] = (byte) shift;
                slotUniformLight[s] = (flags & SectionMetaLayout.FLAG_UNIFORM_LIGHT) != 0;
                slotUniformLightByte[s] = sm.uniformLightAndReserved() & 0xFF;
                slotHasTranslucent[s] = (flags & SectionMetaLayout.FLAG_HAS_TRANSLUCENT) != 0;
                if (slotHasTranslucent[s]) {
                    vramTranslucentSections++;
                }
                long secKey = PackedNodeKey.packLod0(sm.sectionX(), sm.sectionY(), sm.sectionZ());
                Integer prevSlot = sectionToSlot.get(secKey);
                if (prevSlot == null || lod < (slotLod[prevSlot] & 0xFF)) {
                    sectionToSlot.put(secKey, s);
                }
                int span = 1 << shift;
                int topSy = sm.sectionY() + span - 1;
                for (int dz = 0; dz < span; dz++) {
                    for (int dx = 0; dx < span; dx++) {
                        long colKey =
                                PackedNodeKey.columnKey(0, sm.sectionX() + dx, sm.sectionZ() + dz);
                        colMaxSy.merge(colKey, topSy, Math::max);
                        colMinLod.merge(colKey, lod, Math::min);
                    }
                }
            }
        }

        int activeSectionSlotsFromFrame =
                decodeActiveSectionSlots(snap.extraSlice(SLICE_U_FRAME), slotCap);
        boolean[] submittedSlot = new boolean[slotCap];
        int submittedSlotCount =
                decodeSectionOrder(
                        snap.extraSlice(SLICE_SECTION_ORDER),
                        activeSectionSlotsFromFrame,
                        submittedSlot);
        boolean[] occludedSlot = new boolean[slotCap];
        int occludedSlotCount =
                decodeOccludedList(
                        snap.phase1Buffers().get(EngineGraphResource.OCCLUDED_LIST), occludedSlot);

        int submittedTranslucentSections = 0;
        for (int s = 0; s < slotCap; s++) {
            if (submittedSlot[s] && slotActive[s] && slotHasTranslucent[s]) {
                submittedTranslucentSections++;
            }
        }

        // Full-screen VIS_BUFFER + AFTER_TRANSLUCENT + AFTER_BLIT_OPAQUE + AFTER_SKY_CLOUDS scan
        byte[] visBytes = snap.visBufferBytes();
        byte[] transColor = snap.stageColor(CaptureStage.AFTER_TRANSLUCENT);
        byte[] opaqueColor = snap.stageColor(CaptureStage.AFTER_BLIT_OPAQUE);
        byte[] skyCloudsColor = snap.stageColor(CaptureStage.AFTER_SKY_CLOUDS);
        ComputeOutputTarget.ColorPrecision prec = snap.colorPrecision();

        int[] renderedPixels = new int[slotCap];
        int[] darkPixels = new int[slotCap];
        double[] sumLuma = new double[slotCap];
        int[] firstHitX = new int[slotCap];
        int[] firstHitY = new int[slotCap];
        int[] firstDarkX = new int[slotCap];
        int[] firstDarkY = new int[slotCap];
        int[] insideRdMacroSlotPixels = new int[slotCap];
        Arrays.fill(firstHitX, -1);
        Arrays.fill(firstHitY, -1);
        Arrays.fill(firstDarkX, -1);
        Arrays.fill(firstDarkY, -1);

        // pixelClass: 0 = sky, 1 = LOD 0 terrain, 2 = LOD >= 1 macro terrain, 3 = dynamic / other
        byte[] pixelClass = new byte[totalPixels];
        boolean[] stream1Pixel = new boolean[totalPixels];
        int[] lumaHist = new int[64];
        int terrainPixelCount = 0;
        int skyPixelCount = 0;
        int insideRdMacroPixelCount = 0;
        int translucentModifiedPixels = 0;

        ByteBuffer visBuf =
                visBytes != null && visBytes.length >= VisBuffer64.BYTE_SIZE
                        ? ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN)
                        : null;
        int maxVisEntries = visBytes != null ? (visBytes.length / VisBuffer64.BYTE_SIZE) : 0;
        long tilesX = (w + 31L) >>> 5;
        long tilesY = (h + 31L) >>> 5;
        boolean visSwizzled =
                visBytes != null
                        && visBytes.length >= tilesX * tilesY * 1024L * VisBuffer64.BYTE_SIZE;
        ByteBuffer transBuf =
                transColor != null
                        ? ByteBuffer.wrap(transColor).order(ByteOrder.LITTLE_ENDIAN)
                        : null;
        ByteBuffer opaqueBuf =
                opaqueColor != null
                        ? ByteBuffer.wrap(opaqueColor).order(ByteOrder.LITTLE_ENDIAN)
                        : null;
        ByteBuffer skyCloudsBuf =
                skyCloudsColor != null
                        ? ByteBuffer.wrap(skyCloudsColor).order(ByteOrder.LITTLE_ENDIAN)
                        : null;
        float[] tmpRgb = new float[3];
        float[] tmpOpq = new float[3];
        float[] tmpSky = new float[3];

        for (int screenY = 0; screenY < h; screenY++) {
            int gpuY = h - 1 - screenY;
            int rowOff = screenY * w;
            for (int x = 0; x < w; x++) {
                long vis = 0L;
                if (visBuf != null) {
                    int visIdx =
                            visSwizzled
                                    ? VisBuffer64.tileSubblockIndex(x, gpuY, w)
                                    : (gpuY * w + x);
                    if (visIdx >= 0 && visIdx < maxVisEntries) {
                        vis = visBuf.getLong(visIdx * VisBuffer64.BYTE_SIZE);
                    }
                }
                boolean hasColor = readRgb(transBuf, transColor, w, x, gpuY, prec, tmpRgb);
                double luma = hasColor ? relativeLuma(tmpRgb[0], tmpRgb[1], tmpRgb[2]) : 0.0;
                if (hasColor && readRgb(opaqueBuf, opaqueColor, w, x, gpuY, prec, tmpOpq)) {
                    float diff =
                            Math.abs(tmpRgb[0] - tmpOpq[0])
                                    + Math.abs(tmpRgb[1] - tmpOpq[1])
                                    + Math.abs(tmpRgb[2] - tmpOpq[2]);
                    if (diff > 0.015f) {
                        translucentModifiedPixels++;
                    }
                }

                if (VisBuffer64.isSkyVis(vis)) {
                    boolean paintedByTranslucent =
                            hasColor
                                    && readRgb(
                                            skyCloudsBuf, skyCloudsColor, w, x, gpuY, prec, tmpSky)
                                    && (Math.abs(tmpRgb[0] - tmpSky[0])
                                                    + Math.abs(tmpRgb[1] - tmpSky[1])
                                                    + Math.abs(tmpRgb[2] - tmpSky[2]))
                                            > 0.03f;
                    if (paintedByTranslucent) {
                        terrainPixelCount++;
                        pixelClass[rowOff + x] = 1;
                    } else {
                        skyPixelCount++;
                        pixelClass[rowOff + x] = 0;
                    }
                    continue;
                }

                terrainPixelCount++;
                int bucket = Math.clamp((int) (luma * 63.0), 0, 63);
                lumaHist[bucket]++;

                long payload40 = VisBuffer64.unpackPayload40(vis);
                int streamType = PrimId.streamType40(payload40);
                if (streamType == PrimId.STREAM_STATIC_GENERAL_80B) {
                    stream1Pixel[rowOff + x] = true;
                }
                if (streamType == PrimId.STREAM_STATIC_VOXEL_8B
                        || streamType == PrimId.STREAM_STATIC_GENERAL_80B) {
                    int slot = PrimId.ownerSlot40(payload40);
                    if (slot >= 0 && slot < slotCap) {
                        renderedPixels[slot]++;
                        sumLuma[slot] += luma;
                        if (firstHitX[slot] < 0) {
                            firstHitX[slot] = x;
                            firstHitY[slot] = screenY;
                        }
                        if (hasColor && luma < DARK_PIXEL_LUMA_THRESHOLD) {
                            darkPixels[slot]++;
                            if (firstDarkX[slot] < 0) {
                                firstDarkX[slot] = x;
                                firstDarkY[slot] = screenY;
                            }
                        }
                        if (slotActive[slot]) {
                            int lod = slotLod[slot] & 0xFF;
                            pixelClass[rowOff + x] = (byte) (lod == 0 ? 1 : 2);
                            if (lod >= 1) {
                                int sx = slotSx[slot];
                                int sz = slotSz[slot];
                                int cheb = Math.max(Math.abs(sx - camCx), Math.abs(sz - camCz));
                                if (cheb <= insideRdMaxCheb) {
                                    double ndx =
                                            Math.max(
                                                    0.0,
                                                    Math.max(
                                                            sx * 16.0 - input.camX(),
                                                            input.camX() - (sx * 16.0 + 16.0)));
                                    double ndz =
                                            Math.max(
                                                    0.0,
                                                    Math.max(
                                                            sz * 16.0 - input.camZ(),
                                                            input.camZ() - (sz * 16.0 + 16.0)));
                                    if (Math.hypot(ndx, ndz) <= insideRdMaxBlocks) {
                                        insideRdMacroPixelCount++;
                                        insideRdMacroSlotPixels[slot]++;
                                    }
                                }
                            }
                        } else {
                            pixelClass[rowOff + x] = 3;
                        }
                    } else {
                        pixelClass[rowOff + x] = 3;
                    }
                } else {
                    pixelClass[rowOff + x] = 3;
                }
            }
        }

        double medianTerrainLuma = computeMedianLuma(lumaHist, terrainPixelCount);
        int renderedSectionCount = 0;
        List<SectionAnomaly> insideRdMacroSections = new ArrayList<>();
        List<SectionAnomaly> blackSections = new ArrayList<>();
        boolean sunlitScene = medianTerrainLuma >= SUNLIT_SCENE_MEDIAN_LUMA_MIN;

        for (int s = 0; s < slotCap; s++) {
            int pxCount = renderedPixels[s];
            if (pxCount <= 0) {
                continue;
            }
            renderedSectionCount++;
            if (!slotActive[s]) {
                continue;
            }
            int sx = slotSx[s], sy = slotSy[s], sz = slotSz[s];
            int lod = slotLod[s] & 0xFF;
            int cheb = Math.max(Math.abs(sx - camCx), Math.abs(sz - camCz));
            double avgLuma = sumLuma[s] / pxCount;

            if (insideRdMacroSlotPixels[s] > 0) {
                insideRdMacroSections.add(
                        new SectionAnomaly(
                                s,
                                sx,
                                sy,
                                sz,
                                lod,
                                cheb,
                                insideRdMacroSlotPixels[s],
                                avgLuma,
                                slotUniformLight[s],
                                slotUniformLightByte[s],
                                submittedSlot[s],
                                occludedSlot[s],
                                firstHitX[s],
                                firstHitY[s]));
            }

            if (sunlitScene && pxCount >= MIN_RENDERED_PIXELS_FOR_BLACK_SECTION) {
                long colKey = PackedNodeKey.columnKey(0, sx, sz);
                int maxSy = colMaxSy.getOrDefault(colKey, sy);
                boolean surfaceBand = sy >= maxSy - 1;
                double darkRatio = (double) darkPixels[s] / pxCount;
                if (surfaceBand
                        && (avgLuma < DARK_PIXEL_LUMA_THRESHOLD
                                || (darkRatio >= 0.75 && avgLuma < 0.03))) {
                    int fx = firstDarkX[s] >= 0 ? firstDarkX[s] : firstHitX[s];
                    int fy = firstDarkY[s] >= 0 ? firstDarkY[s] : firstHitY[s];
                    blackSections.add(
                            new SectionAnomaly(
                                    s,
                                    sx,
                                    sy,
                                    sz,
                                    lod,
                                    cheb,
                                    pxCount,
                                    avgLuma,
                                    slotUniformLight[s],
                                    slotUniformLightByte[s],
                                    submittedSlot[s],
                                    occludedSlot[s],
                                    fx,
                                    fy));
                }
            }
        }

        insideRdMacroSections.sort(
                Comparator.comparingInt(SectionAnomaly::renderedPixels).reversed());
        blackSections.sort(Comparator.comparingInt(SectionAnomaly::renderedPixels).reversed());

        // Full-screen interior sky-hole, flanking-rift & unbaked foreground-cutoff moat detection
        double[] invCamRelVp = decodeInverseViewProj(snap.extraSlice(SLICE_U_FRAME));
        boolean anyUnloadedTrailColumn = false;
        for (ColumnAuditInfo c : input.columns()) {
            if (c.inActiveTrail() && !c.liveLoaded() && !c.hasVclodData()) {
                anyUnloadedTrailColumn = true;
                break;
            }
        }
        boolean checkProjectedMoats = input.detectUnbakedMoats() || anyUnloadedTrailColumn;
        double groundPlaneY =
                estimateConservativeGroundPlaneY(input.camY(), input.columns(), slotActive, slotSy);
        double moatOuterRadiusBlocks =
                Math.max(input.r0XzBlocks() + 64.0, (input.vanillaRdChunks() + 4) * 16.0);
        FrontierRayContext frontierCtx =
                (!checkProjectedMoats && invCamRelVp != null && !input.columns().isEmpty())
                        ? buildFrontierRayContext(
                                invCamRelVp, input, camCx, camCz, colMinLod, colMaxSy)
                        : null;
        HoleScanResult holeScan =
                scanInteriorSkyHolesAndMoats(
                        pixelClass,
                        stream1Pixel,
                        w,
                        h,
                        checkProjectedMoats ? invCamRelVp : null,
                        input.camY(),
                        groundPlaneY,
                        moatOuterRadiusBlocks,
                        terrainPixelCount,
                        frontierCtx);

        // R0_xz transition band [RD-2, RD+2] & live/unbaked-trail column VRAM audit
        float[] frustumPlanes = decodeFrustumPlanes(snap.extraSlice(SLICE_U_FRAME));
        TransitionBandSummary band =
                auditTransitionBand(
                        input.columns(),
                        input.camX(),
                        input.camY(),
                        input.camZ(),
                        camCx,
                        camCz,
                        input.vanillaRdChunks(),
                        input.r0XzBlocks(),
                        frustumPlanes,
                        input.strict360Eviction(),
                        input.detectUnbakedMoats(),
                        sectionToSlot,
                        colMinLod,
                        slotLod,
                        slotUniformLight,
                        slotUniformLightByte,
                        submittedSlot,
                        occludedSlot,
                        renderedPixels);

        int insideRdEvictedSections =
                countInsideRdEvictedSections(input.columns(), camCx, camCz, insideRdMaxCheb);
        LodIntegritySummary lodIntegrity =
                LodIntegrityAuditor.audit(
                        slotCap,
                        slotActive,
                        slotSx,
                        slotSy,
                        slotSz,
                        slotLod,
                        slotNodeShift,
                        slotUniformLight,
                        slotUniformLightByte,
                        submittedSlot,
                        occludedSlot,
                        renderedPixels,
                        sumLuma,
                        firstHitX,
                        firstHitY,
                        input.camX(),
                        input.camY(),
                        input.camZ(),
                        camCx,
                        camCz,
                        input.vanillaRdChunks(),
                        input.maxAllowedLod(),
                        input.lodRingRadiiBlocks(),
                        insideRdEvictedSections,
                        input.detectUnbakedMoats() || input.activeFlightHandoff(),
                        input.columns());

        boolean passed =
                insideRdMacroPixelCount == 0
                        && blackSections.isEmpty()
                        && holeScan.interiorHolePixels() == 0
                        && holeScan.seamMoatPixels() == 0
                        && band.insideRdVramMacroColumns() == 0
                        && band.missingColumns() == 0
                        && lodIntegrity.isClean();

        return new AuditReport(
                passed,
                w,
                h,
                input.camX(),
                input.camY(),
                input.camZ(),
                input.vanillaRdChunks(),
                input.r0XzBlocks(),
                activeSlotsInVram,
                submittedSlotCount,
                occludedSlotCount,
                renderedSectionCount,
                terrainPixelCount,
                skyPixelCount,
                medianTerrainLuma,
                insideRdMacroPixelCount,
                truncate(insideRdMacroSections),
                blackSections.size(),
                truncate(blackSections),
                holeScan.interiorHolePixels(),
                holeScan.seamMoatPixels(),
                holeScan.pinholePixels(),
                truncate(holeScan.clusters()),
                band,
                new TranslucentSummary(
                        vramTranslucentSections,
                        submittedTranslucentSections,
                        translucentModifiedPixels),
                lodIntegrity);
    }

    private static int countInsideRdEvictedSections(
            List<ColumnAuditInfo> columns, int camCx, int camCz, int insideRdMaxCheb) {
        int evicted = 0;
        for (ColumnAuditInfo col : columns) {
            if (col.evictedSectionCount() <= 0 || !col.liveLoaded()) {
                continue;
            }
            int cheb = Math.max(Math.abs(col.chunkX() - camCx), Math.abs(col.chunkZ() - camCz));
            if (cheb <= insideRdMaxCheb) {
                evicted += col.evictedSectionCount();
            }
        }
        return evicted;
    }

    private record HoleScanResult(
            int interiorHolePixels,
            int seamMoatPixels,
            int pinholePixels,
            List<HoleCluster> clusters) {}

    private record FrontierRayContext(
            double[] invCamRelVp,
            double camX,
            double camY,
            double camZ,
            int camCx,
            int camCz,
            int vanillaRdChunks,
            double surfaceFloorY,
            Map<Long, ColumnAuditInfo> colByKey,
            Map<Long, Integer> colMinLod,
            Map<Long, Integer> colMaxSy) {}

    private static FrontierRayContext buildFrontierRayContext(
            double[] invCamRelVp,
            AuditInput input,
            int camCx,
            int camCz,
            Map<Long, Integer> colMinLod,
            Map<Long, Integer> colMaxSy) {
        Map<Long, ColumnAuditInfo> colByKey =
                new HashMap<>(Math.max(64, input.columns().size() * 2));
        double minLiveSurfaceY = Double.POSITIVE_INFINITY;
        for (ColumnAuditInfo c : input.columns()) {
            colByKey.put(PackedNodeKey.columnKey(0, c.chunkX(), c.chunkZ()), c);
            if (c.liveLoaded()
                    && c.topNonAirSy() != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                minLiveSurfaceY = Math.min(minLiveSurfaceY, c.topNonAirSy() * 16.0);
            }
        }
        double surfaceFloorY =
                Double.isFinite(minLiveSurfaceY)
                        ? Math.min(56.0, minLiveSurfaceY)
                        : Math.min(56.0, input.camY() - 16.0);
        return new FrontierRayContext(
                invCamRelVp,
                input.camX(),
                input.camY(),
                input.camZ(),
                camCx,
                camCz,
                Math.max(1, input.vanillaRdChunks()),
                surfaceFloorY,
                colByKey,
                colMinLod,
                colMaxSy);
    }

    private static HoleScanResult scanInteriorSkyHolesAndMoats(
            byte[] pixelClass,
            boolean[] stream1Pixel,
            int w,
            int h,
            double[] invCamRelVp,
            double camY,
            double groundPlaneY,
            double moatOuterRadiusBlocks,
            int terrainPixelCount,
            FrontierRayContext frontierCtx) {
        int total = w * h;
        // 1. Flood-fill open sky reachable from top border (y = 0), then extend to upper left/right
        // margins.
        boolean[] topOpenSky = new boolean[total];
        boolean[] exteriorSky = new boolean[total];
        int[] queue = new int[total];
        int qHead = 0, qTail = 0;

        for (int x = 0; x < w; x++) {
            if (pixelClass[x] == 0 && !topOpenSky[x]) {
                topOpenSky[x] = true;
                exteriorSky[x] = true;
                queue[qTail++] = x;
            }
        }
        floodSkyNeighbors(pixelClass, w, h, topOpenSky, queue, qHead, qTail, exteriorSky);

        qHead = 0;
        qTail = 0;
        int upperSkyHalf = h / 2;
        for (int y = 1; y < h; y++) {
            int left = y * w;
            if (pixelClass[left] == 0 && y <= upperSkyHalf && !exteriorSky[left]) {
                exteriorSky[left] = true;
                queue[qTail++] = left;
            }
            int right = y * w + (w - 1);
            if (pixelClass[right] == 0 && y <= upperSkyHalf && !exteriorSky[right]) {
                exteriorSky[right] = true;
                queue[qTail++] = right;
            }
        }
        floodSkyNeighbors(pixelClass, w, h, exteriorSky, queue, qHead, qTail, null);

        // 2. Classify sky defects:
        //    - class 2 (seamMoat):
        //        (a) sky strictly between far macro terrain above (bottomMacroY) and near LOD 0
        // below (topLod0Y), OR
        //        (b) East African Rift bay: sky directly above L0 flanked on BOTH left and right by
        // macro ridges above L0, OR
        //        (c) Unbaked no-macro foreground-cutoff moat: downward ray hitting conservative
        // groundPlaneY inside
        //            [0, moatOuterRadiusBlocks] when unbaked moat / active-trail checking is
        // enabled.
        //    - class 1 (interiorHole): any other sky pixel unreachable from exterior top sky border
        int[] colTopLod0 = new int[w];
        int[] colTopMacro = new int[w];
        int[] colBottomMacro = new int[w];
        Arrays.fill(colTopLod0, -1);
        Arrays.fill(colTopMacro, -1);
        Arrays.fill(colBottomMacro, -1);
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                byte c = pixelClass[y * w + x];
                if (c == 1 && colTopLod0[x] < 0) {
                    colTopLod0[x] = y;
                } else if (c == 2 && colTopLod0[x] < 0) {
                    if (colTopMacro[x] < 0) {
                        colTopMacro[x] = y;
                    }
                    colBottomMacro[x] = y;
                }
            }
        }
        int[] leftFlankMacro = computeNearestMacroFlank(colTopMacro, true);
        int[] rightFlankMacro = computeNearestMacroFlank(colTopMacro, false);
        boolean canProjectMoat =
                invCamRelVp != null && terrainPixelCount > 0 && camY > groundPlaneY + 8.0;

        byte[] defectMask = new byte[total];
        for (int x = 0; x < w; x++) {
            int bottomMacroAboveLod0Y = colBottomMacro[x];
            int topLod0Y = colTopLod0[x];
            int riftCeilingY = -1;
            if (bottomMacroAboveLod0Y < 0
                    && topLod0Y >= 0
                    && leftFlankMacro[x] >= 0
                    && rightFlankMacro[x] >= 0) {
                riftCeilingY = Math.max(leftFlankMacro[x], rightFlankMacro[x]);
            }
            for (int y = 0; y < h; y++) {
                int idx = y * w + x;
                if (pixelClass[idx] != 0) {
                    continue;
                }
                if (bottomMacroAboveLod0Y >= 0
                        && topLod0Y > bottomMacroAboveLod0Y
                        && y > bottomMacroAboveLod0Y
                        && y < topLod0Y) {
                    defectMask[idx] = 2;
                } else if (riftCeilingY >= 0
                        && topLod0Y > riftCeilingY + 1
                        && y > riftCeilingY
                        && y < topLod0Y) {
                    defectMask[idx] = 2;
                } else if (canProjectMoat
                        && isProjectedUnbakedHorizonMoat(
                                invCamRelVp,
                                w,
                                h,
                                x,
                                y,
                                camY,
                                groundPlaneY,
                                moatOuterRadiusBlocks)) {
                    defectMask[idx] = 2;
                } else if (!exteriorSky[idx]) {
                    defectMask[idx] = 1;
                }
            }
        }

        // 3. Cluster defect pixels (4-connected) so small 1-3px leaf gaps are separated from true
        // holes/moats.
        boolean[] visited = new boolean[total];
        int interiorHolePixels = 0;
        int seamMoatPixels = 0;
        int pinholePixels = 0;
        List<HoleCluster> clusters = new ArrayList<>();

        for (int i = 0; i < total; i++) {
            if (defectMask[i] == 0 || visited[i]) {
                continue;
            }
            qHead = 0;
            qTail = 0;
            visited[i] = true;
            queue[qTail++] = i;
            int minX = w, minY = h, maxX = 0, maxY = 0;
            long sumX = 0, sumY = 0;
            int count = 0;
            int moatCount = 0;
            boolean allTopOpenSky = true;
            int perimTotal = 0;
            int perimStream1 = 0;
            int perimLod0 = 0;
            int perimMacro = 0;
            while (qHead < qTail) {
                int cur = queue[qHead++];
                int cx = cur % w;
                int cy = cur / w;
                if (cx < minX) minX = cx;
                if (cx > maxX) maxX = cx;
                if (cy < minY) minY = cy;
                if (cy > maxY) maxY = cy;
                sumX += cx;
                sumY += cy;
                count++;
                if (defectMask[cur] == 2) {
                    moatCount++;
                }
                if (!topOpenSky[cur]) {
                    allTopOpenSky = false;
                }
                for (int dir = 0; dir < 4; dir++) {
                    if ((dir == 0 && cx == 0)
                            || (dir == 1 && cx + 1 >= w)
                            || (dir == 2 && cy == 0)
                            || (dir == 3 && cy + 1 >= h)) {
                        continue;
                    }
                    int nIdx = cur + (dir == 0 ? -1 : (dir == 1 ? 1 : (dir == 2 ? -w : w)));
                    if (defectMask[nIdx] != 0) {
                        if (!visited[nIdx]) {
                            visited[nIdx] = true;
                            queue[qTail++] = nIdx;
                        }
                    } else if (pixelClass[nIdx] != 0) {
                        perimTotal++;
                        if (stream1Pixel[nIdx]) perimStream1++;
                        if (pixelClass[nIdx] == 1) perimLod0++;
                        else if (pixelClass[nIdx] == 2) perimMacro++;
                    }
                }
            }
            boolean isMoat = moatCount * 2 >= count;
            if (isMoat && allTopOpenSky) {
                int cw = maxX - minX + 1;
                int ch = maxY - minY + 1;
                if (cw <= 4 && ch > cw * 2) {
                    continue;
                }
            }
            if (!isMoat && (minX == 0 || maxX == w - 1) && perimLod0 == 0 && perimMacro > 0) {
                continue;
            }
            int areaScaledInteriorMin =
                    Math.max(
                            MIN_INTERIOR_HOLE_CLUSTER_PIXELS,
                            (int)
                                    Math.round(
                                            MIN_INTERIOR_HOLE_CLUSTER_PIXELS
                                                    * (((double) w * h) / (1280.0 * 720.0))));
            boolean foliageCanopyWindow =
                    !isMoat
                            && count <= areaScaledInteriorMin * 4
                            && perimTotal > 0
                            && (perimStream1 * 2 >= perimTotal
                                    || isMacroHorizonSilhouetteWindow(
                                            pixelClass,
                                            exteriorSky,
                                            w,
                                            h,
                                            minX,
                                            minY,
                                            maxX,
                                            maxY,
                                            perimLod0,
                                            perimMacro)
                                    || isUnloadedVirginFrontierWindow(
                                            frontierCtx, queue, qTail, w, h));
            int minPixels = isMoat ? MIN_SEAM_MOAT_CLUSTER_PIXELS : areaScaledInteriorMin;
            if (count < minPixels || foliageCanopyWindow) {
                pinholePixels += count;
            } else {
                if (isMoat) {
                    seamMoatPixels += count;
                } else {
                    interiorHolePixels += count;
                }
                clusters.add(
                        new HoleCluster(
                                minX,
                                minY,
                                maxX,
                                maxY,
                                (int) (sumX / count),
                                (int) (sumY / count),
                                count,
                                isMoat));
            }
        }
        clusters.sort(Comparator.comparingInt(HoleCluster::pixelCount).reversed());
        return new HoleScanResult(interiorHolePixels, seamMoatPixels, pinholePixels, clusters);
    }

    private static boolean isUnloadedVirginFrontierWindow(
            FrontierRayContext ctx, int[] clusterPixels, int pixelCount, int w, int h) {
        if (ctx == null || pixelCount <= 0) {
            return false;
        }
        int step = Math.max(1, pixelCount / 24);
        for (int i = 0; i < pixelCount; i += step) {
            int idx = clusterPixels[i];
            if (!isRayExitingToVirginFrontier(ctx, w, h, idx % w, idx / w)) {
                return false;
            }
        }
        int lastIdx = clusterPixels[pixelCount - 1];
        return isRayExitingToVirginFrontier(ctx, w, h, lastIdx % w, lastIdx / w);
    }

    private static boolean isRayExitingToVirginFrontier(
            FrontierRayContext ctx, int w, int h, int px, int screenY) {
        int gpuY = GpuScreenHomographyMath.screenYToGpuY(screenY, h);
        GpuScreenHomographyMath.Ray3D ray =
                GpuScreenHomographyMath.unprojectPixelRayFromInverse(
                        ctx.invCamRelVp(), w, h, px, gpuY);
        double dx = ray.dirX();
        double dy = ray.dirY();
        double dz = ray.dirZ();
        double horizLen = Math.hypot(dx, dz);
        if (horizLen < 1e-5) {
            return dy > 0.0;
        }
        int rd = ctx.vanillaRdChunks();
        int frontierScanMaxCheb = Math.min(rd + 4, 40);
        double maxReachBlocks = (frontierScanMaxCheb + 2) * 16.0;
        double tEnd;
        if (dy < -0.02) {
            double tGround = (ctx.surfaceFloorY() - ctx.camY()) / dy;
            if (!Double.isFinite(tGround) || tGround <= 0.0) {
                return false;
            }
            tEnd = Math.min(tGround, maxReachBlocks / horizLen);
        } else {
            tEnd = maxReachBlocks / horizLen;
        }

        int cx = ctx.camCx();
        int cz = ctx.camCz();
        int stepX = dx >= 0.0 ? 1 : -1;
        int stepZ = dz >= 0.0 ? 1 : -1;
        double tDeltaX = Math.abs(dx) > 1e-9 ? 16.0 / Math.abs(dx) : Double.POSITIVE_INFINITY;
        double tDeltaZ = Math.abs(dz) > 1e-9 ? 16.0 / Math.abs(dz) : Double.POSITIVE_INFINITY;
        double nextBoundaryX = stepX > 0 ? (cx + 1) * 16.0 : cx * 16.0;
        double nextBoundaryZ = stepZ > 0 ? (cz + 1) * 16.0 : cz * 16.0;
        double tMaxX =
                Math.abs(dx) > 1e-9 ? (nextBoundaryX - ctx.camX()) / dx : Double.POSITIVE_INFINITY;
        double tMaxZ =
                Math.abs(dz) > 1e-9 ? (nextBoundaryZ - ctx.camZ()) / dz : Double.POSITIVE_INFINITY;

        double tPrev = 0.0;
        boolean enteredVirgin = false;
        boolean groundHitInVirgin = false;
        for (int iter = 0; iter < 96 && tPrev < tEnd; iter++) {
            double tNext = Math.min(Math.min(tMaxX, tMaxZ), tEnd);
            double yEnter = ctx.camY() + dy * tPrev;
            double yExit = ctx.camY() + dy * tNext;
            double minRayY = Math.min(yEnter, yExit);
            double maxRayY = Math.max(yEnter, yExit);
            int dcx = cx - ctx.camCx();
            int dcz = cz - ctx.camCz();
            int cheb = Math.max(Math.abs(dcx), Math.abs(dcz));
            long colKey = PackedNodeKey.columnKey(0, cx, cz);
            ColumnAuditInfo info = ctx.colByKey().get(colKey);
            Integer vramLod = ctx.colMinLod().get(colKey);

            boolean outsideInnerLive =
                    cheb > rd || (cheb == rd && (dcx * dcx + dcz * dcz) > rd * rd);
            if (info != null) {
                if (info.liveLoaded()) {
                    if (info.topNonAirSy() != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                        Integer vramMaxSy = ctx.colMaxSy().get(colKey);
                        // Live MC corner columns outside cylindrical R0 (e.g. cheb==rd with
                        // r^2>rd^2) are
                        // rendered at LOD>=1 from .vclod, which legitimately omits 0-voxel
                        // decorative tops
                        // (such as 1-layer snow at topNonAirSy while topNonAirSy-1 terrain IS
                        // resident).
                        boolean macroEdgeCoversColumn =
                                outsideInnerLive
                                        && vramLod != null
                                        && vramLod >= 1
                                        && vramMaxSy != null
                                        && vramMaxSy >= info.topNonAirSy() - 1;
                        if (vramLod == null
                                || vramMaxSy == null
                                || (!macroEdgeCoversColumn && vramMaxSy < info.topNonAirSy())) {
                            return false;
                        }
                    }
                    if (minRayY < ctx.surfaceFloorY() && !enteredVirgin) {
                        return false;
                    }
                } else if (info.hasVclodData()) {
                    if (vramLod == null) {
                        return false;
                    }
                } else if (info.inActiveTrail()) {
                    return false;
                }
            }

            boolean isTrulyVirgin =
                    (info == null
                                    || (!info.liveLoaded()
                                            && !info.hasVclodData()
                                            && !info.inActiveTrail()))
                            && vramLod == null;
            if (outsideInnerLive && isTrulyVirgin) {
                if (!enteredVirgin) {
                    if (cheb > frontierScanMaxCheb || maxRayY < ctx.surfaceFloorY()) {
                        return false;
                    }
                    enteredVirgin = true;
                }
                if (tNext >= tEnd - 1e-4) {
                    groundHitInVirgin = true;
                }
            } else if (tNext >= tEnd - 1e-4 && dy < -0.02) {
                return false;
            }

            tPrev = tNext;
            if (tMaxX <= tMaxZ) {
                tMaxX += tDeltaX;
                cx += stepX;
            } else {
                tMaxZ += tDeltaZ;
                cz += stepZ;
            }
        }
        return enteredVirgin && (dy >= -0.02 || groundHitInVirgin);
    }

    /**
     * Identifies small upper-horizon sky pockets trapped beneath a {@code LOD >= 1} tree canopy or
     * overhang right against open horizon sky (bounded solely by macro pixels and separated from
     * {@code exteriorSky} by a shallow overhead canopy {@code <= 24} macro px or narrow {@code <=
     * 12} macro px lateral silhouette).
     */
    private static boolean isMacroHorizonSilhouetteWindow(
            byte[] pixelClass,
            boolean[] exteriorSky,
            int w,
            int h,
            int minX,
            int minY,
            int maxX,
            int maxY,
            int perimLod0,
            int perimMacro) {
        int linScale = Math.max(1, (int) Math.round(h / 720.0));
        int cw = maxX - minX + 1;
        int ch = maxY - minY + 1;
        if (perimLod0 > 0
                || perimMacro <= 0
                || minY >= (h / 2)
                || Math.min(cw, ch) > 16 * linScale
                || Math.max(cw, ch) > 28 * linScale) {
            return false;
        }
        int upMacro = 24 * linScale;
        int upScan = 40 * linScale;
        for (int x = minX; x <= maxX; x++) {
            if (reachesExteriorInDirection(
                    pixelClass, exteriorSky, w, h, x, minY, 0, -1, upMacro, upScan)) {
                return true;
            }
        }
        int sideMacro = 12 * linScale;
        int sideScan = 32 * linScale;
        for (int y = minY; y <= maxY; y++) {
            if (reachesExteriorInDirection(
                            pixelClass, exteriorSky, w, h, minX, y, -1, 0, sideMacro, sideScan)
                    || reachesExteriorInDirection(
                            pixelClass, exteriorSky, w, h, maxX, y, 1, 0, sideMacro, sideScan)) {
                return true;
            }
        }
        return false;
    }

    private static boolean reachesExteriorInDirection(
            byte[] pixelClass,
            boolean[] exteriorSky,
            int w,
            int h,
            int startX,
            int startY,
            int stepX,
            int stepY,
            int maxMacroSteps,
            int maxTotalScanPx) {
        int macroSteps = 0;
        for (int i = 1; i <= maxTotalScanPx; i++) {
            int x = startX + stepX * i;
            int y = startY + stepY * i;
            if (x < 0 || x >= w || y < 0 || y >= h) {
                return false;
            }
            int idx = y * w + x;
            if (exteriorSky[idx]) {
                return macroSteps > 0;
            }
            int cls = pixelClass[idx];
            if (cls == 2) {
                if (++macroSteps > maxMacroSteps) {
                    return false;
                }
            } else if (cls != 0) {
                return false;
            }
        }
        return false;
    }

    private static void floodSkyNeighbors(
            byte[] pixelClass,
            int w,
            int h,
            boolean[] targetMask,
            int[] queue,
            int qHead,
            int qTail,
            boolean[] mirrorMask) {
        while (qHead < qTail) {
            int idx = queue[qHead++];
            int x = idx % w;
            int y = idx / w;
            if (x > 0 && pixelClass[idx - 1] == 0 && !targetMask[idx - 1]) {
                targetMask[idx - 1] = true;
                if (mirrorMask != null) {
                    mirrorMask[idx - 1] = true;
                }
                queue[qTail++] = idx - 1;
            }
            if (x + 1 < w && pixelClass[idx + 1] == 0 && !targetMask[idx + 1]) {
                targetMask[idx + 1] = true;
                if (mirrorMask != null) {
                    mirrorMask[idx + 1] = true;
                }
                queue[qTail++] = idx + 1;
            }
            if (y > 0 && pixelClass[idx - w] == 0 && !targetMask[idx - w]) {
                targetMask[idx - w] = true;
                if (mirrorMask != null) {
                    mirrorMask[idx - w] = true;
                }
                queue[qTail++] = idx - w;
            }
            if (y + 1 < h && pixelClass[idx + w] == 0 && !targetMask[idx + w]) {
                targetMask[idx + w] = true;
                if (mirrorMask != null) {
                    mirrorMask[idx + w] = true;
                }
                queue[qTail++] = idx + w;
            }
        }
    }

    private static int[] computeNearestMacroFlank(int[] colBottomMacro, boolean leftToRight) {
        int w = colBottomMacro.length;
        int[] flank = new int[w];
        int last = -1;
        if (leftToRight) {
            for (int x = 0; x < w; x++) {
                flank[x] = last;
                if (colBottomMacro[x] >= 0) {
                    last = colBottomMacro[x];
                }
            }
        } else {
            for (int x = w - 1; x >= 0; x--) {
                flank[x] = last;
                if (colBottomMacro[x] >= 0) {
                    last = colBottomMacro[x];
                }
            }
        }
        return flank;
    }

    private static boolean isProjectedUnbakedHorizonMoat(
            double[] invCamRelVp,
            int w,
            int h,
            int x,
            int screenY,
            double camY,
            double groundPlaneY,
            double moatOuterRadiusBlocks) {
        int gpuY = GpuScreenHomographyMath.screenYToGpuY(screenY, h);
        GpuScreenHomographyMath.Ray3D ray =
                GpuScreenHomographyMath.unprojectPixelRayFromInverse(invCamRelVp, w, h, x, gpuY);
        if (ray.dirY() >= -0.02f) {
            return false;
        }
        double t = (groundPlaneY - camY) / ray.dirY();
        if (!Double.isFinite(t) || t <= 0.0) {
            return false;
        }
        double horizDist = Math.hypot(ray.dirX() * t, ray.dirZ() * t);
        return horizDist <= moatOuterRadiusBlocks;
    }

    private static double estimateConservativeGroundPlaneY(
            double camY, List<ColumnAuditInfo> columns, boolean[] slotActive, int[] slotSy) {
        double minY = Double.POSITIVE_INFINITY;
        for (ColumnAuditInfo c : columns) {
            if (c.topNonAirSy() != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y) {
                minY = Math.min(minY, c.topNonAirSy() * 16.0);
            }
        }
        if (slotActive != null && slotSy != null) {
            int n = Math.min(slotActive.length, slotSy.length);
            for (int s = 0; s < n; s++) {
                if (slotActive[s]) {
                    minY = Math.min(minY, slotSy[s] * 16.0);
                }
            }
        }
        if (!Double.isFinite(minY)) {
            return Math.min(62.0, camY - 16.0);
        }
        return Math.min(62.0, Math.min(minY, camY - 12.0));
    }

    private static double[] decodeInverseViewProj(byte[] uFrameBytes) {
        if (uFrameBytes == null
                || uFrameBytes.length < FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + 64) {
            return null;
        }
        ByteBuffer fb = ByteBuffer.wrap(uFrameBytes).order(ByteOrder.LITTLE_ENDIAN);
        float[] mat = new float[16];
        boolean anyNonZero = false;
        for (int i = 0; i < 16; i++) {
            float v = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4);
            mat[i] = v;
            if (v != 0.0f) {
                anyNonZero = true;
            }
        }
        if (!anyNonZero) {
            return null;
        }
        try {
            return GpuScreenHomographyMath.invertColumnMajor4x4(mat);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static TransitionBandSummary auditTransitionBand(
            List<ColumnAuditInfo> columns,
            double camX,
            double camY,
            double camZ,
            int camCx,
            int camCz,
            int vanillaRdChunks,
            double r0XzBlocks,
            float[] frustumPlanes,
            boolean strict360Eviction,
            boolean detectUnbakedMoats,
            Map<Long, Integer> sectionToSlot,
            Map<Long, Integer> colMinLod,
            byte[] slotLod,
            boolean[] slotUniformLight,
            int[] slotUniformLightByte,
            boolean[] submittedSlot,
            boolean[] occludedSlot,
            int[] renderedPixels) {
        int minBand = Math.max(1, vanillaRdChunks - 2);
        int maxBand = vanillaRdChunks + 2;
        int insideRdMaxCheb = Math.max(1, vanillaRdChunks - 1);
        double insideRdMaxEuclidean =
                Math.max(
                        16.0,
                        Math.min(
                                vanillaRdChunks * 16.0 - 8.0,
                                r0XzBlocks - LodParameterSolver.HYSTERESIS_BLOCKS));
        // At high RD (>= 24) on 8 GB GPUs under the 1.8 GiB Arena cap, VmaRegionArena may evict
        // out-of-frustum sections behind/under the camera unless strict360Eviction disables the
        // waiver.
        boolean frustumScopedEviction =
                !strict360Eviction && vanillaRdChunks >= 24 && frustumPlanes != null;
        int estGroundSy = Math.floorDiv((int) Math.floor(Math.min(62.0, camY - 16.0)), 16);
        int expectedBandCols = 0;
        int vramLod0Cols = 0;
        int vramMacroCols = 0;
        int missingCols = 0;
        int inFrustumMissingCols = 0;
        int unbakedMoatCols = 0;
        int zeroLightSurface = 0;
        int unlitLiveCols = 0;
        int insideRdVramMacroCols = 0;
        int inFrustumInsideRdVramMacroCols = 0;
        List<ColumnDefect> defects = new ArrayList<>();

        for (ColumnAuditInfo col : columns) {
            int cheb = Math.max(Math.abs(col.chunkX() - camCx), Math.abs(col.chunkZ() - camCz));
            double colCenterHDist =
                    Math.hypot(
                            (col.chunkX() * 16.0 + 8.0) - camX, (col.chunkZ() * 16.0 + 8.0) - camZ);
            boolean strictlyInsideCylindricalRd =
                    cheb <= insideRdMaxCheb && colCenterHDist <= insideRdMaxEuclidean;
            if (col.liveLoaded() && !col.lightReady()) {
                unlitLiveCols++;
            }
            boolean inBand = cheb >= minBand && cheb <= maxBand;
            boolean hasSurface =
                    col.topNonAirSy() != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
            boolean unbakedMoatCandidate =
                    !col.liveLoaded()
                            && !col.hasVclodData()
                            && (col.inActiveTrail() || (detectUnbakedMoats && inBand));
            if (!hasSurface && !col.hasVclodData() && !unbakedMoatCandidate) {
                continue;
            }
            int testSy = hasSurface ? col.topNonAirSy() : estGroundSy;
            boolean colInFrustum =
                    frustumPlanes == null
                            || SectionFrustumCuller.intersectsSection(
                                    frustumPlanes,
                                    col.chunkX(),
                                    testSy,
                                    col.chunkZ(),
                                    camX,
                                    camY,
                                    camZ);
            boolean surfaceInFrustum = !frustumScopedEviction || !hasSurface || colInFrustum;
            boolean moatColInFrustum = strict360Eviction || colInFrustum;

            long colKey = PackedNodeKey.columnKey(0, col.chunkX(), col.chunkZ());
            Integer topSlot =
                    hasSurface
                            ? sectionToSlot.get(
                                    PackedNodeKey.packLod0(
                                            col.chunkX(), col.topNonAirSy(), col.chunkZ()))
                            : null;
            Integer bestSlot = topSlot;
            if (bestSlot == null && hasSurface) {
                bestSlot =
                        sectionToSlot.get(
                                PackedNodeKey.packLod0(
                                        col.chunkX(), col.topNonAirSy() - 1, col.chunkZ()));
            }
            Integer anyColLod = colMinLod.get(colKey);
            int vramLod =
                    bestSlot != null
                            ? (slotLod[bestSlot] & 0xFF)
                            : (anyColLod != null ? anyColLod : -1);

            if (inBand) {
                expectedBandCols++;
                if (vramLod == 0) {
                    vramLod0Cols++;
                } else if (vramLod >= 1) {
                    vramMacroCols++;
                }
            }

            boolean submitted = bestSlot != null && submittedSlot[bestSlot];
            boolean occluded = bestSlot != null && occludedSlot[bestSlot];
            int px = bestSlot != null ? renderedPixels[bestSlot] : 0;

            if (topSlot != null
                    && slotUniformLight[topSlot]
                    && slotUniformLightByte[topSlot] == 0) {
                zeroLightSurface++;
                defects.add(
                        new ColumnDefect(
                                col.chunkX(),
                                col.chunkZ(),
                                col.topNonAirSy(),
                                cheb,
                                col.liveLoaded(),
                                col.lightReady(),
                                vramLod,
                                submitted,
                                occluded,
                                px,
                                "ZERO_UNIFORM_LIGHT_SURFACE"));
            }

            if (col.liveLoaded() && col.lightReady() && strictlyInsideCylindricalRd && hasSurface) {
                if (topSlot == null) {
                    if (surfaceInFrustum) {
                        missingCols++;
                        if (colInFrustum) {
                            inFrustumMissingCols++;
                        }
                        defects.add(
                                new ColumnDefect(
                                        col.chunkX(),
                                        col.chunkZ(),
                                        col.topNonAirSy(),
                                        cheb,
                                        true,
                                        true,
                                        vramLod,
                                        submitted,
                                        occluded,
                                        px,
                                        vramLod < 0
                                                ? "MISSING_LIVE_SURFACE_IN_VRAM"
                                                : "MISSING_TOP_SURFACE_SECTION_IN_VRAM"));
                    }
                } else if ((slotLod[topSlot] & 0xFF) >= 1) {
                    insideRdVramMacroCols++;
                    if (colInFrustum || col.topSurfaceL0Known()) {
                        inFrustumInsideRdVramMacroCols++;
                    }
                    defects.add(
                            new ColumnDefect(
                                    col.chunkX(),
                                    col.chunkZ(),
                                    col.topNonAirSy(),
                                    cheb,
                                    true,
                                    true,
                                    slotLod[topSlot] & 0xFF,
                                    submittedSlot[topSlot],
                                    occludedSlot[topSlot],
                                    renderedPixels[topSlot],
                                    "INSIDE_RD_VRAM_MACRO_LOD"));
                }
            } else if (inBand
                    && !col.liveLoaded()
                    && col.hasVclodData()
                    && vramLod < 0
                    && surfaceInFrustum) {
                missingCols++;
                if (colInFrustum) {
                    inFrustumMissingCols++;
                }
                defects.add(
                        new ColumnDefect(
                                col.chunkX(),
                                col.chunkZ(),
                                col.topNonAirSy(),
                                cheb,
                                false,
                                false,
                                -1,
                                false,
                                false,
                                0,
                                "MISSING_HORIZON_BAND_IN_VRAM"));
            } else if (unbakedMoatCandidate && vramLod < 0 && moatColInFrustum) {
                missingCols++;
                if (colInFrustum) {
                    inFrustumMissingCols++;
                }
                unbakedMoatCols++;
                defects.add(
                        new ColumnDefect(
                                col.chunkX(),
                                col.chunkZ(),
                                col.topNonAirSy(),
                                cheb,
                                false,
                                false,
                                -1,
                                false,
                                false,
                                0,
                                "UNBAKED_MOAT_NO_L0_OR_HORIZON"));
            }
        }
        defects.sort(Comparator.comparingInt(ColumnDefect::chebDist));
        return new TransitionBandSummary(
                minBand,
                maxBand,
                expectedBandCols,
                vramLod0Cols,
                vramMacroCols,
                missingCols,
                zeroLightSurface,
                unlitLiveCols,
                insideRdVramMacroCols,
                truncate(defects),
                unbakedMoatCols,
                inFrustumMissingCols,
                inFrustumInsideRdVramMacroCols);
    }

    private static float[] decodeFrustumPlanes(byte[] uFrameBytes) {
        if (uFrameBytes == null
                || uFrameBytes.length < FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + 96) {
            return null;
        }
        ByteBuffer fb = ByteBuffer.wrap(uFrameBytes).order(ByteOrder.LITTLE_ENDIAN);
        float[] planes = new float[24];
        boolean anyNonZero = false;
        for (int i = 0; i < 24; i++) {
            float v = fb.getFloat(FrameUniformsLayout.OFFSET_FRUSTUM_PLANES + i * 4);
            planes[i] = v;
            if (v != 0.0f) {
                anyNonZero = true;
            }
        }
        return anyNonZero ? planes : null;
    }

    private static int decodeActiveSectionSlots(byte[] uFrameBytes, int fallbackCap) {
        if (uFrameBytes == null || uFrameBytes.length < FrameUniformsLayout.BYTE_SIZE) {
            return fallbackCap;
        }
        ByteBuffer fb = ByteBuffer.wrap(uFrameBytes).order(ByteOrder.LITTLE_ENDIAN);
        int active = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12);
        return active > 0 ? Math.min(active, fallbackCap) : fallbackCap;
    }

    private static int decodeSectionOrder(byte[] bytes, int maxEntries, boolean[] outFlags) {
        if (bytes == null || bytes.length < 4 || maxEntries <= 0) {
            return 0;
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = Math.min(bytes.length / 4, Math.min(maxEntries, outFlags.length));
        int unique = 0;
        for (int i = 0; i < count; i++) {
            int slot = bb.getInt(i * 4);
            if (slot >= 0 && slot < outFlags.length && !outFlags[slot]) {
                outFlags[slot] = true;
                unique++;
            }
        }
        return unique;
    }

    private static int decodeOccludedList(byte[] bytes, boolean[] outFlags) {
        if (bytes == null || bytes.length < 4) {
            return 0;
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int maxEntries = bytes.length / 4;
        int occCount = Math.clamp(bb.getInt(0), 0, maxEntries - 1);
        int unique = 0;
        for (int i = 1; i <= occCount; i++) {
            int slot = bb.getInt(i * 4);
            if (slot >= 0 && slot < outFlags.length && !outFlags[slot]) {
                outFlags[slot] = true;
                unique++;
            }
        }
        return unique;
    }

    private static boolean readRgb(
            ByteBuffer buf,
            byte[] raw,
            int w,
            int x,
            int gpuY,
            ComputeOutputTarget.ColorPrecision precision,
            float[] outRgb) {
        if (raw == null) {
            return false;
        }
        int idx = gpuY * w + x;
        if (precision == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F) {
            int off = idx * 8;
            if (buf == null || off + 8 > raw.length) {
                return false;
            }
            outRgb[0] = Float.float16ToFloat(buf.getShort(off));
            outRgb[1] = Float.float16ToFloat(buf.getShort(off + 2));
            outRgb[2] = Float.float16ToFloat(buf.getShort(off + 4));
            return true;
        }
        int off = idx * 4;
        if (off + 4 > raw.length) {
            return false;
        }
        outRgb[0] = (raw[off] & 0xFF) / 255.0f;
        outRgb[1] = (raw[off + 1] & 0xFF) / 255.0f;
        outRgb[2] = (raw[off + 2] & 0xFF) / 255.0f;
        return true;
    }

    private static double relativeLuma(float r, float g, float b) {
        return 0.2126 * Math.max(0.0, r) + 0.7152 * Math.max(0.0, g) + 0.0722 * Math.max(0.0, b);
    }

    private static double computeMedianLuma(int[] hist, int total) {
        if (total <= 0) {
            return 0.0;
        }
        int half = total / 2;
        int acc = 0;
        for (int i = 0; i < hist.length; i++) {
            acc += hist[i];
            if (acc >= half) {
                return (i + 0.5) / hist.length;
            }
        }
        return 1.0;
    }

    private static <T> List<T> truncate(List<T> items) {
        return items.size() <= MAX_REPORTED_SAMPLES
                ? List.copyOf(items)
                : List.copyOf(items.subList(0, MAX_REPORTED_SAMPLES));
    }
}
