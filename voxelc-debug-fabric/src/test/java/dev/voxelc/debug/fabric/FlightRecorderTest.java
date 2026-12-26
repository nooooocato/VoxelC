package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.debug.core.flight.FlightTrack;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("fast")
final class FlightRecorderTest {

    @Test
    void passiveTickSamplingRespects20HzIntervalBoundedRingAndSavesJson(@TempDir Path flightsDir)
            throws Exception {
        FlightRecorder recorder = new FlightRecorder();
        assertFalse(recorder.isRecording());

        String startMsg =
                recorder.start("cold_frontier", "voxelc_autotest_terrain", "terrain", 1_000L);
        assertTrue(startMsg.contains("cold_frontier"), startMsg);
        assertTrue(recorder.isRecording());

        // Samples closer than 50ms are throttled; 50ms+ samples are captured up to 1200 keyframes
        recorder.sampleIfDue(1_000L, 10.0, 120.0, 20.0, 35.0f, 10.0f);
        recorder.sampleIfDue(1_020L, 99.0, 99.0, 99.0, 0.0f, 0.0f); // skipped (<50ms)
        recorder.sampleIfDue(1_050L, 13.75, 120.5, 24.0, 36.0f, 11.0f);

        String stopMsg = recorder.stop(flightsDir);
        assertFalse(recorder.isRecording());
        assertTrue(stopMsg.contains("2 keyframes"), stopMsg);
        assertEquals(List.of("cold_frontier"), FlightRecorder.list(flightsDir));

        FlightTrack loaded = FlightTrack.load(flightsDir.resolve("cold_frontier.json"));
        assertEquals(2, loaded.keyframes().size());
        assertEquals(0L, loaded.keyframes().get(0).tMs());
        assertEquals(50L, loaded.keyframes().get(1).tMs());
        assertEquals(13.75, loaded.keyframes().get(1).x(), 1e-4);
    }
}
