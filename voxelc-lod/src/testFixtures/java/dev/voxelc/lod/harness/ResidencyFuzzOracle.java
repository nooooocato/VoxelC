package dev.voxelc.lod.harness;

import dev.voxelc.lod.control.ArenaPressureSnapshot;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-JDK outside-judge fuzz oracle auditing nested-monotone residency, {@code N+3} quarantine,
 * dual-watermark hysteresis {@code (P_evict <= 0.75 && P_admit < 0.85)}, {@code EMPTY_RESIDENT}
 * demolitions, and {@code PackedNodeKey[56:55]} disk-boundary stripping on EVERY frame.
 */
public final class ResidencyFuzzOracle {

    private static final int MAX_SAMPLE_VIOLATIONS = 24;
    private static final int BANG_BANG_WINDOW_FRAMES = 2;

    private ResidencyFuzzOracle() {}

    /** Executes the standard 10,000-frame seeded residency soak against {@code driver}. */
    public static ResidencyFuzzVerdict runStandardSoak(
            long seed, ResidencyControllerDriver driver) {
        List<TimelineFrame> timeline = ResidencyTimelineGenerator.generateStandardSoak(seed);
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        return run(seed, timeline, arena, driver);
    }

    /** Executes {@code timeline} against {@code arena} and {@code driver}, auditing every frame. */
    public static ResidencyFuzzVerdict run(
            long seed,
            List<TimelineFrame> timeline,
            InMemoryHorizonArenaOracle arena,
            ResidencyControllerDriver driver) {
        Objects.requireNonNull(timeline, "timeline");
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(driver, "driver");

        long startNs = System.nanoTime();
        int totalFrames = timeline.size();
        int pausedFrames = 0;
        int holeCount = 0;
        int overlapCount = 0;
        int oomCount = 0;
        int bangBangCycles = 0;
        int unstrippedTierViolations = 0;
        int ghostEmptyResurrections = 0;
        double peakPEvict = 0.0;
        double peakPAdmit = 0.0;

        boolean prevPaused = false;
        long lastPauseTransitionFrame = Long.MIN_VALUE / 2;
        long prevEpoch = Long.MIN_VALUE;
        int prevOverCapCount = 0;
        Set<Long> demolishedColumns = new HashSet<>();
        List<String> samples = new ArrayList<>();

        for (TimelineFrame frame : timeline) {
            if (frame.dimensionSwitch() || frame.worldEpoch() != prevEpoch) {
                arena.resetForEpoch(frame.worldEpoch());
                driver.onDimensionReset(frame.worldEpoch(), arena);
                demolishedColumns.clear();
                prevEpoch = frame.worldEpoch();
                prevPaused = false;
            }
            for (long demCol : frame.demolishedEmptyColumns()) {
                demolishedColumns.add(demCol);
            }

            if (frame.forcedCapacityBurst()) {
                long spikeQuads = (long) (arena.capacities().voxelQuadCapacity() * 0.45);
                int spikeSlots = (int) (arena.capacities().sectionSlotsCapacity() * 0.45);
                arena.setForcedCapacityBurst(
                        true, (int) Math.min(Integer.MAX_VALUE, spikeQuads), spikeSlots);
            } else {
                arena.setForcedCapacityBurst(false, 0, 0);
            }

            arena.drainQuarantine(frame.frameIndex());
            ArenaPressureSnapshot prePressure = arena.snapshotPressure(frame.frameIndex());
            ResidencyControllerDriver.StepOutcome outcome = driver.stepFrame(frame, arena);
            ArenaPressureSnapshot postPressure = arena.snapshotPressure(frame.frameIndex());

            double pEvict = postPressure.pEvict();
            double pAdmit = postPressure.pAdmit();
            peakPEvict = Math.max(peakPEvict, pEvict);
            peakPAdmit = Math.max(peakPAdmit, pAdmit);

            boolean paused = outcome.admissionPaused();
            if (paused) {
                pausedFrames++;
            }

            // Audit hysteresis unlock & rapid pause/unpause bang-bang oscillation
            if (prevPaused && !paused) {
                boolean unlockAllowed =
                        prePressure.pEvict() <= ResidencyFuzzVerdict.UNLOCK_P_EVICT_MAX
                                && prePressure.pAdmit() < ResidencyFuzzVerdict.UNLOCK_P_ADMIT_MAX;
                if (!unlockAllowed) {
                    bangBangCycles++;
                    addSample(
                            samples,
                            frame.frameIndex(),
                            String.format(
                                    Locale.ROOT,
                                    "hysteresis_unlock_violation(pEvict=%.3f,pAdmit=%.3f)",
                                    prePressure.pEvict(),
                                    prePressure.pAdmit()));
                }
                lastPauseTransitionFrame = frame.frameIndex();
            } else if (!prevPaused
                    && paused
                    && (frame.frameIndex() - lastPauseTransitionFrame) <= BANG_BANG_WINDOW_FRAMES
                    && !frame.forcedCapacityBurst()) {
                bangBangCycles++;
                addSample(samples, frame.frameIndex(), "bang_bang_re_pause");
            }
            prevPaused = paused;

            // Audit unstripped runtime tier bits [56:55] on disk-bound keys
            for (long diskKey : outcome.diskBoundKeys()) {
                if ((diskKey & PackedNodeKey.TIER_BITS) != 0L) {
                    unstrippedTierViolations++;
                    addSample(
                            samples,
                            frame.frameIndex(),
                            "unstripped_tier_key(tier=" + PackedNodeKey.tier(diskKey) + ")");
                }
            }

            // Audit hard pool capacity OOM violations
            int curOverCap = arena.overCapacityViolationCount();
            if (curOverCap > prevOverCapCount || pEvict > 1.0) {
                oomCount++;
                addSample(
                        samples,
                        frame.frameIndex(),
                        String.format(
                                Locale.ROOT,
                                "pool_oom(pEvict=%.3f,overCap=%d)",
                                pEvict,
                                curOverCap));
            }
            prevOverCapCount = curOverCap;

            // Audit spatial overlaps across L0..L4
            int frameOverlaps = arena.countActiveSpatialOverlaps();
            if (frameOverlaps > 0) {
                overlapCount += frameOverlaps;
                addSample(
                        samples,
                        frame.frameIndex(),
                        "spatial_overlap(count=" + frameOverlaps + ")");
            }

            // Audit horizon coverage holes (strictly skip frame 0 cold reset only if caller
            // populates on frame 0)
            int frameHoles = 0;
            for (long colKey : frame.requiredHorizonColumns()) {
                int cx = TimelineFrame.unpackColumnX(colKey);
                int cz = TimelineFrame.unpackColumnZ(colKey);
                if (!arena.hasActiveCoverageForColumn(cx, cz)) {
                    frameHoles++;
                }
            }
            if (frameHoles > 0) {
                holeCount += frameHoles;
                addSample(samples, frame.frameIndex(), "horizon_holes(count=" + frameHoles + ")");
            }

            // Audit EMPTY_RESIDENT ghost parent resurrections
            int frameGhosts = 0;
            for (long demCol : demolishedColumns) {
                int cx = TimelineFrame.unpackColumnX(demCol);
                int cz = TimelineFrame.unpackColumnZ(demCol);
                if (arena.hasActiveCoverageForColumn(cx, cz)) {
                    frameGhosts++;
                }
            }
            if (frameGhosts > 0) {
                ghostEmptyResurrections += frameGhosts;
                addSample(
                        samples,
                        frame.frameIndex(),
                        "ghost_empty_resurrection(count=" + frameGhosts + ")");
            }
        }

        double pausedRatio = totalFrames > 0 ? ((double) pausedFrames / totalFrames) : 0.0;
        List<String> failedInvariants = new ArrayList<>();
        if (holeCount > 0) {
            failedInvariants.add("holeCount>0");
        }
        if (overlapCount > 0) {
            failedInvariants.add("overlapCount>0");
        }
        if (oomCount > 0) {
            failedInvariants.add("oomCount>0");
        }
        if (pausedRatio > ResidencyFuzzVerdict.MAX_PAUSED_FRAME_RATIO) {
            failedInvariants.add("pausedFrameRatio>0.10");
        }
        if (bangBangCycles > 0) {
            failedInvariants.add("pEvictBangBangCycles>0");
        }
        if (unstrippedTierViolations > 0) {
            failedInvariants.add("unstrippedTierKeyViolations>0");
        }
        if (ghostEmptyResurrections > 0) {
            failedInvariants.add("ghostEmptyResurrectionCount>0");
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        return new ResidencyFuzzVerdict(
                failedInvariants.isEmpty(),
                seed,
                totalFrames,
                pausedFrames,
                pausedRatio,
                holeCount,
                overlapCount,
                oomCount,
                bangBangCycles,
                unstrippedTierViolations,
                ghostEmptyResurrections,
                elapsedMs,
                peakPEvict,
                peakPAdmit,
                List.copyOf(failedInvariants),
                List.copyOf(samples));
    }

    private static void addSample(List<String> samples, long frameIndex, String msg) {
        if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
            samples.add("f" + frameIndex + ":" + msg);
        }
    }
}
