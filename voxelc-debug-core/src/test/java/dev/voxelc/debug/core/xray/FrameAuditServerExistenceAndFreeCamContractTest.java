package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 2 M2.1 red-lock contract tests for:
 *
 * <ul>
 *   <li>{@link FrameVramAuditAnalyzer} server chunk-existence split ({@code
 *       vanillaUnloadedOrUngeneratedColumns} vs real {@code missingColumns});
 *   <li>{@code FreeCamExplorerCommand.buildFrameAuditRequestBody(id, activeFlightHandoff)};
 *   <li>{@code FreeCamExplorerCommand.collectFailureReasons(audit, vvlErrors, frozenInstant)}
 *       dual-mode freeze vs post-unfreeze settled verdict;
 *   <li>{@code ColdFrontierAndFlightCommand.parseAuditResponse} parsing {@code
 *       vanillaUnloadedOrUngeneratedColumns}.
 * </ul>
 */
@Tag("fast")
final class FrameAuditServerExistenceAndFreeCamContractTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method buildFrameAuditRequestBodyMethod;
    private static Method collectFailureReasons3ArgMethod;
    private static Method parseAuditResponseMethod;
    private static Method auditSampleParsedMethod;
    private static Method auditSampleFailedMethod;
    private static Method auditSampleMissingColsMethod;
    private static Method auditSampleVanillaUnloadedMethod;

    @BeforeAll
    static void compileTools() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Must locate repository root containing settings.gradle");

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
                        FrameAuditServerExistenceAndFreeCamContractTest.class.getClassLoader());

        Class<?> freeCamClass = Class.forName("FreeCamExplorerCommand", true, toolLoader);
        Class<?> coldClass = Class.forName("ColdFrontierAndFlightCommand", true, toolLoader);
        Class<?> auditSampleClass =
                Class.forName("ColdFrontierAndFlightCommand$AuditSample", true, toolLoader);

        buildFrameAuditRequestBodyMethod =
                freeCamClass.getDeclaredMethod(
                        "buildFrameAuditRequestBody", String.class, boolean.class);
        buildFrameAuditRequestBodyMethod.setAccessible(true);

        collectFailureReasons3ArgMethod =
                freeCamClass.getDeclaredMethod(
                        "collectFailureReasons", auditSampleClass, int.class, boolean.class);
        collectFailureReasons3ArgMethod.setAccessible(true);

        parseAuditResponseMethod =
                coldClass.getDeclaredMethod(
                        "parseAuditResponse", HttpResponse.class, boolean.class);
        parseAuditResponseMethod.setAccessible(true);

        auditSampleParsedMethod = auditSampleClass.getDeclaredMethod("parsed");
        auditSampleParsedMethod.setAccessible(true);
        auditSampleFailedMethod = auditSampleClass.getDeclaredMethod("failed");
        auditSampleFailedMethod.setAccessible(true);
        auditSampleMissingColsMethod = auditSampleClass.getDeclaredMethod("missingCols");
        auditSampleMissingColsMethod.setAccessible(true);
        auditSampleVanillaUnloadedMethod =
                auditSampleClass.getDeclaredMethod("vanillaUnloadedOrUngeneratedCols");
        auditSampleVanillaUnloadedMethod.setAccessible(true);
    }

    @AfterAll
    static void closeLoader() throws IOException {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    private static CaptureSnapshot buildCleanSunlitSnapshot() {
        int w = 32;
        int h = 32;
        int slots = 8;

        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        // Slot 1: live LOD 0 at (2, 3, 0), cheb=2 inside RD=8
        writeMeta(mb, 1, 2, 3, 0, 12, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);
        // Slot 2: horizon LOD 2 at (10, 3, 0), cheb=10 inside transition band [6, 10]
        writeMeta(
                mb,
                2,
                10,
                3,
                0,
                8,
                2,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = sy < 8 ? 0 : (sy < 18 ? 2 : 1);
                int idx = gpuY * w + x;
                if (slot > 0) {
                    int visIdx = VisBuffer64.tileSubblockIndex(x, gpuY, w);
                    vb.putLong(
                            visIdx * VisBuffer64.BYTE_SIZE,
                            VisBuffer64.pack(0.5f, PrimId.packStaticVoxel40(slot, 1)));
                }
                int cOff = idx * 4;
                trans[cOff] = (byte) 90;
                trans[cOff + 1] = (byte) 150;
                trans[cOff + 2] = (byte) 200;
                trans[cOff + 3] = (byte) 255;
            }
        }

        return new CaptureSnapshot(
                "phase2_split_test",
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
                Map.of(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas));
    }

    private static void writeMeta(
            ByteBuffer mb,
            int slot,
            int sx,
            int sy,
            int sz,
            int voxelCount,
            int lodLevel,
            int flags,
            int uniformLightByte) {
        int off = slot * SectionMetaLayout.BYTE_SIZE;
        SectionMetaLayout.writeTo(
                new SectionMetaLayout.SectionMeta(
                        sx,
                        sy,
                        sz,
                        0,
                        voxelCount,
                        0,
                        0,
                        0,
                        (lodLevel & SectionMetaLayout.LOD_MASK) | flags,
                        -1,
                        0,
                        0,
                        0,
                        0,
                        0,
                        uniformLightByte & 0xFF),
                mb,
                off);
    }

    @Test
    void transitionBandSplitsVanillaUngeneratedColumnFromTrueVramMissingColumn() {
        CaptureSnapshot snap = buildCleanSunlitSnapshot();
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true),
                        // Transition-band column (9, 0) [cheb=9 in RD=8 band [6..10]]:
                        // vanilla server has NOT generated/loaded this chunk yet -> must NOT be
                        // reported as a VoxelC VRAM missing column defect!
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                9,
                                0,
                                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                false,
                                false,
                                false,
                                0,
                                false,
                                false,
                                false,
                                false),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(10, 0, 3, false, false, true));

        for (boolean detectUnbakedMoats : new boolean[] {true, false}) {
            FrameVramAuditAnalyzer.AuditReport report =
                    FrameVramAuditAnalyzer.analyze(
                            new FrameVramAuditAnalyzer.AuditInput(
                                    snap,
                                    8.0,
                                    145.0,
                                    8.0,
                                    8,
                                    144.0,
                                    8,
                                    cols,
                                    -1,
                                    null,
                                    false,
                                    null,
                                    detectUnbakedMoats,
                                    true));
            assertEquals(
                    1,
                    report.transitionBand().vanillaUnloadedOrUngeneratedColumns(),
                    "detectUnbakedMoats="
                            + detectUnbakedMoats
                            + ": ungenerated server column must be counted in"
                            + " vanillaUnloadedOrUngeneratedColumns");
            assertEquals(
                    0,
                    report.transitionBand().missingColumns(),
                    "detectUnbakedMoats="
                            + detectUnbakedMoats
                            + ": ungenerated server column must not inflate missingColumns");
            assertEquals(
                    0,
                    report.transitionBand().inFrustumMissingColumns(),
                    "detectUnbakedMoats="
                            + detectUnbakedMoats
                            + ": ungenerated server column must not inflate"
                            + " inFrustumMissingColumns");
            assertEquals(
                    0,
                    report.transitionBand().unbakedMoatColumns(),
                    "detectUnbakedMoats="
                            + detectUnbakedMoats
                            + ": ungenerated server column must not inflate unbakedMoatColumns");
            assertTrue(
                    report.passed(),
                    "detectUnbakedMoats="
                            + detectUnbakedMoats
                            + ": vanilla-ungenerated transition column must not fail audit");
        }
    }

    @Test
    void transitionBandPositiveControlStillFlagsServerGeneratedMissingColumnAsDefect() {
        CaptureSnapshot snap = buildCleanSunlitSnapshot();
        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true),
                        // Transition-band column (9, 0) where serverChunkGenerated=true, yet
                        // neither live L0 nor vclod data is in VRAM -> genuine missing column!
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(
                                9,
                                0,
                                WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y,
                                false,
                                false,
                                false,
                                0,
                                false,
                                false,
                                false,
                                true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(10, 0, 3, false, false, true));

        FrameVramAuditAnalyzer.AuditReport report =
                FrameVramAuditAnalyzer.analyze(
                        new FrameVramAuditAnalyzer.AuditInput(
                                snap, 8.0, 145.0, 8.0, 8, 144.0, 8, cols, -1, null, false, null,
                                true, true));

        assertEquals(
                1,
                report.transitionBand().missingColumns(),
                "Server-generated column missing from VRAM must still count in missingColumns");
        assertEquals(
                1,
                report.transitionBand().inFrustumMissingColumns(),
                "Server-generated column missing from VRAM must still count in"
                        + " inFrustumMissingColumns");
        assertEquals(
                0,
                report.transitionBand().vanillaUnloadedOrUngeneratedColumns(),
                "Server-generated column must NOT be excused as vanilla-ungenerated");
        assertFalse(report.passed(), "Genuine missing VRAM column must fail audit");
    }

    @Test
    void freeCamBuildFrameAuditRequestBodyEmitsActiveFlightHandoffFlag() throws Exception {
        String activeBody = (String) buildFrameAuditRequestBodyMethod.invoke(null, "stop1", true);
        assertTrue(
                activeBody.contains("\"label\":\"stop1\""),
                "Request body must preserve label: " + activeBody);
        assertTrue(
                activeBody.contains("\"activeFlightHandoff\":true"),
                "Frozen active-flight audit request MUST pass activeFlightHandoff=true: "
                        + activeBody);

        String settledBody = (String) buildFrameAuditRequestBodyMethod.invoke(null, "stop1", false);
        assertTrue(
                settledBody.contains("\"label\":\"stop1\""),
                "Settled request body must preserve label: " + settledBody);
        assertTrue(
                settledBody.contains("\"activeFlightHandoff\":false"),
                "Settled post-unfreeze audit request MUST pass activeFlightHandoff=false: "
                        + settledBody);
    }

    @Test
    @SuppressWarnings("unchecked")
    void freeCamFrozenInstantWaivesTransientRingLagAndStaleLod0Only() throws Exception {
        // Real server response when ONLY ringMisSlots & staleLod0Slots are non-zero on a VVL
        // frozen instant (raw passed=false from LodIntegrityAuditor, all hard defects == 0).
        String lagAndStaleJson =
                "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                        + "\"seamMoatSkyPixelCount\":0,\"insideRdMacroPixelCount\":0,"
                        + "\"blackSectionCount\":0,"
                        + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                        + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":0,"
                        + "\"vanillaUnloadedOrUngeneratedColumns\":2},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":12,"
                        + "\"outsideRdStaleLod0SlotCount\":4,\"outsideRdStaleLod0PixelCount\":0,"
                        + "\"mixedLodColumnCount\":0,\"disallowedLodSlotCount\":0,"
                        + "\"insideRdEvictedSectionCount\":0}}";
        Object lagAndStaleAudit =
                parseAuditResponseMethod.invoke(
                        null, new StubHttpResponse(200, lagAndStaleJson), false);

        List<String> frozenReasons =
                (List<String>)
                        collectFailureReasons3ArgMethod.invoke(null, lagAndStaleAudit, 0, true);
        assertTrue(
                frozenReasons.isEmpty(),
                "Frozen instant must waive transient ringMisSlots + staleLod0Slots when all hard"
                        + " defects are 0, got: "
                        + frozenReasons);

        // Ring lag alone -> waived on frozen instant.
        String ringOnlyJson =
                "{\"ok\":true,\"passed\":false,\"transitionBand\":{\"missingColumns\":0},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":7,"
                        + "\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0}}";
        Object ringOnlyAudit =
                parseAuditResponseMethod.invoke(
                        null, new StubHttpResponse(200, ringOnlyJson), false);
        List<String> ringFrozenReasons =
                (List<String>) collectFailureReasons3ArgMethod.invoke(null, ringOnlyAudit, 0, true);
        assertTrue(
                ringFrozenReasons.isEmpty(),
                "Frozen instant must waive ringMisSlots alone, got: " + ringFrozenReasons);

        // Stale LOD0 alone -> waived on frozen instant.
        String staleOnlyJson =
                "{\"ok\":true,\"passed\":false,\"transitionBand\":{\"missingColumns\":0},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                        + "\"outsideRdStaleLod0SlotCount\":3,\"mixedLodColumnCount\":0}}";
        Object staleOnlyAudit =
                parseAuditResponseMethod.invoke(
                        null, new StubHttpResponse(200, staleOnlyJson), false);
        List<String> staleFrozenReasons =
                (List<String>)
                        collectFailureReasons3ArgMethod.invoke(null, staleOnlyAudit, 0, true);
        assertTrue(
                staleFrozenReasons.isEmpty(),
                "Frozen instant must waive staleLod0Slots alone, got: " + staleFrozenReasons);
    }

    @Test
    @SuppressWarnings("unchecked")
    void freeCamDualModePositiveControlEnforcesHardDefectsOnFreezeAndLagStaleOnSettled()
            throws Exception {
        // Hard defects MUST STILL fail on frozenInstant=true!
        Map<String, String> hardDefectPayloads =
                Map.of(
                        "mixedLodCols=2",
                        "{\"ok\":true,\"passed\":false,\"lodIntegrity\":{\"mixedLodColumnCount\":2}}",
                        "missingCols=1",
                        "{\"ok\":true,\"passed\":false,\"transitionBand\":{\"missingColumns\":1}}",
                        "blackSections=1",
                        "{\"ok\":true,\"passed\":false,\"blackSectionCount\":1}",
                        "holePx=64",
                        "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":64}",
                        "insideRdEvictedSections=3",
                        "{\"ok\":true,\"passed\":false,\"lodIntegrity\":{\"insideRdEvictedSectionCount\":3}}");
        for (Map.Entry<String, String> e : hardDefectPayloads.entrySet()) {
            Object audit =
                    parseAuditResponseMethod.invoke(
                            null, new StubHttpResponse(200, e.getValue()), false);
            List<String> reasons =
                    (List<String>) collectFailureReasons3ArgMethod.invoke(null, audit, 0, true);
            assertTrue(
                    reasons.contains(e.getKey()),
                    "Frozen instant MUST still reject hard defect "
                            + e.getKey()
                            + ", got: "
                            + reasons);
        }

        // VVL errors > 0 MUST STILL fail on frozenInstant=true!
        String cleanJson =
                "{\"ok\":true,\"passed\":true,\"transitionBand\":{\"missingColumns\":0},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                        + "\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0}}";
        Object cleanAudit =
                parseAuditResponseMethod.invoke(null, new StubHttpResponse(200, cleanJson), false);
        List<String> vvlReasons =
                (List<String>) collectFailureReasons3ArgMethod.invoke(null, cleanAudit, 2, true);
        assertTrue(
                vvlReasons.contains("vvlErrors=2"),
                "Frozen instant MUST still reject non-zero VVL errors, got: " + vvlReasons);

        // Clean audit with 0 VVL passes in settled mode too.
        List<String> cleanSettledReasons =
                (List<String>) collectFailureReasons3ArgMethod.invoke(null, cleanAudit, 0, false);
        assertTrue(
                cleanSettledReasons.isEmpty(),
                "Clean settled audit must produce empty failureReasons, got: "
                        + cleanSettledReasons);

        // Post-unfreeze 2.0s settled readback (frozenInstant=false) MUST reject ringMisSlots > 0
        // AND staleLod0Slots > 0!
        String ringSettledJson =
                "{\"ok\":true,\"passed\":false,\"lodIntegrity\":{\"lodRingMismatchSlotCount\":5}}";
        Object ringSettledAudit =
                parseAuditResponseMethod.invoke(
                        null, new StubHttpResponse(200, ringSettledJson), false);
        List<String> ringSettledReasons =
                (List<String>)
                        collectFailureReasons3ArgMethod.invoke(null, ringSettledAudit, 0, false);
        assertTrue(
                ringSettledReasons.contains("ringMisSlots=5"),
                "Settled mode MUST reject ringMisSlots > 0, got: " + ringSettledReasons);

        String staleSettledJson =
                "{\"ok\":true,\"passed\":false,\"lodIntegrity\":{\"outsideRdStaleLod0SlotCount\":2}}";
        Object staleSettledAudit =
                parseAuditResponseMethod.invoke(
                        null, new StubHttpResponse(200, staleSettledJson), false);
        List<String> staleSettledReasons =
                (List<String>)
                        collectFailureReasons3ArgMethod.invoke(null, staleSettledAudit, 0, false);
        assertTrue(
                staleSettledReasons.contains("staleLod0Slots=2"),
                "Settled mode MUST reject staleLod0Slots > 0, got: " + staleSettledReasons);
    }

    @Test
    void coldFrontierParseAuditResponseExtractsVanillaUnloadedOrUngeneratedColumns()
            throws Exception {
        String body =
                "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,"
                        + "\"seamMoatSkyPixelCount\":0,"
                        + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                        + "\"unbakedMoatColumns\":0,\"vanillaUnloadedOrUngeneratedColumns\":3},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                        + "\"outsideRdStaleLod0SlotCount\":0,\"mixedLodColumnCount\":0}}";
        Object sample =
                parseAuditResponseMethod.invoke(null, new StubHttpResponse(200, body), false);

        assertTrue((boolean) auditSampleParsedMethod.invoke(sample), "Response must parse cleanly");
        assertFalse((boolean) auditSampleFailedMethod.invoke(sample), "Clean audit must not fail");
        assertEquals(0, (int) auditSampleMissingColsMethod.invoke(sample));
        assertEquals(
                3,
                (int) auditSampleVanillaUnloadedMethod.invoke(sample),
                "parseAuditResponse must extract transitionBand.vanillaUnloadedOrUngeneratedColumns"
                        + " into AuditSample.vanillaUnloadedOrUngeneratedCols()");
    }

    private record StubHttpResponse(int statusCode, String body) implements HttpResponse<String> {
        @Override
        public HttpRequest request() {
            return null;
        }

        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (_, _) -> true);
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return URI.create("http://127.0.0.1:0/api/inspect/frame-audit");
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
