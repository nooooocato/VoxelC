package dev.voxelc.debug.fabric.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.voxelc.adapter.render.RetainedLod0HandoffTracker;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.xray.FrameVramAuditAnalyzer;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end wire contract tests proving 100% schema parity between the in-client audit serializer
 * ({@link FrameVramAuditAnalyzer} -&gt; {@link ClientFrameVramAuditService} {@code formatJson}) and
 * the CLI parsers ({@code ProbeCommand.isWatertightAuditClean} + {@code ScenarioRunnerCommand})
 * with zero mocked or hand-typed audit JSON payloads.
 */
final class FrameAuditJsonContractTest {

    private static final int WIDTH = 64;
    private static final int HEIGHT = 64;
    private static final int SLOT_CAP = 16;
    private static final int VANILLA_RD_CHUNKS = 8;
    private static final double R0_XZ_BLOCKS = 144.0;
    private static final double CAM_X = 8.0;
    private static final double CAM_Y = 56.0;
    private static final double CAM_Z = 8.0;
    private static final float[] RING_RADII = {144.0f, 400.0f, 800.0f, 1600.0f};
    private static final int MIN_TERRAIN_PX = 100;

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Method formatJsonMethod;
    private static Method cliRunMethod;
    private static Method isWatertightAuditCleanMethod;

    @BeforeAll
    static void compileCliAndReflectSeam() throws Exception {
        formatJsonMethod =
                ClientFrameVramAuditService.class.getDeclaredMethod(
                        "formatJson", FrameVramAuditAnalyzer.AuditReport.class, List.class);
        formatJsonMethod.setAccessible(true);

        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Could not locate repository root");

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac must be available");
        Path toolsDir = repoRoot.resolve("tools").toAbsolutePath();
        ByteArrayOutputStream compilerErr = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        compilerErr,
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
                        toolsDir.resolve("ScenarioRunnerCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java (including CliSupport.java) must compile cleanly:\n"
                        + compilerErr.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        FrameAuditJsonContractTest.class.getClassLoader());
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

        Class<?> probeClass = Class.forName("ProbeCommand", true, toolLoader);
        isWatertightAuditCleanMethod =
                probeClass.getDeclaredMethod(
                        "isWatertightAuditClean", String.class, int.class, boolean.class);
        isWatertightAuditCleanMethod.setAccessible(true);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    void cleanSunlitFramePassesServerSerializerProbeAndScenarioRunner(@TempDir Path tempDir)
            throws Exception {
        FrameVramAuditAnalyzer.AuditReport report = new AuditFixture().analyze();
        assertTrue(report.passed(), "Baseline clean frame must pass FrameVramAuditAnalyzer");

        String json = formatAuditJson(report, List.of());
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        assertTrue(root.get("ok").getAsBoolean());
        assertTrue(root.get("passed").getAsBoolean());
        assertEquals(0, root.get("interiorSkyHolePixelCount").getAsInt());
        assertEquals(0, root.get("seamMoatSkyPixelCount").getAsInt());
        assertEquals(0, root.get("insideRdMacroPixelCount").getAsInt());
        assertEquals(0, root.get("blackSectionCount").getAsInt());

        JsonObject tb = root.getAsJsonObject("transitionBand");
        assertNotNull(tb, "transitionBand must be present");
        assertEquals(0, tb.get("missingColumns").getAsInt());
        assertEquals(0, tb.get("zeroLightSurfaceSections").getAsInt());
        assertEquals(0, tb.get("unlitLiveColumns").getAsInt());
        assertEquals(0, tb.get("insideRdVramMacroColumns").getAsInt());
        assertTrue(tb.getAsJsonArray("defects").isEmpty());

        JsonObject tr = root.getAsJsonObject("translucent");
        assertNotNull(tr, "translucent must be present");
        assertEquals(0, tr.get("vramTranslucentSections").getAsInt());
        assertEquals(0, tr.get("submittedTranslucentSections").getAsInt());
        assertEquals(0, tr.get("pixelsModifiedByTranslucent").getAsInt());

        JsonObject li = root.getAsJsonObject("lodIntegrity");
        assertNotNull(li, "lodIntegrity must be present");
        assertEquals(1, li.get("maxAllowedLod").getAsInt());
        assertEquals(0, li.get("disallowedLodSlotCount").getAsInt());
        assertEquals(0, li.get("disallowedLodPixelCount").getAsInt());
        assertEquals(0, li.get("outsideRdStaleLod0SlotCount").getAsInt());
        assertEquals(0, li.get("outsideRdStaleLod0PixelCount").getAsInt());
        assertEquals(0, li.get("retainedUnbakedHandoffLod0SlotCount").getAsInt());
        assertEquals(0, li.get("mixedLodColumnCount").getAsInt());
        assertEquals(0, li.get("lodRingMismatchSlotCount").getAsInt());
        assertEquals(0, li.get("insideRdEvictedSectionCount").getAsInt());

        assertTrue(
                invokeIsWatertightAuditClean(json, MIN_TERRAIN_PX, true),
                "ProbeCommand.isWatertightAuditClean must accept clean serialized frame-audit JSON");

        ScenarioRunOutcome scenario = runScenarioWithAuditJson(tempDir, json);
        assertEquals(
                0,
                scenario.exitCode(),
                "run-scenario must exit 0 for clean audit; stdout="
                        + scenario.stdout()
                        + " stderr="
                        + scenario.stderr());
        assertTrue(scenario.passed(), "Scenario report must record passed=true");
        assertTrue(
                scenario.failures().isEmpty(),
                "Expected zero failures, got " + scenario.failures());
    }

    @Test
    void retainedHandoffParityMatchesMovingUnloadLagUpToRdPlusSixAndRejectsStrictViolations() {
        int rd = 8;
        int maxMargin = RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS;
        // Active-flight C2ME liveLoaded server-unload-lag window covers RD+3..RD+maxMargin and
        // strictly rejects beyond.
        assertTrue(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, true, false, false, true, rd + 4, rd));
        assertTrue(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, true, false, false, true, rd + 5, rd));
        assertTrue(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, true, false, false, true, rd + maxMargin, rd));
        assertFalse(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, true, false, false, true, rd + maxMargin + 1, rd),
                "Active-flight liveLoaded beyond RD+MAX_RETAIN_MARGIN_CHUNKS must strictly fail");
        // Settled (activeFlightHandoff=false) and stationary liveLoaded strictly reject.
        assertFalse(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        false, true, false, false, true, rd + 3, rd),
                "Settled audit must never exempt stale L0");
        assertFalse(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, true, false, false, false, rd + 3, rd),
                "Stationary liveLoaded outside RD+2 must not be exempted");
        // Untracked unloaded (!liveLoaded && !isRetainedColumn) strictly rejects even during active
        // flight.
        assertFalse(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, false, false, false, true, rd + 4, rd),
                "Untracked unloaded column must strictly fail");
        // Tracked unloaded column: unbaked up to RD+maxMargin, baked warm moving up to
        // RD+warmMargin only.
        int warmMargin = RetainedLod0HandoffTracker.MOVING_WARM_RETAIN_MARGIN_CHUNKS;
        assertTrue(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, false, true, false, true, rd + maxMargin, rd));
        assertFalse(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, false, true, false, true, rd + maxMargin + 1, rd));
        assertTrue(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, false, true, true, true, rd + warmMargin, rd));
        assertFalse(
                ClientFrameVramAuditService.isRetainedForUnbakedHandoff(
                        true, false, true, true, true, rd + warmMargin + 1, rd));
    }

    @Test
    void fault1EnclosedInteriorSkyHoleFailsBothProbeAndScenario(@TempDir Path tempDir)
            throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.paintRect(24, 34, 31, 41, 0, 130, 180, 240);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(64, report.interiorSkyHolePixelCount());
        assertEquals(0, report.seamMoatSkyPixelCount());
        assertTrue(report.lodIntegrity().isClean());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "holes=");
    }

    @Test
    void fault2FullWidthSeamMoatFailsBothProbeAndScenario(@TempDir Path tempDir) throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.paintRect(0, 22, WIDTH - 1, 24, 0, 130, 180, 240);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(192, report.seamMoatSkyPixelCount());
        assertEquals(0, report.interiorSkyHolePixelCount());
        assertTrue(report.lodIntegrity().isClean());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "moats=");
    }

    @Test
    void fault3InsideRdMacroContaminationFailsBothProbeAndScenario(@TempDir Path tempDir)
            throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.addSlot(
                3,
                3,
                3,
                0,
                8,
                1,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);
        fx.paintRect(8, 32, 15, 39, 3, 80, 140, 200);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(64, report.insideRdMacroPixelCount());
        assertEquals(0, report.interiorSkyHolePixelCount());
        assertEquals(0, report.seamMoatSkyPixelCount());
        assertTrue(report.lodIntegrity().isClean());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "insideRdMacroPx=");
    }

    @Test
    void fault4PitchBlackSunlitSectionFailsBothProbeAndScenario(@TempDir Path tempDir)
            throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.addSlot(
                3,
                10,
                3,
                0,
                8,
                1,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0x00);
        fx.paintRect(16, 12, 23, 19, 3, 1, 1, 1);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(1, report.blackSectionCount());
        assertEquals(3, report.blackSections().getFirst().ownerSlot());
        assertTrue(report.lodIntegrity().isClean());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "blackSections=");
    }

    @Test
    void fault5MissingTransitionBandColumnFailsScenarioAndAttachesResidencyDebug(
            @TempDir Path tempDir) throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.columns.add(new FrameVramAuditAnalyzer.ColumnAuditInfo(6, 0, 3, true, true, false, 0));

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(1, report.transitionBand().missingColumns());
        assertEquals(1, report.transitionBand().defects().size());
        assertTrue(report.lodIntegrity().isClean());

        String expectedDebug =
                "state=DIRTY flags=0x3 hasGpu=false gpuSlot=-1 lod=0 waitLight=false skyZero=false";
        String json = formatAuditJson(report, List.of(expectedDebug));
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray defects = root.getAsJsonObject("transitionBand").getAsJsonArray("defects");
        assertEquals(1, defects.size());
        assertEquals(
                expectedDebug,
                defects.get(0).getAsJsonObject().get("residencyDebug").getAsString(),
                "formatJson must attach defectDetails into transitionBand.defects[0].residencyDebug");

        ScenarioRunOutcome scenario = runScenarioWithAuditJson(tempDir, json);
        assertEquals(
                1, scenario.exitCode(), "ScenarioRunnerCommand must fail on missingColumns > 0");
        assertFalse(scenario.passed());
        assertTrue(
                scenario.hasFailureContaining("missingColumns="),
                "Expected missingColumns= failure, got " + scenario.failures());
    }

    @Test
    void fault6DisallowedLod2UnderMaxAllowedLod1FailsBothProbeAndScenario(@TempDir Path tempDir)
            throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.maxAllowedLod = 1;
        fx.addSlot(
                3,
                12,
                3,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);
        fx.paintRect(16, 12, 23, 19, 3, 80, 140, 200);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(1, report.lodIntegrity().disallowedLodSlotCount());
        assertEquals(64, report.lodIntegrity().disallowedLodPixelCount());
        assertEquals(0, report.lodIntegrity().lodRingMismatchSlotCount());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "disallowedLod");
    }

    @Test
    void fault7StaleLod0OutsideRdFailsBothProbeAndScenario(@TempDir Path tempDir) throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.addSlot(3, 13, 3, 0, 8, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        fx.paintRect(16, 32, 23, 39, 3, 70, 150, 210);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(1, report.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertEquals(64, report.lodIntegrity().outsideRdStaleLod0PixelCount());
        assertEquals(0, report.lodIntegrity().disallowedLodSlotCount());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "outsideRdStaleLod0");
    }

    @Test
    void fault8SameColumnMixedMacroLodPatchworkFailsBothProbeAndScenario(@TempDir Path tempDir)
            throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.maxAllowedLod = 2;
        // sx=25 sits at dist=400m (inside hysteresis overlap [R1-48=352m, R1+48=448m]) -> pure
        // mixed-column fault.
        fx.addSlot(
                3,
                25,
                3,
                0,
                8,
                1,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);
        fx.addSlot(
                4,
                25,
                4,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(1, report.lodIntegrity().mixedLodColumnCount());
        assertEquals(0, report.lodIntegrity().lodRingMismatchSlotCount());
        assertEquals(0, report.lodIntegrity().disallowedLodSlotCount());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "lodPatchwork");
    }

    @Test
    void fault9StuckRingMismatchMacroLodPast48mHysteresisFailsBothProbeAndScenario(
            @TempDir Path tempDir) throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.maxAllowedLod = 2;
        // sx=12 sits at dist=192m < R1(400m) - 48m = 352m -> stuck non-upgraded LOD 2 ring
        // mismatch.
        fx.addSlot(
                3,
                12,
                3,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(1, report.lodIntegrity().lodRingMismatchSlotCount());
        assertEquals(0, report.lodIntegrity().mixedLodColumnCount());
        assertEquals(0, report.lodIntegrity().disallowedLodSlotCount());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "lodPatchwork");
    }

    @Test
    void fault10LiveInsideRdEvictedSectionsFailBothProbeAndScenarioEvenWithZeroSkyHoles(
            @TempDir Path tempDir) throws Exception {
        AuditFixture fx = new AuditFixture();
        fx.columns.set(0, new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true, 2));

        FrameVramAuditAnalyzer.AuditReport report = fx.analyze();
        assertFalse(report.passed());
        assertEquals(0, report.interiorSkyHolePixelCount());
        assertEquals(0, report.seamMoatSkyPixelCount());
        assertEquals(0, report.transitionBand().missingColumns());
        assertEquals(2, report.lodIntegrity().insideRdEvictedSectionCount());

        assertBothFailWithFailureToken(tempDir, report, List.of(), "insideRdEvictedSections");
    }

    private static void assertBothFailWithFailureToken(
            Path tempDir,
            FrameVramAuditAnalyzer.AuditReport report,
            List<String> defectDetails,
            String expectedFailureToken)
            throws Exception {
        String json = formatAuditJson(report, defectDetails);
        assertFalse(
                invokeIsWatertightAuditClean(json, MIN_TERRAIN_PX, true),
                "ProbeCommand.isWatertightAuditClean must reject JSON for token '"
                        + expectedFailureToken
                        + "': "
                        + json);

        ScenarioRunOutcome scenario = runScenarioWithAuditJson(tempDir, json);
        assertEquals(
                1,
                scenario.exitCode(),
                "run-scenario must return exit 1 for token '"
                        + expectedFailureToken
                        + "'; stdout="
                        + scenario.stdout());
        assertFalse(scenario.passed(), "Scenario report must record passed=false");
        assertTrue(
                scenario.hasFailureContaining(expectedFailureToken),
                "Expected failure containing '"
                        + expectedFailureToken
                        + "' but got "
                        + scenario.failures());
    }

    private static String formatAuditJson(
            FrameVramAuditAnalyzer.AuditReport report, List<String> defectDetails)
            throws Exception {
        return (String) formatJsonMethod.invoke(null, report, defectDetails);
    }

    private static boolean invokeIsWatertightAuditClean(
            String auditJson, int minTerrainPx, boolean checkBlackSections) throws Exception {
        return (boolean)
                isWatertightAuditCleanMethod.invoke(
                        null, auditJson, minTerrainPx, checkBlackSections);
    }

    private record ScenarioRunOutcome(
            int exitCode, boolean passed, List<String> failures, String stdout, String stderr) {
        boolean hasFailureContaining(String token) {
            return failures.stream().anyMatch(f -> f.contains(token));
        }
    }

    private static ScenarioRunOutcome runScenarioWithAuditJson(Path tempDir, String auditJson)
            throws Exception {
        Path scenarioFile = tempDir.resolve("frame_audit_contract.json");
        Files.writeString(
                scenarioFile,
                """
                {
                  "name": "frame_audit_contract",
                  "defaults": { "failFast": true, "exportReproOnFail": false },
                  "steps": [
                    {
                      "id": "audit",
                      "action": "frame-audit",
                      "label": "contract_audit",
                      "settle": "none",
                      "minTerrainPixels": 100,
                      "checks": [
                        "zeroHoles",
                        "zeroInsideRdMacro",
                        "zeroBlackSections",
                        "zeroMissingColumns",
                        "maxActiveLod",
                        "zeroStaleLod0",
                        "zeroMixedLod",
                        "zeroInsideRdEvicted"
                      ]
                    }
                  ]
                }
                """,
                StandardCharsets.UTF_8);

        String statusJson =
                """
                {"ok":true,"camX":8.0,"camY":56.0,"camZ":8.0,"viewportWidth":64,"viewportHeight":64,\
                "renderDistance":8,"vvlVoxelCErrorCount":0,"lod0PressureEvictionCount":0,\
                "pausedAdmissionRejectCount":0,"uploadFailedCount":0,"arenaPaused":false}\
                """;

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/automation/status", ex -> replyJson(ex, statusJson));
        server.createContext("/api/inspect/frame-audit", ex -> replyJson(ex, auditJson));
        server.start();
        try {
            int port = server.getAddress().getPort();
            Path missingInstance = tempDir.resolve("nonexistent-instance.json");
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            int rc =
                    (int)
                            cliRunMethod.invoke(
                                    null,
                                    new String[] {
                                        "--port",
                                        Integer.toString(port),
                                        "--instance-file",
                                        missingInstance.toString(),
                                        "--repo-root",
                                        repoRoot.toString(),
                                        "run-scenario",
                                        scenarioFile.toString()
                                    },
                                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                    new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            String stdout = outBuf.toString(StandardCharsets.UTF_8).trim();
            String stderr = errBuf.toString(StandardCharsets.UTF_8).trim();
            JsonObject reportObj = JsonParser.parseString(stdout).getAsJsonObject();
            boolean passed = reportObj.get("passed").getAsBoolean();
            List<String> failures = new ArrayList<>();
            JsonArray steps = reportObj.getAsJsonArray("steps");
            if (steps != null && !steps.isEmpty()) {
                JsonArray failArr = steps.get(0).getAsJsonObject().getAsJsonArray("failures");
                for (int i = 0; i < failArr.size(); i++) {
                    failures.add(failArr.get(i).getAsString());
                }
            }
            return new ScenarioRunOutcome(rc, passed, List.copyOf(failures), stdout, stderr);
        } finally {
            server.stop(0);
        }
    }

    private static void replyJson(HttpExchange ex, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        try (var os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** Mutable real GPU/VRAM audit snapshot builder starting from a verified clean sunlit frame. */
    private static final class AuditFixture {
        final byte[] metas = new byte[SLOT_CAP * SectionMetaLayout.BYTE_SIZE];
        final ByteBuffer metaBuf = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        final byte[] visBytes;
        final ByteBuffer visBuf;
        final byte[] opaque = new byte[WIDTH * HEIGHT * 4];
        final byte[] trans = new byte[WIDTH * HEIGHT * 4];
        final List<Integer> submittedSlots = new ArrayList<>();
        final List<FrameVramAuditAnalyzer.ColumnAuditInfo> columns = new ArrayList<>();
        int maxAllowedLod = 1;

        AuditFixture() {
            int tilesX = (WIDTH + 31) >>> 5;
            int tilesY = (HEIGHT + 31) >>> 5;
            this.visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
            this.visBuf = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);

            // Clean slots: slot 1 = near LOD 0 at (2, 3, 0), slot 2 = far LOD 1 at (9, 3, 0)
            addSlot(1, 2, 3, 0, 12, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
            addSlot(
                    2,
                    9,
                    3,
                    0,
                    8,
                    1,
                    SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                    0xF0);

            // Screen layout (y=0 top sky, y=10..21 far macro LOD 1, y=22..63 near LOD 0): seamless
            // handoff
            paintRect(0, 0, WIDTH - 1, 9, 0, 130, 180, 240);
            paintRect(0, 10, WIDTH - 1, 21, 2, 75, 135, 195);
            paintRect(0, 22, WIDTH - 1, HEIGHT - 1, 1, 65, 150, 210);

            columns.add(new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true, 0));
            columns.add(new FrameVramAuditAnalyzer.ColumnAuditInfo(9, 0, 3, false, false, true, 0));
        }

        void addSlot(
                int slot,
                int sx,
                int sy,
                int sz,
                int voxelQuads,
                int lod,
                int flags,
                int uniformLightByte) {
            SectionMetaLayout.writeTo(
                    new SectionMetaLayout.SectionMeta(
                            sx,
                            sy,
                            sz,
                            0,
                            voxelQuads,
                            0,
                            0,
                            0,
                            (lod & SectionMetaLayout.LOD_MASK) | flags,
                            -1,
                            0,
                            0,
                            0,
                            0,
                            0,
                            uniformLightByte & 0xFF),
                    metaBuf,
                    slot * SectionMetaLayout.BYTE_SIZE);
            submittedSlots.add(slot);
        }

        void paintRect(int minX, int minY, int maxX, int maxY, int slot, int r, int g, int b) {
            long vis =
                    slot > 0
                            ? VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(slot, 1))
                            : VisBuffer64.EMPTY_VIS_ENTRY;
            for (int sy = minY; sy <= maxY; sy++) {
                int gpuY = HEIGHT - 1 - sy;
                for (int x = minX; x <= maxX; x++) {
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, WIDTH);
                    visBuf.putLong(visIdx * VisBuffer64.BYTE_SIZE, vis);
                    int cOff = (gpuY * WIDTH + x) * 4;
                    opaque[cOff] = (byte) r;
                    opaque[cOff + 1] = (byte) g;
                    opaque[cOff + 2] = (byte) b;
                    opaque[cOff + 3] = (byte) 255;
                    trans[cOff] = (byte) r;
                    trans[cOff + 1] = (byte) g;
                    trans[cOff + 2] = (byte) b;
                    trans[cOff + 3] = (byte) 255;
                }
            }
        }

        FrameVramAuditAnalyzer.AuditReport analyze() {
            byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
            ByteBuffer.wrap(uFrame)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(
                            FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12,
                            submittedSlots.size());

            byte[] secOrder = new byte[SLOT_CAP * 4];
            ByteBuffer ob = ByteBuffer.wrap(secOrder).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < submittedSlots.size(); i++) {
                ob.putInt(i * 4, submittedSlots.get(i));
            }

            byte[] occluded = new byte[(SLOT_CAP + 1) * 4];

            CaptureSnapshot snap =
                    new CaptureSnapshot(
                            "contract_audit",
                            CapturePreset.STAGE_STRIP,
                            1L,
                            WIDTH,
                            HEIGHT,
                            ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                            1,
                            false,
                            false,
                            Map.of(
                                    CaptureStage.AFTER_BLIT_OPAQUE,
                                    opaque,
                                    CaptureStage.AFTER_TRANSLUCENT,
                                    trans),
                            Map.of(),
                            visBytes,
                            null,
                            Map.of(EngineGraphResource.OCCLUDED_LIST, occluded),
                            Map.of(),
                            null,
                            null,
                            0L,
                            null,
                            Map.of(
                                    FrameVramAuditAnalyzer.SLICE_U_FRAME, uFrame,
                                    FrameVramAuditAnalyzer.SLICE_SECTION_ORDER, secOrder,
                                    FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));

            return FrameVramAuditAnalyzer.analyze(
                    new FrameVramAuditAnalyzer.AuditInput(
                            snap,
                            CAM_X,
                            CAM_Y,
                            CAM_Z,
                            VANILLA_RD_CHUNKS,
                            R0_XZ_BLOCKS,
                            SLOT_CAP,
                            columns,
                            maxAllowedLod,
                            RING_RADII));
        }
    }
}
