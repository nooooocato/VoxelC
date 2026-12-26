package dev.voxelc.debug.fabric;

import dev.voxelc.debug.core.flight.FlightTrack;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Passive 20 Hz camera pose flight recorder backed by a bounded 1200-keyframe ring (60 s max) with
 * zero world-block snapshotting overhead.
 */
final class FlightRecorder {

    private final ArrayDeque<FlightTrack.Keyframe> ring =
            new ArrayDeque<>(FlightTrack.MAX_KEYFRAMES);
    private boolean recording;
    private String activeName = "";
    private String worldName = "";
    private String preset = "terrain";
    private long startMs;
    private long lastSampleMs = Long.MIN_VALUE;

    synchronized boolean isRecording() {
        return recording;
    }

    synchronized String start(String name, String worldName, String preset, long nowMs) {
        this.activeName = FlightTrack.sanitizeName(name);
        this.worldName = worldName == null ? "" : worldName;
        this.preset = preset == null || preset.isBlank() ? "terrain" : preset;
        this.ring.clear();
        this.startMs = nowMs;
        this.lastSampleMs = Long.MIN_VALUE;
        this.recording = true;
        return "Recording flight '" + this.activeName + "' (20Hz, max 60s)";
    }

    synchronized void sampleIfDue(
            long nowMs, double x, double y, double z, float yaw, float pitch) {
        if (!recording) {
            return;
        }
        if (lastSampleMs != Long.MIN_VALUE
                && (nowMs - lastSampleMs) < FlightTrack.DEFAULT_SAMPLE_INTERVAL_MS) {
            return;
        }
        lastSampleMs = nowMs;
        if (ring.size() >= FlightTrack.MAX_KEYFRAMES) {
            ring.removeFirst();
        }
        ring.addLast(new FlightTrack.Keyframe(Math.max(0L, nowMs - startMs), x, y, z, yaw, pitch));
    }

    synchronized String stop(Path flightsDir) throws IOException {
        if (!recording) {
            return "No active flight recording";
        }
        recording = false;
        List<FlightTrack.Keyframe> raw = new ArrayList<>(ring);
        long baseT = raw.isEmpty() ? 0L : raw.getFirst().tMs();
        List<FlightTrack.Keyframe> normalized = new ArrayList<>(raw.size());
        for (FlightTrack.Keyframe kf : raw) {
            normalized.add(
                    new FlightTrack.Keyframe(
                            Math.max(0L, kf.tMs() - baseT),
                            kf.x(),
                            kf.y(),
                            kf.z(),
                            kf.yaw(),
                            kf.pitch()));
        }
        FlightTrack track =
                new FlightTrack(
                        activeName,
                        worldName,
                        preset,
                        FlightTrack.DEFAULT_SAMPLE_INTERVAL_MS,
                        normalized);
        Path saved = track.save(flightsDir);
        ring.clear();
        return "Saved flight '"
                + track.name()
                + "' ("
                + track.keyframes().size()
                + " keyframes) -> "
                + saved.getFileName();
    }

    static List<String> list(Path flightsDir) throws IOException {
        return FlightTrack.listNames(flightsDir);
    }
}
