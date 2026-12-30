package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 * Red-lock contract tests for live VRAM sampled {@code QUAD_DATA} sentinel {@code materialId == 0}
 * detection in {@link FrameVramAuditAnalyzer} and CLI audit rejection in {@code
 * ColdFrontierAndFlightCommand} and {@code FreeCamExplorerCommand}.
 */
@Tag("fast")
final class SentinelMaterialAuditContractTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method collectFailureReasons3ArgMethod;
    private static Method parseAuditResponseMethod;
    private static Method auditSampleParsedMethod;
    private static Method auditSampleFailedMethod;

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
                        SentinelMaterialAuditContractTest.class.getClassLoader());

        Class<?> freeCamClass = Class.forName("FreeCamExplorerCommand", true, toolLoader);
        Class<?> coldClass = Class.forName("ColdFrontierAndFlightCommand", true, toolLoader);
        Class<?> auditSampleClass =
                Class.forName("ColdFrontierAndFlightCommand$AuditSample", true, toolLoader);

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
    }

    @AfterAll
    static void closeLoader() throws IOException {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    void frameVramAuditFailsWhenSampledLod1QuadDataContainsSentinelMaterialZero() {
        byte[] poisonedQuads = packVoxelQuads(15, 15, 15, 0);
        FrameVramAuditAnalyzer.AuditInput input =
                buildCleanLod1AuditInput(Map.of("sentinel_q_1_10", poisonedQuads));

        FrameVramAuditAnalyzer.AuditReport report = FrameVramAuditAnalyzer.analyze(input);

        assertEquals(0, report.insideRdMacroPixelCount());
        assertEquals(0, report.blackSectionCount());
        assertEquals(0, report.interiorSkyHolePixelCount());
        assertEquals(0, report.seamMoatSkyPixelCount());
        assertEquals(0, report.transitionBand().missingColumns());
        assertTrue(report.lodIntegrity().isClean());
        assertFalse(
                report.passed(),
                "Sampled LOD >= 1 QUAD_DATA containing materialId == 0 must fail"
                        + " FrameVramAuditAnalyzer");
    }

    @Test
    void
            frameVramAuditPassesWhenSampledLod1QuadDataHasAllNonZeroMaterialsAndIgnoresStaleOffsetSlice() {
        // Positive control A: all 4 sampled LOD 1 quads have valid non-zero materialId = 15.
        byte[] healthyQuads = packVoxelQuads(15, 15, 15, 15);
        FrameVramAuditAnalyzer.AuditReport healthyReport =
                FrameVramAuditAnalyzer.analyze(
                        buildCleanLod1AuditInput(Map.of("sentinel_q_1_10", healthyQuads)));
        assertTrue(
                healthyReport.passed(),
                "Sampled LOD 1 QUAD_DATA with all non-zero materialIds must pass audit");

        // Positive control B: stale-offset slice sentinel_q_1_999 (slot 1 voxelQuadOffset == 10)
        // containing a materialId == 0 quad must be ignored.
        byte[] stalePoisonedQuads = packVoxelQuads(15, 0, 15, 15);
        FrameVramAuditAnalyzer.AuditReport staleOffsetReport =
                FrameVramAuditAnalyzer.analyze(
                        buildCleanLod1AuditInput(Map.of("sentinel_q_1_999", stalePoisonedQuads)));
        assertTrue(
                staleOffsetReport.passed(),
                "Stale sentinel_q slice with mismatched voxelQuadOffset must be ignored");

        // Positive control C: LOD 0 slot with a non-zero slice is unaffected, and snapshots
        // without any sentinel_q_* slices continue to pass.
        FrameVramAuditAnalyzer.AuditReport lod0SliceReport =
                FrameVramAuditAnalyzer.analyze(
                        buildCleanLod1AuditInput(Map.of("sentinel_q_2_20", healthyQuads)));
        assertTrue(
                lod0SliceReport.passed(),
                "LOD 0 slot with non-zero sentinel_q slice must pass audit");

        FrameVramAuditAnalyzer.AuditReport missingSliceReport =
                FrameVramAuditAnalyzer.analyze(buildCleanLod1AuditInput(Map.of()));
        assertTrue(
                missingSliceReport.passed(),
                "Snapshot without sentinel_q_* slices must keep passing audit");
    }

    @Test
    @SuppressWarnings("unchecked")
    void cliToolsRejectFrameAuditJsonWithSentinelMaterialSlotsEvenWhenOtherMetricsAreZero()
            throws Exception {
        String sentinelJson =
                "{\"ok\":true,\"passed\":false,\"interiorSkyHolePixelCount\":0,"
                        + "\"seamMoatSkyPixelCount\":0,\"insideRdMacroPixelCount\":0,"
                        + "\"blackSectionCount\":0,\"sentinelMaterialSlotCount\":2,"
                        + "\"sentinelMaterialQuadCount\":7,"
                        + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                        + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":0,"
                        + "\"inFrustumInsideRdVramMacroColumns\":0,"
                        + "\"vanillaUnloadedOrUngeneratedColumns\":0},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                        + "\"outsideRdStaleLod0SlotCount\":0,\"outsideRdStaleLod0PixelCount\":0,"
                        + "\"retainedUnbakedHandoffLod0SlotCount\":0,\"mixedLodColumnCount\":0,"
                        + "\"disallowedLodSlotCount\":0,\"disallowedLodPixelCount\":0,"
                        + "\"insideRdEvictedSectionCount\":0}}";

        Object settledAudit =
                parseAuditResponseMethod.invoke(
                        null, new StubHttpResponse(200, sentinelJson), false);
        assertTrue((boolean) auditSampleParsedMethod.invoke(settledAudit));
        assertTrue(
                (boolean) auditSampleFailedMethod.invoke(settledAudit),
                "ColdFrontierAndFlightCommand.parseAuditResponse(inFlight=false) must mark"
                        + " failed() == true when sentinelMaterialSlotCount > 0");

        Object inFlightAudit =
                parseAuditResponseMethod.invoke(
                        null, new StubHttpResponse(200, sentinelJson), true);
        assertTrue((boolean) auditSampleParsedMethod.invoke(inFlightAudit));
        assertTrue(
                (boolean) auditSampleFailedMethod.invoke(inFlightAudit),
                "ColdFrontierAndFlightCommand.parseAuditResponse(inFlight=true) must mark"
                        + " failed() == true when sentinelMaterialSlotCount > 0");

        for (boolean frozenInstant : new boolean[] {true, false}) {
            List<String> reasons =
                    (List<String>)
                            collectFailureReasons3ArgMethod.invoke(
                                    null, settledAudit, 0, frozenInstant);
            assertFalse(
                    reasons.isEmpty(),
                    "FreeCamExplorerCommand.collectFailureReasons(frozenInstant="
                            + frozenInstant
                            + ") must return non-empty failure reasons for sentinel material");
            boolean mentionsSentinel =
                    reasons.stream().anyMatch(r -> r.toLowerCase(Locale.ROOT).contains("sentinel"));
            assertTrue(
                    mentionsSentinel,
                    "FreeCamExplorerCommand.collectFailureReasons(frozenInstant="
                            + frozenInstant
                            + ") must mention sentinel in failure reasons, got: "
                            + reasons);
        }

        // Positive control: zero sentinel material slots/quads with passed=true passes cleanly.
        String cleanJson =
                "{\"ok\":true,\"passed\":true,\"interiorSkyHolePixelCount\":0,"
                        + "\"seamMoatSkyPixelCount\":0,\"insideRdMacroPixelCount\":0,"
                        + "\"blackSectionCount\":0,\"sentinelMaterialSlotCount\":0,"
                        + "\"sentinelMaterialQuadCount\":0,"
                        + "\"transitionBand\":{\"missingColumns\":0,\"inFrustumMissingColumns\":0,"
                        + "\"unbakedMoatColumns\":0,\"insideRdVramMacroColumns\":0,"
                        + "\"inFrustumInsideRdVramMacroColumns\":0,"
                        + "\"vanillaUnloadedOrUngeneratedColumns\":0},"
                        + "\"lodIntegrity\":{\"lodRingMismatchSlotCount\":0,"
                        + "\"outsideRdStaleLod0SlotCount\":0,\"outsideRdStaleLod0PixelCount\":0,"
                        + "\"retainedUnbakedHandoffLod0SlotCount\":0,\"mixedLodColumnCount\":0,"
                        + "\"disallowedLodSlotCount\":0,\"disallowedLodPixelCount\":0,"
                        + "\"insideRdEvictedSectionCount\":0}}";
        Object cleanAudit =
                parseAuditResponseMethod.invoke(null, new StubHttpResponse(200, cleanJson), false);
        assertTrue((boolean) auditSampleParsedMethod.invoke(cleanAudit));
        assertFalse((boolean) auditSampleFailedMethod.invoke(cleanAudit));
        for (boolean frozenInstant : new boolean[] {true, false}) {
            List<String> cleanReasons =
                    (List<String>)
                            collectFailureReasons3ArgMethod.invoke(
                                    null, cleanAudit, 0, frozenInstant);
            assertTrue(
                    cleanReasons.isEmpty(),
                    "Clean frame-audit JSON with zero sentinel counts must have empty failure"
                            + " reasons (frozenInstant="
                            + frozenInstant
                            + "), got: "
                            + cleanReasons);
        }
    }

    private static FrameVramAuditAnalyzer.AuditInput buildCleanLod1AuditInput(
            Map<String, byte[]> sentinelSlices) {
        int w = 32;
        int h = 32;
        int slots = 8;

        byte[] metas = new byte[slots * SectionMetaLayout.BYTE_SIZE];
        ByteBuffer mb = ByteBuffer.wrap(metas).order(ByteOrder.LITTLE_ENDIAN);
        // Slot 1: active LOD 1 (nodeShift=0) cleanly outside RD=8 at (10, 3, 0),
        // voxelQuadOffset=10, voxelQuadCount=4.
        writeMeta(
                mb,
                1,
                10,
                3,
                0,
                10,
                4,
                1,
                SectionMetaLayout.FLAG_ACTIVE | SectionMetaLayout.FLAG_UNIFORM_LIGHT,
                0xF0);
        // Slot 2: active LOD 0 inside RD=8 at (2, 3, 0), voxelQuadOffset=20, voxelQuadCount=4.
        writeMeta(mb, 2, 2, 3, 0, 20, 4, 0, SectionMetaLayout.FLAG_ACTIVE, 0xF0);

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer.wrap(uFrame)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, 2);

        byte[] secOrder = new byte[slots * 4];
        ByteBuffer.wrap(secOrder).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 1).putInt(4, 2);

        int tilesX = (w + 31) >>> 5;
        int tilesY = (h + 31) >>> 5;
        byte[] visBytes = new byte[tilesX * tilesY * 1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] trans = new byte[w * h * 4];
        for (int sy = 0; sy < h; sy++) {
            int gpuY = h - 1 - sy;
            for (int x = 0; x < w; x++) {
                int slot = sy < 8 ? 0 : (sy < 18 ? 1 : 2);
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

        Map<String, byte[]> extraSlices = new LinkedHashMap<>();
        extraSlices.put(FrameVramAuditAnalyzer.SLICE_U_FRAME, uFrame);
        extraSlices.put(FrameVramAuditAnalyzer.SLICE_SECTION_ORDER, secOrder);
        extraSlices.put(FrameVramAuditAnalyzer.SLICE_SECTION_METAS, metas);
        extraSlices.putAll(sentinelSlices);

        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "sentinel_material_audit_test",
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
                        extraSlices);

        List<FrameVramAuditAnalyzer.ColumnAuditInfo> cols =
                List.of(
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(2, 0, 3, true, true, true),
                        new FrameVramAuditAnalyzer.ColumnAuditInfo(10, 0, 3, false, false, true));

        return new FrameVramAuditAnalyzer.AuditInput(snap, 8.0, 145.0, 8.0, 8, 144.0, slots, cols);
    }

    private static byte[] packVoxelQuads(int... materialIds) {
        ByteBuffer buf =
                ByteBuffer.allocate(materialIds.length * QuadData.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < materialIds.length; i++) {
            int word0 =
                    QuadData.packWord0Raw(i & 7, 0, 0, 1, 1, QuadDirection.UP.dir(), 0xF0, false);
            int word1 = QuadData.packWord1Raw(materialIds[i], false, false, 0, 0);
            buf.putInt(word0);
            buf.putInt(word1);
        }
        return buf.array();
    }

    private static void writeMeta(
            ByteBuffer mb,
            int slot,
            int sx,
            int sy,
            int sz,
            int voxelQuadOffset,
            int voxelQuadCount,
            int lodLevel,
            int flags,
            int uniformLightByte) {
        int off = slot * SectionMetaLayout.BYTE_SIZE;
        SectionMetaLayout.writeTo(
                new SectionMetaLayout.SectionMeta(
                        sx,
                        sy,
                        sz,
                        voxelQuadOffset,
                        voxelQuadCount,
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
