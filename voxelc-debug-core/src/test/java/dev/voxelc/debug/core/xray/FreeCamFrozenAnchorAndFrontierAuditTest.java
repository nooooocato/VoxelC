package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for Bug 2: large virgin/ungenerated frontier sky &amp; moat clusters, underside
 * views through server-ungenerated columns, detached frozen FreeCam streaming-anchor parity, and
 * {@code FreeCamExplorerCommand} {@code mixedLodCols} manifest + non-zero exit code.
 */
@Tag("fast")
final class FreeCamFrozenAnchorAndFrontierAuditTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method handleFreeCamExploreMethod;
    private static Method miniJsonParse;

    @BeforeAll
    static void compileTools() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        errBuf,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/ColdFrontierAndFlightCommand.java").toString(),
                        repoRoot.resolve("tools/ColdRandomFlightOracle.java").toString(),
                        repoRoot.resolve("tools/FreeCamExplorerCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(0, rc, "tools compilation failed: " + errBuf.toString(StandardCharsets.UTF_8));
        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        FreeCamFrozenAnchorAndFrontierAuditTest.class.getClassLoader());
        Class<?> explorerClass = Class.forName("FreeCamExplorerCommand", true, toolLoader);
        handleFreeCamExploreMethod =
                explorerClass.getDeclaredMethod(
                        "handleFreeCamExplore",
                        HttpClient.class,
                        int.class,
                        List.class,
                        PrintStream.class,
                        PrintStream.class);
        handleFreeCamExploreMethod.setAccessible(true);
        Class<?> miniJsonClass = Class.forName("CliSupport$MiniJson", true, toolLoader);
        miniJsonParse = miniJsonClass.getDeclaredMethod("parse", String.class);
        miniJsonParse.setAccessible(true);
    }

    @AfterAll
    static void closeLoader() throws IOException {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    void largeVirginFrontierSkyAndMoatClustersBeyondBakedTrailPassWhileLoadedHolesStillFail() {
        int w = 640;
        int h = 360;
        int slots = 32;
        double camX = 8.0;
        double camY = 175.0;
        double camZ = 8.0;
        int rd = 8;

        // Looking +Z with pitch=20 deg downward so upper-mid pixels clear cheb 0..14 (baked trail)
        // and exit cleanly into virgin frontier at cheb >= 15, while steep lower pixels hit ground
        // inside RD=8!
        byte[] uFrame = buildUFrame(w, h, 0.0, 20.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        // Live L0 inside RD along +Z (cz=0..8) and baked L1 trail along +Z (cz=9..14)
        for (int cz = 0; cz <= 8; cz++) {
            writeMeta(mb, 1 + cz, 0, 4, cz, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        }
        for (int cz = 9; cz <= 14; cz++) {
            writeMeta(mb, 1 + cz, 0, 4, cz, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        }

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols = new ArrayList<>();
        for (int cz = 0; cz <= 8; cz++) {
            cols.add(
                    new FrameVramAuditAnalyzer.ColumnAuditInfo(
                            0, cz, 4, true, true, true, 0, true));
        }
        for (int cz = 9; cz <= 14; cz++) {
            cols.add(
                    new FrameVramAuditAnalyzer.ColumnAuditInfo(
                            0, cz, 4, false, false, true, 0, true));
        }

        // Paint: y=0..69 sky, y=70..135 macro (slot 10), y=136..155 LARGE 40x20=800px MOAT gap
        // between macro above and L0 below (rays exiting to virgin frontier past cz=14!),
        // y=156..359 L0 (slot 1), plus a 30x20=600px interior sky window at y=160..179 whose rays
        // also clear y=64 across cz=0..14 into virgin frontier!
        CaptureSnapshot virginSnap =
                buildSceneSnapshot(w, h, uFrame, metas, 1, 10, false, true, false);
        FrameVramAuditAnalyzer.AuditReport virginRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                virginSnap,
                                camX,
                                camY,
                                camZ,
                                rd,
                                144.0,
                                slots,
                                cols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                false));
        assertEquals(
                0,
                virginRep.seamMoatSkyPixelCount(),
                "Large virgin-frontier moat cluster with !detectUnbakedMoats must not false-fail");
        assertEquals(
                0,
                virginRep.interiorSkyHolePixelCount(),
                "Large virgin-frontier sky cluster past 14-chunk baked trail must not false-fail");
        assertTrue(virginRep.passed(), "Clean virgin frontier frame must pass: " + virginRep);

        // Positive control: steep interior hole near bottom of screen hitting ground inside RD=8
        // MUST STILL FAIL!
        CaptureSnapshot realHoleSnap =
                buildSceneSnapshot(w, h, uFrame, metas, 1, 10, false, true, true);
        FrameVramAuditAnalyzer.AuditReport realHoleRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                realHoleSnap,
                                camX,
                                camY,
                                camZ,
                                rd,
                                144.0,
                                slots,
                                cols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                false));
        assertFalse(realHoleRep.passed(), "Real interior hole inside RD must still fail audit");
        assertTrue(realHoleRep.interiorSkyHolePixelCount() > 0);
    }

    @Test
    void undersideSkyThroughServerUngeneratedColumnsPassesWhileLoadedBedrockHoleFails() {
        int w = 320;
        int h = 180;
        int slots = 8;
        double camX = 8.0;
        double camY = -78.0;
        double camZ = 8.0;

        // Looking upward at pitch=-45 deg along +Z from below bedrock (y=-78 -> pierces y=-64 at
        // dz=14m, i.e. cz=1..2).
        byte[] uFrame = buildUFrame(w, h, 0.0, -45.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 0, -4, 0, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        // Column (0,0) is loaded (bedrock at sy=-4); columns (0,1..8) are explicitly
        // serverChunkGenerated=false!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> ungenCols = new ArrayList<>();
        ungenCols.add(new FrameVramAuditAnalyzer.ColumnAuditInfo(0, 0, -4, true, true, false));
        for (int cz = 1; cz <= 8; cz++) {
            ungenCols.add(
                    new FrameVramAuditAnalyzer.ColumnAuditInfo(
                            0,
                            cz,
                            WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                            false,
                            false,
                            false,
                            0,
                            false,
                            false,
                            false,
                            false));
        }

        // Large 40x20=800px enclosed sky patch at screen center (x=140..179, y=80..99)
        CaptureSnapshot underSnap = buildUndersideSnapshot(w, h, uFrame, metas, 1);
        FrameVramAuditAnalyzer.AuditReport ungenRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                underSnap, camX, camY, camZ, 8, 144.0, slots, ungenCols, -1, null,
                                false, null, false, true));
        assertEquals(
                0,
                ungenRep.interiorSkyHolePixelCount(),
                "Underside sky patch strictly through server-ungenerated columns must not fail");
        assertTrue(ungenRep.passed(), "Underside view through ungenerated columns must pass");

        // Positive control: when columns (0,1..4) ARE liveLoaded with bedrock, the same underside
        // sky patch MUST FAIL as a real bedrock hole!
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> loadedCols = new ArrayList<>();
        for (int cz = 0; cz <= 4; cz++) {
            loadedCols.add(new FrameVramAuditAnalyzer.ColumnAuditInfo(0, cz, 4, true, true, false));
        }
        FrameVramAuditAnalyzer.AuditReport holeRep =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                underSnap,
                                camX,
                                camY,
                                camZ,
                                8,
                                144.0,
                                slots,
                                loadedCols,
                                -1,
                                null,
                                false,
                                null,
                                false,
                                true));
        assertFalse(holeRep.passed(), "Underside hole through live-loaded bedrock must fail");
        assertEquals(800, holeRep.interiorSkyHolePixelCount());
    }

    @Test
    void detachedFrozenFreeCamAnchorsResidencyRingsAtStreamingOriginInsteadOfEye() {
        int w = 64;
        int h = 64;
        int slots = 8;
        // Player streaming anchor at (128, 175, 128) [anchorCx=8, anchorCz=8, RD=8];
        // Detached FreeCam eye moved +32m (+2 chunks) to (160, 115, 160) [eyeCx=10, eyeCz=10].
        // Slot 1: live L0 at (0, 4, 8) [cheb=8 from anchor, cheb=10 from eye -> NOT stale].
        // Slot 2: valid macro L1 at (16, 4, 10) [cheb=8 from anchor (valid outer edge), cheb=6 and
        //         dist=96m<=112m from eye (falsely triggers insideRdMacro if anchored at eye!)].
        byte[] uFrame = buildUFrame(w, h, 0.0, 20.0, 70.0, slots);
        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(mb, 1, 0, 4, 8, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(mb, 2, 16, 4, 10, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        CaptureSnapshot snap = buildSceneSnapshot(w, h, uFrame, metas, 1, 2, false, false, false);

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(0, 8, 4, true, true, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(16, 10, 4, true, true, true));

        // Anchored at detached eye (old behavior): falsely flags slot 2 as insideRdMacro!
        FrameVramAuditAnalyzer.AuditReport unanchored =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                160.0,
                                115.0,
                                160.0,
                                8,
                                144.0,
                                slots,
                                cols,
                                4,
                                new float[] {144f, 342f, 685f, 1024f, 1024f},
                                false,
                                null,
                                false,
                                true));
        assertTrue(
                unanchored.insideRdMacroPixelCount() > 0
                        || unanchored.transitionBand().insideRdVramMacroColumns() > 0,
                "Without ringAnchor, shifted FreeCam eye falsely flags boundary macro as insideRd");

        // Anchored at frozen streaming origin (128, 175, 128): ZERO false insideRdMacro or
        // missingCols!
        FrameVramAuditAnalyzer.AuditReport anchored =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap,
                                160.0,
                                115.0,
                                160.0,
                                8,
                                144.0,
                                slots,
                                cols,
                                4,
                                new float[] {144f, 342f, 685f, 1024f, 1024f},
                                false,
                                null,
                                false,
                                true,
                                128.0,
                                175.0,
                                128.0));
        assertEquals(0, anchored.insideRdMacroPixelCount());
        assertEquals(0, anchored.transitionBand().insideRdVramMacroColumns());
        assertEquals(0, anchored.transitionBand().missingColumns());
        assertEquals(0, anchored.lodIntegrity().outsideRdStaleLod0SlotCount());
        assertTrue(anchored.passed(), "Ring-anchored frozen FreeCam audit must pass: " + anchored);

        // Outer transition-band LOD 1 at cheb=7 (centerDist=119.8m > 112m, or !liveLoaded lawful
        // flight fallback) must NOT falsely trigger insideRdMacroPx when insideRdVramMacroCols==0!
        byte[] bandMetas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer bmb = ByteBuffer.wrap(bandMetas).order(ByteOrder.LITTLE_ENDIAN);
        writeMeta(bmb, 1, 8, 4, 8, 16, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        writeMeta(bmb, 2, 9, 4, 1, 16, 1, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        CaptureSnapshot bandSnap =
                buildSceneSnapshot(w, h, uFrame, bandMetas, 1, 2, false, false, false);
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> bandCols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(8, 8, 4, true, true, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(9, 1, 4, false, false, true));
        FrameVramAuditAnalyzer.AuditReport bandReport =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                bandSnap,
                                160.0,
                                115.0,
                                160.0,
                                8,
                                144.0,
                                slots,
                                bandCols,
                                4,
                                new float[] {144f, 342f, 685f, 1024f, 1024f},
                                false,
                                null,
                                false,
                                true,
                                134.3,
                                175.0,
                                128.0));
        assertEquals(0, bandReport.insideRdMacroPixelCount());
        assertEquals(0, bandReport.transitionBand().insideRdVramMacroColumns());
        assertTrue(bandReport.passed(), "Lawful outer-band LOD 1 must pass: " + bandReport);
    }

    @Test
    @SuppressWarnings("unchecked")
    void freeCamExplorerEmitsMixedLodColsInManifestAndReturnsExitCode1OnFailure(
            @TempDir Path outDir) throws Exception {
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MiniFreeCamServer srv = new MiniFreeCamServer(outDir)) {
            // 1. Failing audit with mixedLodColumnCount=2 -> exit code MUST be 1, manifest MUST
            //    contain mixedLodCols=2!
            srv.auditJson.set(
                    "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                            + "\"seamMoatSkyPixelCount\":0,"
                            + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                            + "\"unbakedMoatColumns\":0,\"vanillaUnloadedOrUngeneratedColumns\":0},"
                            + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                            + "\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":2}}");
            Path failDir = outDir.resolve("fail_run");
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            int failRc =
                    (int)
                            handleFreeCamExploreMethod.invoke(
                                    null,
                                    http,
                                    srv.port(),
                                    List.of(
                                            "--seed",
                                            "42",
                                            "--stops",
                                            "1",
                                            "--flight-sec",
                                            "1",
                                            "--out-dir",
                                            failDir.toString()),
                                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                    new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            assertEquals(
                    1,
                    failRc,
                    "handleFreeCamExplore MUST return exit code 1 when any capture or settled audit"
                            + " fails");
            Map<String, Object> manifest =
                    (Map<String, Object>)
                            miniJsonParse.invoke(
                                    null,
                                    Files.readString(
                                            failDir.resolve("manifest.json"),
                                            StandardCharsets.UTF_8));
            List<Map<String, Object>> captures =
                    (List<Map<String, Object>>) manifest.get("captures");
            assertFalse(captures.isEmpty());
            assertEquals(
                    2L,
                    ((Number) captures.get(0).get("mixedLodCols")).longValue(),
                    "manifest.json captures must record mixedLodCols");

            // 2. Clean audit -> exit code MUST be 0 with mixedLodCols=0!
            srv.auditJson.set(
                    "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,"
                            + "\"seamMoatSkyPixelCount\":0,"
                            + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                            + "\"unbakedMoatColumns\":0,\"vanillaUnloadedOrUngeneratedColumns\":0},"
                            + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                            + "\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0}}");
            Path passDir = outDir.resolve("pass_run");
            int passRc =
                    (int)
                            handleFreeCamExploreMethod.invoke(
                                    null,
                                    http,
                                    srv.port(),
                                    List.of(
                                            "--seed",
                                            "42",
                                            "--stops",
                                            "1",
                                            "--flight-sec",
                                            "1",
                                            "--out-dir",
                                            passDir.toString()),
                                    new PrintStream(
                                            new ByteArrayOutputStream(),
                                            true,
                                            StandardCharsets.UTF_8),
                                    new PrintStream(
                                            new ByteArrayOutputStream(),
                                            true,
                                            StandardCharsets.UTF_8));
            assertEquals(0, passRc, "handleFreeCamExplore must return 0 when all audits pass");
        }
    }

    @Test
    void freeCamFrozenInstantWaivesInFlightInsideRdMacroHandoffButSettledEnforcesZero(
            @TempDir Path outDir) throws Exception {
        String inFlightMacroJson =
                "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                        + "\"seamMoatSkyPixelCount\":0,\"insideRdMacroPixelCount\":0,"
                        + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                        + "\"unbakedMoatColumns\":0,\"vanillaUnloadedOrUngeneratedColumns\":0,"
                        + "\"insideRdVramMacroColumns\":1},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                        + "\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0}}";
        String cleanSettledJson =
                "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,"
                        + "\"seamMoatSkyPixelCount\":0,\"insideRdMacroPixelCount\":0,"
                        + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                        + "\"unbakedMoatColumns\":0,\"vanillaUnloadedOrUngeneratedColumns\":0,"
                        + "\"insideRdVramMacroColumns\":0},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                        + "\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0}}";
        try (HttpClient http =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                MiniFreeCamServer srv = new MiniFreeCamServer(outDir)) {
            srv.auditJson.set(inFlightMacroJson);
            srv.settledAuditJson.set(cleanSettledJson);
            int passRc =
                    (int)
                            handleFreeCamExploreMethod.invoke(
                                    null,
                                    http,
                                    srv.port(),
                                    List.of(
                                            "--seed",
                                            "42",
                                            "--stops",
                                            "1",
                                            "--flight-sec",
                                            "1",
                                            "--out-dir",
                                            outDir.resolve("frozen_handoff_ok").toString()),
                                    new PrintStream(
                                            new ByteArrayOutputStream(),
                                            true,
                                            StandardCharsets.UTF_8),
                                    new PrintStream(
                                            new ByteArrayOutputStream(),
                                            true,
                                            StandardCharsets.UTF_8));
            assertEquals(
                    0,
                    passRc,
                    "Frozen instant must waive transient in-flight insideRdVramMacroCols when"
                            + " settled readback clears to 0");

            srv.settledAuditJson.set(inFlightMacroJson);
            int failSettledRc =
                    (int)
                            handleFreeCamExploreMethod.invoke(
                                    null,
                                    http,
                                    srv.port(),
                                    List.of(
                                            "--seed",
                                            "42",
                                            "--stops",
                                            "1",
                                            "--flight-sec",
                                            "1",
                                            "--out-dir",
                                            outDir.resolve("settled_handoff_fail").toString()),
                                    new PrintStream(
                                            new ByteArrayOutputStream(),
                                            true,
                                            StandardCharsets.UTF_8),
                                    new PrintStream(
                                            new ByteArrayOutputStream(),
                                            true,
                                            StandardCharsets.UTF_8));
            assertEquals(
                    1,
                    failSettledRc,
                    "Settled readback MUST still fail when insideRdVramMacroCols remains > 0");
        }
    }

    private static byte[] buildUFrame(
            int w, int h, double yawDeg, double pitchDeg, double fovDeg, int activeSlots) {
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        float dirX = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        float dirY = (float) (-Math.sin(pitchRad));
        float dirZ = (float) (Math.cos(yawRad) * Math.cos(pitchRad));
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, dirX, dirY, dirZ, 0.0f, 1.0f, 0.0f);
        Matrix4f proj =
                new Matrix4f()
                        .perspective(
                                (float) Math.toRadians(fovDeg),
                                (float) w / h,
                                0.05f,
                                1024.0f,
                                true);
        float[] vpMat = new float[16];
        new Matrix4f(proj).mul(view).get(vpMat);
        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, vpMat[i]);
        }
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, activeSlots);
        return uFrame;
    }

    private static CaptureSnapshot buildSceneSnapshot(
            int w,
            int h,
            byte[] uFrame,
            byte[] metas,
            int lod0Slot,
            int macroSlot,
            boolean skyOnly,
            boolean addFrontierClusters,
            boolean addNearRealHole) {
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(lod0Slot, 1));
        long macroVis = VisBuffer64.pack(0.8f, PrimId.packStaticVoxel40(macroSlot, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                long vis = 0L;
                if (!skyOnly && sy >= 70) {
                    if (sy <= 115) {
                        vis = macroVis;
                    } else if (sy <= 135) {
                        boolean inMoat = addFrontierClusters && x >= 300 && x < 340;
                        vis = inMoat ? 0L : macroVis;
                    } else {
                        boolean inFrontierWindow =
                                addFrontierClusters && x >= 305 && x < 335 && sy >= 140 && sy < 160;
                        boolean inNearHole =
                                addNearRealHole && x >= 305 && x < 335 && sy >= 300 && sy < 320;
                        vis = (inFrontierWindow || inNearHole) ? 0L : lod0Vis;
                    }
                }
                if (vis != 0L) {
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE, vis);
                }
                int off = (gpuY * w + x) * 4;
                trans[off] = 90;
                trans[off + 1] = (byte) 150;
                trans[off + 2] = 90;
                trans[off + 3] = (byte) 255;
            }
        }
        return new CaptureSnapshot(
                "frontier_cluster_test",
                CapturePreset.STAGE_STRIP,
                1L,
                w,
                h,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                1,
                false,
                false,
                Map.of(CaptureStage.AFTER_TRANSLUCENT, trans),
                Map.of(),
                visBytes,
                null,
                Map.of(),
                Map.of(),
                null,
                null,
                0L,
                null,
                Map.of(
                        FrameVramAuditAnalyzer.SLICE_U_FRAME,
                        uFrame,
                        FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                        metas));
    }

    private static CaptureSnapshot buildUndersideSnapshot(
            int w, int h, byte[] uFrame, byte[] metas, int lod0Slot) {
        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        long lod0Vis = VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(lod0Slot, 1));
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                boolean hole = x >= 140 && x < 180 && sy >= 80 && sy < 100;
                if (!hole) {
                    vb.putLong(
                            VisBuffer64.tileSubblockIndex(x, gpuY, w) * VisBuffer64.BYTE_SIZE,
                            lod0Vis);
                }
                int off = (gpuY * w + x) * 4;
                trans[off] = 90;
                trans[off + 1] = (byte) 140;
                trans[off + 2] = 90;
                trans[off + 3] = (byte) 255;
            }
        }
        return new CaptureSnapshot(
                "underside_test",
                CapturePreset.STAGE_STRIP,
                1L,
                w,
                h,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                1,
                false,
                false,
                Map.of(CaptureStage.AFTER_TRANSLUCENT, trans),
                Map.of(),
                visBytes,
                null,
                Map.of(),
                Map.of(),
                null,
                null,
                0L,
                null,
                Map.of(
                        FrameVramAuditAnalyzer.SLICE_U_FRAME,
                        uFrame,
                        FrameVramAuditAnalyzer.SLICE_SECTION_METAS,
                        metas));
    }

    private static void writeMeta(
            ByteBuffer mb,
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
                mb,
                slot * SectionMetaLayout.BYTE_SIZE);
    }

    private static final class MiniFreeCamServer implements AutoCloseable {
        private final HttpServer server;
        final AtomicReference<String> auditJson = new AtomicReference<>("{}");
        final AtomicReference<String> settledAuditJson = new AtomicReference<>();
        private volatile double poseX = 50000.0;
        private volatile double poseZ = 50000.0;

        MiniFreeCamServer(Path outDir) throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/automation/pose",
                    ex -> {
                        String body =
                                new String(
                                        ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        poseX = extractField(body, "\"x\":", poseX);
                        poseZ = extractField(body, "\"z\":", poseZ);
                        reply(ex, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/automation/status",
                    ex ->
                            reply(
                                    ex,
                                    "{\"ok\":true,\"renderDistance\":8,\"camX\":"
                                            + poseX
                                            + ",\"camZ\":"
                                            + poseZ
                                            + ",\"residentSections\":2000,"
                                            + "\"terrainPendingCount\":0,\"vvlVoxelCErrorCount\":0}"));
            server.createContext(
                    "/api/control/freeze", ex -> reply(ex, "{\"ok\":true,\"frozen\":true}"));
            server.createContext(
                    "/api/control/freecam", ex -> reply(ex, "{\"ok\":true,\"enabled\":true}"));
            server.createContext(
                    "/api/inspect/frame-audit",
                    ex -> {
                        String reqBody =
                                new String(
                                        ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        String settled = settledAuditJson.get();
                        String resp =
                                (settled != null
                                                && reqBody.contains(
                                                        "\"activeFlightHandoff\":false"))
                                        ? settled
                                        : auditJson.get();
                        reply(ex, resp);
                    });
            server.createContext(
                    "/api/capture/run",
                    ex -> {
                        Path capDir = outDir.resolve("mock_cap");
                        Files.createDirectories(capDir);
                        Files.write(
                                capDir.resolve("shaded.png"),
                                new byte[] {(byte) 0x89, 'P', 'N', 'G'});
                        reply(
                                ex,
                                "{\"ok\":true,\"outputDir\":\""
                                        + capDir.toString().replace("\\", "\\\\")
                                        + "\"}");
                    });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        private static double extractField(String json, String key, double fallback) {
            int idx = json.indexOf(key);
            if (idx < 0) {
                return fallback;
            }
            int start = idx + key.length();
            int end = start;
            while (end < json.length()
                    && (Character.isDigit(json.charAt(end))
                            || json.charAt(end) == '-'
                            || json.charAt(end) == '.')) {
                end++;
            }
            try {
                return Double.parseDouble(json.substring(start, end));
            } catch (NumberFormatException _) {
                return fallback;
            }
        }

        private static void reply(HttpExchange ex, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
