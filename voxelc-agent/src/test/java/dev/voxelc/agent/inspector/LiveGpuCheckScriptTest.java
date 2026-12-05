package dev.voxelc.agent.inspector;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineExecutableReport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L2 integration test executing {@code tools/LiveGpuCheck.java} against an in-process
 * {@link WebInspectorServer} to verify JSON tokenization, NVIDIA {@code Local Memory Size} decoding,
 * regression failures (exit 2), and empty-ISA guards (exit 3).
 */
@Tag("integration")
class LiveGpuCheckScriptTest {

    @Test
    void liveGpuCheckHandlesBaselineLocalMemRegressionAndEmptyReports(@TempDir Path tempDir) throws Exception {
        Path repoRoot = findRepoRoot();
        Path script = repoRoot.resolve("tools/LiveGpuCheck.java");
        String javaExe = ProcessHandle.current().info().command().orElse("java");

        ShaderIsaStore store = new ShaderIsaStore();
        HardwareSnapshot hw = new HardwareSnapshot(
                "NVIDIA GeForce GTX 1070", 0x10DE, "IMR_DISCRETE", "1.4.312",
                15, 32, 49_152, 8L << 30, true, false, true, true,
                16, 8, 256, 8, 4);

        try (WebInspectorServer server = new WebInspectorServer(
                0,
                ControlHostBridge.NO_OP,
                () -> new WebInspectorServer.MetricsSnapshot(null, List.of(), hw),
                Runnable::run,
                Duration.ofSeconds(5),
                store)) {
            server.start();
            int port = server.boundPort();

            // Case C: Empty reports -> exit 3
            Path emptyOut = tempDir.resolve("empty.md");
            int emptyCode = runScript(javaExe, script, port, emptyOut);
            assertEquals(3, emptyCode);
            assertTrue(Files.readString(emptyOut).contains("0 pipeline reports"));

            // Case A: Baseline GTX 1070 stats (CLEAR=0B with 0x10_0000_0000 flag, QUAD_SETUP=96B) -> exit 0
            store.publishReport(new PipelineExecutableReport(
                    "CLEAR", "main", "COMPUTE", 32,
                    List.of(
                            new ExecutableStatistic("Register Count", "", "UINT64", "14"),
                            new ExecutableStatistic("Local Memory Size", "", "UINT64", "68719476736"),
                            new ExecutableStatistic("Shared Memory Size", "", "UINT64", "0")
                    ), List.of()));
            store.publishReport(new PipelineExecutableReport(
                    "QUAD_SETUP", "main", "COMPUTE", 32,
                    List.of(
                            new ExecutableStatistic("Register Count", "", "UINT64", "56"),
                            new ExecutableStatistic("Local Memory Size", "", "UINT64", "68719476832"),
                            new ExecutableStatistic("Shared Memory Size", "", "UINT64", "4992")
                    ), List.of()));

            Path okOut = tempDir.resolve("ok.md");
            int okCode = runScript(javaExe, script, port, okOut);
            assertEquals(0, okCode);
            String okMd = Files.readString(okOut);
            assertTrue(okMd.contains("96 / 0"));
            assertTrue(okMd.contains("Dynamic PMU Triage Summary"));

            // Case B: Regression (RASTER_LARRABEE baseline 0B receives 16B -> 68719476752) -> exit 2
            store.publishReport(new PipelineExecutableReport(
                    "RASTER_LARRABEE", "main", "COMPUTE", 32,
                    List.of(
                            new ExecutableStatistic("Register Count", "", "UINT64", "41"),
                            new ExecutableStatistic("Local Memory Size", "", "UINT64", "68719476752")
                    ), List.of()));

            Path failOut = tempDir.resolve("fail.md");
            int failCode = runScript(javaExe, script, port, failOut);
            assertEquals(2, failCode);
            assertTrue(Files.readString(failOut).contains("localMemory=16 B > baseline 0 B"));
        }
    }

    private static int runScript(String javaExe, Path script, int port, Path outFile) throws Exception {
        Process p = new ProcessBuilder(
                javaExe, script.toAbsolutePath().toString(), Integer.toString(port), outFile.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "LiveGpuCheck timed out");
        return p.exitValue();
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
