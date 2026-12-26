package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pure-Java {@code L0} TDD harness for declarative scenario assertions ({@code xray-batch} {@code
 * "asserts"}, {@code snapshot-status}, {@code assert-status}), {@code zoomFactor} / {@code goto
 * --zoom}, and {@code strict360} / {@code frame-audit --strict360} in {@code tools/*.java}.
 */
final class ScenarioDeclarativeAssertionsTest {

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Method cliRunMethod;
    private static Method miniJsonParse;

    @BeforeAll
    static void compileCliTools() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac compiler must be available");

        Path toolsDir = repoRoot.resolve("tools").toAbsolutePath();
        ByteArrayOutputStream diagOut = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        diagOut,
                        "-sourcepath",
                        toolsDir.toString(),
                        "-d",
                        compiledDir.toString(),
                        toolsDir.resolve("VoxelCDebugCli.java").toString(),
                        toolsDir.resolve("CliSupport.java").toString(),
                        toolsDir.resolve("HotEvalCommand.java").toString(),
                        toolsDir.resolve("ProbeCommand.java").toString(),
                        toolsDir.resolve("E2aLiveCommand.java").toString(),
                        toolsDir.resolve("E2aLiveEvaluator.java").toString(),
                        toolsDir.resolve("ScenarioAssertions.java").toString(),
                        toolsDir.resolve("ScenarioRunnerCommand.java").toString(),
                        toolsDir.resolve("ScenarioFuzzWalker.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java must compile cleanly:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        ScenarioDeclarativeAssertionsTest.class.getClassLoader());
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

        Class<?> miniJsonClass = Class.forName("CliSupport$MiniJson", true, toolLoader);
        miniJsonParse = miniJsonClass.getDeclaredMethod("parse", String.class);
        miniJsonParse.setAccessible(true);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    // -------------------------------------------------------------------------
    // 1. pose "zoomFactor" & CLI goto --zoom
    // -------------------------------------------------------------------------

    @Test
    void poseActionAndGotoCliForwardZoomFactorToPoseEndpoint(@TempDir Path tempDir)
            throws Exception {
        try (MockServer s = new MockServer()) {
            String zoomSpec =
                    """
                    {
                      "name": "pose_zoom_test",
                      "steps": [
                        {"id": "z1", "action": "pose", "x": 10, "y": 80, "z": 20, "yaw": 0, "pitch": 0, "zoomFactor": 10.0, "settle": "none"},
                        {"id": "z2", "action": "pose", "x": 10, "y": 80, "z": 20, "yaw": 0, "pitch": 0, "settle": "none"}
                      ]
                    }
                    """;
            CliResult scenRes = runScenarioJson(tempDir, s.port(), zoomSpec);
            assertEquals(
                    0,
                    scenRes.rc(),
                    "pose zoomFactor scenario must succeed; out=" + scenRes.stdout());
            List<String> posePosts = s.posts("/api/automation/pose");
            assertEquals(2, posePosts.size());

            Map<String, Object> zoomedBody = asMap(parseJson(posePosts.get(0)));
            assertTrue(
                    zoomedBody.containsKey("zoomFactor"),
                    "pose with zoomFactor must send zoomFactor: " + posePosts.get(0));
            assertEquals(10.0, num(zoomedBody.get("zoomFactor")).doubleValue(), 1e-4);

            Map<String, Object> plainBody = asMap(parseJson(posePosts.get(1)));
            assertFalse(
                    plainBody.containsKey("zoomFactor"),
                    "pose without zoomFactor must omit zoomFactor: " + posePosts.get(1));

            s.clearRecorded();
            CliResult gotoRes =
                    runCli(tempDir, s.port(), "goto", "10", "80", "20", "0", "0", "--zoom", "10");
            assertEquals(
                    0, gotoRes.rc(), "goto --zoom 10 must succeed; stderr=" + gotoRes.stderr());
            List<String> gotoPosts = s.posts("/api/automation/pose");
            assertEquals(1, gotoPosts.size());
            Map<String, Object> gotoBody = asMap(parseJson(gotoPosts.getFirst()));
            assertTrue(
                    gotoBody.containsKey("zoomFactor"),
                    "goto --zoom must send zoomFactor: " + gotoPosts.getFirst());
            assertEquals(10.0, num(gotoBody.get("zoomFactor")).doubleValue(), 1e-4);
        }
    }

    // -------------------------------------------------------------------------
    // 2. frame-audit "strict360": true & CLI frame-audit --strict360
    // -------------------------------------------------------------------------

    @Test
    void frameAuditActionAndCliForwardStrict360Flag(@TempDir Path tempDir) throws Exception {
        try (MockServer s = new MockServer()) {
            String strictSpec =
                    """
                    {
                      "name": "audit_strict360_test",
                      "steps": [
                        {"id": "a_strict", "action": "frame-audit", "label": "s360", "strict360": true, "checks": ["zeroMissingColumns"]},
                        {"id": "a_default", "action": "frame-audit", "label": "sdef", "checks": ["zeroMissingColumns"]}
                      ]
                    }
                    """;
            CliResult scenRes = runScenarioJson(tempDir, s.port(), strictSpec);
            assertEquals(
                    0,
                    scenRes.rc(),
                    "frame-audit strict360 scenario must succeed; out=" + scenRes.stdout());
            List<String> auditPosts = s.posts("/api/inspect/frame-audit");
            assertEquals(2, auditPosts.size());

            Map<String, Object> strictReq = asMap(parseJson(auditPosts.get(0)));
            assertEquals(
                    Boolean.TRUE,
                    strictReq.get("strict360"),
                    "frame-audit with strict360:true must post strict360:true: "
                            + auditPosts.get(0));

            Map<String, Object> defaultReq = asMap(parseJson(auditPosts.get(1)));
            assertFalse(
                    Boolean.TRUE.equals(defaultReq.get("strict360")),
                    "default frame-audit must omit or set strict360:false: " + auditPosts.get(1));

            // CLI: frame-audit --strict360
            s.clearRecorded();
            CliResult cliStrict = runCli(tempDir, s.port(), "frame-audit", "--strict360");
            assertEquals(
                    0,
                    cliStrict.rc(),
                    "frame-audit --strict360 must exit 0; stderr=" + cliStrict.stderr());
            Map<String, Object> cliStrictReq =
                    asMap(parseJson(s.posts("/api/inspect/frame-audit").getFirst()));
            assertEquals(
                    Boolean.TRUE,
                    cliStrictReq.get("strict360"),
                    "CLI frame-audit --strict360 must post strict360:true");

            // CLI: default frame-audit
            s.clearRecorded();
            CliResult cliDefault = runCli(tempDir, s.port(), "frame-audit");
            assertEquals(
                    0,
                    cliDefault.rc(),
                    "default frame-audit must exit 0; stderr=" + cliDefault.stderr());
            Map<String, Object> cliDefReq =
                    asMap(parseJson(s.posts("/api/inspect/frame-audit").getFirst()));
            assertFalse(
                    Boolean.TRUE.equals(cliDefReq.get("strict360")),
                    "CLI default frame-audit must omit or set strict360:false");
        }
    }

    // -------------------------------------------------------------------------
    // 3. xray-batch declarative "asserts" (clean pass + exhaustive fault matrix)
    // -------------------------------------------------------------------------

    @Test
    void xrayBatchDeclarativeAssertsPassAndCatchEveryRuleOperatorIndexAndUnknownKey(
            @TempDir Path tempDir) throws Exception {
        try (MockServer s = new MockServer()) {
            // Pixel 0: grass_block, isSky=false, lod=0, stream=0, worldY=72.5, skyLight=15,
            // rgb=[0.40,0.60,0.20] (luma=0.5286)
            // Pixel 1: oak_leaves,  isSky=false, lod=1, stream=1, worldY=85.0, skyLight=12,
            // rgb=[0.30,0.50,0.25] (luma=0.4394)
            String cleanPixel0 =
                    pixelJson(
                            640,
                            360,
                            false,
                            0,
                            0,
                            72.5,
                            15,
                            0.40,
                            0.60,
                            0.20,
                            "minecraft:grass_block[snowy=false]");
            String cleanPixel1 =
                    pixelJson(
                            320,
                            180,
                            false,
                            1,
                            1,
                            85.0,
                            12,
                            0.30,
                            0.50,
                            0.25,
                            "minecraft:oak_leaves[distance=1]");
            s.pixelResponder.set(_ -> batchPixelsJson(cleanPixel0, cleanPixel1));

            String cleanAssertsSpec =
                    """
                    {
                      "name": "xray_asserts_clean",
                      "steps": [
                        {
                          "id": "xr_clean",
                          "action": "xray-batch",
                          "pixels": [[640, 360], [320, 180]],
                          "asserts": [
                            {"isSky": {"eq": false}, "clipmapLod": {"min": 0, "max": 1}, "worldY": {"min": 70.0, "max": 90.0}, "skyLight": {"min": 10, "max": 15}, "luma": {"min": 0.30, "max": 0.80}},
                            {"index": 0, "isSky": {"eq": false}, "clipmapLod": {"eq": 0}, "streamType": {"eq": 0}, "blockContains": "grass_block"},
                            {"index": 1, "clipmapLod": {"eq": 1}, "streamType": {"eq": 1}, "blockContains": "oak_leaves"}
                          ]
                        }
                      ]
                    }
                    """;
            CliResult clean = runScenarioJson(tempDir, s.port(), cleanAssertsSpec);
            assertEquals(
                    0,
                    clean.rc(),
                    "Clean multi-pixel xray-batch asserts must pass; out=" + clean.stdout());

            // 1-by-1 fault injection failing EACH rule and operator:
            // isSky eq
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    true,
                                    0,
                                    0,
                                    72.5,
                                    15,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:air"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"isSky\":{\"eq\":false}}]"),
                    "isSky");

            // clipmapLod eq / min / max
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    2,
                                    0,
                                    72.5,
                                    15,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"clipmapLod\":{\"eq\":0}}]"),
                    "clipmapLod");
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"clipmapLod\":{\"max\":1}}]"),
                    "clipmapLod");

            s.pixelResponder.set(_ -> batchPixelsJson(cleanPixel0, cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"clipmapLod\":{\"min\":1}}]"),
                    "clipmapLod");

            // streamType eq
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    1,
                                    72.5,
                                    15,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"streamType\":{\"eq\":0}}]"),
                    "streamType");

            // worldY min / max
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    0,
                                    50.0,
                                    15,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"worldY\":{\"min\":60.0}}]"),
                    "worldY");

            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    0,
                                    120.0,
                                    15,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"worldY\":{\"max\":90.0}}]"),
                    "worldY");

            // skyLight min / max
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    0,
                                    72.5,
                                    4,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"skyLight\":{\"min\":10}}]"),
                    "skyLight");

            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    0,
                                    72.5,
                                    15,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"skyLight\":{\"max\":12}}]"),
                    "skyLight");

            // luma min / max (computed from 4_after_translucent [r, g, b])
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    0,
                                    72.5,
                                    15,
                                    0.05,
                                    0.05,
                                    0.05,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"luma\":{\"min\":0.30}}]"),
                    "luma");

            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    0,
                                    72.5,
                                    15,
                                    0.95,
                                    0.95,
                                    0.95,
                                    "minecraft:grass_block"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"luma\":{\"max\":0.80}}]"),
                    "luma");

            // blockContains
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            pixelJson(
                                    640,
                                    360,
                                    false,
                                    0,
                                    0,
                                    72.5,
                                    15,
                                    0.40,
                                    0.60,
                                    0.20,
                                    "minecraft:stone"),
                            cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":0,\"blockContains\":\"grass_block\"}]"),
                    "blockContains");

            // Broadcast (omitted index) must catch failure on pixel 1 even when pixel 0 passes
            s.pixelResponder.set(_ ->
                    batchPixelsJson(
                            cleanPixel0,
                            pixelJson(
                                    320,
                                    180,
                                    false,
                                    3,
                                    1,
                                    85.0,
                                    12,
                                    0.30,
                                    0.50,
                                    0.25,
                                    "minecraft:oak_leaves")));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"clipmapLod\":{\"max\":1}}]"),
                    "broadcast clipmapLod");

            // Out-of-range index (both >= size and < 0)
            s.pixelResponder.set(_ -> batchPixelsJson(cleanPixel0, cleanPixel1));
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":2,\"isSky\":{\"eq\":false}}]"),
                    "out-of-range high index");
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    xrayAssertSpec("[{\"index\":-1,\"isSky\":{\"eq\":false}}]"),
                    "negative index");

            // Unknown assert key must fail with "unknownAssert("
            CliResult unknownRes =
                    runScenarioJson(
                            tempDir,
                            s.port(),
                            xrayAssertSpec("[{\"index\":0,\"bogusPixelKey\":{\"eq\":1}}]"));
            assertTrue(unknownRes.rc() != 0, "Unknown xray-batch assert key must fail");
            assertTrue(
                    unknownRes.stdout().contains("unknownAssert("),
                    "Unknown xray-batch assert key must emit 'unknownAssert(': "
                            + unknownRes.stdout());
        }
    }

    // -------------------------------------------------------------------------
    // 4. snapshot-status + assert-status (0-ms zoom scenario + fault matrix)
    // -------------------------------------------------------------------------

    @Test
    void snapshotStatusAndAssertStatusCoverZoomScenarioAndFaultInjection(@TempDir Path tempDir)
            throws Exception {
        try (MockServer s = new MockServer()) {
            // End-to-end 0-ms zoom scenario:
            // snapshot-status -> pose(zoomFactor=10) -> assert-status(lodFocalGain min 5.0,
            // arenaPaused eq false, uploadCount maxDelta 0)
            s.resetStatus();
            s.uploadCount.set(100);
            s.lodFocalGain.set(1.0);
            s.zoomGainOnZoomPose.set(8.5);

            String zoomScenario =
                    """
                    {
                      "name": "zoom_focal_gain_zero_upload",
                      "steps": [
                        {"id": "snap", "action": "snapshot-status"},
                        {"id": "zoom", "action": "pose", "x": 10, "y": 80, "z": 20, "yaw": 0, "pitch": 0, "zoomFactor": 10.0, "settle": "none"},
                        {
                          "id": "verify",
                          "action": "assert-status",
                          "rules": [
                            {"field": "lodFocalGain", "min": 5.0},
                            {"field": "arenaPaused", "eq": false},
                            {"field": "uploadCount", "maxDelta": 0},
                            {"field": "worldPreset", "eq": "terrain"},
                            {"field": "renderDistance", "eq": 12},
                            {"field": "generalPoolUtilPct", "max": 80}
                          ]
                        }
                      ]
                    }
                    """;
            CliResult cleanZoom = runScenarioJson(tempDir, s.port(), zoomScenario);
            assertEquals(
                    0,
                    cleanZoom.rc(),
                    "Clean 0-ms zoom status scenario must pass; out=" + cleanZoom.stdout());

            // maxDelta without explicit snapshot-status uses scenario-start baseline
            s.resetStatus();
            s.uploadCount.set(50);
            String noSnapClean =
                    """
                    {
                      "name": "assert_status_default_baseline",
                      "steps": [
                        {"id": "verify", "action": "assert-status", "rules": [{"field": "uploadCount", "maxDelta": 0}]}
                      ]
                    }
                    """;
            assertEquals(
                    0,
                    runScenarioJson(tempDir, s.port(), noSnapClean).rc(),
                    "assert-status maxDelta without prior snapshot-status should compare against scenario start");

            // Fault 1: eq boolean failure
            s.resetStatus();
            s.arenaPaused.set(true);
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    statusRuleSpec("{\"field\":\"arenaPaused\",\"eq\":false}"),
                    "eq bool");

            // Fault 2: eq string failure
            s.resetStatus();
            s.worldPreset.set("nether");
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    statusRuleSpec("{\"field\":\"worldPreset\",\"eq\":\"terrain\"}"),
                    "eq string");

            // Fault 3: eq number failure
            s.resetStatus();
            s.renderDistance.set(16);
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    statusRuleSpec("{\"field\":\"renderDistance\",\"eq\":12}"),
                    "eq number");

            // Fault 4: min failure
            s.resetStatus();
            s.lodFocalGain.set(1.0);
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    statusRuleSpec("{\"field\":\"lodFocalGain\",\"min\":5.0}"),
                    "min");

            // Fault 5: max failure
            s.resetStatus();
            s.generalPoolUtilPct.set(92);
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    statusRuleSpec("{\"field\":\"generalPoolUtilPct\",\"max\":80}"),
                    "max");

            // Fault 6: maxDelta failure against latest snapshot-status
            s.resetStatus();
            s.uploadCount.set(100);
            s.uploadIncrementOnPose.set(3);
            String deltaFailSpec =
                    """
                    {
                      "name": "assert_status_delta_fail",
                      "steps": [
                        {"id": "snap", "action": "snapshot-status"},
                        {"id": "move", "action": "pose", "x": 10, "y": 80, "z": 20, "yaw": 0, "pitch": 0, "settle": "none"},
                        {"id": "verify", "action": "assert-status", "rules": [{"field": "uploadCount", "maxDelta": 0}]}
                      ]
                    }
                    """;
            assertScenarioFails(tempDir, s.port(), deltaFailSpec, "maxDelta");

            // Fault 7: missing field failure
            s.resetStatus();
            assertScenarioFails(
                    tempDir,
                    s.port(),
                    statusRuleSpec("{\"field\":\"nonExistentStatusMetric\",\"min\":1}"),
                    "missing field");

            // Fault 8: unknown operator must fail with "unknownAssert("
            s.resetStatus();
            CliResult unknownOp =
                    runScenarioJson(
                            tempDir,
                            s.port(),
                            statusRuleSpec("{\"field\":\"lodFocalGain\",\"bogusOp\":5.0}"));
            assertTrue(unknownOp.rc() != 0, "Unknown assert-status operator must fail");
            assertTrue(
                    unknownOp.stdout().contains("unknownAssert("),
                    "Unknown assert-status operator must emit 'unknownAssert(': "
                            + unknownOp.stdout());
        }
    }

    // -------------------------------------------------------------------------
    // 5. Strict edge-case hardening (vacuous rules, missing fields, malformed operands & CLI)
    // -------------------------------------------------------------------------

    @Test
    void rejectsVacuousRulesMissingPixelFieldsMalformedOperandsAndBadCliZoom(@TempDir Path tempDir)
            throws Exception {
        try (MockServer s = new MockServer()) {
            String cleanPixel =
                    pixelJson(
                            640,
                            360,
                            false,
                            0,
                            0,
                            72.5,
                            15,
                            0.40,
                            0.60,
                            0.20,
                            "minecraft:grass_block");
            s.pixelResponder.set(_ -> batchPixelsJson(cleanPixel, cleanPixel));

            // 1. Vacuous assert-status rule (field only, no eq/min/max/maxDelta) must fail loudly
            CliResult vacuousStatus =
                    runScenarioJson(
                            tempDir, s.port(), statusRuleSpec("{\"field\":\"lodFocalGain\"}"));
            assertTrue(vacuousStatus.rc() != 0, "Vacuous assert-status rule must fail");
            assertTrue(
                    vacuousStatus.stdout().contains("emptyStatusRule(lodFocalGain)"),
                    vacuousStatus.stdout());

            // 2. Vacuous xray-batch assert rules (index-only, empty object, empty numeric spec)
            // must fail loudly
            CliResult idxOnly =
                    runScenarioJson(tempDir, s.port(), xrayAssertSpec("[{\"index\":0}]"));
            assertTrue(
                    idxOnly.rc() != 0 && idxOnly.stdout().contains("emptyXrayAssert(0)"),
                    idxOnly.stdout());

            CliResult emptyObj = runScenarioJson(tempDir, s.port(), xrayAssertSpec("[{}]"));
            assertTrue(
                    emptyObj.rc() != 0 && emptyObj.stdout().contains("emptyXrayAssert(0)"),
                    emptyObj.stdout());

            CliResult emptyNum =
                    runScenarioJson(
                            tempDir, s.port(), xrayAssertSpec("[{\"index\":0,\"clipmapLod\":{}}]"));
            assertTrue(
                    emptyNum.rc() != 0 && emptyNum.stdout().contains("emptyNumericAssert("),
                    emptyNum.stdout());

            // 3. Missing pixel fields (including isSky!) must fail loudly with missingField(...)
            s.pixelResponder.set(
                    _ -> batchPixelsJson("{\"ok\":true,\"gpu\":{\"ok\":true}}", cleanPixel));
            for (String ruleJson :
                    List.of(
                            "[{\"index\":0,\"isSky\":{\"eq\":false}}]",
                            "[{\"index\":0,\"clipmapLod\":{\"eq\":0}}]",
                            "[{\"index\":0,\"clipmapLod\":0}]",
                            "[{\"index\":0,\"streamType\":{\"eq\":0}}]",
                            "[{\"index\":0,\"worldY\":{\"min\":0.0}}]",
                            "[{\"index\":0,\"skyLight\":{\"min\":0}}]",
                            "[{\"index\":0,\"luma\":{\"min\":0.0}}]",
                            "[{\"index\":0,\"blockContains\":\"grass\"}]")) {
                CliResult res = runScenarioJson(tempDir, s.port(), xrayAssertSpec(ruleJson));
                assertTrue(res.rc() != 0, "Missing pixel field must fail for " + ruleJson);
                assertTrue(
                        res.stdout().contains("missingField("),
                        "Expected missingField( for " + ruleJson + ", got: " + res.stdout());
            }

            // 4. Null / non-numeric operands in status rules & xray numeric specs must fail loudly
            // (no NPE / no silent pass)
            s.pixelResponder.set(_ -> batchPixelsJson(cleanPixel, cleanPixel));
            for (String badStatusRule :
                    List.of(
                            "{\"field\":\"lodFocalGain\",\"min\":null}",
                            "{\"field\":\"lodFocalGain\",\"min\":\"bad\"}",
                            "{\"field\":\"lodFocalGain\",\"max\":null}",
                            "{\"field\":\"uploadCount\",\"maxDelta\":null}",
                            "{\"field\":\"arenaPaused\",\"eq\":null}")) {
                CliResult res = runScenarioJson(tempDir, s.port(), statusRuleSpec(badStatusRule));
                assertTrue(res.rc() != 0, "Malformed status operand must fail: " + badStatusRule);
                assertTrue(
                        res.stdout().contains("invalidAssert("),
                        "Expected invalidAssert( for " + badStatusRule + ", got: " + res.stdout());
            }
            for (String badXrayRule :
                    List.of(
                            "[{\"index\":0,\"clipmapLod\":{\"min\":null}}]",
                            "[{\"index\":0,\"clipmapLod\":{\"max\":\"bad\"}}]",
                            "[{\"index\":0,\"clipmapLod\":{\"eq\":null}}]",
                            "[{\"index\":1.5,\"isSky\":false}]",
                            "[{\"index\":\"0\",\"isSky\":false}]",
                            "[{\"index\":0,\"blockContains\":\"\"}]")) {
                CliResult res = runScenarioJson(tempDir, s.port(), xrayAssertSpec(badXrayRule));
                assertTrue(res.rc() != 0, "Malformed xray operand must fail: " + badXrayRule);
                assertTrue(
                        res.stdout().contains("invalidAssert("),
                        "Expected invalidAssert( for " + badXrayRule + ", got: " + res.stdout());
            }

            // 5. Malformed asserts / rules containers (non-list, empty list, non-object item) must
            // fail cleanly
            CliResult objAsserts =
                    runScenarioJson(
                            tempDir,
                            s.port(),
                            "{\"name\":\"bad_a\",\"steps\":[{\"id\":\"xr\",\"action\":\"xray-batch\","
                                    + "\"pixels\":[[640,360]],\"asserts\":{\"isSky\":false}}]}");
            assertTrue(
                    objAsserts.rc() != 0 && objAsserts.stdout().contains("invalidXrayAsserts"),
                    objAsserts.stdout());

            CliResult emptyAsserts = runScenarioJson(tempDir, s.port(), xrayAssertSpec("[]"));
            assertTrue(
                    emptyAsserts.rc() != 0 && emptyAsserts.stdout().contains("emptyXrayAsserts"),
                    emptyAsserts.stdout());

            CliResult nonObjAssertItem =
                    runScenarioJson(tempDir, s.port(), xrayAssertSpec("[\"not-an-object\"]"));
            assertTrue(
                    nonObjAssertItem.rc() != 0
                            && nonObjAssertItem.stdout().contains("invalidXrayAssert(0)"),
                    nonObjAssertItem.stdout());

            CliResult objRules =
                    runScenarioJson(
                            tempDir,
                            s.port(),
                            "{\"name\":\"bad_r\",\"steps\":[{\"id\":\"st\",\"action\":\"assert-status\","
                                    + "\"rules\":{\"field\":\"arenaPaused\",\"eq\":false}}]}");
            assertTrue(
                    objRules.rc() != 0 && objRules.stdout().contains("invalidStatusRules"),
                    objRules.stdout());

            // 6. CLI goto --zoom validation & --help documentation
            CliResult missingZoom =
                    runCli(tempDir, s.port(), "goto", "10", "80", "20", "0", "0", "--zoom");
            assertEquals(2, missingZoom.rc(), "Dangling --zoom must exit 2");

            CliResult zeroZoom =
                    runCli(tempDir, s.port(), "goto", "10", "80", "20", "0", "0", "--zoom", "0");
            assertEquals(2, zeroZoom.rc(), "Non-positive --zoom 0 must exit 2");

            CliResult negZoom =
                    runCli(tempDir, s.port(), "goto", "10", "80", "20", "0", "0", "--zoom", "-3");
            assertEquals(2, negZoom.rc(), "Negative --zoom must exit 2");

            CliResult helpRes = runCli(tempDir, s.port(), "--help");
            assertEquals(0, helpRes.rc());
            assertTrue(
                    helpRes.stdout().contains("--zoom 1..20"),
                    "Help must document goto --zoom: " + helpRes.stdout());
            assertTrue(
                    helpRes.stdout().contains("frame-audit")
                            && helpRes.stdout().contains("--strict360"),
                    "Help must document frame-audit --strict360: " + helpRes.stdout());
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Mock Server
    // -------------------------------------------------------------------------

    private record CliResult(int rc, String stdout, String stderr) {}

    private static void assertScenarioFails(Path tempDir, int port, String jsonSpec, String label)
            throws Exception {
        CliResult res = runScenarioJson(tempDir, port, jsonSpec);
        assertTrue(
                res.rc() != 0,
                "Expected scenario failure for [" + label + "]; out=" + res.stdout());
    }

    private static CliResult runScenarioJson(Path tempDir, int port, String jsonSpec)
            throws Exception {
        Path specFile = tempDir.resolve("decl_scenario_" + System.nanoTime() + ".json");
        Files.writeString(specFile, jsonSpec, StandardCharsets.UTF_8);
        return runCli(tempDir, port, "run-scenario", specFile.toString());
    }

    private static CliResult runCli(Path tempDir, int port, String... subArgs) throws Exception {
        List<String> argv =
                new ArrayList<>(
                        List.of(
                                "--repo-root", repoRoot.toString(),
                                "--instance-file",
                                        tempDir.resolve("nonexistent-instance.json").toString(),
                                "--port", Integer.toString(port)));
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

    private static String xrayAssertSpec(String assertsJsonArray) {
        return "{\"name\":\"xray_fault\",\"steps\":[{\"id\":\"xr\",\"action\":\"xray-batch\","
                + "\"pixels\":[[640,360],[320,180]],\"asserts\":"
                + assertsJsonArray
                + "}]}";
    }

    private static String statusRuleSpec(String ruleJsonObj) {
        return "{\"name\":\"status_fault\",\"steps\":[{\"id\":\"st\",\"action\":\"assert-status\","
                + "\"rules\":["
                + ruleJsonObj
                + "]}]}";
    }

    private static String batchPixelsJson(String... items) {
        return "{\"ok\":true,\"results\":[" + String.join(",", items) + "]}";
    }

    private static String pixelJson(
            int px,
            int py,
            boolean isSky,
            int clipmapLod,
            int streamType,
            double worldY,
            int skyLight,
            double r,
            double g,
            double b,
            String blockState) {
        return String.format(
                Locale.ROOT,
                "{\"ok\":true,\"pixelX\":%d,\"pixelY\":%d,\"viewportWidth\":1280,\"viewportHeight\":720,"
                        + "\"gpu\":{\"ok\":true,\"isSky\":%s,\"streamType\":%d,\"worldX\":10.5,\"worldY\":%.2f,\"worldZ\":20.5,"
                        + "\"skyLight\":%d,\"lodProbe\":{\"clipmapLod\":%d},"
                        + "\"stageColors\":{\"4_after_translucent\":[%.3f,%.3f,%.3f,1.0]}},"
                        + "\"cpuRaycast\":{\"kind\":\"BLOCK\",\"blockState\":\"%s\"}}",
                px,
                py,
                isSky,
                streamType,
                worldY,
                skyLight,
                clipmapLod,
                r,
                g,
                b,
                blockState);
    }

    private static Object parseJson(String raw) {
        try {
            return miniJsonParse.invoke(null, raw);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new AssertionError("MiniJson.parse failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        assertInstanceOf(Map.class, o, "Expected JSON object, got: " + o);
        return (Map<String, Object>) o;
    }

    private static Number num(Object o) {
        assertInstanceOf(Number.class, o, "Expected JSON number, got: " + o);
        return (Number) o;
    }

    private static final String GREEN_AUDIT_JSON =
            "{"
                    + "\"ok\":true,\"passed\":true,\"viewportWidth\":1280,\"viewportHeight\":720,"
                    + "\"terrainPixelCount\":120000,\"skyPixelCount\":801600,\"medianTerrainLuma\":0.42,"
                    + "\"insideRdMacroPixelCount\":0,\"blackSectionCount\":0,"
                    + "\"interiorSkyHolePixelCount\":0,\"seamMoatSkyPixelCount\":0,\"pinholeSkyPixelCount\":0,"
                    + "\"transitionBand\":{\"missingColumns\":0,\"insideRdVramMacroColumns\":0,\"defects\":[]},"
                    + "\"lodIntegrity\":{\"maxAllowedLod\":1,\"disallowedLodSlotCount\":0,\"disallowedLodPixelCount\":0,"
                    + "\"outsideRdStaleLod0SlotCount\":0,\"outsideRdStaleLod0PixelCount\":0,"
                    + "\"mixedLodColumnCount\":0,\"lodRingMismatchSlotCount\":0,\"insideRdEvictedSectionCount\":0}}";

    private static final class MockServer implements AutoCloseable {
        private final HttpServer server;
        private final Map<String, List<String>> recorded = new ConcurrentHashMap<>();

        final AtomicReference<Function<String, String>> pixelResponder =
                new AtomicReference<>(_ -> "{\"ok\":true,\"results\":[]}");
        final AtomicBoolean arenaPaused = new AtomicBoolean(false);
        final AtomicInteger renderDistance = new AtomicInteger(12);
        final AtomicInteger generalPoolUtilPct = new AtomicInteger(55);
        final AtomicInteger uploadCount = new AtomicInteger(100);
        final AtomicInteger uploadIncrementOnPose = new AtomicInteger(0);
        final AtomicReference<Double> lodFocalGain = new AtomicReference<>(1.0);
        final AtomicReference<Double> zoomGainOnZoomPose = new AtomicReference<>(1.0);
        final AtomicReference<String> worldPreset = new AtomicReference<>("terrain");

        MockServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/status",
                    ex -> {
                        drain(ex);
                        reply(ex, 200, buildStatusJson());
                    });
            server.createContext(
                    "/api/automation/pose",
                    ex -> {
                        String body = drain(ex);
                        record("/api/automation/pose", body);
                        if (body.contains("\"zoomFactor\"")) {
                            lodFocalGain.set(zoomGainOnZoomPose.get());
                        }
                        int inc = uploadIncrementOnPose.get();
                        if (inc != 0) {
                            uploadCount.addAndGet(inc);
                        }
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/inspect/frame-audit",
                    ex -> {
                        String body = drain(ex);
                        record("/api/inspect/frame-audit", body);
                        reply(ex, 200, GREEN_AUDIT_JSON);
                    });
            server.createContext(
                    "/api/inspect/pixel",
                    ex -> {
                        String body = drain(ex);
                        record("/api/inspect/pixel", body);
                        reply(ex, 200, pixelResponder.get().apply(body));
                    });
            server.createContext(
                    "/api/automation/await-steady",
                    ex -> {
                        drain(ex);
                        reply(ex, 200, "{\"ok\":true,\"steadyFrames\":4}");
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

        void resetStatus() {
            clearRecorded();
            arenaPaused.set(false);
            renderDistance.set(12);
            generalPoolUtilPct.set(55);
            uploadCount.set(100);
            uploadIncrementOnPose.set(0);
            lodFocalGain.set(1.0);
            zoomGainOnZoomPose.set(1.0);
            worldPreset.set("terrain");
        }

        private String buildStatusJson() {
            return String.format(
                    Locale.ROOT,
                    "{\"ok\":true,\"worldLoaded\":true,\"ready\":true,\"windowIconified\":false,"
                            + "\"viewportWidth\":1280,\"viewportHeight\":720,"
                            + "\"renderDistance\":%d,\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0,"
                            + "\"vanillaChunksCompiling\":0,\"steadyFrames\":5,"
                            + "\"arenaPaused\":%s,\"generalPoolUtilPct\":%d,\"uploadCount\":%d,"
                            + "\"lodFocalGain\":%.3f,\"worldPreset\":\"%s\","
                            + "\"pausedAdmissionRejectCount\":0,\"lod0PressureEvictionCount\":0,"
                            + "\"uploadFailedCount\":0,\"vvlVoxelCErrorCount\":0,"
                            + "\"camX\":10.0,\"camY\":80.0,\"camZ\":20.0}",
                    renderDistance.get(),
                    arenaPaused.get(),
                    generalPoolUtilPct.get(),
                    uploadCount.get(),
                    lodFocalGain.get(),
                    worldPreset.get());
        }

        private void record(String path, String body) {
            recorded.computeIfAbsent(path, _ -> new CopyOnWriteArrayList<>()).add(body);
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
}
