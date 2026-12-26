package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 unit tests for {@code tools/HotEvalCommand.java} wired through {@code
 * tools/VoxelCDebugCli.java}, backed by an ephemeral localhost JDK {@link HttpServer} (port 0, zero
 * collisions).
 */
final class HotEvalCommandTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method cliRunMethod;

    @BeforeAll
    static void compileCli() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertTrue(repoRoot != null, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertTrue(compiler != null, "JDK javac must be available");
        int rc =
                compiler.run(
                        null,
                        null,
                        null,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/HotEvalCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(0, rc, "tools/*.java must compile cleanly with HotEvalCommand");
        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        HotEvalCommandTest.class.getClassLoader());
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);
    }

    @AfterAll
    static void closeLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    private static HttpServer startMockClient(
            AtomicInteger reloadHits,
            AtomicInteger gotoHits,
            String profileJson,
            String isaJson,
            String reloadJson)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/automation/reload",
                ex -> {
                    reloadHits.incrementAndGet();
                    replyJson(ex, 200, reloadJson);
                });
        server.createContext(
                "/api/automation/bookmarks",
                ex -> {
                    gotoHits.incrementAndGet();
                    replyJson(ex, 200, "{\"ok\":true,\"newVvlErrors\":[]}");
                });
        server.createContext(
                "/api/automation/await-steady",
                ex -> replyJson(ex, 200, "{\"ok\":true,\"newVvlErrors\":[]}"));
        server.createContext("/api/capture/run", ex -> replyJson(ex, 200, profileJson));
        server.createContext("/api/shader-isa", ex -> replyJson(ex, 200, isaJson));
        server.start();
        return server;
    }

    private static void replyJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (var os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String sampleProfileJson(String newVvlJson) {
        return "{\"ok\":true,\"mode\":\"profile-passes\",\"samples\":3,"
                + "\"worldTotalMedianMs\":2.1500,\"worldTotalP90Ms\":2.4200,"
                + "\"worldSubPassStats\":{"
                + "\"BLIT_VOXEL\":{\"minMs\":0.61,\"medianMs\":0.68,\"p90Ms\":0.74,\"maxMs\":0.79,\"sharePct\":31.6},"
                + "\"phase1_hiz_build_a\":{\"minMs\":0.10,\"medianMs\":0.12,\"p90Ms\":0.15,\"maxMs\":0.18,\"sharePct\":5.6},"
                + "\"RASTER_LARRABEE\":{\"minMs\":0.88,\"medianMs\":0.95,\"p90Ms\":1.05,\"maxMs\":1.10,\"sharePct\":44.2}"
                + "},\"handSubPassStats\":{},\"newVvlErrors\":"
                + newVvlJson
                + "}";
    }

    private static String sampleIsaJson(int vgprs, long spillInstr, boolean spillViolation) {
        return "[{\"passName\":\"BLIT_VOXEL\",\"analysis\":{\"vgprs\":"
                + vgprs
                + ",\"sgprs\":32,"
                + "\"spillInstructionCount\":"
                + spillInstr
                + ",\"explicitSpillBytes\":0,"
                + "\"localMemoryBytes\":0,\"spillViolation\":"
                + spillViolation
                + ",\"localMemoryRegression\":false}},"
                + "{\"passName\":\"HIZ_BUILD_PASS_A\",\"analysis\":{\"vgprs\":36,\"sgprs\":24,"
                + "\"spillInstructionCount\":0,\"explicitSpillBytes\":0,"
                + "\"localMemoryBytes\":0,\"spillViolation\":false,\"localMemoryRegression\":false}},"
                + "{\"passName\":\"RASTER_LARRABEE\",\"analysis\":{\"vgprs\":64,\"sgprs\":40,"
                + "\"spillInstructionCount\":0,\"explicitSpillBytes\":0,"
                + "\"localMemoryBytes\":0,\"spillViolation\":false,\"localMemoryRegression\":false}}]";
    }

    @Test
    void hotEvalChainsReloadBookmarkProfileIsaAndWritesTsv(@TempDir Path tempDir) throws Exception {
        AtomicInteger reloads = new AtomicInteger();
        AtomicInteger gotos = new AtomicInteger();
        HttpServer srv =
                startMockClient(
                        reloads,
                        gotos,
                        sampleProfileJson("[]"),
                        sampleIsaJson(52, 0L, false),
                        "{\"ok\":true,\"newVvlErrors\":[]}");
        try {
            int port = srv.getAddress().getPort();
            Path tsv = tempDir.resolve("experiments.tsv");
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            int rc =
                    (int)
                            cliRunMethod.invoke(
                                    null,
                                    new String[] {
                                        "--port",
                                        Integer.toString(port),
                                        "hot-eval",
                                        "--pass",
                                        "blit_voxel",
                                        "--bookmark",
                                        "terrain_overlook",
                                        "--samples",
                                        "3",
                                        "--label",
                                        "baseline",
                                        "--append-tsv",
                                        tsv.toString()
                                    },
                                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                    new PrintStream(errBuf, true, StandardCharsets.UTF_8));

            String stdout = outBuf.toString(StandardCharsets.UTF_8);
            assertEquals(0, rc, "Clean hot-eval must return 0; stderr=" + errBuf);
            assertEquals(1, reloads.get(), "reload must be invoked once");
            assertEquals(1, gotos.get(), "bookmark goto must be invoked once");
            assertTrue(stdout.contains("\"ok\":true"), stdout);
            assertTrue(stdout.contains("\"pass\":\"BLIT_VOXEL\""), stdout);
            assertTrue(stdout.contains("\"passMedianMs\":0.6800"), stdout);
            assertTrue(stdout.contains("\"vgprs\":52"), stdout);
            assertTrue(stdout.contains("\"newVvlErrors\":0"), stdout);

            List<String> lines = Files.readAllLines(tsv, StandardCharsets.UTF_8);
            assertEquals(2, lines.size(), "TSV must contain header + 1 data row");
            assertTrue(lines.get(0).startsWith("timestamp\tlabel\tpass\tok\t"));
            assertTrue(lines.get(1).contains("\tbaseline\tBLIT_VOXEL\ttrue\t0.6800\t"));
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void hotEvalRespectsNoReloadAndFailsExitCode3OnSpillOrVvl() throws Exception {
        AtomicInteger reloads = new AtomicInteger();
        AtomicInteger gotos = new AtomicInteger();
        HttpServer srv =
                startMockClient(
                        reloads,
                        gotos,
                        sampleProfileJson("[\"VUID-Test-Error\"]"),
                        sampleIsaJson(88, 4L, true),
                        "{\"ok\":true,\"newVvlErrors\":[]}");
        try {
            int port = srv.getAddress().getPort();
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            int rc =
                    (int)
                            cliRunMethod.invoke(
                                    null,
                                    new String[] {
                                        "--port",
                                        Integer.toString(port),
                                        "hot-eval",
                                        "--no-reload",
                                        "--pass",
                                        "blit_voxel"
                                    },
                                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                    new PrintStream(errBuf, true, StandardCharsets.UTF_8));

            String stdout = outBuf.toString(StandardCharsets.UTF_8);
            assertEquals(3, rc, "Spill or VVL error must return exit code 3");
            assertEquals(0, reloads.get(), "--no-reload must skip /api/automation/reload");
            assertEquals(0, gotos.get(), "omitted --bookmark must skip /api/automation/bookmarks");
            assertTrue(stdout.contains("\"ok\":false"), stdout);
            assertTrue(stdout.contains("\"spillOrLmemFail\":true"), stdout);
            assertTrue(stdout.contains("\"newVvlErrors\":1"), stdout);
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void hotEvalNormalizesRenderGraphVsIsaPassNamesCountsBracketedVvlAndFailsOnUnknownPass()
            throws Exception {
        AtomicInteger reloads = new AtomicInteger();
        AtomicInteger gotos = new AtomicInteger();
        HttpServer srv =
                startMockClient(
                        reloads,
                        gotos,
                        sampleProfileJson("[\"[VUID-Test-1] err A\", \"[VUID-Test-2] err B\"]"),
                        sampleIsaJson(52, 0L, false),
                        "{\"ok\":true,\"newVvlErrors\":[]}");
        try {
            int port = srv.getAddress().getPort();
            ByteArrayOutputStream out1 = new ByteArrayOutputStream();
            ByteArrayOutputStream err1 = new ByteArrayOutputStream();
            int rc1 =
                    (int)
                            cliRunMethod.invoke(
                                    null,
                                    new String[] {
                                        "--port",
                                        Integer.toString(port),
                                        "hot-eval",
                                        "--no-reload",
                                        "--pass",
                                        "phase1_hiz_build_a"
                                    },
                                    new PrintStream(out1, true, StandardCharsets.UTF_8),
                                    new PrintStream(err1, true, StandardCharsets.UTF_8));
            String s1 = out1.toString(StandardCharsets.UTF_8);
            assertEquals(3, rc1, "2 bracketed VVL errors must return exit 3");
            assertTrue(s1.contains("\"isaPass\":\"HIZ_BUILD_PASS_A\""), s1);
            assertTrue(s1.contains("\"vgprs\":36"), s1);
            assertTrue(s1.contains("\"newVvlErrors\":2"), s1);

            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            ByteArrayOutputStream err2 = new ByteArrayOutputStream();
            int rc2 =
                    (int)
                            cliRunMethod.invoke(
                                    null,
                                    new String[] {
                                        "--port",
                                        Integer.toString(port),
                                        "hot-eval",
                                        "--no-reload",
                                        "--pass",
                                        "nonexistent_pass"
                                    },
                                    new PrintStream(out2, true, StandardCharsets.UTF_8),
                                    new PrintStream(err2, true, StandardCharsets.UTF_8));
            assertEquals(2, rc2, "Unmatched --pass must fail loudly with exit 2");
            assertTrue(err2.toString(StandardCharsets.UTF_8).contains("HOT_EVAL_PASS_MISMATCH"));
        } finally {
            srv.stop(0);
        }
    }
}
