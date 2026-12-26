package dev.voxelc.debug.core.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 unit tests for the {@code L1.5} {@code .vctrace} binary codec, built-in stress scenarios,
 * headless {@link StreamingTraceReplayer}, and {@link StreamingTraceCli}.
 */
final class StreamingTraceReplayerTest {

    @Test
    void binaryCodecRoundTripsTraceLosslessly(@TempDir Path tempDir) throws Exception {
        StreamingTrace original =
                StreamingTraceScenarios.create(StreamingTraceScenarios.HIGH_RD_FLIGHT, 8, 20, 42L);
        Path file = tempDir.resolve("sample.vctrace");
        StreamingTraceCodec.write(file, original);

        assertTrue(Files.size(file) > 16L, "Compressed .vctrace file must be non-empty");
        StreamingTrace decoded = StreamingTraceCodec.read(file);
        assertEquals(original, decoded, "Decoded .vctrace must match original trace bit-for-bit");
    }

    @Test
    void allBuiltInStressScenariosPassHeadlessReplayWithZeroInFrustumLod0Evictions() {
        for (String name : StreamingTraceScenarios.scenarioNames()) {
            StreamingTrace trace = StreamingTraceScenarios.create(name, 0, 120, 2026_1211L);
            StreamingTraceReplayer.ReplayMetrics m = StreamingTraceReplayer.replay(trace);

            assertTrue(m.passed(), "Scenario " + name + " must pass invariants: " + m.toJson());
            assertEquals(
                    0,
                    m.inFrustumLod0Evictions(),
                    "Scenario " + name + " must NEVER evict visible in-frustum LOD 0 sections");
            assertTrue(
                    m.totalUploads() > 0,
                    "Scenario " + name + " must upload sections into VmaRegionArena");
            assertTrue(
                    m.peakResidentSections() > 0,
                    "Scenario " + name + " must populate resident sections");
        }
    }

    @Test
    void cliExportsReplaysFromDiskAndAppendsTsv(@TempDir Path tempDir) throws Exception {
        Path traceFile = tempDir.resolve("flight.vctrace");
        Path tsvFile = tempDir.resolve("experiments.tsv");

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        int rc1 =
                StreamingTraceCli.run(
                        new String[] {
                            "--scenario", "light_grid_pressure",
                            "--rd", "12",
                            "--ticks", "60",
                            "--export", traceFile.toString(),
                            "--append-tsv", tsvFile.toString(),
                            "--label", "baseline"
                        },
                        new PrintStream(out1, true, StandardCharsets.UTF_8),
                        new PrintStream(err1, true, StandardCharsets.UTF_8));
        assertEquals(0, rc1, "CLI export+replay must return 0; stderr=" + err1);
        assertTrue(Files.isRegularFile(traceFile), "Exported .vctrace must exist");
        assertTrue(out1.toString(StandardCharsets.UTF_8).contains("\"passed\":true"));

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int rc2 =
                StreamingTraceCli.run(
                        new String[] {
                            "--trace", traceFile.toString(),
                            "--append-tsv", tsvFile.toString(),
                            "--label", "from_disk"
                        },
                        new PrintStream(out2, true, StandardCharsets.UTF_8),
                        new PrintStream(err2, true, StandardCharsets.UTF_8));
        assertEquals(0, rc2, "CLI disk replay must return 0; stderr=" + err2);

        List<String> lines = Files.readAllLines(tsvFile, StandardCharsets.UTF_8);
        assertEquals(3, lines.size(), "TSV must have header + 2 replay rows");
        assertTrue(lines.get(1).contains("\tbaseline\tlight_grid_pressure\t"));
        assertTrue(lines.get(2).contains("\tfrom_disk\tlight_grid_pressure\t"));
    }
}
