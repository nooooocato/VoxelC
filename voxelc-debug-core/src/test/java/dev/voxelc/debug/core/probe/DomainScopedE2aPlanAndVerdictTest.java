package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD contract tests for domain-scoped {@code e2a-plan}, {@code e2a-run --profile/--auto-escalate},
 * anti-cheat {@code verify-verdict} scope checks, {@code freecam-explore} {@code failureReasons},
 * and {@code xray --pixels} cross-shell separators.
 */
final class DomainScopedE2aPlanAndVerdictTest {

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Class<?> probeCommandClass;
    private static Class<?> evaluatorClass;
    private static Class<?> freeCamClass;
    private static Method cliRunMethod;
    private static Method parseJsonMethod;

    @BeforeAll
    static void compileTools() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);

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
                        repoRoot.resolve("tools/E2aGateThresholds.java").toString(),
                        repoRoot.resolve("tools/E2aScopeClassifier.java").toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                        repoRoot.resolve("tools/FreeCamExplorerCommand.java").toString());
        assertEquals(0, rc, "tools must compile:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        DomainScopedE2aPlanAndVerdictTest.class.getClassLoader());
        probeCommandClass = Class.forName("ProbeCommand", true, toolLoader);
        evaluatorClass = Class.forName("E2aLiveEvaluator", true, toolLoader);
        freeCamClass = Class.forName("FreeCamExplorerCommand", true, toolLoader);
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);
        Class<?> miniJson = Class.forName("CliSupport", true, toolLoader);
        parseJsonMethod = miniJson.getDeclaredMethod("parseJsonObject", String.class);
        parseJsonMethod.setAccessible(true);
    }

    @AfterAll
    static void closeLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseObj(String json) throws Exception {
        return (Map<String, Object>) parseJsonMethod.invoke(null, json);
    }

    @Test
    void e2aPlanRoutesDomainsPreciselyAndFailsClosedOnUnknownOrFull() throws Exception {
        Method classify = probeCommandClass.getMethod("classifyChangedPaths", List.class);
        Method classifyForce =
                probeCommandClass.getMethod("classifyChangedPaths", List.class, boolean.class);

        Map<String, Object> offline =
                parseObj((String) classify.invoke(null, List.of("kratos/PROTOCOL.md")));
        assertEquals("OFFLINE", offline.get("profile"));
        assertEquals("", offline.get("e2aRunProfile"));
        assertEquals(List.of("OFFLINE"), offline.get("domains"));

        Map<String, Object> shaderOptics =
                parseObj(
                        (String)
                                classify.invoke(
                                        null,
                                        List.of(
                                                "voxelc-core/src/main/resources/assets/voxelc/shaders/common/lighting_fog.slang")));
        assertEquals("SHADER_OPTICS", shaderOptics.get("profile"));
        assertEquals("shader_optics", shaderOptics.get("e2aRunProfile"));
        assertEquals(Boolean.TRUE, shaderOptics.get("T-A"));
        assertEquals(Boolean.TRUE, shaderOptics.get("T-B"));
        assertEquals(Boolean.FALSE, shaderOptics.get("T-C"));
        assertEquals(Boolean.FALSE, shaderOptics.get("T-P"));
        assertTrue(
                String.valueOf(shaderOptics.get("recommendedCommands"))
                        .contains("e2a-run --profile shader_optics --auto-escalate"));

        Map<String, Object> stream1 =
                parseObj(
                        (String)
                                classify.invoke(
                                        null,
                                        List.of(
                                                "voxelc-adapter/src/client/java/dev/voxelc/adapter/world/SubchunkStream1Baker.java")));
        assertEquals("STREAM1_ENTITY", stream1.get("profile"));
        assertEquals("stream1_entity", stream1.get("e2aRunProfile"));
        assertEquals(Boolean.FALSE, stream1.get("T-P"));

        Map<String, Object> syncGraph =
                parseObj(
                        (String)
                                classify.invoke(
                                        null,
                                        List.of(
                                                "voxelc-core/src/main/java/dev/voxelc/core/vulkan/VulkanSync2.java")));
        assertEquals("SYNC_GRAPH", syncGraph.get("profile"));
        assertEquals("sync_graph", syncGraph.get("e2aRunProfile"));
        assertEquals(Boolean.TRUE, syncGraph.get("T-C"));

        Map<String, Object> forcedFull =
                parseObj(
                        (String)
                                classifyForce.invoke(
                                        null,
                                        List.of(
                                                "voxelc-core/src/main/resources/assets/voxelc/shaders/common/lighting_fog.slang"),
                                        true));
        assertEquals("FULL", forcedFull.get("profile"));
        assertEquals("full", forcedFull.get("e2aRunProfile"));
        assertEquals(Boolean.TRUE, forcedFull.get("T-A"));
        assertEquals(Boolean.TRUE, forcedFull.get("T-B"));
        assertEquals(Boolean.TRUE, forcedFull.get("T-C"));
        assertEquals(Boolean.TRUE, forcedFull.get("T-P"));

        Map<String, Object> unknown =
                parseObj((String) classify.invoke(null, List.of("mystery-mod/Foo.java")));
        assertEquals("FULL", unknown.get("profile"));
        assertEquals(Boolean.TRUE, unknown.get("unknownAreaTriggered"));

        // Red-team fail-closed cases: build files, core modules, frozen GPU ABI, thresholds,
        // traversal
        for (String critical :
                List.of(
                        "build.gradle",
                        "settings.gradle",
                        "gradle/libs.versions.toml",
                        "voxelc-api/src/main/java/dev/voxelc/api/VoxelCApi.java",
                        "voxelc-agent/src/main/java/dev/voxelc/agent/VoxelCAgent.java",
                        "voxelc-adapter/src/main/resources/voxelc.mixins.json",
                        "tools/E2aGateThresholds.java",
                        "voxelc-core/src/main/resources/assets/voxelc/shaders/common/v2_types.slang",
                        "kratos/..")) {
            Map<String, Object> plan = parseObj((String) classify.invoke(null, List.of(critical)));
            assertEquals("FULL", plan.get("profile"), "Critical path must be FULL: " + critical);
            assertEquals(
                    Boolean.TRUE, plan.get("T-P"), "Critical path must include T-P: " + critical);
        }
    }

    @Test
    void verifyVerdictRejectsScopedProfileWithoutBaseAndBlocksScopeCheating() throws Exception {
        Method verifyScoped =
                evaluatorClass.getMethod(
                        "verifyVerdictJson",
                        String.class,
                        String.class,
                        String.class,
                        String.class,
                        boolean.class,
                        List.class);

        String shaderVerdict =
                "{\"ok\":true,\"passed\":true,\"profile\":\"SHADER_OPTICS\",\"fullMatrix\":false,"
                        + "\"nonce\":\"n-1\",\"pid\":42,\"vvlVoxelCErrorCount\":0,\"localMemBytes\":0,"
                        + "\"teardownVerified\":true,\"gitHead\":\"abc123\",\"dirtyDiffSha\":\"clean\","
                        + "\"escalation\":{\"required\":false}}";

        @SuppressWarnings("unchecked")
        List<String> withoutRequired =
                (List<String>)
                        verifyScoped.invoke(
                                null, "n-1", "abc123", "clean", shaderVerdict, false, List.of());
        assertTrue(
                withoutRequired.contains("scopedProfileRequiresBaseCheck"),
                "Scoped verdict must fail-closed without --base requiredDomains: "
                        + withoutRequired);

        @SuppressWarnings("unchecked")
        List<String> matching =
                (List<String>)
                        verifyScoped.invoke(
                                null,
                                "n-1",
                                "abc123",
                                "clean",
                                shaderVerdict,
                                false,
                                List.of("SHADER_OPTICS"));
        assertTrue(matching.isEmpty(), "Matching scoped verdict must pass: " + matching);

        @SuppressWarnings("unchecked")
        List<String> cheating =
                (List<String>)
                        verifyScoped.invoke(
                                null,
                                "n-1",
                                "abc123",
                                "clean",
                                shaderVerdict,
                                false,
                                List.of("LOD_STREAMING"));
        assertTrue(
                cheating.stream().anyMatch(f -> f.startsWith("scopeInsufficient")),
                "Scoped verdict must reject uncovered LOD_STREAMING change: " + cheating);

        String escalatedVerdict =
                shaderVerdict.replace(
                        "\"escalation\":{\"required\":false}",
                        "\"escalation\":{\"required\":true,\"targetDomain\":\"SYNC_GRAPH\"}");
        @SuppressWarnings("unchecked")
        List<String> unresolvedEsc =
                (List<String>)
                        verifyScoped.invoke(
                                null,
                                "n-1",
                                "abc123",
                                "clean",
                                escalatedVerdict,
                                false,
                                List.of("SHADER_OPTICS"));
        assertTrue(
                unresolvedEsc.contains("escalationUnresolved"),
                "Unresolved escalation must fail sign-off: " + unresolvedEsc);

        // Red-team C1: omitted fullMatrix with scoped profile must fail-closed
        String omittedFullMatrix = shaderVerdict.replace(",\"fullMatrix\":false", "");
        @SuppressWarnings("unchecked")
        List<String> c1 =
                (List<String>)
                        verifyScoped.invoke(
                                null,
                                "n-1",
                                "abc123",
                                "clean",
                                omittedFullMatrix,
                                false,
                                List.of());
        assertTrue(
                c1.contains("scopedProfileRequiresBaseCheck"),
                "Omitted fullMatrix must fail-closed: " + c1);

        // Red-team C2: forged fullMatrix=true with scoped profile must fail
        String forgedFull = shaderVerdict.replace("\"fullMatrix\":false", "\"fullMatrix\":true");
        @SuppressWarnings("unchecked")
        List<String> c2 =
                (List<String>)
                        verifyScoped.invoke(
                                null, "n-1", "abc123", "clean", forgedFull, false, List.of());
        assertTrue(
                c2.stream().anyMatch(f -> f.startsWith("fullMatrixProfileMismatch")),
                "fullMatrix=true with SHADER_OPTICS must fail: " + c2);

        // Red-team C3: missing profile with --base requiredDomains must fail
        String noProfileFull = forgedFull.replace(",\"profile\":\"SHADER_OPTICS\"", "");
        @SuppressWarnings("unchecked")
        List<String> c3 =
                (List<String>)
                        verifyScoped.invoke(
                                null,
                                "n-1",
                                "abc123",
                                "clean",
                                noProfileFull,
                                false,
                                List.of("LOD_STREAMING"));
        assertTrue(c3.contains("missingProfile"), "Missing profile under --base must fail: " + c3);

        // Red-team C4: empty diff (--base HEAD) must fail for scoped profile
        @SuppressWarnings("unchecked")
        List<String> c4 =
                (List<String>)
                        verifyScoped.invoke(
                                null,
                                "n-1",
                                "abc123",
                                "clean",
                                shaderVerdict,
                                false,
                                List.of("EMPTY_DIFF"));
        assertTrue(c4.contains("emptyBaseDiff"), "Empty base diff must fail scoped verdict: " + c4);

        // Red-team C5: forged high VGPR / abortedEarly / omitted localMemBytes must fail
        String forgedMetrics =
                "{\"ok\":true,\"passed\":true,\"profile\":\"FULL\",\"fullMatrix\":true,"
                        + "\"maxHotVgpr\":999,\"abortedEarly\":true,\"nonce\":\"n-1\",\"pid\":42,"
                        + "\"vvlVoxelCErrorCount\":0,\"teardownVerified\":true,\"gitHead\":\"abc123\","
                        + "\"dirtyDiffSha\":\"clean\",\"escalation\":{\"required\":false}}";
        @SuppressWarnings("unchecked")
        List<String> c5 =
                (List<String>)
                        verifyScoped.invoke(
                                null, "n-1", "abc123", "clean", forgedMetrics, false, List.of());
        assertTrue(c5.contains("localMemBytes"), "Omitted localMemBytes must fail: " + c5);
        assertTrue(c5.contains("maxHotVgpr"), "maxHotVgpr>64 must fail: " + c5);
        assertTrue(c5.contains("abortedEarly"), "abortedEarly=true must fail: " + c5);

        // Red-team C7: malformed JSON with trailing comma must fail-closed
        String malformedJson = shaderVerdict.replace("}}", "},}");
        @SuppressWarnings("unchecked")
        List<String> c7 =
                (List<String>)
                        verifyScoped.invoke(
                                null,
                                "n-1",
                                "abc123",
                                "clean",
                                malformedJson,
                                false,
                                List.of("SHADER_OPTICS"));
        assertTrue(c7.contains("invalidJson"), "Malformed JSON must fail-closed: " + c7);
    }

    @Test
    void escalationAdviceRoutesCrossLaneAnomaliesDeterministically() throws Exception {
        Method computeEsc =
                probeCommandClass.getMethod(
                        "computeEscalationJson",
                        String.class,
                        boolean.class,
                        int.class,
                        int.class,
                        long.class,
                        boolean.class);

        Map<String, Object> vvlEsc =
                parseObj(
                        (String) computeEsc.invoke(null, "SHADER_OPTICS", false, 2, 56, 0L, false));
        assertEquals(Boolean.TRUE, vvlEsc.get("required"));
        assertEquals("SYNC_GRAPH", vvlEsc.get("targetDomain"));
        assertTrue(String.valueOf(vvlEsc.get("recommendedCommand")).contains("runClientSyncVal"));

        Map<String, Object> isaEsc =
                parseObj(
                        (String) computeEsc.invoke(null, "SHADER_OPTICS", false, 0, 72, 0L, false));
        assertEquals(Boolean.TRUE, isaEsc.get("required"));
        assertEquals("PERF_HOTPATH", isaEsc.get("targetDomain"));
        assertTrue(String.valueOf(isaEsc.get("recommendedCommand")).contains("e2a-live"));

        Map<String, Object> scopedFail =
                parseObj(
                        (String) computeEsc.invoke(null, "SHADER_OPTICS", false, 0, 56, 0L, false));
        assertEquals(Boolean.TRUE, scopedFail.get("required"));
        assertEquals("FULL", scopedFail.get("targetDomain"));
        assertTrue(
                String.valueOf(scopedFail.get("recommendedCommand"))
                        .contains("e2a-run --profile full"));

        Map<String, Object> clean =
                parseObj((String) computeEsc.invoke(null, "SHADER_OPTICS", true, 0, 56, 0L, false));
        assertEquals(Boolean.FALSE, clean.get("required"));
    }

    @Test
    void freeCamFailureReasonsExplainNonZeroHiddenDefectsWithoutContradiction() throws Exception {
        Method collectReasons =
                freeCamClass.getDeclaredMethod(
                        "collectFailureReasons",
                        Class.forName("ColdFrontierAndFlightCommand$AuditSample", true, toolLoader),
                        int.class);
        collectReasons.setAccessible(true);

        Class<?> coldClass = Class.forName("ColdFrontierAndFlightCommand", true, toolLoader);
        Method parseAudit =
                coldClass.getDeclaredMethod(
                        "parseAuditResponse", java.net.http.HttpResponse.class, boolean.class);
        parseAudit.setAccessible(true);

        // Simulate raw passed=false with mixedLodColumnCount=1 while the 6 primary counters are 0
        String body =
                "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                        + "\"seamMoatSkyPixelCount\":0,\"missingColumns\":0,\"blackSectionCount\":0,"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,\"mixedLodColumnCount\":1}}";
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext(
                "/audit",
                ex -> {
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        srv.start();
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            var resp =
                    http.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    "http://127.0.0.1:"
                                                            + srv.getAddress().getPort()
                                                            + "/audit"))
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            Object sample = parseAudit.invoke(null, resp, false);
            @SuppressWarnings("unchecked")
            List<String> reasons = (List<String>) collectReasons.invoke(null, sample, 0);
            assertFalse(reasons.isEmpty(), "Failed audit must emit explicit failureReasons");
            assertTrue(
                    reasons.stream().anyMatch(r -> r.contains("mixedLodCols=1")),
                    "Must identify hidden mixedLodCols=1 defect: " + reasons);
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void xrayPixelsAcceptsPowerShellSafeSeparators() throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>("");
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext(
                "/api/inspect/pixel",
                (HttpExchange ex) -> {
                    receivedBody.set(
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, ok.length);
                    ex.getResponseBody().write(ok);
                    ex.close();
                });
        srv.start();
        try {
            int port = srv.getAddress().getPort();
            for (String spec : List.of("10,20;30,40", "10,20|30,40", "10,20:30,40")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                int rc =
                        (int)
                                cliRunMethod.invoke(
                                        null,
                                        new String[] {
                                            "--port",
                                            Integer.toString(port),
                                            "xray",
                                            "--pixels",
                                            spec,
                                            "--gpu-only"
                                        },
                                        new PrintStream(out, true, StandardCharsets.UTF_8),
                                        new PrintStream(err, true, StandardCharsets.UTF_8));
                assertEquals(
                        0,
                        rc,
                        "Separator '" + spec + "' failed: " + err.toString(StandardCharsets.UTF_8));
                assertTrue(
                        receivedBody.get().contains("\"pixels\":[[10,20],[30,40]]"),
                        "Unexpected payload for '" + spec + "': " + receivedBody.get());
            }
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void reviewFixesLockSubmoduleGradleFailClosedInvalidBaseAndNestedLocalMem() throws Exception {
        Method classify = probeCommandClass.getMethod("classifyChangedPaths", List.class);

        // 1) Submodule build.gradle must escalate to FULL, never fall through to OFFLINE.
        Map<String, Object> subGradle =
                parseObj((String) classify.invoke(null, List.of("voxelc-adapter/build.gradle")));
        assertEquals("FULL", subGradle.get("profile"));
        assertEquals(Boolean.TRUE, subGradle.get("T-A"));
        assertEquals(Boolean.TRUE, subGradle.get("T-B"));
        assertEquals(Boolean.TRUE, subGradle.get("T-C"));
        assertEquals(Boolean.TRUE, subGradle.get("T-P"));

        // 2) Stage1CruiseInterleavePolicy governs rtVoxelCP99Ms and must activate T-P.
        Map<String, Object> policy =
                parseObj(
                        (String)
                                classify.invoke(
                                        null,
                                        List.of(
                                                "voxelc-adapter/src/client/java/dev/voxelc/adapter/render/Stage1CruiseInterleavePolicy.java")));
        assertEquals(Boolean.TRUE, policy.get("T-P"));

        // 3) Invalid --base SHA on e2a-plan must fail closed (non-zero), never emit OFFLINE.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int badBaseRc =
                (int)
                        cliRunMethod.invoke(
                                null,
                                new String[] {
                                    "e2a-plan", "--base", "000000000000000000000000000000000000dead"
                                },
                                new PrintStream(out, true, StandardCharsets.UTF_8),
                                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertTrue(
                badBaseRc != 0,
                "Invalid --base must fail-closed, got rc="
                        + badBaseRc
                        + " stdout="
                        + out.toString(StandardCharsets.UTF_8));

        // 4) Nested decoy localMemBytes:0 must not shadow non-zero top-level localMemBytes.
        Method verifyScoped =
                evaluatorClass.getMethod(
                        "verifyVerdictJson",
                        String.class,
                        String.class,
                        String.class,
                        String.class,
                        boolean.class,
                        List.class);
        String nestedDecoy =
                "{\"ok\":true,\"passed\":true,\"profile\":\"FULL\",\"fullMatrix\":true,"
                        + "\"nested\":{\"localMemBytes\":0},\"localMemBytes\":16,\"maxHotVgpr\":64,"
                        + "\"abortedEarly\":false,\"nonce\":\"n-1\",\"pid\":42,"
                        + "\"vvlVoxelCErrorCount\":0,\"teardownVerified\":true,\"gitHead\":\"abc123\","
                        + "\"dirtyDiffSha\":\"clean\",\"escalation\":{\"required\":false}}";
        @SuppressWarnings("unchecked")
        List<String> decoyFailures =
                (List<String>)
                        verifyScoped.invoke(
                                null, "n-1", "abc123", "clean", nestedDecoy, false, List.of());
        assertTrue(
                decoyFailures.contains("localMemBytes"),
                "Nested localMemBytes:0 must not bypass top-level localMemBytes:16: "
                        + decoyFailures);
    }
}
