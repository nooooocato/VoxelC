package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("fast")
final class ProactiveColumnArchivePlannerTest {

    private static long pack(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFF_FFFFL);
    }

    @Test
    void interiorBackfillCoversPlayerOriginAndEliminatesHollowSquareDonut() {
        ProactiveColumnArchivePlanner planner = new ProactiveColumnArchivePlanner();
        int camCx = -13662;
        int camCz = 4785;
        int outerMin = 4;
        int maxRing = 6;
        Set<Long> backed = new HashSet<>();
        // Pre-seed entire outer rim [4..6] as already backed (simulating legacy hollow donut on
        // disk!).
        for (int dx = -maxRing; dx <= maxRing; dx++) {
            for (int dz = -maxRing; dz <= maxRing; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) >= outerMin) {
                    backed.add(pack(camCx + dx, camCz + dz));
                }
            }
        }

        List<Long> submitOrder = new ArrayList<>();
        for (int frame = 0; frame < 40; frame++) {
            planner.runProactiveSweep(
                    camCx,
                    camCz,
                    outerMin,
                    maxRing,
                    true,
                    24,
                    4,
                    2,
                    () -> 0L,
                    0L,
                    500_000L,
                    (cx, cz, allowWarm) -> {
                        long k = pack(cx, cz);
                        if (backed.contains(k)) {
                            return ProactiveColumnArchivePlanner.ProbeOutcome.ALREADY_BACKED;
                        }
                        backed.add(k);
                        submitOrder.add(k);
                        return ProactiveColumnArchivePlanner.ProbeOutcome.SUBMITTED;
                    });
        }

        assertEquals(
                pack(camCx, camCz),
                submitOrder.get(0),
                "Interior backfill must start radially outward at the player's own chunk (0, 0)");
        int missing = 0;
        for (int dx = -maxRing; dx <= maxRing; dx++) {
            for (int dz = -maxRing; dz <= maxRing; dz++) {
                if (!backed.contains(pack(camCx + dx, camCz + dz))) {
                    missing++;
                }
            }
        }
        assertEquals(
                0,
                missing,
                "Entire [0..maxRing] square must converge to 0 missing interior columns (no hollow square donut)");
    }

    @Test
    void outerRimKeepsPriorityDuringActiveFlightAndRespectsRegionWarmCap() {
        ProactiveColumnArchivePlanner planner = new ProactiveColumnArchivePlanner();
        Set<Long> warmed = new HashSet<>();
        Set<Long> submitted = new HashSet<>();

        // During active flight (allowInteriorBackfill=false, maxRegionWarms=0), ONLY outer rim
        // [4..6] is probed.
        planner.runProactiveSweep(
                0,
                0,
                4,
                6,
                false,
                24,
                4,
                0,
                () -> 0L,
                0L,
                500_000L,
                (cx, cz, allowWarm) -> {
                    assertTrue(
                            Math.max(Math.abs(cx), Math.abs(cz)) >= 4,
                            "Active flight must never touch interior when allowInteriorBackfill=false");
                    assertTrue(!allowWarm, "maxRegionWarms=0 must pass allowRegionWarm=false");
                    submitted.add(pack(cx, cz));
                    return ProactiveColumnArchivePlanner.ProbeOutcome.SUBMITTED;
                });
        assertEquals(4, submitted.size());

        // Under calm backfill with maxRegionWarms=2, at most 2 unloaded regions are warmed per
        // frame.
        int[] warmAllowedCount = {0};
        planner.runProactiveSweep(
                0,
                0,
                4,
                6,
                true,
                24,
                4,
                2,
                () -> 0L,
                0L,
                500_000L,
                (cx, cz, allowWarm) -> {
                    if (allowWarm) {
                        warmAllowedCount[0]++;
                        warmed.add(pack(cx >> 3, cz >> 3));
                        return ProactiveColumnArchivePlanner.ProbeOutcome.UNLOADED_REGION_WARMED;
                    }
                    return ProactiveColumnArchivePlanner.ProbeOutcome.ALREADY_BACKED;
                });
        assertEquals(
                2,
                warmAllowedCount[0],
                "Region warm requests must strictly honor maxRegionWarms=2 cap");
    }

    @Test
    void handlesZeroOuterMinRingWithoutDivisionByZero() {
        ProactiveColumnArchivePlanner planner = new ProactiveColumnArchivePlanner();
        Set<Long> visited = new HashSet<>();
        int count =
                planner.runProactiveSweep(
                        10,
                        20,
                        0,
                        0,
                        true,
                        8,
                        4,
                        1,
                        () -> 0L,
                        0L,
                        500_000L,
                        (cx, cz, allowWarm) -> {
                            visited.add(pack(cx, cz));
                            return ProactiveColumnArchivePlanner.ProbeOutcome.SUBMITTED;
                        });
        assertTrue(count >= 1);
        assertTrue(visited.contains(pack(10, 20)));
    }
}
