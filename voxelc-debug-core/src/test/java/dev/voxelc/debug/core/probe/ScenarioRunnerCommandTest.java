package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unforgiving L0 TDD suite for {@code tools/CliSupport.java} ({@code MiniJson}) and {@code
 * tools/ScenarioRunnerCommand.java} wired through {@code tools/VoxelCDebugCli.java}, backed by an
 * ephemeral localhost JDK {@link HttpServer} (port 0, zero collisions).
 */
final class ScenarioRunnerCommandTest {

    private static final Set<String> KNOWN_ACTIONS =
            Set.of(
                    "config",
                    "bookmark",
                    "scenario",
                    "pose",
                    "cmd",
                    "world",
                    "flight",
                    "fuzz-walk",
                    "probe",
                    "frame-audit",
                    "compare",
                    "xray-batch",
                    "snapshot-status",
                    "assert-status",
                    "export-repro",
                    "control",
                    "pairwise-seam-probe",
                    "lod-oracle-probe");

    private static final List<String> ALL_13_AUDIT_CHECKS =
            List.of(
                    "zeroHoles",
                    "zeroInsideRdMacro",
                    "zeroBlackSections",
                    "zeroMissingColumns",
                    "maxActiveLod",
                    "zeroStaleLod0",
                    "zeroMixedLod",
                    "zeroInsideRdEvicted",
                    "zeroArenaPause",
                    "zeroLod0Evict",
                    "zeroUploadFail",
                    "zeroVvl",
                    "zeroLocalMem");

    private static final Set<String> KNOWN_AUDIT_CHECKS = Set.copyOf(ALL_13_AUDIT_CHECKS);
    private static final Set<String> KNOWN_FLIGHT_CHECKS =
            Set.of("zeroArenaPause", "zeroLod0Evict", "zeroUploadFail", "zeroVvl");

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Method cliRunMethod;
    private static Method miniJsonParse;
    private static Method miniJsonStringify;

    @BeforeAll
    static void compileCliTools() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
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
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/HotEvalCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                        repoRoot.resolve("tools/ScenarioAssertions.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java must compile cleanly:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        ScenarioRunnerCommandTest.class.getClassLoader());
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

        Class<?> miniJsonClass = Class.forName("CliSupport$MiniJson", true, toolLoader);
        miniJsonParse = miniJsonClass.getDeclaredMethod("parse", String.class);
        miniJsonParse.setAccessible(true);
        miniJsonStringify = miniJsonClass.getDeclaredMethod("stringify", Object.class);
        miniJsonStringify.setAccessible(true);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    // -------------------------------------------------------------------------
    // 1. CliSupport.MiniJson strict RFC 8259 parser & serializer tests
    // -------------------------------------------------------------------------

    @Test
    void miniJsonParsesValidRfc8259ValuesAndRoundTripsStringify() {
        String complex =
                " \t\r\n{\n"
                        + "  \"emptyObj\": {}, \"emptyArr\": [], \"t\": true, \"f\": false, \"n\": null,\n"
                        + "  \"zero\": 0, \"negZero\": -0, \"zeroFrac\": 0.5, \"negZeroFrac\": -0.5, \"zeroExp\": 0e0,\n"
                        + "  \"negInt\": -42, \"flt\": 3.14159, \"sciSmall\": 1.5e-3, \"sciBig\": -2E+4,\n"
                        + "  \"esc\": \"quote=\\\" slash=\\\\ fwd=\\/ b=\\b f=\\f n=\\n r=\\r t=\\t A=\\u0041 zh=\\u4e2d\",\n"
                        + "  \"nested\": [{\"k\": [1, -2, true, false, null, \"ok\"]}]\n"
                        + "} \n";
        Map<String, Object> root = asMap(parseJson(complex));
        assertTrue(asMap(root.get("emptyObj")).isEmpty());
        assertTrue(asList(root.get("emptyArr")).isEmpty());
        assertEquals(Boolean.TRUE, root.get("t"));
        assertEquals(Boolean.FALSE, root.get("f"));
        assertTrue(root.containsKey("n") && root.get("n") == null);
        assertEquals(0L, num(root.get("zero")).longValue());
        assertEquals(0.0, num(root.get("negZero")).doubleValue(), 1e-12);
        assertEquals(0.5, num(root.get("zeroFrac")).doubleValue(), 1e-12);
        assertEquals(-0.5, num(root.get("negZeroFrac")).doubleValue(), 1e-12);
        assertEquals(0.0, num(root.get("zeroExp")).doubleValue(), 1e-12);
        assertEquals(-42L, num(root.get("negInt")).longValue());
        assertEquals(3.14159, num(root.get("flt")).doubleValue(), 1e-9);
        assertEquals(1.5e-3, num(root.get("sciSmall")).doubleValue(), 1e-12);
        assertEquals(-20000.0, num(root.get("sciBig")).doubleValue(), 1e-9);
        assertEquals(
                "quote=\" slash=\\ fwd=/ b=\b f=\f n=\n r=\r t=\t A=A zh=\u4e2d", root.get("esc"));

        List<Object> innerArr = asList(asMap(asList(root.get("nested")).getFirst()).get("k"));
        assertEquals(6, innerArr.size());
        assertEquals(-2L, num(innerArr.get(1)).longValue());
        assertNull(innerArr.get(4));
        assertEquals("ok", innerArr.get(5));

        Map<String, Object> original = new LinkedHashMap<>();
        original.put("str", "line1\nline2\t\"quoted\"\\path\b\f\r\u4e2d");
        original.put("flagT", true);
        original.put("flagF", false);
        original.put("nil", null);
        original.put("intVal", -12345L);
        original.put("dblVal", 12.75);
        original.put("list", Arrays.asList(1L, 2.5, true, false, null, "x"));
        original.put("map", Map.of("a", "b"));

        Map<String, Object> rt = asMap(parseJson(stringifyJson(original)));
        assertEquals(original.get("str"), rt.get("str"));
        assertEquals(Boolean.TRUE, rt.get("flagT"));
        assertEquals(Boolean.FALSE, rt.get("flagF"));
        assertNull(rt.get("nil"));
        assertEquals(-12345L, num(rt.get("intVal")).longValue());
        assertEquals(12.75, num(rt.get("dblVal")).doubleValue(), 1e-12);
        assertEquals(6, asList(rt.get("list")).size());
        assertNull(asList(rt.get("list")).get(4));
        assertEquals("b", asMap(rt.get("map")).get("a"));
    }

    @Test
    void miniJsonRejectsMalformedRfc8259InputsAndNonFiniteNumbers() {
        List<String> invalidInputs =
                Arrays.asList(
                        null,
                        "",
                        "   \t\r\n ",
                        "{} 123",
                        "[] trailing",
                        "+5",
                        ".5",
                        "-.5",
                        "01",
                        "-01",
                        "00",
                        "1.",
                        "-1.",
                        "-",
                        "1e",
                        "1e+",
                        "1e-",
                        "[1,]",
                        "{\"a\":1,}",
                        "\"\\u12\"",
                        "\"\\u123\"",
                        "\"\\uZZZZ\"",
                        "\"\\q\"",
                        "\"a\nb\"",
                        "\"a\tb\"",
                        "\"a\u0000b\"",
                        "\"unterminated",
                        "[1, 2",
                        "{\"a\": 1",
                        "{\"a\":}",
                        "[1 2]");
        for (String bad : invalidInputs) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> parseJson(bad),
                    "MiniJson.parse must throw IllegalArgumentException for malformed input: "
                            + describe(bad));
        }
        List<Object> nonFiniteValues =
                List.of(
                        Double.NaN,
                        Double.POSITIVE_INFINITY,
                        Double.NEGATIVE_INFINITY,
                        Float.NaN,
                        Float.POSITIVE_INFINITY,
                        Float.NEGATIVE_INFINITY,
                        Map.of("bad", Double.NaN),
                        List.of(1.0, Double.POSITIVE_INFINITY));
        for (Object badVal : nonFiniteValues) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> stringifyJson(badVal),
                    "MiniJson.stringify must reject non-finite number: " + badVal);
        }
    }

    // -------------------------------------------------------------------------
    // 2. Shipped presets validation (tools/scenarios/*.json)
    // -------------------------------------------------------------------------

    @Test
    void shippedScenarioPresetsListCleanlyWithValidActionsAndChecks(@TempDir Path tempDir)
            throws Exception {
        List<Path> jsonFiles;
        try (Stream<Path> walk = Files.list(repoRoot.resolve("tools/scenarios"))) {
            jsonFiles =
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".json"))
                            .sorted()
                            .toList();
        }
        List<String> names = jsonFiles.stream().map(p -> p.getFileName().toString()).toList();
        assertTrue(
                names.containsAll(
                        List.of(
                                "quick_smoke.json",
                                "u1_watertight.json",
                                "forest_roundtrip_rd16.json",
                                "seeded_fuzz_explore.json",
                                "lod_residency_oracles.json",
                                "lod_visual_seam_oracles.json")),
                "Missing canonical presets in tools/scenarios/: " + names);

        for (Path presetFile : jsonFiles) {
            String preset = presetFile.getFileName().toString().replaceFirst("\\.json$", "");
            CliResult res = runCli(tempDir, -1, "run-scenario", preset, "--list");
            assertEquals(
                    0, res.rc(), "--list must exit 0 for " + preset + "; stderr=" + res.stderr());

            Map<String, Object> listJson = asMap(parseJson(res.stdout()));
            assertEquals(Boolean.TRUE, listJson.get("ok"));
            List<Object> listedSteps = asList(listJson.get("steps"));
            assertFalse(listedSteps.isEmpty(), "Preset must declare >=1 step: " + preset);
            assertEquals(listedSteps.size(), num(listJson.get("stepCount")).intValue());
            for (Object rawStep : listedSteps) {
                String action =
                        String.valueOf(asMap(rawStep).get("action")).toLowerCase(Locale.ROOT);
                assertTrue(
                        KNOWN_ACTIONS.contains(action),
                        "Unknown action in --list of " + preset + ": " + action);
            }

            Map<String, Object> rawSpec =
                    asMap(parseJson(Files.readString(presetFile, StandardCharsets.UTF_8)));
            List<Object> rawSteps = asList(rawSpec.get("steps"));
            assertEquals(listedSteps.size(), rawSteps.size());
            for (Object rawStep : rawSteps) {
                Map<String, Object> step = asMap(rawStep);
                String action = String.valueOf(step.get("action")).toLowerCase(Locale.ROOT);
                assertTrue(
                        KNOWN_ACTIONS.contains(action),
                        "Unknown action in " + preset + ": " + action);
                if (step.containsKey("checks")) {
                    Set<String> allowed =
                            ("flight".equals(action) || "fuzz-walk".equals(action))
                                    ? KNOWN_FLIGHT_CHECKS
                                    : KNOWN_AUDIT_CHECKS;
                    for (Object chkObj : asList(step.get("checks"))) {
                        assertTrue(
                                allowed.contains(String.valueOf(chkObj)),
                                "Unknown check '"
                                        + chkObj
                                        + "' for action '"
                                        + action
                                        + "' in "
                                        + preset);
                    }
                }
                if ("fuzz-walk".equals(action) && step.containsKey("auditChecks")) {
                    for (Object chkObj : asList(step.get("auditChecks"))) {
                        assertTrue(
                                KNOWN_AUDIT_CHECKS.contains(String.valueOf(chkObj)),
                                "Unknown auditCheck '"
                                        + chkObj
                                        + "' for action '"
                                        + action
                                        + "' in "
                                        + preset);
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. Every run-scenario step action end-to-end against mock HTTP
    // -------------------------------------------------------------------------

    @Test
    void executesCoreScenarioActionsAndDetectsFailuresAndUnknownActions(@TempDir Path tempDir)
            throws Exception {
        try (MockHarness h = new MockHarness()) {
            String happySpec =
                    """
                    {
                      "name": "all_actions_happy",
                      "steps": [
                        {"id": "s_cfg", "action": "config", "body": {"clipmapMaxLod": 1, "maxFrustumDistance": 64}},
                        {"id": "s_bm", "action": "bookmark", "bookmark": "terrain_overlook", "settle": "pendingZero"},
                        {"id": "s_scn", "action": "scenario", "preset": "forest_ridge", "x": 12.5, "y": 140.0, "z": -30.5, "yaw": 45.0, "pitch": 15.0, "settle": "pendingZero"},
                        {"id": "s_pose", "action": "pose", "x": 100.0, "y": 150.0, "z": -200.0, "yaw": 30.0, "pitch": 10.0, "settle": "pendingZero"},
                        {"id": "s_cmd", "action": "cmd", "command": "time set noon"},
                        {"id": "s_world", "action": "world", "body": {"type": "placeBlock", "x": 1, "y": 64, "z": 2, "block": "minecraft:stone"}},
                        {"id": "s_probe", "action": "probe", "frames": 12, "yawDegPerFrame": 4.0, "label": "p1"},
                        {"id": "s_cmp", "action": "compare", "oracle": "vanilla", "label": "cmp1", "settle": "steady"},
                        {"id": "s_repro", "action": "export-repro", "label": "rep1", "mode": "SCRUBBED_CI"}
                      ]
                    }
                    """;
            CliResult okRes = runScenarioJson(tempDir, h.port(), happySpec);
            assertEquals(
                    0,
                    okRes.rc(),
                    "Happy multi-action scenario must pass; stderr=" + okRes.stderr());
            Map<String, Object> report = asMap(parseJson(okRes.stdout()));
            assertEquals(Boolean.TRUE, report.get("passed"));
            List<Object> steps = asList(report.get("steps"));
            assertEquals(9, steps.size());

            assertEquals(
                    1L,
                    num(asMap(parseJson(h.posts("/api/config").getFirst())).get("clipmapMaxLod"))
                            .longValue());
            Map<String, Object> bmBody =
                    asMap(parseJson(h.posts("/api/automation/bookmarks").getFirst()));
            assertEquals("goto", bmBody.get("action"));
            assertEquals("terrain_overlook", bmBody.get("id"));
            Map<String, Object> scnBody =
                    asMap(parseJson(h.posts("/api/automation/scenario").getFirst()));
            assertEquals("apply", scnBody.get("action"));
            assertEquals("forest_ridge", scnBody.get("preset"));
            assertEquals(12.5, num(scnBody.get("x")).doubleValue(), 1e-6);
            assertEquals(-30.5, num(scnBody.get("z")).doubleValue(), 1e-6);
            assertEquals(45.0, num(scnBody.get("yaw")).doubleValue(), 1e-6);
            assertEquals(15.0, num(scnBody.get("pitch")).doubleValue(), 1e-6);
            assertEquals(1, h.posts("/api/automation/pose").size());
            assertEquals(
                    "time set noon",
                    asMap(parseJson(h.posts("/api/automation/command").getFirst())).get("command"));
            assertEquals(
                    "placeBlock",
                    asMap(parseJson(h.posts("/api/automation/world-action").getFirst()))
                            .get("type"));
            assertEquals(1, h.posts("/api/capture/probe").size());
            assertEquals(
                    "compare",
                    asMap(parseJson(h.posts("/api/capture/run").getFirst())).get("mode"));
            assertEquals("build/repro/rep1.voxelc-repro", asMap(steps.get(8)).get("reproPath"));

            // Failure modes: config 500, config ok:false, probe passed:false, probe VVL delta,
            // export-repro ok:false, unknownAction
            h.configStatus.set(500);
            h.configReply.set("{\"error\":\"boom\"}");
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"c500\",\"steps\":[{\"id\":\"c\",\"action\":\"config\",\"body\":{\"a\":1}}]}",
                    "configHttp=500");
            h.configStatus.set(200);
            h.configReply.set("{\"ok\":false}");
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"cf\",\"steps\":[{\"id\":\"c\",\"action\":\"config\",\"body\":{\"a\":1}}]}",
                    "configHttp=200");
            h.configReply.set("{\"ok\":true}");

            h.probeReply.set(
                    "{\"ok\":true,\"passed\":false,\"abaFlickerCount\":4,\"rotationalHoleCount\":0,\"flashCount\":0,\"vvlVoxelCErrorCount\":0}");
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"pf\",\"steps\":[{\"id\":\"p\",\"action\":\"probe\",\"frames\":8}]}",
                    "probeFailed(");
            h.probeReply.set(
                    "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0,\"vvlVoxelCErrorCount\":1}");
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"pv\",\"steps\":[{\"id\":\"p\",\"action\":\"probe\",\"frames\":8}]}",
                    "newVvlErrors");

            h.reproReply.set("{\"ok\":false,\"error\":\"busy\"}");
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"rf\",\"steps\":[{\"id\":\"r\",\"action\":\"export-repro\",\"label\":\"x\"}]}",
                    "exportReproFailed");

            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"unk\",\"steps\":[{\"id\":\"u\",\"action\":\"teleport_magic\"}]}",
                    "unknownAction(teleport_magic)");
        }
    }

    @Test
    void executesOneWayAndRoundtripFlightTrackingPoseCoordinates(@TempDir Path tempDir)
            throws Exception {
        try (MockHarness h = new MockHarness()) {
            h.includeCamInStatus.set(false);
            String rtSpec =
                    """
                    {
                      "name": "rt_flight",
                      "steps": [
                        {"id": "start_pose", "action": "pose", "x": 100.0, "y": 150.0, "z": -200.0, "yaw": 30.0, "pitch": 12.0, "settle": "pendingZero"},
                        {"id": "fly_rt", "action": "flight", "yaw": 30.0, "pitch": 12.0, "speed": 40.0, "seconds": 0.1, "stepMs": 5, "roundtrip": true, "settle": "none"}
                      ]
                    }
                    """;
            CliResult rtRes = runScenarioJson(tempDir, h.port(), rtSpec);
            assertEquals(
                    0,
                    rtRes.rc(),
                    "Roundtrip flight must pass; err=" + rtRes.stderr() + " out=" + rtRes.stdout());

            List<String> poses = h.posts("/api/automation/pose");
            assertEquals(41, poses.size(), "Expected 1 setup pose + 20 outbound + 20 return poses");
            double stepDist = 40.0 * (5.0 / 1000.0);
            double dx1 = -Math.sin(Math.toRadians(30.0)) * stepDist;
            double dz1 = Math.cos(Math.toRadians(30.0)) * stepDist;
            double dx2 = -Math.sin(Math.toRadians(210.0)) * stepDist;
            double dz2 = Math.cos(Math.toRadians(210.0)) * stepDist;

            double ex = 100.0;
            double ez = -200.0;
            for (int i = 0; i < 20; i++) {
                ex += dx1;
                ez += dz1;
                Map<String, Object> p = asMap(parseJson(poses.get(1 + i)));
                assertEquals(30.0, num(p.get("yaw")).doubleValue(), 1e-2);
                assertEquals(ex, num(p.get("x")).doubleValue(), 1.5e-2);
                assertEquals(150.0, num(p.get("y")).doubleValue(), 1e-2);
                assertEquals(ez, num(p.get("z")).doubleValue(), 1.5e-2);
            }
            for (int i = 0; i < 20; i++) {
                ex += dx2;
                ez += dz2;
                Map<String, Object> p = asMap(parseJson(poses.get(21 + i)));
                assertEquals(210.0, num(p.get("yaw")).doubleValue(), 1e-2);
                assertEquals(ex, num(p.get("x")).doubleValue(), 1.5e-2);
                assertEquals(ez, num(p.get("z")).doubleValue(), 1.5e-2);
            }
            Map<String, Object> endPose = asMap(parseJson(poses.getLast()));
            assertEquals(
                    100.0,
                    num(endPose.get("x")).doubleValue(),
                    1e-2,
                    "Roundtrip must return to start X");
            assertEquals(
                    -200.0,
                    num(endPose.get("z")).doubleValue(),
                    1e-2,
                    "Roundtrip must return to start Z");

            // One-way flight (roundtrip: false) along yaw=90 (-X axis)
            h.clearRecorded();
            String owSpec =
                    """
                    {"name":"ow","steps":[{"id":"fly_ow","action":"flight","x":10.0,"y":120.0,"z":20.0,"yaw":90.0,"pitch":8.0,"speed":20.0,"seconds":0.1,"stepMs":5,"roundtrip":false,"settle":"none"}]}\
                    """;
            CliResult owRes = runScenarioJson(tempDir, h.port(), owSpec);
            assertEquals(0, owRes.rc(), "One-way flight must pass; err=" + owRes.stderr());
            List<String> owPoses = h.posts("/api/automation/pose");
            assertEquals(20, owPoses.size());
            Map<String, Object> owEnd = asMap(parseJson(owPoses.getLast()));
            assertEquals(90.0, num(owEnd.get("yaw")).doubleValue(), 1e-2);
            assertEquals(8.0, num(owEnd.get("x")).doubleValue(), 1e-2);
            assertEquals(20.0, num(owEnd.get("z")).doubleValue(), 1e-2);
        }
    }

    @Test
    void xrayBatchHonorsViewportDefault720pScalingMinNonSkyAndEmptyPixels(@TempDir Path tempDir)
            throws Exception {
        try (MockHarness h = new MockHarness()) {
            h.viewportWidth.set(2560);
            h.viewportHeight.set(1440);
            h.pixelResponder.set(reqBody -> {
                Map<String, Object> req = asMap(parseJson(reqBody));
                if (req.containsKey("pixels")) {
                    List<Object> pts = asList(req.get("pixels"));
                    StringBuilder sb =
                            new StringBuilder("{\"ok\":true,\"batch\":true,\"results\":[");
                    for (int i = 0; i < pts.size(); i++) {
                        if (i > 0) sb.append(',');
                        sb.append("{\"ok\":true,\"isSky\":")
                                .append(i % 2 == 1)
                                .append(",\"clipmapLod\":0}");
                    }
                    return sb.append("]}").toString();
                }
                return "{\"ok\":true,\"isSky\":false,\"clipmapLod\":0}";
            });

            // 1. Default coordSpace ("viewport") at 2560x1440 sends exact [[1200,700],[1280,720]]
            // (never double-scaled)
            CliResult vpRes =
                    runScenarioJson(
                            tempDir,
                            h.port(),
                            "{\"name\":\"vp\",\"steps\":[{\"id\":\"x\",\"action\":\"xray-batch\",\"pixels\":[[1200,700],[1280,720]],\"minNonSky\":1}]}");
            assertEquals(0, vpRes.rc(), "Viewport xray-batch must pass; out=" + vpRes.stdout());
            List<String> pxPosts = h.posts("/api/inspect/pixel");
            assertEquals(1, pxPosts.size());
            List<Object> sentPts = asList(asMap(parseJson(pxPosts.getFirst())).get("pixels"));
            assertEquals(1200L, num(asList(sentPts.get(0)).get(0)).longValue());
            assertEquals(700L, num(asList(sentPts.get(0)).get(1)).longValue());
            assertEquals(1280L, num(asList(sentPts.get(1)).get(0)).longValue());
            assertEquals(720L, num(asList(sentPts.get(1)).get(1)).longValue());
            assertFalse(
                    pxPosts.getFirst().contains("2400"), "Viewport coords must never double-scale");

            // 2. Explicit coordSpace "720p" at 2560x1440 scales [640,360] -> [1280,720]
            h.clearRecorded();
            CliResult s720Res =
                    runScenarioJson(
                            tempDir,
                            h.port(),
                            "{\"name\":\"s720\",\"steps\":[{\"id\":\"x\",\"action\":\"xray-batch\",\"coordSpace\":\"720p\",\"pixels\":[[640,360]],\"minNonSky\":1}]}");
            assertEquals(0, s720Res.rc(), "720p xray-batch must pass; out=" + s720Res.stdout());
            Map<String, Object> req720 = asMap(parseJson(h.posts("/api/inspect/pixel").getFirst()));
            if (req720.containsKey("pixels")) {
                List<Object> pt = asList(asList(req720.get("pixels")).getFirst());
                assertEquals(1280L, num(pt.get(0)).longValue());
                assertEquals(720L, num(pt.get(1)).longValue());
            } else {
                assertEquals(1280L, num(req720.get("x")).longValue());
                assertEquals(720L, num(req720.get("y")).longValue());
            }

            // 3. minNonSky failure when nonSky (1) < minNonSky (2)
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"low\",\"steps\":[{\"id\":\"x\",\"action\":\"xray-batch\",\"pixels\":[[1200,700],[1280,720]],\"minNonSky\":2}]}",
                    "xrayNonSky=1<2");

            // 4. Empty pixels array must fail with emptyPixels without HTTP call
            h.clearRecorded();
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    "{\"name\":\"empty\",\"steps\":[{\"id\":\"x\",\"action\":\"xray-batch\",\"pixels\":[]}]}",
                    "emptyPixels");
            assertTrue(
                    h.posts("/api/inspect/pixel").isEmpty(),
                    "Empty pixels must not POST /api/inspect/pixel");
        }
    }

    // -------------------------------------------------------------------------
    // 4. Exhaustive 1-by-1 Adversarial Fault-Injection Matrix for frame-audit
    // -------------------------------------------------------------------------

    @Test
    void frameAuditFaultInjectionMatrixCatchesEveryDefectMissingFieldAndUnknownCheck(
            @TempDir Path tempDir) throws Exception {
        try (MockHarness h = new MockHarness()) {
            String allChecksSpec = buildAuditScenario(ALL_13_AUDIT_CHECKS, 5000);
            CliResult clean = runScenarioJson(tempDir, h.port(), allChecksSpec);
            assertEquals(
                    0,
                    clean.rc(),
                    "Clean frame-audit must pass all 13 checks; out=" + clean.stdout());

            record AuditCase(String label, String search, String replace, String token) {}
            List<AuditCase> auditDefects =
                    List.of(
                            new AuditCase(
                                    "lowTerrainPx",
                                    "\"terrainPixelCount\":120000",
                                    "\"terrainPixelCount\":1200",
                                    "terrainPx="),
                            new AuditCase(
                                    "interiorHoles",
                                    "\"interiorSkyHolePixelCount\":0",
                                    "\"interiorSkyHolePixelCount\":12",
                                    "holes=12"),
                            new AuditCase(
                                    "seamMoats",
                                    "\"seamMoatSkyPixelCount\":0",
                                    "\"seamMoatSkyPixelCount\":8",
                                    "moats=8"),
                            new AuditCase(
                                    "insideRdMacroPx",
                                    "\"insideRdMacroPixelCount\":0",
                                    "\"insideRdMacroPixelCount\":16",
                                    "insideRdMacroPx=16"),
                            new AuditCase(
                                    "insideRdVramCols",
                                    "\"insideRdVramMacroColumns\":0",
                                    "\"insideRdVramMacroColumns\":2",
                                    "vramCols=2"),
                            new AuditCase(
                                    "blackSections",
                                    "\"blackSectionCount\":0",
                                    "\"blackSectionCount\":1",
                                    "blackSections=1"),
                            new AuditCase(
                                    "missingColumns",
                                    "\"missingColumns\":0",
                                    "\"missingColumns\":3",
                                    "missingColumns=3"),
                            new AuditCase(
                                    "disallowedLodSlots",
                                    "\"disallowedLodSlotCount\":0",
                                    "\"disallowedLodSlotCount\":1",
                                    "disallowedLod("),
                            new AuditCase(
                                    "disallowedLodPx",
                                    "\"disallowedLodPixelCount\":0",
                                    "\"disallowedLodPixelCount\":40",
                                    "disallowedLod("),
                            new AuditCase(
                                    "staleLod0Slots",
                                    "\"outsideRdStaleLod0SlotCount\":0",
                                    "\"outsideRdStaleLod0SlotCount\":2",
                                    "outsideRdStaleLod0("),
                            new AuditCase(
                                    "staleLod0Px",
                                    "\"outsideRdStaleLod0PixelCount\":0",
                                    "\"outsideRdStaleLod0PixelCount\":25",
                                    "outsideRdStaleLod0("),
                            new AuditCase(
                                    "mixedLodCols",
                                    "\"mixedLodColumnCount\":0",
                                    "\"mixedLodColumnCount\":1",
                                    "lodPatchwork("),
                            new AuditCase(
                                    "lodRingMismatch",
                                    "\"lodRingMismatchSlotCount\":0",
                                    "\"lodRingMismatchSlotCount\":3",
                                    "lodPatchwork("),
                            new AuditCase(
                                    "insideRdEvicted",
                                    "\"insideRdEvictedSectionCount\":0",
                                    "\"insideRdEvictedSectionCount\":4",
                                    "insideRdEvictedSections=4"));
            for (AuditCase tc : auditDefects) {
                h.resetFaults();
                String mutated = GREEN_AUDIT_JSON.replace(tc.search(), tc.replace());
                assertFalse(
                        mutated.equals(GREEN_AUDIT_JSON), "Mutation must apply for " + tc.label());
                h.auditReply.set(mutated);
                assertScenarioFail(tempDir, h.port(), allChecksSpec, tc.token());
            }

            // Status-delta & ISA defect cases
            h.resetFaults();
            h.afterAuditArenaPaused.set(true);
            assertScenarioFail(tempDir, h.port(), allChecksSpec, "arenaPaused(");

            h.resetFaults();
            h.afterAuditPausedRejectDelta.set(1);
            assertScenarioFail(tempDir, h.port(), allChecksSpec, "arenaPaused(");

            h.resetFaults();
            h.afterAuditLod0EvictDelta.set(1);
            assertScenarioFail(tempDir, h.port(), allChecksSpec, "lod0Evictions=1");

            h.resetFaults();
            h.afterAuditUploadFailDelta.set(1);
            assertScenarioFail(tempDir, h.port(), allChecksSpec, "uploadFailures=1");

            h.resetFaults();
            h.afterAuditVvlDelta.set(1);
            assertScenarioFail(tempDir, h.port(), allChecksSpec, "newVvlErrors");

            h.resetFaults();
            h.isaReply.set(
                    "[{\"passName\":\"BLIT_VOXEL\",\"analysis\":{\"vgprs\":52,\"explicitSpillBytes\":0,\"localMemoryBytes\":16}}]");
            assertScenarioFail(tempDir, h.port(), allChecksSpec, "localMemBytes=16");

            h.resetFaults();
            h.isaReply.set(
                    "[{\"passName\":\"BLIT_VOXEL\",\"analysis\":{\"vgprs\":52,\"explicitSpillBytes\":8,\"localMemoryBytes\":0}}]");
            assertScenarioFail(tempDir, h.port(), allChecksSpec, "localMemBytes=8");

            // Strict missing-field rejection when lodIntegrity block is omitted
            h.resetFaults();
            String noLodIntegrity =
                    GREEN_AUDIT_JSON.substring(0, GREEN_AUDIT_JSON.indexOf(",\"lodIntegrity\":"))
                            + "}";
            h.auditReply.set(noLodIntegrity);
            for (String lodCheck :
                    List.of(
                            "maxActiveLod",
                            "zeroStaleLod0",
                            "zeroMixedLod",
                            "zeroInsideRdEvicted")) {
                assertScenarioFail(
                        tempDir,
                        h.port(),
                        buildAuditScenario(List.of(lodCheck), 5000),
                        "missingField");
            }

            // Strict unknown check name rejection
            h.resetFaults();
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    buildAuditScenario(List.of("zeroHoles", "maxActveLod_typo"), 5000),
                    "unknownCheck(maxActveLod_typo)");
        }
    }

    // -------------------------------------------------------------------------
    // 5. Exhaustive Fault-Injection Matrix for flight checks & gates
    // -------------------------------------------------------------------------

    @Test
    void flightFaultInjectionMatrixCatchesMidFlightBreachesLowSamplesAndUnknownChecks(
            @TempDir Path tempDir) throws Exception {
        try (MockHarness h = new MockHarness()) {
            String fullSpec =
                    buildFlightScenario(
                            List.of("zeroArenaPause", "zeroLod0Evict", "zeroUploadFail", "zeroVvl"),
                            84,
                            60.0,
                            1.5);
            CliResult clean = runScenarioJson(tempDir, h.port(), fullSpec);
            assertEquals(0, clean.rc(), "Clean flight must pass all gates; out=" + clean.stdout());

            h.resetFaults();
            h.midFlightArenaPausedOnly.set(true); // recovers before flight end!
            assertScenarioFail(tempDir, h.port(), fullSpec, "arenaPaused(");

            h.resetFaults();
            h.afterFlightPausedRejectDelta.set(1);
            assertScenarioFail(tempDir, h.port(), fullSpec, "arenaPaused(");

            h.resetFaults();
            h.afterFlightLod0EvictDelta.set(2);
            assertScenarioFail(tempDir, h.port(), fullSpec, "lod0PressureEvictions=2");

            h.resetFaults();
            h.afterFlightUploadFailDelta.set(1);
            assertScenarioFail(tempDir, h.port(), fullSpec, "uploadFailedCount=1");

            h.resetFaults();
            h.afterFlightVvlDelta.set(1);
            assertScenarioFail(tempDir, h.port(), fullSpec, "vvlErrors=1");

            h.resetFaults();
            h.midFlightGenPoolPeakOnly.set(88); // recovers to 60 before flight end!
            assertScenarioFail(tempDir, h.port(), fullSpec, "peakGenPoolPct=88>84");

            h.resetFaults();
            h.metricIntervalMs.set(33.33); // ~30 FPS
            assertScenarioFail(tempDir, h.port(), fullSpec, "onePctLow=");

            h.resetFaults();
            h.maxMetricSamplesCap.set(5); // < 30 minSamples must fail, never silently pass
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    buildFlightScenario(List.of(), -1, 60.0, -1.0),
                    "insufficientSamples");

            h.resetFaults();
            h.metricCpuMs.set(4.0);
            assertScenarioFail(tempDir, h.port(), fullSpec, "rtP99=");

            h.resetFaults();
            h.maxMetricSamplesCap.set(5);
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    buildFlightScenario(List.of(), -1, -1.0, 1.5),
                    "insufficientSamples");

            h.resetFaults();
            assertScenarioFail(
                    tempDir,
                    h.port(),
                    buildFlightScenario(List.of("zeroVvl", "zeroBogusFlightCheck"), -1, -1.0, -1.0),
                    "unknownCheck(zeroBogusFlightCheck)");
        }
    }

    // -------------------------------------------------------------------------
    // 6. Orchestration flags
    // -------------------------------------------------------------------------

    @Test
    void orchestrationFlagsEnforceOnlyValidationFailFastReportOutAndReproOnFail(
            @TempDir Path tempDir) throws Exception {
        try (MockHarness h = new MockHarness()) {
            Path specFile = tempDir.resolve("orch_suite.json");
            Files.writeString(
                    specFile,
                    """
                    {
                      "name": "orch_suite",
                      "defaults": {"failFast": true},
                      "steps": [
                        {"id": "step_a", "action": "cmd", "command": "say a"},
                        {"id": "step_b", "action": "config", "body": {"clipmapMaxLod": 1}},
                        {"id": "step_c", "action": "world", "body": {"type": "equipItem", "item": "minecraft:stick"}}
                      ]
                    }
                    """,
                    StandardCharsets.UTF_8);

            // --only step_b runs ONLY step_b
            CliResult onlyB =
                    runCli(
                            tempDir,
                            h.port(),
                            "run-scenario",
                            specFile.toString(),
                            "--only",
                            "step_b");
            assertEquals(0, onlyB.rc(), "--only step_b must succeed; stderr=" + onlyB.stderr());
            List<Object> ran = asList(asMap(parseJson(onlyB.stdout())).get("steps"));
            assertEquals(1, ran.size());
            assertEquals("step_b", asMap(ran.getFirst()).get("id"));
            assertTrue(h.posts("/api/automation/command").isEmpty());
            assertEquals(1, h.posts("/api/config").size());
            assertTrue(h.posts("/api/automation/world-action").isEmpty());

            // --only step_b,typo_step MUST fail loudly with exit code 2
            h.clearRecorded();
            CliResult onlyTypo =
                    runCli(
                            tempDir,
                            h.port(),
                            "run-scenario",
                            specFile.toString(),
                            "--only",
                            "step_b,typo_step");
            assertEquals(
                    2,
                    onlyTypo.rc(),
                    "Unknown step ID in --only must exit 2; stderr=" + onlyTypo.stderr());
            assertTrue(
                    onlyTypo.stderr().contains("typo_step")
                            || onlyTypo.stdout().contains("typo_step"));
            assertTrue(
                    h.posts("/api/config").isEmpty(),
                    "Unknown --only step ID must abort before running steps");

            // Default failFast:true aborts after step_a failure, exports repro, writes --out
            h.clearRecorded();
            h.cmdReply.set("{\"ok\":false}");
            Path outFile = tempDir.resolve("reports/orch_report.json");
            CliResult ffRes =
                    runCli(
                            tempDir,
                            h.port(),
                            "run-scenario",
                            specFile.toString(),
                            "--export-repro-on-fail",
                            "--out",
                            outFile.toString());
            assertEquals(1, ffRes.rc());
            Map<String, Object> ffReport = asMap(parseJson(ffRes.stdout()));
            assertEquals(Boolean.FALSE, ffReport.get("passed"));
            assertEquals(Boolean.TRUE, ffReport.get("abortedEarly"));
            List<Object> ffSteps = asList(ffReport.get("steps"));
            assertEquals(1, ffSteps.size());
            assertTrue(h.posts("/api/config").isEmpty(), "failFast must skip step_b");
            assertEquals(1, h.posts("/api/capture/repro").size());
            assertEquals(
                    "build/repro/fail_step_a.voxelc-repro",
                    asMap(ffSteps.getFirst()).get("reproPath"));
            assertTrue(Files.isRegularFile(outFile));
            assertEquals(
                    "orch_suite",
                    asMap(parseJson(Files.readString(outFile, StandardCharsets.UTF_8)))
                            .get("scenario"));

            // --no-fail-fast executes all 3 steps even when step_a fails
            h.clearRecorded();
            CliResult noFf =
                    runCli(
                            tempDir,
                            h.port(),
                            "run-scenario",
                            specFile.toString(),
                            "--no-fail-fast");
            assertEquals(1, noFf.rc());
            Map<String, Object> noFfReport = asMap(parseJson(noFf.stdout()));
            assertEquals(Boolean.FALSE, noFfReport.get("abortedEarly"));
            assertEquals(3, asList(noFfReport.get("steps")).size());
            assertEquals(1, h.posts("/api/config").size());
            assertEquals(1, h.posts("/api/automation/world-action").size());
        }
    }

    // -------------------------------------------------------------------------
    // 7. Repo structural guardrails
    // -------------------------------------------------------------------------

    @Test
    void repoStructuralGuardrailsProtectProbeCommandLineBudgetAndPreventLod3Leak()
            throws Exception {
        String probeSrc =
                Files.readString(
                        repoRoot.resolve("tools/ProbeCommand.java"), StandardCharsets.UTF_8);
        assertTrue(
                probeSrc.contains("semanticOraclesRun"),
                "tools/ProbeCommand.java must contain semanticOraclesRun");
        assertTrue(
                probeSrc.contains("handleWatertightProbe"),
                "tools/ProbeCommand.java must contain handleWatertightProbe");

        long captureLines =
                Files.readAllLines(
                                repoRoot.resolve(
                                        "voxelc-debug-fabric/src/client/java/dev/voxelc/debug/fabric/ClientCaptureService.java"),
                                StandardCharsets.UTF_8)
                        .size();
        assertTrue(
                captureLines < 800L,
                "ClientCaptureService.java must remain < 800 lines (got " + captureLines + ")");

        List<Path> guarded =
                new ArrayList<>(
                        List.of(
                                repoRoot.resolve("tools/ProbeCommand.java"),
                                repoRoot.resolve("tools/E2aLiveCommand.java")));
        Path visualProbes = repoRoot.resolve("tools/VisualOracleProbes.java");
        if (Files.isRegularFile(visualProbes)) {
            guarded.add(visualProbes);
        }
        for (Path f : guarded) {
            String src = Files.readString(f, StandardCharsets.UTF_8);
            assertFalse(
                    src.contains("\\\"clipmapMaxLod\\\":3") || src.contains("\"clipmapMaxLod\":3"),
                    f.getFileName() + " must NEVER hardcode \"clipmapMaxLod\":3");
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Mock Harness
    // -------------------------------------------------------------------------

    private record CliResult(int rc, String stdout, String stderr) {}

    private static void assertScenarioFail(
            Path tempDir, int port, String jsonSpec, String expectedToken) throws Exception {
        CliResult res = runScenarioJson(tempDir, port, jsonSpec);
        assertTrue(
                res.rc() != 0,
                "Expected non-zero exit for '" + expectedToken + "'; out=" + res.stdout());
        assertTrue(
                res.stdout().contains(expectedToken),
                "Expected failure token '" + expectedToken + "' in stdout: " + res.stdout());
    }

    private static CliResult runScenarioJson(Path tempDir, int port, String jsonSpec)
            throws Exception {
        Path specFile = tempDir.resolve("scenario_" + System.nanoTime() + ".json");
        Files.writeString(specFile, jsonSpec, StandardCharsets.UTF_8);
        return runCli(tempDir, port, "run-scenario", specFile.toString());
    }

    private static CliResult runCli(Path tempDir, int port, String... subArgs) throws Exception {
        List<String> argv =
                new ArrayList<>(
                        List.of(
                                "--repo-root", repoRoot.toString(),
                                "--instance-file",
                                        tempDir.resolve("nonexistent-instance.json").toString()));
        if (port > 0) {
            argv.add("--port");
            argv.add(Integer.toString(port));
        }
        argv.addAll(Arrays.asList(subArgs));
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc =
                (int)
                        cliRunMethod.invoke(
                                null,
                                argv.toArray(String[]::new),
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        return new CliResult(
                rc,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private static String buildAuditScenario(List<String> checks, int minTerrainPx) {
        return "{\"name\":\"audit_test\",\"steps\":[{\"id\":\"aud\",\"action\":\"frame-audit\",\"label\":\"a1\","
                + "\"minTerrainPixels\":"
                + minTerrainPx
                + ",\"checks\":"
                + quoteJsonArray(checks)
                + "}]}";
    }

    private static String buildFlightScenario(
            List<String> checks, int maxGenPct, double minFps, double maxRt) {
        StringBuilder sb =
                new StringBuilder(
                        "{\"name\":\"flight_test\",\"steps\":[{\"id\":\"flt\",\"action\":\"flight\","
                                + "\"x\":0.5,\"y\":132.0,\"z\":0.5,\"yaw\":15.0,\"pitch\":12.0,"
                                + "\"speed\":30.0,\"seconds\":0.1,\"stepMs\":5,\"roundtrip\":false,\"settle\":\"none\"");
        if (maxGenPct > 0) sb.append(",\"maxGeneralPoolPct\":").append(maxGenPct);
        if (minFps > 0.0) sb.append(",\"minOnePercentLowFps\":").append(minFps);
        if (maxRt > 0.0) sb.append(",\"maxRtP99Ms\":").append(maxRt);
        return sb.append(",\"checks\":").append(quoteJsonArray(checks)).append("}]}").toString();
    }

    private static String quoteJsonArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(items.get(i)).append('"');
        }
        return sb.append(']').toString();
    }

    private static Object parseJson(String raw) {
        return invokeStaticUnwrapped(miniJsonParse, raw);
    }

    private static String stringifyJson(Object val) {
        return (String) invokeStaticUnwrapped(miniJsonStringify, val);
    }

    private static Object invokeStaticUnwrapped(Method m, Object arg) {
        try {
            return m.invoke(null, arg);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new AssertionError(
                    "Unexpected checked exception from " + m.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        assertInstanceOf(Map.class, o, "Expected JSON object, got: " + o);
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        assertInstanceOf(List.class, o, "Expected JSON array, got: " + o);
        return (List<Object>) o;
    }

    private static Number num(Object o) {
        assertInstanceOf(Number.class, o, "Expected JSON number, got: " + o);
        return (Number) o;
    }

    private static String describe(String s) {
        return s == null
                ? "<null>"
                : s.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static final String GREEN_AUDIT_JSON =
            "{"
                    + "\"ok\":true,\"passed\":true,\"viewportWidth\":1280,\"viewportHeight\":720,"
                    + "\"camX\":0.5,\"camY\":132.0,\"camZ\":0.5,\"vanillaRdChunks\":12,\"r0XzBlocks\":208.0,"
                    + "\"activeSlotsInVram\":512,\"submittedSlotCount\":320,\"occludedSlotCount\":192,"
                    + "\"renderedSectionCount\":280,\"terrainPixelCount\":120000,\"skyPixelCount\":801600,"
                    + "\"medianTerrainLuma\":0.4125,\"insideRdMacroPixelCount\":0,\"insideRdMacroSections\":[],"
                    + "\"blackSectionCount\":0,\"blackSections\":[],"
                    + "\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,\"pinholeSkyPixelCount\":0,\"holeClusters\":[],"
                    + "\"transitionBand\":{\"minCheb\":10,\"maxCheb\":14,\"expectedColumns\":120,"
                    + "\"vramLod0Columns\":70,\"vramMacroColumns\":50,\"missingColumns\":0,"
                    + "\"zeroLightSurfaceSections\":0,\"unlitLiveColumns\":0,\"insideRdVramMacroColumns\":0,\"defects\":[]},"
                    + "\"translucent\":{\"vramTranslucentSections\":12,\"submittedTranslucentSections\":10,\"pixelsModifiedByTranslucent\":4500},"
                    + "\"lodIntegrity\":{\"maxAllowedLod\":1,\"disallowedLodSlotCount\":0,\"disallowedLodPixelCount\":0,"
                    + "\"outsideRdStaleLod0SlotCount\":0,\"outsideRdStaleLod0PixelCount\":0,"
                    + "\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":0,\"insideRdEvictedSectionCount\":0,\"samples\":[]}}";

    private static final String GREEN_ISA_JSON =
            "[{\"passName\":\"BLIT_VOXEL\",\"analysis\":{\"vgprs\":52,\"sgprs\":32,"
                    + "\"spillInstructionCount\":0,\"explicitSpillBytes\":0,\"localMemoryBytes\":0}}]";

    private static final class MockHarness implements AutoCloseable {
        private final HttpServer server;
        private final Map<String, List<String>> recorded = new ConcurrentHashMap<>();

        final AtomicInteger configStatus = new AtomicInteger(200);
        final AtomicReference<String> configReply = new AtomicReference<>("{\"ok\":true}");
        final AtomicReference<String> cmdReply = new AtomicReference<>("{\"ok\":true}");
        final AtomicReference<String> probeReply =
                new AtomicReference<>(
                        "{\"ok\":true,\"passed\":true,\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0,\"vvlVoxelCErrorCount\":0}");
        final AtomicReference<String> auditReply = new AtomicReference<>(GREEN_AUDIT_JSON);
        final AtomicReference<String> isaReply = new AtomicReference<>(GREEN_ISA_JSON);
        final AtomicReference<String> reproReply = new AtomicReference<>(null);
        final AtomicReference<Function<String, String>> pixelResponder =
                new AtomicReference<>(body -> "{\"ok\":true,\"isSky\":false,\"clipmapLod\":0}");

        final AtomicBoolean includeCamInStatus = new AtomicBoolean(true);
        final AtomicInteger viewportWidth = new AtomicInteger(1280);
        final AtomicInteger viewportHeight = new AtomicInteger(720);
        final AtomicBoolean auditCompleted = new AtomicBoolean(false);
        final AtomicBoolean afterAuditArenaPaused = new AtomicBoolean(false);
        final AtomicInteger afterAuditPausedRejectDelta = new AtomicInteger(0);
        final AtomicInteger afterAuditLod0EvictDelta = new AtomicInteger(0);
        final AtomicInteger afterAuditUploadFailDelta = new AtomicInteger(0);
        final AtomicInteger afterAuditVvlDelta = new AtomicInteger(0);
        final AtomicBoolean midFlightArenaPausedOnly = new AtomicBoolean(false);
        final AtomicInteger midFlightGenPoolPeakOnly = new AtomicInteger(0);
        final AtomicInteger afterFlightPausedRejectDelta = new AtomicInteger(0);
        final AtomicInteger afterFlightLod0EvictDelta = new AtomicInteger(0);
        final AtomicInteger afterFlightUploadFailDelta = new AtomicInteger(0);
        final AtomicInteger afterFlightVvlDelta = new AtomicInteger(0);
        final AtomicInteger metricFrameSeq = new AtomicInteger(100);
        final AtomicInteger metricSamplesEmitted = new AtomicInteger(0);
        final AtomicInteger maxMetricSamplesCap = new AtomicInteger(Integer.MAX_VALUE);
        final AtomicReference<Double> metricIntervalMs = new AtomicReference<>(10.0);
        final AtomicReference<Double> metricCpuMs = new AtomicReference<>(0.8);

        MockHarness() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        drain(ex);
                        reply(ex, 200, buildStatusJson());
                    });
            server.createContext(
                    "/api/config",
                    ex -> {
                        record("/api/config", drain(ex));
                        reply(ex, configStatus.get(), configReply.get());
                    });
            server.createContext(
                    "/api/automation/bookmarks",
                    ex -> {
                        record("/api/automation/bookmarks", drain(ex));
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/scenario",
                    ex -> {
                        record("/api/automation/scenario", drain(ex));
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/pose",
                    ex -> {
                        record("/api/automation/pose", drain(ex));
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/command",
                    ex -> {
                        record("/api/automation/command", drain(ex));
                        reply(ex, 200, cmdReply.get());
                    });
            server.createContext(
                    "/api/automation/world-action",
                    ex -> {
                        record("/api/automation/world-action", drain(ex));
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/await-steady",
                    ex -> {
                        drain(ex);
                        reply(ex, 200, "{\"ok\":true,\"newVvlErrors\":[]}");
                    });
            server.createContext(
                    "/api/capture/probe",
                    ex -> {
                        record("/api/capture/probe", drain(ex));
                        reply(ex, 200, probeReply.get());
                    });
            server.createContext(
                    "/api/capture/run",
                    ex -> {
                        record("/api/capture/run", drain(ex));
                        reply(ex, 200, "{\"ok\":true,\"passed\":true}");
                    });
            server.createContext(
                    "/api/inspect/frame-audit",
                    ex -> {
                        drain(ex);
                        auditCompleted.set(true);
                        reply(ex, 200, auditReply.get());
                    });
            server.createContext(
                    "/api/inspect/pixel",
                    ex -> {
                        String body = drain(ex);
                        record("/api/inspect/pixel", body);
                        reply(ex, 200, pixelResponder.get().apply(body));
                    });
            server.createContext(
                    "/api/shader-isa",
                    ex -> {
                        drain(ex);
                        reply(ex, 200, isaReply.get());
                    });
            server.createContext(
                    "/api/control/freeze",
                    ex -> {
                        record("/api/control/freeze", drain(ex));
                        reply(ex, 200, "{\"ok\":true,\"frozen\":true}");
                    });
            server.createContext(
                    "/api/control/freecam",
                    ex -> {
                        record("/api/control/freecam", drain(ex));
                        reply(ex, 200, "{\"ok\":true,\"enabled\":true}");
                    });
            server.createContext(
                    "/api/control/render-filter",
                    ex -> {
                        record("/api/control/render-filter", drain(ex));
                        reply(ex, 200, "{\"ok\":true,\"lodMask5\":3}");
                    });
            server.createContext(
                    "/api/inspect/column",
                    ex -> {
                        record(
                                "/api/inspect/column",
                                String.valueOf(ex.getRequestURI().getRawQuery()));
                        reply(ex, 200, "{\"ok\":true,\"cx\":12,\"cz\":-4}");
                    });
            server.createContext(
                    "/api/inspect/lod-map",
                    ex -> {
                        record(
                                "/api/inspect/lod-map",
                                String.valueOf(ex.getRequestURI().getRawQuery()));
                        reply(ex, 200, "{\"ok\":true,\"columns\":[]}");
                    });
            server.createContext(
                    "/api/metrics",
                    ex -> {
                        drain(ex);
                        reply(ex, 200, buildMetricsJson());
                    });
            server.createContext(
                    "/api/capture/repro",
                    ex -> {
                        String body = drain(ex);
                        record("/api/capture/repro", body);
                        String ov = reproReply.get();
                        if (ov != null) {
                            reply(ex, 200, ov);
                        } else {
                            String label =
                                    String.valueOf(
                                            asMap(parseJson(body)).getOrDefault("label", "repro"));
                            reply(
                                    ex,
                                    200,
                                    "{\"ok\":true,\"outputPath\":\"build/repro/"
                                            + label
                                            + ".voxelc-repro\"}");
                        }
                    });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        List<String> posts(String path) {
            return recorded.getOrDefault(path, List.of());
        }

        void clearRecorded() {
            recorded.clear();
        }

        private void record(String path, String body) {
            recorded.computeIfAbsent(path, _ -> new CopyOnWriteArrayList<>()).add(body);
        }

        void resetFaults() {
            clearRecorded();
            auditReply.set(GREEN_AUDIT_JSON);
            isaReply.set(GREEN_ISA_JSON);
            auditCompleted.set(false);
            afterAuditArenaPaused.set(false);
            afterAuditPausedRejectDelta.set(0);
            afterAuditLod0EvictDelta.set(0);
            afterAuditUploadFailDelta.set(0);
            afterAuditVvlDelta.set(0);
            midFlightArenaPausedOnly.set(false);
            midFlightGenPoolPeakOnly.set(0);
            afterFlightPausedRejectDelta.set(0);
            afterFlightLod0EvictDelta.set(0);
            afterFlightUploadFailDelta.set(0);
            afterFlightVvlDelta.set(0);
            metricFrameSeq.set(100);
            metricSamplesEmitted.set(0);
            maxMetricSamplesCap.set(Integer.MAX_VALUE);
            metricIntervalMs.set(10.0);
            metricCpuMs.set(0.8);
        }

        private String buildStatusJson() {
            int poses = posts("/api/automation/pose").size();
            boolean midFlight = poses >= 5 && poses <= 12;
            boolean postFlight = poses >= 1;
            boolean postAudit = auditCompleted.get();
            boolean arenaPaused =
                    (postAudit && afterAuditArenaPaused.get())
                            || (midFlight && midFlightArenaPausedOnly.get());
            int genPct =
                    (midFlight && midFlightGenPoolPeakOnly.get() > 0)
                            ? midFlightGenPoolPeakOnly.get()
                            : 60;
            int pausedRej =
                    (postAudit ? afterAuditPausedRejectDelta.get() : 0)
                            + (postFlight ? afterFlightPausedRejectDelta.get() : 0);
            int lod0Evict =
                    (postAudit ? afterAuditLod0EvictDelta.get() : 0)
                            + (postFlight ? afterFlightLod0EvictDelta.get() : 0);
            int uploadFail =
                    (postAudit ? afterAuditUploadFailDelta.get() : 0)
                            + (postFlight ? afterFlightUploadFailDelta.get() : 0);
            int vvlErr =
                    (postAudit ? afterAuditVvlDelta.get() : 0)
                            + (postFlight ? afterFlightVvlDelta.get() : 0);

            StringBuilder sb =
                    new StringBuilder(256)
                            .append(
                                    "{\"ok\":true,\"worldLoaded\":true,\"ready\":true,\"windowIconified\":false")
                            .append(",\"viewportWidth\":")
                            .append(viewportWidth.get())
                            .append(",\"viewportHeight\":")
                            .append(viewportHeight.get())
                            .append(
                                    ",\"renderDistance\":12,\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0")
                            .append(",\"vanillaChunksCompiling\":0,\"steadyFrames\":5")
                            .append(",\"arenaPaused\":")
                            .append(arenaPaused)
                            .append(",\"arenaMaxPoolUtil\":")
                            .append(String.format(Locale.ROOT, "%.2f", genPct / 100.0))
                            .append(",\"generalPoolUtilPct\":")
                            .append(genPct)
                            .append(",\"pausedAdmissionRejectCount\":")
                            .append(pausedRej)
                            .append(",\"lod0PressureEvictionCount\":")
                            .append(lod0Evict)
                            .append(",\"uploadFailedCount\":")
                            .append(uploadFail)
                            .append(",\"vvlVoxelCErrorCount\":")
                            .append(vvlErr);
            if (includeCamInStatus.get()) {
                sb.append(",\"camX\":0.5,\"camY\":132.0,\"camZ\":0.5");
            }
            return sb.append('}').toString();
        }

        private String buildMetricsJson() {
            if (posts("/api/automation/pose").isEmpty()) {
                return "{\"samples\":[{\"frameIndex\":100,\"frameIntervalMs\":10.0,\"cpuTotalMs\":0.8}]}";
            }
            int count =
                    Math.max(
                            0, Math.min(6, maxMetricSamplesCap.get() - metricSamplesEmitted.get()));
            StringBuilder sb = new StringBuilder("{\"samples\":[");
            for (int i = 0; i < count; i++) {
                if (i > 0) sb.append(',');
                metricSamplesEmitted.incrementAndGet();
                sb.append(
                        String.format(
                                Locale.ROOT,
                                "{\"frameIndex\":%d,\"frameIntervalMs\":%.2f,\"cpuTotalMs\":%.2f}",
                                metricFrameSeq.incrementAndGet(),
                                metricIntervalMs.get(),
                                metricCpuMs.get()));
            }
            return sb.append("]}").toString();
        }

        private static String drain(HttpExchange ex) throws IOException {
            return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        private static void reply(HttpExchange ex, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @Test
    void pairwiseSeamProbeAndFailureFourLayerForensicsInvokeControlAndInspectEndpoints(
            @TempDir Path tempDir) throws Exception {
        try (MockHarness mock = new MockHarness()) {
            CliResult seamOut =
                    runScenarioJson(
                            tempDir,
                            mock.port(),
                            """
                            {
                              "name": "pairwise_seam_test",
                              "steps": [
                                { "id": "seam", "action": "pairwise-seam-probe", "r0Xz": 192.0, "r1Xz": 384.0 }
                              ]
                            }
                            """);
            assertEquals(0, seamOut.rc(), seamOut.stderr());
            assertTrue(
                    mock.posts("/api/control/freeze").size() >= 2,
                    "Must freeze and unfreeze cleanly");
            assertTrue(
                    mock.posts("/api/control/freecam").size() >= 2,
                    "Must position FreeCam at L0|L1 and L1|L2");
            assertTrue(
                    mock.posts("/api/control/render-filter").size() >= 3,
                    "Must set L0|L1, L1|L2, and reset ALL");

            mock.resetFaults();
            mock.auditReply.set(
                    GREEN_AUDIT_JSON
                            .replace(
                                    "\"interiorSkyHolePixelCount\":0",
                                    "\"interiorSkyHolePixelCount\":24")
                            .replace(
                                    "\"defects\":[]",
                                    "\"defects\":[{\"cx\":12,\"cz\":-4,\"reason\":\"MISSING_VRAM\"}]"));
            CliResult failOut =
                    runScenarioJson(
                            tempDir,
                            mock.port(),
                            """
                            {
                              "name": "fail_forensics",
                              "steps": [
                                { "id": "bad_audit", "action": "frame-audit", "asserts": ["zeroHoles"] }
                              ]
                            }
                            """);
            assertFalse(failOut.rc() == 0);
            assertFalse(
                    mock.posts("/api/inspect/pixel").isEmpty(),
                    "Must capture center pixel 4L X-ray on hole failure");
            assertFalse(
                    mock.posts("/api/inspect/column").isEmpty(),
                    "Must capture failing column 4L profile");
            assertTrue(failOut.stderr().contains("[4L_FORENSICS]"), failOut.stderr());
        }
    }

    @Test
    void lodOracleProbeSupportsStrictGateAndReportOnlyModes(@TempDir Path tempDir)
            throws Exception {
        try (MockHarness mock = new MockHarness()) {
            mock.auditReply.set(
                    GREEN_AUDIT_JSON.replace(
                            "\"interiorSkyHolePixelCount\":0", "\"interiorSkyHolePixelCount\":5"));
            CliResult reportOut =
                    runScenarioJson(
                            tempDir,
                            mock.port(),
                            """
                            {
                              "name": "lod_oracle_report_only",
                              "steps": [
                                { "id": "slope_report", "action": "lod-oracle-probe", "oracle": "steepSlopeCrossLodSeam", "reportOnly": true }
                              ]
                            }
                            """);
            assertEquals(
                    0,
                    reportOut.rc(),
                    "reportOnly=true should report cracks without failing: " + reportOut.stderr());
            assertTrue(
                    mock.posts("/api/control/render-filter").size() >= 4,
                    "Must probe L0|L1, L1|L2, L2|L3 and reset");

            CliResult strictFail =
                    runScenarioJson(
                            tempDir,
                            mock.port(),
                            """
                            {
                              "name": "lod_oracle_strict_fail",
                              "steps": [
                                { "id": "slope_strict", "action": "lod-oracle-probe", "oracle": "steepSlopeCrossLodSeam", "reportOnly": false }
                              ]
                            }
                            """);
            assertFalse(
                    strictFail.rc() == 0, "Strict steepSlopeCrossLodSeam must fail on sky cracks");
        }
    }
}
