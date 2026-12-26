package dev.voxelc.lod.control;

import java.util.List;
import java.util.Objects;

/**
 * Authoritative dual-watermark {@code P_admit} / {@code P_evict} {@code N+3} closed-loop pressure
 * controller ({@code Track L-1a FR-3}):
 *
 * <ul>
 *   <li>Tracks {@code P_admit = (resident + netNewInflight) / capacity} and {@code P_evict =
 *       resident / capacity}.
 *   <li>Strictly excludes {@code replacesExistingSlot == true} (COW halo re-bakes / in-place
 *       replacements) from {@code netNewInflight} accounting.
 *   <li>Latches admission pause at {@code P_admit >= 0.85} (or on {@code FAILED_CAPACITY}) and
 *       strictly unlatches ONLY when {@code P_evict <= 0.75 && P_admit < 0.85}.
 *   <li>Accounts for pending {@code N+3} quarantine slots when sizing coarsen retirements so
 *       retirements land smoothly below {@code 0.75} with {@code 0} {@code P_evict} bang-bang
 *       oscillation cycles.
 *   <li>Paces readmissions by {@code headroom / T_compile} using the observed compile/upload EMA to
 *       prevent post-pause burst stampedes.
 * </ul>
 */
public final class DualWatermarkPressureController {

    /** Hard admission pause latch threshold ({@code P_admit >= 0.85}). */
    public static final double DEFAULT_PAUSE_ADMIT_THRESHOLD = 0.85;

    /** Hard resident utilization threshold required to unlatch pause ({@code P_evict <= 0.75}). */
    public static final double DEFAULT_UNLATCH_EVICT_THRESHOLD = 0.75;

    /**
     * Hard projected admission utilization ceiling required to unlatch pause ({@code P_admit <
     * 0.85}).
     */
    public static final double DEFAULT_UNLATCH_ADMIT_THRESHOLD = 0.85;

    /** Proactive gentle coarsen watermark preventing steady-state pressure from hitting pause. */
    public static final double DEFAULT_PROACTIVE_COARSEN_EVICT = 0.78;

    /**
     * Target post-quarantine utilization when draining a pause ({@code 0.72 <= 0.75} with margin).
     */
    public static final double DEFAULT_PAUSED_TARGET_EVICT = 0.72;

    /** Standard GPU deferred-free quarantine depth ({@code N+3} frames). */
    public static final int DEFAULT_QUARANTINE_FRAMES = 3;

    /** Default ceiling on net-new slot admissions per frame. */
    public static final int DEFAULT_MAX_NEW_ADMISSIONS_PER_FRAME = 256;

    /** Default ceiling on coarsen operations per frame. */
    public static final int DEFAULT_MAX_COARSEN_OPS_PER_FRAME = 64;

    /** Minimum {@code T_compile} floor in milliseconds preventing division blowup on cache hits. */
    public static final double DEFAULT_MIN_COMPILE_TIME_MS = 1.0;

    /** Immutable configuration for {@link DualWatermarkPressureController}. */
    public record ControlConfig(
            double pauseAdmitThreshold,
            double unlatchEvictThreshold,
            double unlatchAdmitThreshold,
            double proactiveCoarsenEvictThreshold,
            double pausedTargetEvictRatio,
            int quarantineFrames,
            int maxNewAdmissionsPerFrame,
            int maxCoarsenOperationsPerFrame,
            double minCompileTimeMs) {
        /** Production default configuration matching Track {@code L-1a} SSOT watermarks. */
        public static final ControlConfig DEFAULT =
                new ControlConfig(
                        DEFAULT_PAUSE_ADMIT_THRESHOLD,
                        DEFAULT_UNLATCH_EVICT_THRESHOLD,
                        DEFAULT_UNLATCH_ADMIT_THRESHOLD,
                        DEFAULT_PROACTIVE_COARSEN_EVICT,
                        DEFAULT_PAUSED_TARGET_EVICT,
                        DEFAULT_QUARANTINE_FRAMES,
                        DEFAULT_MAX_NEW_ADMISSIONS_PER_FRAME,
                        DEFAULT_MAX_COARSEN_OPS_PER_FRAME,
                        DEFAULT_MIN_COMPILE_TIME_MS);

        public ControlConfig {
            if (unlatchEvictThreshold <= 0.0
                    || unlatchEvictThreshold >= pauseAdmitThreshold
                    || pauseAdmitThreshold > 1.0) {
                throw new IllegalArgumentException(
                        "Invalid watermarks: unlatchEvict="
                                + unlatchEvictThreshold
                                + " pauseAdmit="
                                + pauseAdmitThreshold);
            }
            if (unlatchAdmitThreshold <= 0.0 || unlatchAdmitThreshold > pauseAdmitThreshold) {
                throw new IllegalArgumentException(
                        "Invalid unlatchAdmitThreshold: " + unlatchAdmitThreshold);
            }
            if (quarantineFrames < 0) {
                throw new IllegalArgumentException(
                        "quarantineFrames must be >= 0: " + quarantineFrames);
            }
            if (maxNewAdmissionsPerFrame < 1 || maxCoarsenOperationsPerFrame < 1) {
                throw new IllegalArgumentException("Per-frame budgets must be >= 1");
            }
            if (!Double.isFinite(minCompileTimeMs) || minCompileTimeMs <= 0.0) {
                throw new IllegalArgumentException("minCompileTimeMs must be finite > 0");
            }
        }
    }

    /** Immutable per-frame closed-loop admission &amp; coarsening directive. */
    public record ControlDirective(
            long frameIndex,
            boolean admissionPaused,
            boolean latchedThisFrame,
            boolean unlatchedThisFrame,
            int maxNewAdmissionSlots,
            int targetRetireSlots,
            boolean allowRefinement,
            boolean allowZoomBoost,
            double pAdmit,
            double pEvict,
            double compileTimeEmaMs) {}

    private final ControlConfig config;
    private boolean admissionPaused;
    private boolean proactiveRefinementDamped;
    private long totalFrames;
    private long pausedFrames;
    private long pauseLatchCount;
    private long bangBangCycleCount;
    private long lastUnlatchFrame = Long.MIN_VALUE;
    private boolean sawUnlatchWithRecentRelatchWindow;

    public DualWatermarkPressureController() {
        this(ControlConfig.DEFAULT);
    }

    public DualWatermarkPressureController(ControlConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    /** Resets latch state and counters cleanly for a new world epoch. */
    public void reset() {
        this.admissionPaused = false;
        this.proactiveRefinementDamped = false;
        this.totalFrames = 0L;
        this.pausedFrames = 0L;
        this.pauseLatchCount = 0L;
        this.bangBangCycleCount = 0L;
        this.lastUnlatchFrame = Long.MIN_VALUE;
        this.sawUnlatchWithRecentRelatchWindow = false;
    }

    /** Forces admission pause after an unexpected {@code FAILED_CAPACITY} rollback. */
    public void notifyRollbackAfterFailedCapacity() {
        if (!admissionPaused) {
            admissionPaused = true;
            pauseLatchCount++;
        }
    }

    /**
     * Evaluates one frame's {@link ArenaPressureSnapshot} and emits the authoritative {@link
     * ControlDirective}.
     */
    public ControlDirective evaluate(ArenaPressureSnapshot snapshot, int lastFailedCapacityCount) {
        Objects.requireNonNull(snapshot, "snapshot");
        totalFrames++;
        double pEvict = snapshot.pEvict();
        double pAdmit = snapshot.pAdmit();
        boolean latched = false;
        boolean unlatched = false;

        if (!admissionPaused) {
            if (pAdmit >= config.pauseAdmitThreshold() || lastFailedCapacityCount > 0) {
                admissionPaused = true;
                latched = true;
                pauseLatchCount++;
                // A bang-bang cycle occurs when pause re-latches within 2 * (N+3) frames of
                // unlatching due to P_evict rebound.
                if (sawUnlatchWithRecentRelatchWindow
                        && (snapshot.frameIndex() - lastUnlatchFrame)
                                <= Math.max(2L, config.quarantineFrames() * 2L)
                        && lastFailedCapacityCount == 0) {
                    bangBangCycleCount++;
                }
            }
        } else {
            // Strict dual-condition unlatch: P_evict <= 0.75 && P_admit < 0.85.
            if (pEvict <= config.unlatchEvictThreshold()
                    && pAdmit < config.unlatchAdmitThreshold()
                    && lastFailedCapacityCount == 0) {
                admissionPaused = false;
                unlatched = true;
                lastUnlatchFrame = snapshot.frameIndex();
                sawUnlatchWithRecentRelatchWindow = true;
            }
        }

        if (admissionPaused) {
            pausedFrames++;
        }

        // N+3 quarantine-aware retirement sizing across ALL 5 GPU arena pools (section, light,
        // biome, voxel, general):
        // subtract already-retiring slots so we neither over-evict during N+3 lag nor stall on a
        // tighter non-slot pool.
        int projectedResident =
                Math.max(0, snapshot.sectionSlotsResident() - snapshot.quarantinePendingSlots());
        int targetRetireSlots = 0;
        if (admissionPaused) {
            targetRetireSlots =
                    computeRetireSlotsForTargetRatio(
                            snapshot, projectedResident, pEvict, config.pausedTargetEvictRatio());
        } else if (pEvict > config.proactiveCoarsenEvictThreshold()) {
            proactiveRefinementDamped = true;
            int needed =
                    computeRetireSlotsForTargetRatio(
                            snapshot, projectedResident, pEvict, config.unlatchEvictThreshold());
            targetRetireSlots = Math.min(config.maxCoarsenOperationsPerFrame(), needed);
        }
        if (proactiveRefinementDamped && pEvict <= config.pausedTargetEvictRatio()) {
            proactiveRefinementDamped = false;
        }

        // Paced readmission: headroom / T_compile bounded across ALL 5 pools to stay strictly below
        // P_admit = 0.85.
        // Never speculatively admit net-new slots on a frame that is proactively coarsening
        // (prevents self-fighting).
        int maxNewAdmissionSlots = 0;
        long framesSinceUnlatch =
                sawUnlatchWithRecentRelatchWindow
                        ? (snapshot.frameIndex() - lastUnlatchFrame)
                        : Long.MAX_VALUE;
        boolean inPostUnlatchRamp =
                framesSinceUnlatch >= 0L
                        && framesSinceUnlatch
                                <= Math.max(2L, (config.quarantineFrames() + 1L) * 2L);
        if (!admissionPaused && targetRetireSlots == 0) {
            double rampCeiling =
                    Math.min(
                            config.pauseAdmitThreshold(),
                            (config.unlatchEvictThreshold() + config.pauseAdmitThreshold()) * 0.5);
            double ceilingRatio = inPostUnlatchRamp ? rampCeiling : config.pauseAdmitThreshold();
            int headroomToWatermark =
                    computeMultiPoolAdmissionHeadroom(snapshot, ceilingRatio, pAdmit);
            if (headroomToWatermark > 0) {
                double tCompile = Math.max(config.minCompileTimeMs(), snapshot.compileTimeEmaMs());
                // Damp post-unlatch readmission across the N+3 settle window to prevent rebound
                // above 0.85.
                double divisor =
                        inPostUnlatchRamp
                                ? Math.max(tCompile, Math.max(2.0, config.quarantineFrames() + 1.0))
                                : Math.max(tCompile, 1.0);
                int paced = (int) Math.floor(headroomToWatermark / divisor);
                if (paced == 0 && headroomToWatermark > 0) {
                    paced = 1;
                }
                // Never consume all remaining headroom in a single burst when headroom >= 4.
                if (headroomToWatermark >= 4) {
                    paced = Math.min(paced, headroomToWatermark - 1);
                }
                maxNewAdmissionSlots = Math.min(config.maxNewAdmissionsPerFrame(), paced);
            }
        }

        double refineEvictCeiling =
                Math.min(config.unlatchEvictThreshold(), config.proactiveCoarsenEvictThreshold());
        boolean allowRefinement =
                !admissionPaused
                        && targetRetireSlots == 0
                        && maxNewAdmissionSlots > 0
                        && !proactiveRefinementDamped
                        && pEvict < refineEvictCeiling;
        boolean allowZoomBoost =
                allowRefinement
                        && !inPostUnlatchRamp
                        && pAdmit < config.proactiveCoarsenEvictThreshold();

        return new ControlDirective(
                snapshot.frameIndex(),
                admissionPaused,
                latched,
                unlatched,
                maxNewAdmissionSlots,
                targetRetireSlots,
                allowRefinement,
                allowZoomBoost,
                pAdmit,
                pEvict,
                snapshot.compileTimeEmaMs());
    }

    private static int computeRetireSlotsForTargetRatio(
            ArenaPressureSnapshot snapshot,
            int projectedResidentSlots,
            double pEvict,
            double targetRatio) {
        int needed = 0;
        int secCap = snapshot.sectionSlotsCapacity();
        if (secCap > 0) {
            int secTarget = (int) Math.floor(secCap * targetRatio);
            needed = Math.max(needed, projectedResidentSlots - secTarget);
        }
        int lightCap = snapshot.lightGridCapacity();
        if (lightCap > 0) {
            int projectedLight =
                    Math.max(0, snapshot.lightGridResident() - snapshot.quarantinePendingSlots());
            int lightTarget = (int) Math.floor(lightCap * targetRatio);
            needed = Math.max(needed, projectedLight - lightTarget);
        }
        int biomeCap = snapshot.biomePaletteCapacity();
        if (biomeCap > 0) {
            int projectedBiome =
                    Math.max(
                            0, snapshot.biomePaletteResident() - snapshot.quarantinePendingSlots());
            int biomeTarget = (int) Math.floor(biomeCap * targetRatio);
            needed = Math.max(needed, projectedBiome - biomeTarget);
        }
        int curResident = snapshot.sectionSlotsResident();
        if (curResident > 0 && projectedResidentSlots > 0 && pEvict > targetRatio) {
            double keepFraction = (double) projectedResidentSlots / (double) curResident;
            double projectedPEvict = pEvict * keepFraction;
            if (projectedPEvict > targetRatio) {
                int proportional =
                        (int)
                                Math.ceil(
                                        projectedResidentSlots
                                                * (1.0 - (targetRatio / projectedPEvict)));
                needed = Math.max(needed, proportional);
            }
        }
        return Math.max(0, needed);
    }

    private static int computeMultiPoolAdmissionHeadroom(
            ArenaPressureSnapshot snapshot, double ceilingRatio, double pAdmit) {
        if (pAdmit >= ceilingRatio) {
            return 0;
        }
        int secCap = Math.max(1, snapshot.sectionSlotsCapacity());
        int secCeiling = (int) Math.floor(secCap * ceilingRatio) - 1;
        int secUsed = snapshot.sectionSlotsResident() + snapshot.netNewInflightSectionSlots();
        int headroom = Math.max(0, secCeiling - secUsed);
        headroom = Math.min(headroom, snapshot.sectionSlotHeadroom());

        int lightCap = snapshot.lightGridCapacity();
        if (lightCap > 0) {
            int lightCeiling = (int) Math.floor(lightCap * ceilingRatio) - 1;
            int lightUsed = snapshot.lightGridResident() + snapshot.netNewInflightSectionSlots();
            headroom = Math.min(headroom, Math.max(0, lightCeiling - lightUsed));
        }
        int biomeCap = snapshot.biomePaletteCapacity();
        if (biomeCap > 0) {
            int biomeCeiling = (int) Math.floor(biomeCap * ceilingRatio) - 1;
            int biomeUsed = snapshot.biomePaletteResident() + snapshot.netNewInflightSectionSlots();
            headroom = Math.min(headroom, Math.max(0, biomeCeiling - biomeUsed));
        }
        return Math.max(0, headroom);
    }

    /**
     * Counts strictly net-new upload tickets (excluding {@code replacesExistingSlot == true} COW
     * re-bakes).
     */
    public static int countNetNewInflightSlots(List<UploadTicket> tickets) {
        if (tickets == null || tickets.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (UploadTicket ticket : tickets) {
            if (ticket != null && !ticket.replacesExistingSlot()) {
                count++;
            }
        }
        return count;
    }

    /**
     * Sums estimated Stream-0 voxel quads strictly across net-new tickets (excluding COW
     * replacements).
     */
    public static long sumNetNewInflightVoxelQuads(List<UploadTicket> tickets) {
        if (tickets == null || tickets.isEmpty()) {
            return 0L;
        }
        long sum = 0L;
        for (UploadTicket ticket : tickets) {
            if (ticket != null && !ticket.replacesExistingSlot()) {
                sum += ticket.estimatedVoxelQuads();
            }
        }
        return sum;
    }

    /**
     * Sums estimated Stream-1 general quads strictly across net-new tickets (excluding COW
     * replacements).
     */
    public static long sumNetNewInflightGeneralQuads(List<UploadTicket> tickets) {
        if (tickets == null || tickets.isEmpty()) {
            return 0L;
        }
        long sum = 0L;
        for (UploadTicket ticket : tickets) {
            if (ticket != null && !ticket.replacesExistingSlot()) {
                sum += ticket.estimatedGeneralQuads();
            }
        }
        return sum;
    }

    public ControlConfig config() {
        return config;
    }

    public boolean isAdmissionPaused() {
        return admissionPaused;
    }

    public long totalFrames() {
        return totalFrames;
    }

    public long pausedFrames() {
        return pausedFrames;
    }

    public double pausedFrameRatio() {
        return totalFrames == 0L ? 0.0 : (double) pausedFrames / (double) totalFrames;
    }

    public long pauseLatchCount() {
        return pauseLatchCount;
    }

    public long bangBangCycleCount() {
        return bangBangCycleCount;
    }
}
