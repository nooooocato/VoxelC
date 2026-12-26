package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real forked-JVM end-to-end JBR DCEVM enhanced class redefinition integration test. Launches a
 * child JBR process with {@code -XX:+AllowEnhancedClassRedefinition} and {@code
 * -javaagent:<voxelc-agent.jar>=port=0}, performs a structural class hot-reload (adding a new
 * private field AND a new helper method to a live instantiated class), and verifies Mixin class
 * rejection over live HTTP without restarting the child JVM.
 */
@Tag("integration")
final class JbrLiveHotReloadIntegrationTest {

    private static final Pattern PORT_PATTERN = Pattern.compile("(?:127\\.0\\.0\\.1:|port=)(\\d+)");

    @Test
    void liveJbrForkedJvmSupportsStructuralEnhancedRedefinitionAndRejectsMixins(
            @TempDir Path tempDir) throws Exception {
        Path agentJar = locateAgentJar();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(
                compiler, "JDK javac must be available for live JBR hot-reload integration test");

        Path srcV1 = tempDir.resolve("src-v1");
        Path classesV1 = tempDir.resolve("classes-v1");
        Path srcV2 = tempDir.resolve("src-v2");
        Path classesV2 = tempDir.resolve("classes-v2");
        Files.createDirectories(classesV1);
        Files.createDirectories(classesV2);

        // Compile stub @Mixin annotation, v1 LiveTarget (+ inner Helper), FakeMixinTarget, and
        // Driver
        Path mixinAnnoSrc =
                writeSource(
                        srcV1,
                        "org/spongepowered/asm/mixin/Mixin.java",
                        """
                        package org.spongepowered.asm.mixin;
                        import java.lang.annotation.Retention;
                        import java.lang.annotation.RetentionPolicy;
                        @Retention(RetentionPolicy.CLASS)
                        public @interface Mixin {
                            Class<?>[] value() default {};
                        }
                        """);
        Path liveTargetV1Src =
                writeSource(
                        srcV1,
                        "hotreload/LiveTarget.java",
                        """
                        package hotreload;
                        public class LiveTarget {
                            public static final class Helper {
                                public static int base() {
                                    return 42;
                                }
                            }
                            public String evaluate() {
                                return "v1:" + Helper.base();
                            }
                        }
                        """);
        Path fakeMixinSrc =
                writeSource(
                        srcV1,
                        "hotreload/FakeMixinTarget.java",
                        """
                        package hotreload;
                        import org.spongepowered.asm.mixin.Mixin;
                        @Mixin(Object.class)
                        public class FakeMixinTarget {
                            public String marker() {
                                return "mixin";
                            }
                        }
                        """);
        Path driverSrc =
                writeSource(
                        srcV1,
                        "hotreload/Driver.java",
                        """
                        package hotreload;
                        import java.io.BufferedReader;
                        import java.io.InputStreamReader;
                        public final class Driver {
                            public static void main(String[] args) throws Exception {
                                LiveTarget target = new LiveTarget();
                                FakeMixinTarget mixin = new FakeMixinTarget();
                                System.out.println("MIXIN=" + mixin.marker());
                                System.out.println("READY");
                                System.out.flush();
                                BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
                                String line;
                                while ((line = in.readLine()) != null) {
                                    String cmd = line.trim();
                                    if ("EVAL".equals(cmd)) {
                                        System.out.println("EVAL=" + target.evaluate());
                                        System.out.flush();
                                    } else if ("QUIT".equals(cmd)) {
                                        System.out.println("BYE");
                                        System.out.flush();
                                        break;
                                    }
                                }
                            }
                        }
                        """);
        compile(compiler, classesV1, null, mixinAnnoSrc, liveTargetV1Src, fakeMixinSrc, driverSrc);

        String javaBin =
                ProcessHandle.current()
                        .info()
                        .command()
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "Unable to resolve current java executable"));

        ProcessBuilder pb =
                new ProcessBuilder(
                        javaBin,
                        "-Xmx256m",
                        "-XX:+AllowEnhancedClassRedefinition",
                        "-javaagent:" + agentJar.toAbsolutePath() + "=port=0",
                        "-cp",
                        classesV1.toAbsolutePath().toString(),
                        "hotreload.Driver");
        pb.redirectErrorStream(true);

        Process child = pb.start();
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        List<String> transcript = new ArrayList<>();
        Thread reader =
                Thread.ofVirtual()
                        .start(() -> {
                            try (BufferedReader br =
                                    new BufferedReader(
                                            new InputStreamReader(
                                                    child.getInputStream(),
                                                    StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = br.readLine()) != null) {
                                    transcript.add(line);
                                    lines.offer(line);
                                }
                            } catch (IOException _) {
                                // Stream closed on process exit
                            }
                        });

        try (BufferedWriter childIn =
                        new BufferedWriter(
                                new OutputStreamWriter(
                                        child.getOutputStream(), StandardCharsets.UTF_8));
                HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {

            int port = -1;
            boolean ready = false;
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (!ready && System.nanoTime() < deadlineNanos) {
                long remainingMs =
                        Math.max(
                                50L,
                                TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                String line = lines.poll(remainingMs, TimeUnit.MILLISECONDS);
                if (line == null) {
                    break;
                }
                if (port <= 0 && line.contains("[VoxelC-Agent]")) {
                    Matcher m = PORT_PATTERN.matcher(line);
                    if (m.find()) {
                        port = Integer.parseInt(m.group(1));
                    }
                }
                if ("READY".equals(line.trim())) {
                    ready = true;
                }
            }
            assertTrue(
                    ready,
                    "Child JVM never printed READY; transcript:\n" + String.join("\n", transcript));
            assertTrue(
                    port > 0,
                    "Could not parse Web Inspector port from child output:\n"
                            + String.join("\n", transcript));

            // 1. GET /api/agent/hot-reload -> verify JBR enhanced flag & redefineSupported
            HttpResponse<String> status0 =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/agent/hot-reload"))
                                    .timeout(Duration.ofSeconds(5))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status0.statusCode(), status0.body());
            assertTrue(status0.body().contains("\"ok\":true"), status0.body());
            assertTrue(status0.body().contains("\"agentAttached\":true"), status0.body());
            assertTrue(status0.body().contains("\"redefineSupported\":true"), status0.body());
            assertTrue(
                    status0.body().contains("\"enhancedRedefinitionFlag\":true"), status0.body());
            assertTrue(status0.body().contains("\"reloadCount\":0"), status0.body());

            // 2. Confirm v1 behavior
            assertEquals("EVAL=v1:42", requestEval(childIn, lines, transcript));

            // 3. Compile v2 with BOTH a changed inner class (Helper.base() 42 -> 77) AND
            //    structural outer class changes (added private field + added helper method)
            Path liveTargetV2Src =
                    writeSource(
                            srcV2,
                            "hotreload/LiveTarget.java",
                            """
                            package hotreload;
                            public class LiveTarget {
                                private int addedField;
                                public static final class Helper {
                                    public static int base() {
                                        return 77;
                                    }
                                }
                                private String formatAdded(int val, int helperVal) {
                                    return "v2:added-method:" + val + ":helper=" + helperVal;
                                }
                                public String evaluate() {
                                    int h = Helper.base();
                                    this.addedField = h + 22;
                                    return formatAdded(this.addedField, h);
                                }
                            }
                            """);
            compile(compiler, classesV2, classesV1, liveTargetV2Src);
            Path v2ClassFile = classesV2.resolve("hotreload/LiveTarget.class");
            Path v2HelperClassFile = classesV2.resolve("hotreload/LiveTarget$Helper.class");
            assertTrue(Files.isRegularFile(v2ClassFile));
            assertTrue(Files.isRegularFile(v2HelperClassFile));

            // 4. POST /api/agent/hot-reload with BOTH outer LiveTarget and inner LiveTarget$Helper
            // atomically
            String v2Payload =
                    "{\"classes\":["
                            + "{\"className\":\"hotreload.LiveTarget\",\"classFile\":\""
                            + escapeJson(v2ClassFile.toAbsolutePath().toString())
                            + "\"},"
                            + "{\"className\":\"hotreload.LiveTarget$Helper\",\"classFile\":\""
                            + escapeJson(v2HelperClassFile.toAbsolutePath().toString())
                            + "\"}"
                            + "]}";
            HttpResponse<String> reloadRes =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/agent/hot-reload"))
                                    .timeout(Duration.ofSeconds(10))
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(v2Payload))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(
                    200,
                    reloadRes.statusCode(),
                    "Expected HTTP 200 on structural DCEVM redefine: " + reloadRes.body());
            assertTrue(reloadRes.body().contains("\"ok\":true"), reloadRes.body());
            assertTrue(reloadRes.body().contains("\"needsRestart\":false"), reloadRes.body());
            assertTrue(reloadRes.body().contains("\"redefinedCount\":2"), reloadRes.body());
            assertTrue(reloadRes.body().contains("hotreload.LiveTarget"), reloadRes.body());
            assertTrue(reloadRes.body().contains("hotreload.LiveTarget$Helper"), reloadRes.body());

            // 5. Confirm live JVM now evaluates v2 (both outer structural change AND inner Helper
            // 42->77) WITHOUT restarting!
            assertEquals(
                    "EVAL=v2:added-method:99:helper=77", requestEval(childIn, lines, transcript));

            // Confirm reloadCount incremented
            HttpResponse<String> status1 =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/agent/hot-reload"))
                                    .timeout(Duration.ofSeconds(5))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status1.statusCode());
            assertTrue(status1.body().contains("\"reloadCount\":1"), status1.body());

            // 6. POST @Mixin-annotated class -> HTTP 409 needsRestart:true
            Path mixinClassFile = classesV1.resolve("hotreload/FakeMixinTarget.class");
            String mixinPayload =
                    "{\"classes\":[{\"className\":\"hotreload.FakeMixinTarget\",\"classFile\":\""
                            + escapeJson(mixinClassFile.toAbsolutePath().toString())
                            + "\"}]}";
            HttpResponse<String> mixinRes =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/agent/hot-reload"))
                                    .timeout(Duration.ofSeconds(10))
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(mixinPayload))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(409, mixinRes.statusCode(), mixinRes.body());
            assertTrue(mixinRes.body().contains("\"ok\":false"), mixinRes.body());
            assertTrue(mixinRes.body().contains("\"needsRestart\":true"), mixinRes.body());
            assertTrue(
                    mixinRes.body().contains("mixin_class:hotreload.FakeMixinTarget"),
                    mixinRes.body());

            // Graceful quit
            childIn.write("QUIT\n");
            childIn.flush();
            assertTrue(
                    child.waitFor(5, TimeUnit.SECONDS),
                    "Child JVM did not exit cleanly after QUIT");
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
            reader.join(2_000L);
        }
    }

    private static String requestEval(
            BufferedWriter childIn, BlockingQueue<String> lines, List<String> transcript)
            throws Exception {
        childIn.write("EVAL\n");
        childIn.flush();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadlineNanos) {
            long remMs =
                    Math.max(50L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            String line = lines.poll(remMs, TimeUnit.MILLISECONDS);
            if (line == null) {
                break;
            }
            if (line.startsWith("EVAL=")) {
                return line.trim();
            }
        }
        throw new AssertionError(
                "Timed out waiting for EVAL= response; transcript:\n"
                        + String.join("\n", transcript));
    }

    private static Path locateAgentJar() throws IOException {
        String prop = System.getProperty("voxelc.agent.jar");
        if (prop != null && !prop.isBlank()) {
            Path p = Path.of(prop);
            assertTrue(Files.isRegularFile(p), "voxelc.agent.jar does not exist: " + p);
            return p;
        }
        List<Path> candidateDirs =
                List.of(
                        Path.of("build/libs").toAbsolutePath(),
                        Path.of("voxelc-agent/build/libs").toAbsolutePath());
        for (Path dir : candidateDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> s = Files.list(dir)) {
                List<Path> jars =
                        s.filter(Files::isRegularFile)
                                .filter(p -> {
                                    String name = p.getFileName().toString();
                                    return name.startsWith("voxelc-agent-")
                                            && name.endsWith(".jar")
                                            && !name.endsWith("-sources.jar")
                                            && !name.endsWith("-javadoc.jar");
                                })
                                .sorted()
                                .toList();
                if (!jars.isEmpty()) {
                    return jars.getLast();
                }
            }
        }
        throw new AssertionError(
                "Could not locate voxelc-agent-*.jar in "
                        + candidateDirs
                        + " (ensure :voxelc-agent:jar runs before :voxelc-agent:integrationTest)");
    }

    private static Path writeSource(Path root, String relativePath, String content)
            throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static void compile(
            JavaCompiler compiler, Path outDir, Path extraClasspath, Path... sources) {
        List<String> args = new ArrayList<>();
        args.add("--release");
        args.add("25");
        if (extraClasspath != null) {
            args.add("-cp");
            args.add(extraClasspath.toAbsolutePath().toString());
        }
        args.add("-d");
        args.add(outDir.toAbsolutePath().toString());
        for (Path src : sources) {
            args.add(src.toAbsolutePath().toString());
        }
        ByteArrayOutputStream diag = new ByteArrayOutputStream();
        int rc = compiler.run(null, null, diag, args.toArray(String[]::new));
        assertEquals(
                0,
                rc,
                "Failed to compile test target classes:\n" + diag.toString(StandardCharsets.UTF_8));
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
