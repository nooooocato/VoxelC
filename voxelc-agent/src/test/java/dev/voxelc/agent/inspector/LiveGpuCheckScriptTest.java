package dev.voxelc.agent.inspector;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineExecutableReport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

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

        Path compiledDir = tempDir.resolve("compiled");
        Files.createDirectories(compiledDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, "-d", compiledDir.toAbsolutePath().toString(),
                script.toAbsolutePath().toString()), "LiveGpuCheck.java must compile cleanly");

        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{compiledDir.toUri().toURL()},
                LiveGpuCheckScriptTest.class.getClassLoader())) {
            Class<?> scriptClass = Class.forName("LiveGpuCheck", true, loader);
            Method runMethod = scriptClass.getMethod("run", String[].class);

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

                // Case C: Empty reports via real single-file JVM launch (CLI smoke coverage) -> exit 3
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
                int okCode = runInProcess(runMethod, port, okOut);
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
                int failCode = runInProcess(runMethod, port, failOut);
                assertEquals(2, failCode);
                assertTrue(Files.readString(failOut).contains("RASTER_LARRABEE spill/scratch=16 B"));
            }

            // Case D: AMD RDNA3 dynamic-array scratch headroom (192B <= 256B OK) + Vega SGPR > 102 fail
            ShaderIsaStore amdStore = new ShaderIsaStore();
            HardwareSnapshot amdHw = new HardwareSnapshot(
                    "AMD Radeon RX 7900 XTX (RADV GFX1100)", 0x1002, "IMR_DISCRETE", "1.3.280",
                    96, 32, 65_536, 24L << 30, true, true, true, true,
                    16, 8, 256, 8, 4);
            amdStore.publishReport(new PipelineExecutableReport(
                    "QUAD_SETUP_GENERAL", "main", "COMPUTE", 32,
                    List.of(
                            new ExecutableStatistic("VGPRs", "", "UINT64", "64"),
                            new ExecutableStatistic("SGPRs", "", "UINT64", "64"),
                            new ExecutableStatistic("Scratch Memory Size", "", "UINT64", "192")
                    ), List.of()));
            try (WebInspectorServer amdServer = new WebInspectorServer(
                    0, ControlHostBridge.NO_OP, () -> new WebInspectorServer.MetricsSnapshot(null, List.of(), amdHw),
                    Runnable::run, Duration.ofSeconds(5), amdStore)) {
                amdServer.start();
                Path amdOut = tempDir.resolve("amd-ok.md");
                assertEquals(0, runInProcess(runMethod, amdServer.boundPort(), amdOut));
            }

            ShaderIsaStore vegaStore = new ShaderIsaStore();
            HardwareSnapshot vegaHw = new HardwareSnapshot(
                    "AMD Radeon RX Vega 64", 0x1002, "IMR_DISCRETE", "1.3.250",
                    64, 64, 65_536, 8L << 30, true, false, true, false,
                    16, 8, 256, 8, 4);
            vegaStore.publishReport(new PipelineExecutableReport(
                    "RASTER_TRANSLUCENT", "main", "COMPUTE", 64,
                    List.of(
                            new ExecutableStatistic("VGPRs", "", "UINT64", "48"),
                            new ExecutableStatistic("SGPRs", "", "UINT64", "104")
                    ), List.of()));
            try (WebInspectorServer vegaServer = new WebInspectorServer(
                    0, ControlHostBridge.NO_OP, () -> new WebInspectorServer.MetricsSnapshot(null, List.of(), vegaHw),
                    Runnable::run, Duration.ofSeconds(5), vegaStore)) {
                vegaServer.start();
                Path vegaOut = tempDir.resolve("vega-fail.md");
                assertEquals(2, runInProcess(runMethod, vegaServer.boundPort(), vegaOut));
                assertTrue(Files.readString(vegaOut).contains("SGPR=104 > arch cap for gfx900"));
            }
        }
    }

    private static int runInProcess(Method runMethod, int port, Path outFile) throws Exception {
        return (Integer) runMethod.invoke(null,
                (Object) new String[]{Integer.toString(port), outFile.toAbsolutePath().toString()});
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
