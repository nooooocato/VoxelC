package dev.voxelc.debug.core.offline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-lock contract tests for RF-20 ({@code [R20-B4]}):
 *
 * <ul>
 *   <li>When {@code ProbeCommand.waitForPendingZero} observes any pending or coarsen-blocking state
 *       on an earlier poll, it must invoke {@code /api/automation/await-steady} at least once after
 *       pending counts drain to {@code 0}, even if {@code steadyFrames} is already {@code >= 3}.
 *   <li>When the initial poll is already clean with {@code steadyFrames >= 3}, {@code
 *       waitForPendingZero} must return promptly without calling {@code await-steady}.
 * </ul>
 */
@Tag("fast")
final class ProbeWaitForPendingZeroPostDrainSteadyContractTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method waitForPendingZeroMethod;

    @BeforeAll
    static void compileTools() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac compiler must be available");

        ByteArrayOutputStream diagOut = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        diagOut,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java compilation failed:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        ProbeWaitForPendingZeroPostDrainSteadyContractTest.class.getClassLoader());
        Class<?> probeClass = Class.forName("ProbeCommand", true, toolLoader);
        waitForPendingZeroMethod =
                probeClass.getDeclaredMethod(
                        "waitForPendingZero", HttpClient.class, int.class, long.class);
        waitForPendingZeroMethod.setAccessible(true);
    }

    @AfterAll
    static void closeToolLoader() throws IOException {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    void waitForPendingZeroAwaitsPostDrainSteadyFramesEvenWhenSteadyFramesAlreadyHigh()
            throws Exception {
        AtomicInteger statusPolls = new AtomicInteger();
        AtomicInteger awaitSteadyCalls = new AtomicInteger();
        AtomicInteger pollAtFirstAwaitSteady = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/automation/status",
                exchange -> {
                    int poll = statusPolls.incrementAndGet();
                    int blockingPages = poll == 1 ? 2 : 0;
                    sendJson(exchange, statusJson(blockingPages, 10));
                });
        server.createContext(
                "/api/automation/await-steady",
                exchange -> {
                    pollAtFirstAwaitSteady.compareAndSet(0, statusPolls.get());
                    awaitSteadyCalls.incrementAndGet();
                    sendJson(exchange, "{\"steady\":true}");
                });
        server.start();
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            int port = server.getAddress().getPort();
            long t0 = System.nanoTime();
            invokeWaitForPendingZero(http, port, 4_000L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertTrue(
                    awaitSteadyCalls.get() >= 1,
                    "waitForPendingZero must call /api/automation/await-steady after pending"
                            + " counts drain to 0 even when steadyFrames was already >= 3,"
                            + " got awaitSteadyCalls="
                            + awaitSteadyCalls.get());
            assertTrue(
                    statusPolls.get() >= 3,
                    "Expected at least 3 status polls (pending -> drained -> post-steady"
                            + " recheck), got statusPolls="
                            + statusPolls.get());
            assertTrue(
                    pollAtFirstAwaitSteady.get() >= 2,
                    "await-steady must be invoked after vclodCoarsenBlockingPages reaches 0,"
                            + " got pollAtFirstAwaitSteady="
                            + pollAtFirstAwaitSteady.get());
            assertTrue(
                    elapsedMs < 3_000L,
                    "waitForPendingZero should finish promptly once drained and steady,"
                            + " elapsedMs="
                            + elapsedMs);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void waitForPendingZeroSkipsAwaitSteadyWhenImmediatelyCleanAndSteady() throws Exception {
        AtomicInteger statusPolls = new AtomicInteger();
        AtomicInteger awaitSteadyCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/automation/status",
                exchange -> {
                    statusPolls.incrementAndGet();
                    sendJson(exchange, statusJson(0, 10));
                });
        server.createContext(
                "/api/automation/await-steady",
                exchange -> {
                    awaitSteadyCalls.incrementAndGet();
                    sendJson(exchange, "{\"steady\":true}");
                });
        server.start();
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            int port = server.getAddress().getPort();
            long t0 = System.nanoTime();
            invokeWaitForPendingZero(http, port, 4_000L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertEquals(
                    0,
                    awaitSteadyCalls.get(),
                    "Already-clean status with steadyFrames=10 must skip /api/automation/await-"
                            + "steady");
            assertEquals(
                    2,
                    statusPolls.get(),
                    "Immediately clean status must complete in 2 status polls (initial + recheck)");
            assertTrue(
                    elapsedMs < 2_000L,
                    "Immediately clean status must return promptly, elapsedMs=" + elapsedMs);
        } finally {
            server.stop(0);
        }
    }

    private static String statusJson(int vclodCoarsenBlockingPages, int steadyFrames) {
        return "{\"arenaPaused\":false,\"horizonNearPending\":false,"
                + "\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0,"
                + "\"vanillaChunksCompiling\":0,\"steadyFrames\":"
                + steadyFrames
                + ",\"renderDistance\":8,\"vclodCoarsenBlockingPages\":"
                + vclodCoarsenBlockingPages
                + "}";
    }

    private static void invokeWaitForPendingZero(HttpClient http, int port, long timeoutMs)
            throws Exception {
        try {
            waitForPendingZeroMethod.invoke(null, http, port, timeoutMs);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }

    private static void sendJson(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        } finally {
            exchange.close();
        }
    }
}
