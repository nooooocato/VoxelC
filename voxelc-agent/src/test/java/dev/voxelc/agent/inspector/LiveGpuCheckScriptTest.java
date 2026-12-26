package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.api.PipelineExecutableReport;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L2 integration test executing {@code tools/LiveGpuCheck.java} against an in-process {@link
 * WebInspectorServer} to verify JSON tokenization, NVIDIA {@code Local Memory Size} decoding,
 * regression failures (exit 2), and empty-ISA guards (exit 3).
 */
@Tag("integration")
class LiveGpuCheckScriptTest {

    @Test
    void liveGpuCheckHandlesBaselineLocalMemRegressionAndEmptyReports(@TempDir Path tempDir)
            throws Exception {
        Path repoRoot = findRepoRoot();
        Path script = repoRoot.resolve("tools/LiveGpuCheck.java");
        String javaExe = ProcessHandle.current().info().command().orElse("java");

        Path compiledDir = tempDir.resolve("compiled");
        Files.createDirectories(compiledDir);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(
                0,
                javac.run(
                        null,
                        null,
                        null,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toAbsolutePath().toString(),
                        script.toAbsolutePath().toString()),
                "LiveGpuCheck.java must compile cleanly");

        try (URLClassLoader loader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        LiveGpuCheckScriptTest.class.getClassLoader())) {
            Class<?> scriptClass = Class.forName("LiveGpuCheck", true, loader);
            Method runMethod = scriptClass.getMethod("run", String[].class);

            ShaderIsaStore store = new ShaderIsaStore();
            store.publishCompileConfig(
                    new PipelineCompileConfig(
                            "IMR_SSBO_MINMAX",
                            Map.of("RASTER_BATCH_SIZE", "12", "TRANSLUCENT_BATCH_SIZE", "4"),
                            Map.of("kHeavyTileChunkQuads", "256", "kEnableDiagCounters", "1")));
            HardwareSnapshot hw =
                    new HardwareSnapshot(
                            "NVIDIA GeForce GTX 1070",
                            0x10DE,
                            "IMR_DISCRETE",
                            "1.4.312",
                            15,
                            32,
                            49_152,
                            8L << 30,
                            true,
                            false,
                            true,
                            true,
                            true,
                            16,
                            8,
                            256,
                            12,
                            4);
            double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
            timings[6] = 0.35; // PHASE2
            timings[7] = 0.80; // BLIT_VOXEL
            timings[9] = 0.45; // TRANSLUCENT
            timings[10] = 0.20; // RESOLVE
            timings[13] = 0.12; // QUAD_SETUP_DYNAMIC
            timings[14] = 0.08; // TRANSFER
            timings[15] = 0.25; // QUAD_SETUP_GENERAL
            timings[17] = 0.30; // ENV_SKY_CLOUDS
            timings[18] = 0.15; // HAND_SUBFRAME
            timings[19] = 0.05; // SEED_VANILLA_SOLID
            int measuredMask =
                    (1 << 6) | (1 << 7) | (1 << 9) | (1 << 10) | (1 << 13) | (1 << 14) | (1 << 15)
                            | (1 << 17) | (1 << 18) | (1 << 19);
            FrameTelemetryRecord liveRecord =
                    new FrameTelemetryRecord(
                            42L,
                            DebugViewMode.SHADED,
                            8.3333,
                            1.1,
                            measuredMask,
                            timings,
                            new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT],
                            2.55,
                            2.95,
                            1920,
                            1080,
                            128,
                            128,
                            4096L,
                            2,
                            1,
                            80L,
                            true,
                            hw,
                            150,
                            32);

            try (WebInspectorServer server =
                    new WebInspectorServer(
                            0,
                            ControlHostBridge.NO_OP,
                            () ->
                                    new WebInspectorServer.MetricsSnapshot(
                                            liveRecord, List.of(liveRecord), hw),
                            Runnable::run,
                            Duration.ofSeconds(5),
                            store)) {
                server.start();
                int port = server.boundPort();

                // Case C: Empty reports via real single-file JVM launch (CLI smoke coverage) ->
                // exit 3
                Path emptyOut = tempDir.resolve("empty.md");
                int emptyCode = runScript(javaExe, script, port, emptyOut);
                assertEquals(3, emptyCode);
                assertTrue(Files.readString(emptyOut).contains("0 pipeline reports"));

                // Case A: Baseline GTX 1070 stats (CLEAR=0B & QUAD_SETUP=0B with 0x10_0000_0000
                // flag) -> exit 0
                store.publishReport(
                        new PipelineExecutableReport(
                                "CLEAR",
                                "main",
                                "COMPUTE",
                                32,
                                List.of(
                                        new ExecutableStatistic(
                                                "Register Count", "", "UINT64", "14"),
                                        new ExecutableStatistic(
                                                "Local Memory Size", "", "UINT64", "68719476736"),
                                        new ExecutableStatistic(
                                                "Shared Memory Size", "", "UINT64", "0")),
                                List.of()));
                store.publishReport(
                        new PipelineExecutableReport(
                                "QUAD_SETUP",
                                "main",
                                "COMPUTE",
                                32,
                                List.of(
                                        new ExecutableStatistic(
                                                "Register Count", "", "UINT64", "48"),
                                        new ExecutableStatistic(
                                                "Local Memory Size", "", "UINT64", "68719476736"),
                                        new ExecutableStatistic(
                                                "Shared Memory Size", "", "UINT64", "2432")),
                                List.of()));

                Path okOut = tempDir.resolve("ok.md");
                int okCode = runInProcess(runMethod, port, okOut);
                assertEquals(0, okCode);
                String okMd = Files.readString(okOut);
                assertTrue(okMd.contains("0 / 0"));
                assertTrue(okMd.contains("Dynamic PMU Triage Summary"));
                assertTrue(okMd.contains("BackendProfile=IMR_SSBO_MINMAX"));
                assertTrue(okMd.contains("samplerFilterMinmax=true"));
                assertTrue(okMd.contains("**FPS**: `120.0 fps"));
                assertTrue(okMd.contains("**gpuSpanMs**: `2.95`"));
                assertTrue(okMd.contains("**unattributedGpuMs**: `0.4`"));
                assertTrue(okMd.contains("**dynamicQuadCount**: `150` | **handQuadCount**: `32`"));
                assertTrue(okMd.contains("## Per-Pass GPU Timings"));
                assertTrue(okMd.contains("`BLIT_VOXEL`"));
                assertTrue(okMd.contains("`TRANSLUCENT`"));
                assertTrue(okMd.contains("`QUAD_SETUP_GENERAL`"));
                assertTrue(okMd.contains("`QUAD_SETUP_DYNAMIC`"));
                assertTrue(okMd.contains("`ENV_SKY_CLOUDS`"));
                assertTrue(okMd.contains("`PHASE2`"));
                assertTrue(okMd.contains("`RESOLVE`"));
                assertTrue(okMd.contains("`TRANSFER`"));
                assertTrue(okMd.contains("`HAND_SUBFRAME`"));
                assertTrue(okMd.contains("`SEED_VANILLA_SOLID`"));

                // Case B: Regression (RASTER_LARRABEE baseline 0B receives 16B -> 68719476752) ->
                // exit 2
                store.publishReport(
                        new PipelineExecutableReport(
                                "RASTER_LARRABEE",
                                "main",
                                "COMPUTE",
                                32,
                                List.of(
                                        new ExecutableStatistic(
                                                "Register Count", "", "UINT64", "41"),
                                        new ExecutableStatistic(
                                                "Local Memory Size", "", "UINT64", "68719476752")),
                                List.of()));

                Path failOut = tempDir.resolve("fail.md");
                int failCode = runInProcess(runMethod, port, failOut);
                assertEquals(2, failCode);
                assertTrue(
                        Files.readString(failOut).contains("RASTER_LARRABEE spill/scratch=16 B"));
            }

            // Case D: AMD RDNA3 strict 0 B scratch gate rejects 192 B on QUAD_SETUP_GENERAL -> exit
            // 2; Vega SGPR > 102 -> exit 2
            ShaderIsaStore amdStore = new ShaderIsaStore();
            HardwareSnapshot amdHw =
                    new HardwareSnapshot(
                            "AMD Radeon RX 7900 XTX (RADV GFX1100)",
                            0x1002,
                            "IMR_DISCRETE",
                            "1.3.280",
                            96,
                            32,
                            65_536,
                            24L << 30,
                            true,
                            true,
                            true,
                            true,
                            16,
                            8,
                            256,
                            8,
                            4);
            amdStore.publishReport(
                    new PipelineExecutableReport(
                            "QUAD_SETUP_GENERAL",
                            "main",
                            "COMPUTE",
                            32,
                            List.of(
                                    new ExecutableStatistic("VGPRs", "", "UINT64", "64"),
                                    new ExecutableStatistic("SGPRs", "", "UINT64", "64"),
                                    new ExecutableStatistic(
                                            "Scratch Memory Size", "", "UINT64", "192")),
                            List.of()));
            try (WebInspectorServer amdServer =
                    new WebInspectorServer(
                            0,
                            ControlHostBridge.NO_OP,
                            () -> new WebInspectorServer.MetricsSnapshot(null, List.of(), amdHw),
                            Runnable::run,
                            Duration.ofSeconds(5),
                            amdStore)) {
                amdServer.start();
                Path amdOut = tempDir.resolve("amd-fail.md");
                assertEquals(2, runInProcess(runMethod, amdServer.boundPort(), amdOut));
                assertTrue(
                        Files.readString(amdOut)
                                .contains("QUAD_SETUP_GENERAL spill/scratch=192 B"));
            }

            ShaderIsaStore vegaStore = new ShaderIsaStore();
            HardwareSnapshot vegaHw =
                    new HardwareSnapshot(
                            "AMD Radeon RX Vega 64",
                            0x1002,
                            "IMR_DISCRETE",
                            "1.3.250",
                            64,
                            64,
                            65_536,
                            8L << 30,
                            true,
                            false,
                            true,
                            false,
                            16,
                            8,
                            256,
                            8,
                            4);
            vegaStore.publishReport(
                    new PipelineExecutableReport(
                            "RASTER_TRANSLUCENT",
                            "main",
                            "COMPUTE",
                            64,
                            List.of(
                                    new ExecutableStatistic("VGPRs", "", "UINT64", "48"),
                                    new ExecutableStatistic("SGPRs", "", "UINT64", "104")),
                            List.of()));
            try (WebInspectorServer vegaServer =
                    new WebInspectorServer(
                            0,
                            ControlHostBridge.NO_OP,
                            () -> new WebInspectorServer.MetricsSnapshot(null, List.of(), vegaHw),
                            Runnable::run,
                            Duration.ofSeconds(5),
                            vegaStore)) {
                vegaServer.start();
                Path vegaOut = tempDir.resolve("vega-fail.md");
                assertEquals(2, runInProcess(runMethod, vegaServer.boundPort(), vegaOut));
                assertTrue(Files.readString(vegaOut).contains("SGPR=104 > arch cap for gfx900"));
            }

            // Case E: analysis == null fallback enforces Stage 1 strict 0 B local memory + bare
            // filename output
            AtomicReference<String> isaPayload =
                    new AtomicReference<>(
                            """
                            {
                              "archProfile": "sm_61",
                              "reports": [
                                {
                                  "passName": "QUAD_SETUP_DYNAMIC",
                                  "subgroupSize": 32,
                                  "statistics": [
                                    {"name": "Workgroup Threads", "value": "64"},
                                    {"name": "Register Count", "value": "40"},
                                    {"name": "Local Memory Size", "value": "0x1000000000"},
                                    {"name": "Shared Memory Size", "value": "3328"}
                                  ]
                                }
                              ]
                            }
                            """);
            HttpServer rawServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            try {
                rawServer.createContext(
                        "/api/metrics",
                        ex -> {
                            byte[] body =
                                    "{\"latest\":null,\"history\":[],\"hardware\":{\"gpuName\":\"NVIDIA GTX 1070\"}}"
                                            .getBytes(StandardCharsets.UTF_8);
                            ex.getResponseHeaders().set("Content-Type", "application/json");
                            ex.sendResponseHeaders(200, body.length);
                            try (OutputStream out = ex.getResponseBody()) {
                                out.write(body);
                            }
                        });
                rawServer.createContext(
                        "/api/shader-isa",
                        ex -> {
                            byte[] body = isaPayload.get().getBytes(StandardCharsets.UTF_8);
                            ex.getResponseHeaders().set("Content-Type", "application/json");
                            ex.sendResponseHeaders(200, body.length);
                            try (OutputStream out = ex.getResponseBody()) {
                                out.write(body);
                            }
                        });
                rawServer.start();
                int rawPort = rawServer.getAddress().getPort();

                // Bare filename (outFile.getParent() == null) in tempDir working directory
                int bareOk = runScriptInDir(javaExe, script, tempDir, rawPort, "live-gpu-bare.md");
                assertEquals(0, bareOk);
                Path bareOut = tempDir.resolve("live-gpu-bare.md");
                assertTrue(Files.isRegularFile(bareOut));
                String bareMd = Files.readString(bareOut);
                assertTrue(bareMd.contains("0 / 0"));
                assertTrue(bareMd.contains("| OK |"));

                // Any non-zero local memory in fallback mode (even former 160 B 0x10000000A0) must
                // fail with exit 2
                isaPayload.set(
                        """
                        {
                          "archProfile": "sm_61",
                          "reports": [
                            {
                              "passName": "QUAD_SETUP_DYNAMIC",
                              "subgroupSize": 32,
                              "statistics": [
                                {"name": "Register Count", "value": "40"},
                                {"name": "Local Memory Size", "value": "0x10000000A0"}
                              ]
                            }
                          ]
                        }
                        """);
                Path fallbackFailOut = tempDir.resolve("fallback-fail.md");
                assertEquals(2, runInProcess(runMethod, rawPort, fallbackFailOut));
                assertTrue(
                        Files.readString(fallbackFailOut)
                                .contains(
                                        "QUAD_SETUP_DYNAMIC spill/scratch=160 B (instr=0) > baseline 0 B"));

                // Case F: Dynamic passCatalog served by /api/metrics & /api/shader-isa drives
                // timing labels & ISA validation
                AtomicReference<String> dynIsaBody = new AtomicReference<>();
                HttpServer dynamicServer =
                        HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                try {
                    String dynCatalog =
                            "[{\"ordinal\":0,\"name\":\"SYNTH_PASS_A\",\"displayName\":\"SynthA\",\"shaderPassNames\":[\"SYNTH_PASS_A\"]}]";
                    dynIsaBody.set(
                            "{\"archProfile\":\"sm_61\",\"passCatalog\":"
                                    + dynCatalog
                                    + ",\"reports\":[{\"passName\":\"SYNTH_PASS_A\",\"subgroupSize\":32,\"statistics\":[]}]}");
                    dynamicServer.createContext(
                            "/api/metrics",
                            ex -> {
                                byte[] body =
                                        ("{\"latest\":{\"viewMode\":\"SHADED\",\"passTimingsMs\":[0.42]},"
                                                        + "\"history\":[],\"hardware\":{\"gpuName\":\"MockGPU\"},\"passCatalog\":"
                                                        + dynCatalog
                                                        + "}")
                                                .getBytes(StandardCharsets.UTF_8);
                                ex.getResponseHeaders().set("Content-Type", "application/json");
                                ex.sendResponseHeaders(200, body.length);
                                try (OutputStream out = ex.getResponseBody()) {
                                    out.write(body);
                                }
                            });
                    dynamicServer.createContext(
                            "/api/shader-isa",
                            ex -> {
                                byte[] body = dynIsaBody.get().getBytes(StandardCharsets.UTF_8);
                                ex.getResponseHeaders().set("Content-Type", "application/json");
                                ex.sendResponseHeaders(200, body.length);
                                try (OutputStream out = ex.getResponseBody()) {
                                    out.write(body);
                                }
                            });
                    dynamicServer.start();
                    int dynPort = dynamicServer.getAddress().getPort();
                    Path dynOut = tempDir.resolve("dynamic-catalog.md");
                    assertEquals(0, runInProcess(runMethod, dynPort, dynOut));
                    String dynMd = Files.readString(dynOut);
                    assertTrue(
                            dynMd.contains("`SYNTH_PASS_A`"),
                            "LiveGpuCheck must resolve per-pass timing labels dynamically from served passCatalog");

                    // Unregistered passName against served passCatalog must fail with exit 2
                    dynIsaBody.set(
                            "{\"archProfile\":\"sm_61\",\"passCatalog\":"
                                    + dynCatalog
                                    + ",\"reports\":[{\"passName\":\"UNKNOWN_ORPHAN_PASS\",\"subgroupSize\":32,\"statistics\":[]}]}");
                    Path orphanOut = tempDir.resolve("dynamic-orphan.md");
                    assertEquals(2, runInProcess(runMethod, dynPort, orphanOut));
                    assertTrue(
                            Files.readString(orphanOut)
                                    .contains("UNKNOWN_ORPHAN_PASS is not registered"));
                } finally {
                    dynamicServer.stop(0);
                }
            } finally {
                rawServer.stop(0);
            }

            // Case G: Unreachable server (ConnectException) MUST fail non-zero (exit 4), never
            // false-green 0
            int closedPort;
            try (ServerSocket ss = new ServerSocket(0)) {
                closedPort = ss.getLocalPort();
            }
            Path unreachableOut = tempDir.resolve("unreachable.md");
            int unreachableCode = runInProcess(runMethod, closedPort, unreachableOut);
            assertEquals(
                    4,
                    unreachableCode,
                    "LiveGpuCheck must exit non-zero (4) when Web Inspector is unreachable (ConnectException)");
            assertTrue(
                    Files.readString(unreachableOut)
                            .contains("ERROR: No running VoxelC Web Inspector found"));
        }
    }

    private static int runInProcess(Method runMethod, int port, Path outFile) throws Exception {
        return (Integer)
                runMethod.invoke(
                        null,
                        (Object)
                                new String[] {
                                    Integer.toString(port), outFile.toAbsolutePath().toString()
                                });
    }

    private static int runScript(String javaExe, Path script, int port, Path outFile)
            throws Exception {
        Process p =
                new ProcessBuilder(
                                javaExe,
                                script.toAbsolutePath().toString(),
                                Integer.toString(port),
                                outFile.toAbsolutePath().toString())
                        .redirectErrorStream(true)
                        .start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "LiveGpuCheck timed out");
        return p.exitValue();
    }

    private static int runScriptInDir(
            String javaExe, Path script, Path workingDir, int port, String outArg)
            throws Exception {
        Process p =
                new ProcessBuilder(
                                javaExe,
                                script.toAbsolutePath().toString(),
                                Integer.toString(port),
                                outArg)
                        .directory(workingDir.toFile())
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
