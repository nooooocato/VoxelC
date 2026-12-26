package dev.voxelc.lod.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.harness.ReferenceMonotoneController.FaultMode;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L0 negative fault-injection and 10,000-frame reference soak self-tests for {@link
 * ResidencyFuzzOracle} and {@link InMemoryHorizonArenaOracle}.
 */
final class ResidencyFuzzOracleSelfTest {

    @Test
    void cleanReferenceMonotoneFixturePasses10kFramesWithin5SecondsDeterministically() {
        long seed = 0x5EED_CAFE_1234L;
        ResidencyFuzzVerdict v1 =
                ResidencyFuzzOracle.runStandardSoak(seed, new ReferenceMonotoneController());
        ResidencyFuzzVerdict v2 =
                ResidencyFuzzOracle.runStandardSoak(seed, new ReferenceMonotoneController());

        assertTrue(v1.passed(), "Clean reference fixture must pass 10k-frame soak: " + v1.toJson());
        assertEquals(10_000, v1.totalFrames());
        assertEquals(0, v1.holeCount());
        assertEquals(0, v1.overlapCount());
        assertEquals(0, v1.oomCount());
        assertEquals(0, v1.pEvictBangBangCycles());
        assertEquals(0, v1.unstrippedTierKeyViolations());
        assertEquals(0, v1.ghostEmptyResurrectionCount());
        assertTrue(v1.pausedFrameRatio() <= ResidencyFuzzVerdict.MAX_PAUSED_FRAME_RATIO);
        assertTrue(
                v1.elapsedMs() < 5_000L,
                "10k-frame pure-JVM soak must finish in < 5.0 s, took " + v1.elapsedMs() + " ms");

        // Strict determinism across identical seed
        assertEquals(v1.pausedFrames(), v2.pausedFrames());
        assertEquals(v1.peakPEvict(), v2.peakPEvict(), 1e-12);
        assertEquals(v1.peakPAdmit(), v2.peakPAdmit(), 1e-12);
        assertTrue(v1.toJson().contains("\"passed\":true"));
    }

    @Test
    void negativeFaultInjectorsTriggerEveryInvariantFailureDeterministically() {
        List<TimelineFrame> shortTimeline = ResidencyTimelineGenerator.generate(999L, 300, 6);

        // 1. Injected hole
        ResidencyFuzzVerdict holeVerdict =
                ResidencyFuzzOracle.run(
                        999L,
                        shortTimeline,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController(FaultMode.DROP_COLUMN_HOLE));
        assertFalse(holeVerdict.passed());
        assertTrue(holeVerdict.holeCount() > 0);
        assertTrue(holeVerdict.failedInvariants().contains("holeCount>0"));

        // 2. Concurrent parent + child spatial overlap
        ResidencyFuzzVerdict overlapVerdict =
                ResidencyFuzzOracle.run(
                        999L,
                        shortTimeline,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController(FaultMode.CONCURRENT_PARENT_CHILD_OVERLAP));
        assertFalse(overlapVerdict.passed());
        assertTrue(overlapVerdict.overlapCount() > 0);
        assertTrue(overlapVerdict.failedInvariants().contains("overlapCount>0"));

        // 3. Pool OOM (exceeding hard slot/quad caps)
        InMemoryHorizonArenaOracle uncappedArena =
                new InMemoryHorizonArenaOracle(
                        InMemoryHorizonArenaOracle.PoolCapacities.DEFAULT_TEST,
                        InMemoryHorizonArenaOracle.DEFAULT_QUARANTINE_DELAY_FRAMES,
                        false);
        ResidencyFuzzVerdict oomVerdict =
                ResidencyFuzzOracle.run(
                        999L,
                        shortTimeline,
                        uncappedArena,
                        new ReferenceMonotoneController(FaultMode.POOL_OOM_UNBOUNDED));
        assertFalse(oomVerdict.passed());
        assertTrue(oomVerdict.oomCount() > 0);
        assertTrue(oomVerdict.failedInvariants().contains("oomCount>0"));

        // 4. Prolonged pause storm (> 10% frames paused)
        ResidencyFuzzVerdict pauseStormVerdict =
                ResidencyFuzzOracle.run(
                        999L,
                        shortTimeline,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController(FaultMode.PROLONGED_PAUSE_STORM));
        assertFalse(pauseStormVerdict.passed());
        assertTrue(
                pauseStormVerdict.pausedFrameRatio() > ResidencyFuzzVerdict.MAX_PAUSED_FRAME_RATIO);
        assertTrue(pauseStormVerdict.failedInvariants().contains("pausedFrameRatio>0.10"));

        // 5. P_evict / P_admit bang-bang oscillation
        ResidencyFuzzVerdict bangBangVerdict =
                ResidencyFuzzOracle.run(
                        999L,
                        shortTimeline,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController(FaultMode.BANG_BANG_HYSTERESIS_VIOLATION));
        assertFalse(bangBangVerdict.passed());
        assertTrue(bangBangVerdict.pEvictBangBangCycles() > 0);
        assertTrue(bangBangVerdict.failedInvariants().contains("pEvictBangBangCycles>0"));

        // 6. Unstripped PackedNodeKey[56:55] tier bits at disk boundary
        ResidencyFuzzVerdict unstrippedVerdict =
                ResidencyFuzzOracle.run(
                        999L,
                        shortTimeline,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController(FaultMode.UNSTRIPPED_TIER_DISK_KEY));
        assertFalse(unstrippedVerdict.passed());
        assertTrue(unstrippedVerdict.unstrippedTierKeyViolations() > 0);
        assertTrue(unstrippedVerdict.failedInvariants().contains("unstrippedTierKeyViolations>0"));

        // 7. Ghost parent / slot left active over EMPTY_RESIDENT demolished column
        ResidencyFuzzVerdict ghostVerdict =
                ResidencyFuzzOracle.run(
                        999L,
                        shortTimeline,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController(FaultMode.GHOST_EMPTY_RESIDENT_PARENT));
        assertFalse(ghostVerdict.passed());
        assertTrue(ghostVerdict.ghostEmptyResurrectionCount() > 0);
        assertTrue(ghostVerdict.failedInvariants().contains("ghostEmptyResurrectionCount>0"));
    }

    @Test
    void traceTickAdapterConvertsTraceEventsIntoOracleTimeline() {
        List<ResidencyTimelineGenerator.TraceTickInput> ticks =
                List.of(
                        new ResidencyTimelineGenerator.TraceTickInput(
                                0L,
                                8.0,
                                96.0,
                                8.0,
                                0.0f,
                                10.0f,
                                8,
                                new long[] {PackedNodeKey.packLod0(0, 4, 0)},
                                new long[0]),
                        new ResidencyTimelineGenerator.TraceTickInput(
                                1L,
                                12.0,
                                96.0,
                                8.0,
                                45.0f,
                                10.0f,
                                8,
                                new long[] {PackedNodeKey.packLod0(1, 4, 0)},
                                new long[] {PackedNodeKey.packLod0(0, 4, 0)}));
        List<TimelineFrame> converted = ResidencyTimelineGenerator.fromTraceTicks(ticks, 4);
        assertEquals(2, converted.size());
        ResidencyFuzzVerdict verdict =
                ResidencyFuzzOracle.run(
                        1L,
                        converted,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController());
        assertTrue(
                verdict.passed(), "Converted trace frames must pass cleanly: " + verdict.toJson());
    }
}
