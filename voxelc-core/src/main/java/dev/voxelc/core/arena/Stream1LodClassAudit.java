package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Zero-allocation Stream-1 {@code lodClass x {<109m, >=109m}} residency audit counter for {@link
 * VmaRegionArena} ({@code U2 FR-3.3}).
 *
 * <p>Tracks exact per-class quad counts for every active primary section holding Stream-1 geometry
 * so live telemetry and tests can split {@code leaves_shell_0} (and all 16 profile classes) across
 * the {@code 109 m} threshold without GPU readback or heap allocation.
 */
public final class Stream1LodClassAudit {

    /** Distance threshold separating near vs far Stream-1 residency telemetry ({@code 109 m}). */
    public static final double FAR_DISTANCE_METERS = 109.0;

    private static final double FAR_DISTANCE_SQ = FAR_DISTANCE_METERS * FAR_DISTANCE_METERS;

    /** Number of tracked Stream-1 {@code lodClass} buckets ({@code 0..15}). */
    public static final int CLASS_COUNT = 16;

    private static final int NO_AUDIT_SLOT = -1;

    /**
     * Immutable snapshot of Stream-1 quad counts partitioned by {@code lodClass} and {@code 109 m}.
     */
    public record Snapshot(
            int[] nearQuadsByClass, int[] farQuadsByClass, int nearTotalQuads, int farTotalQuads) {
        public Snapshot {
            nearQuadsByClass = nearQuadsByClass.clone();
            farQuadsByClass = farQuadsByClass.clone();
        }

        /**
         * @return {@code leaves_shell_0} quads within {@code < 109 m} of the camera.
         */
        public int leavesShell0Near() {
            return nearQuadsByClass[GeneralQuadLayout.CUTOUT_LOD_SHELL_0];
        }

        /**
         * @return {@code leaves_shell_0} quads at {@code >= 109 m} from the camera.
         */
        public int leavesShell0Far() {
            return farQuadsByClass[GeneralQuadLayout.CUTOUT_LOD_SHELL_0];
        }
    }

    private final int maxPrimarySlots;
    private final int[] auditSlotOfPrimary;
    private int[] counts;
    private int[] freeStack;
    private int freeTop;
    private int bump;

    Stream1LodClassAudit(int maxPrimarySlots) {
        this.maxPrimarySlots = Math.max(1, maxPrimarySlots);
        this.auditSlotOfPrimary = new int[this.maxPrimarySlots];
        Arrays.fill(this.auditSlotOfPrimary, NO_AUDIT_SLOT);
        int initialCap = Math.max(16, Math.min(this.maxPrimarySlots, 16_384));
        this.counts = new int[initialCap * CLASS_COUNT];
        this.freeStack = new int[initialCap];
        this.freeTop = 0;
        this.bump = 0;
    }

    void recordSection(int primarySlot, SectionUploadPayload payload) {
        if (primarySlot < 0 || primarySlot >= maxPrimarySlots) {
            return;
        }
        removeSection(primarySlot);
        int gqCount = payload != null ? payload.generalQuadCount() : 0;
        if (gqCount <= 0) {
            return;
        }
        int auditSlot = acquireAuditSlot();
        auditSlotOfPrimary[primarySlot] = auditSlot;
        int base = auditSlot * CLASS_COUNT;
        Arrays.fill(counts, base, base + CLASS_COUNT, 0);

        ByteBuffer gqBuf = payload.generalQuads();
        int gqPos = gqBuf != null ? gqBuf.position() : 0;
        int gqLim = gqBuf != null ? gqBuf.limit() : 0;

        for (int i = 0; i < gqCount; i++) {
            int gqOff = gqPos + i * GeneralQuadLayout.BYTE_SIZE;
            if (gqBuf == null || gqOff + GeneralQuadLayout.BYTE_SIZE > gqLim) {
                counts[base + GeneralQuadLayout.CUTOUT_LOD_PROTECTED] += (gqCount - i);
                break;
            }
            int packedMeta = gqBuf.getInt(gqOff + GeneralQuadLayout.OFFSET_PACKED_META);
            int packedColor = gqBuf.getInt(gqOff + GeneralQuadLayout.OFFSET_PACKED_COLOR);
            int lodClass = classifyPackedMeta(packedMeta, packedColor);
            counts[base + lodClass]++;
        }
    }

    private static int classifyPackedMeta(int packedMeta, int packedColor) {
        if (GeneralQuadLayout.hasShellPorosityAo(packedMeta)) {
            return GeneralQuadLayout.CUTOUT_LOD_SHELL_1;
        }
        int layer = GeneralQuadLayout.renderLayer(packedMeta);
        if (layer == GeneralQuadLayout.LAYER_CUTOUT) {
            if (GeneralQuadLayout.isShell0Canopy(packedMeta)) {
                return ((packedColor >>> 24) & 0xFF) < 0xFF
                        ? GeneralQuadLayout.CUTOUT_LOD_SHELL_1
                        : GeneralQuadLayout.CUTOUT_LOD_SHELL_0;
            }
            return (GeneralQuadLayout.isStructuralLattice(packedMeta)
                            || GeneralQuadLayout.isEmissiveProtect(packedMeta))
                    ? GeneralQuadLayout.CUTOUT_LOD_PROTECTED
                    : GeneralQuadLayout.CUTOUT_LOD_CLUTTER;
        }
        if (layer == GeneralQuadLayout.LAYER_TRANSLUCENT) {
            return GeneralQuadLayout.LOD_PROFILE_FLUID_WATER;
        }
        return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
    }

    void removeSection(int primarySlot) {
        if (primarySlot < 0 || primarySlot >= maxPrimarySlots) {
            return;
        }
        int auditSlot = auditSlotOfPrimary[primarySlot];
        if (auditSlot >= 0) {
            auditSlotOfPrimary[primarySlot] = NO_AUDIT_SLOT;
            freeStack[freeTop++] = auditSlot;
        }
    }

    void clear() {
        Arrays.fill(auditSlotOfPrimary, NO_AUDIT_SLOT);
        freeTop = 0;
        bump = 0;
    }

    /**
     * Populates {@code outNear16} and {@code outFar16} across all active resident sections with 0
     * allocations.
     */
    void collect(
            ArenaResidentTracker tracker,
            double camX,
            double camY,
            double camZ,
            int[] outNear16,
            int[] outFar16) {
        Arrays.fill(outNear16, 0, CLASS_COUNT, 0);
        Arrays.fill(outFar16, 0, CLASS_COUNT, 0);
        int activeCount = tracker.size();
        int[] activeSlots = tracker.activeSlotsArray();
        long[] activePacked = tracker.activePackedPosLodArray();
        int[] localCounts = this.counts;
        int maxAudit = localCounts.length / CLASS_COUNT;
        int safeCount = Math.min(activeCount, Math.min(activeSlots.length, activePacked.length));
        for (int i = 0; i < safeCount; i++) {
            int primarySlot = activeSlots[i];
            if (primarySlot < 0 || primarySlot >= maxPrimarySlots) {
                continue;
            }
            int auditSlot = auditSlotOfPrimary[primarySlot];
            if (auditSlot < 0 || auditSlot >= maxAudit) {
                continue;
            }
            long packed = activePacked[i];
            double cx = ArenaResidentTracker.unpackX(packed) * 16.0 + 8.0;
            double cy = ArenaResidentTracker.unpackY(packed) * 16.0 + 8.0;
            double cz = ArenaResidentTracker.unpackZ(packed) * 16.0 + 8.0;
            double dx = cx - camX;
            double dy = cy - camY;
            double dz = cz - camZ;
            int[] dst = (dx * dx + dy * dy + dz * dz) >= FAR_DISTANCE_SQ ? outFar16 : outNear16;
            int base = auditSlot * CLASS_COUNT;
            for (int c = 0; c < CLASS_COUNT; c++) {
                dst[c] += localCounts[base + c];
            }
        }
    }

    Snapshot snapshot(ArenaResidentTracker tracker, double camX, double camY, double camZ) {
        int[] near = new int[CLASS_COUNT];
        int[] far = new int[CLASS_COUNT];
        collect(tracker, camX, camY, camZ, near, far);
        int nearTotal = 0;
        int farTotal = 0;
        for (int c = 0; c < CLASS_COUNT; c++) {
            nearTotal += near[c];
            farTotal += far[c];
        }
        return new Snapshot(near, far, nearTotal, farTotal);
    }

    private int acquireAuditSlot() {
        if (freeTop > 0) {
            return freeStack[--freeTop];
        }
        int curCap = freeStack.length;
        if (bump == curCap) {
            int nextCap = Math.min(maxPrimarySlots, curCap * 2);
            counts = Arrays.copyOf(counts, nextCap * CLASS_COUNT);
            freeStack = Arrays.copyOf(freeStack, nextCap);
        }
        return bump++;
    }
}
