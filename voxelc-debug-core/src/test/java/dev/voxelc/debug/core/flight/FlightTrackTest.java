package dev.voxelc.debug.core.flight;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("fast")
final class FlightTrackTest {

    @Test
    void jsonRoundTripSaveAndListPreserveKeyframesAndBounds(@TempDir Path dir) throws Exception {
        List<FlightTrack.Keyframe> frames =
                List.of(
                        new FlightTrack.Keyframe(0L, 120.5, 140.0, -32.25, 45.5f, 12.25f),
                        new FlightTrack.Keyframe(50L, 124.25, 140.5, -36.0, 46.0f, 12.5f));
        FlightTrack track =
                new FlightTrack("cold_run", "voxelc_autotest_terrain", "terrain", 50, frames);

        Path saved = track.save(dir);
        FlightTrack loaded = FlightTrack.load(saved);
        assertEquals("cold_run", loaded.name());
        assertEquals("voxelc_autotest_terrain", loaded.worldName());
        assertEquals("terrain", loaded.preset());
        assertEquals(50, loaded.sampleIntervalMs());
        assertEquals(2, loaded.keyframes().size());
        assertEquals(120.5, loaded.keyframes().get(0).x(), 1e-4);
        assertEquals(50L, loaded.keyframes().get(1).tMs());
        assertEquals(46.0f, loaded.keyframes().get(1).yaw(), 1e-3f);
        assertEquals(List.of("cold_run"), FlightTrack.listNames(dir));

        // Bounded ring cap at MAX_KEYFRAMES (1200)
        List<FlightTrack.Keyframe> oversized = new ArrayList<>();
        for (int i = 0; i < FlightTrack.MAX_KEYFRAMES + 50; i++) {
            oversized.add(new FlightTrack.Keyframe(i * 50L, i, 100.0, 0.0, 0f, 0f));
        }
        FlightTrack bounded = new FlightTrack("capped", "", "terrain", 50, oversized);
        assertEquals(FlightTrack.MAX_KEYFRAMES, bounded.keyframes().size());
        assertEquals(50, bounded.keyframes().getFirst().x(), 1e-6);

        assertThrows(IllegalArgumentException.class, () -> FlightTrack.sanitizeName("../escape"));
        assertTrue(FlightTrack.listNames(dir.resolve("missing")).isEmpty());
    }
}
