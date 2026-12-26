package dev.voxelc.debug.fabric.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CapturePreset;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.xray.PixelXRayAnalyzer;
import dev.voxelc.debug.core.xray.PixelXRayReport;
import dev.voxelc.debug.core.xray.PixelXRaySnapshot;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pure-Java contract &amp; execution tests for {@link PixelXRayBatchHelper}: validates coordinate
 * parsing boundaries, out-of-bounds / missing-coordinator / mid-capture-resize error guards,
 * all-sky 1-pass fast path, Pass-B Arena slice deduplication, full 2-pass execution across Sky /
 * Stream 0 / Stream 1 / Stream 2, and round-trip parity with {@code
 * ProbeCommand.extractBatchResultObjects}.
 */
final class PixelXRayBatchExecutionTest {

    private static final int VP_W = 16;
    private static final int VP_H = 16;

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method extractBatchResultObjectsMethod;

    @BeforeAll
    static void compileCliForRoundTripContract() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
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
                        PixelXRayBatchExecutionTest.class.getClassLoader());
        Class<?> probeClass = Class.forName("ProbeCommand", true, toolLoader);
        extractBatchResultObjectsMethod =
                probeClass.getMethod("extractBatchResultObjects", String.class);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    void parseBatchCoordsSupportsMixedFormsExact512BoundaryAndRejectsMalformedInputs() {
        List<PixelXRayBatchHelper.PixelCoord> mixed =
                PixelXRayBatchHelper.parseBatchCoords(
                        JsonParser.parseString(
                                        "[[0,0],{\"x\":15,\"y\":14},[640,360],{\"x\":1279,\"y\":719}]")
                                .getAsJsonArray());
        assertEquals(
                List.of(
                        new PixelXRayBatchHelper.PixelCoord(0, 0),
                        new PixelXRayBatchHelper.PixelCoord(15, 14),
                        new PixelXRayBatchHelper.PixelCoord(640, 360),
                        new PixelXRayBatchHelper.PixelCoord(1279, 719)),
                mixed);

        JsonArray exact512 = new JsonArray();
        for (int i = 0; i < PixelXRayBatchHelper.MAX_BATCH_PIXELS; i++) {
            JsonArray pair = new JsonArray();
            pair.add(i);
            pair.add(i + 1);
            exact512.add(pair);
        }
        List<PixelXRayBatchHelper.PixelCoord> parsed512 =
                PixelXRayBatchHelper.parseBatchCoords(exact512);
        assertEquals(512, parsed512.size());
        assertEquals(new PixelXRayBatchHelper.PixelCoord(0, 1), parsed512.getFirst());
        assertEquals(new PixelXRayBatchHelper.PixelCoord(511, 512), parsed512.getLast());

        JsonArray over513 = exact512.deepCopy();
        JsonArray extra = new JsonArray();
        extra.add(512);
        extra.add(513);
        over513.add(extra);
        assertThrows(
                IllegalArgumentException.class,
                () -> PixelXRayBatchHelper.parseBatchCoords(over513));

        assertThrows(
                IllegalArgumentException.class, () -> PixelXRayBatchHelper.parseBatchCoords(null));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[[10]]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[{\"y\":10}]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[{\"x\":10}]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[42]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[\"10,20\"]").getAsJsonArray()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PixelXRayBatchHelper.parseBatchCoords(
                                JsonParser.parseString("[null]").getAsJsonArray()));
    }

    @Test
    void executeBatchWithArmerGuardsOutOfBoundsNullArmerAndViewportResize() {
        FakeArenaMetaLookup arena = new FakeArenaMetaLookup(16_384);
        float[] vpMat = perspectiveLookNegZ(1.0f, 70.0f, 0.05f);

        List<PixelXRayBatchHelper.PixelCoord> oobCases =
                List.of(
                        new PixelXRayBatchHelper.PixelCoord(-1, 0),
                        new PixelXRayBatchHelper.PixelCoord(VP_W, 0),
                        new PixelXRayBatchHelper.PixelCoord(0, -1),
                        new PixelXRayBatchHelper.PixelCoord(0, VP_H));
        for (PixelXRayBatchHelper.PixelCoord bad : oobCases) {
            AtomicInteger armCalls = new AtomicInteger();
            String json =
                    PixelXRayBatchHelper.executeBatchWithArmer(
                                    List.of(new PixelXRayBatchHelper.PixelCoord(1, 1), bad),
                                    VP_W,
                                    VP_H,
                                    new int[] {VP_W, VP_H},
                                    vpMat,
                                    0,
                                    0,
                                    0,
                                    1f,
                                    1f,
                                    1f,
                                    arena,
                                    null,
                                    req -> {
                                        armCalls.incrementAndGet();
                                        return CompletableFuture.completedFuture(null);
                                    },
                                    () -> ClientPixelXRayService.TextureDimsSnapshot.EMPTY,
                                    PixelXRayBatchExecutionTest::syncRunner)
                            .join();
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            assertFalse(obj.get("ok").getAsBoolean());
            assertEquals("COORDINATE_OUT_OF_BOUNDS", obj.get("errorCode").getAsString());
            assertEquals(0, armCalls.get(), "Out-of-bounds batch must never arm a GPU capture");
        }

        String noArmerJson =
                PixelXRayBatchHelper.executeBatchWithArmer(
                                List.of(new PixelXRayBatchHelper.PixelCoord(2, 2)),
                                VP_W,
                                VP_H,
                                new int[] {VP_W, VP_H},
                                vpMat,
                                0,
                                0,
                                0,
                                1f,
                                1f,
                                1f,
                                arena,
                                null,
                                null,
                                () -> ClientPixelXRayService.TextureDimsSnapshot.EMPTY,
                                PixelXRayBatchExecutionTest::syncRunner)
                        .join();
        JsonObject noArmerObj = JsonParser.parseString(noArmerJson).getAsJsonObject();
        assertFalse(noArmerObj.get("ok").getAsBoolean());
        assertEquals("CAPTURE_COORDINATOR_UNAVAILABLE", noArmerObj.get("errorCode").getAsString());

        AtomicInteger resizeArmCalls = new AtomicInteger();
        CaptureSnapshot shrunkSnap =
                new CaptureSnapshot(
                        "shrunk",
                        CapturePreset.STAGE_STRIP,
                        7L,
                        8,
                        8,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(),
                        Map.of(),
                        new byte[1024 * VisBuffer64.BYTE_SIZE],
                        null,
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of());
        String resizedJson =
                PixelXRayBatchHelper.executeBatchWithArmer(
                                List.of(new PixelXRayBatchHelper.PixelCoord(12, 10)),
                                VP_W,
                                VP_H,
                                new int[] {VP_W, VP_H},
                                vpMat,
                                0,
                                0,
                                0,
                                1f,
                                1f,
                                1f,
                                arena,
                                null,
                                req -> {
                                    resizeArmCalls.incrementAndGet();
                                    return CompletableFuture.completedFuture(shrunkSnap);
                                },
                                () -> ClientPixelXRayService.TextureDimsSnapshot.EMPTY,
                                PixelXRayBatchExecutionTest::syncRunner)
                        .join();
        JsonObject resizedObj = JsonParser.parseString(resizedJson).getAsJsonObject();
        assertEquals(1, resizeArmCalls.get());
        assertFalse(resizedObj.get("ok").getAsBoolean());
        assertEquals("VIEWPORT_RESIZED_DURING_CAPTURE", resizedObj.get("errorCode").getAsString());
    }

    @Test
    void allSkyBatchTakesSinglePassFastPathWithoutInvokingRenderThreadOrPassB() {
        FakeArenaMetaLookup arena = new FakeArenaMetaLookup(16_384);
        float[] vpMat = perspectiveLookNegZ(1.0f, 70.0f, 0.05f);
        byte[] uFrame = packUFrame(vpMat, 0, 0, 0, 4, 1f, 1f, 1f);
        byte[] visBytes =
                new byte[1024 * VisBuffer64.BYTE_SIZE]; // all VisBuffer64.EMPTY_VIS_ENTRY (sky)
        byte[] trans = new byte[VP_W * VP_H * 4];
        CaptureSnapshot passASnap =
                new CaptureSnapshot(
                        "sky_p1",
                        CapturePreset.STAGE_STRIP,
                        42L,
                        VP_W,
                        VP_H,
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
                        Map.of(ClientPixelXRayService.SLICE_U_FRAME, uFrame));

        List<PixelXRayBatchHelper.PixelCoord> coords =
                List.of(
                        new PixelXRayBatchHelper.PixelCoord(0, 0),
                        new PixelXRayBatchHelper.PixelCoord(5, 3),
                        new PixelXRayBatchHelper.PixelCoord(10, 8),
                        new PixelXRayBatchHelper.PixelCoord(15, 15));

        AtomicInteger armCalls = new AtomicInteger();
        AtomicInteger renderThreadCalls = new AtomicInteger();
        String json =
                PixelXRayBatchHelper.executeBatchWithArmer(
                                coords,
                                VP_W,
                                VP_H,
                                new int[] {VP_W, VP_H},
                                vpMat,
                                0,
                                0,
                                0,
                                1f,
                                1f,
                                1f,
                                arena,
                                null,
                                req -> {
                                    armCalls.incrementAndGet();
                                    return CompletableFuture.completedFuture(passASnap);
                                },
                                () -> ClientPixelXRayService.TextureDimsSnapshot.EMPTY,
                                supplier -> {
                                    renderThreadCalls.incrementAndGet();
                                    return CompletableFuture.completedFuture(supplier.get());
                                })
                        .join();

        assertEquals(1, armCalls.get(), "All-sky batch must skip Pass-B capture");
        assertEquals(
                0,
                renderThreadCalls.get(),
                "All-sky batch must skip render-thread Pass-B planning");

        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        assertTrue(root.get("ok").getAsBoolean());
        assertTrue(root.get("batch").getAsBoolean());
        assertEquals(4, root.get("count").getAsInt());
        assertEquals(42L, root.get("captureFrameIndex").getAsLong());
        JsonArray results = root.getAsJsonArray("results");
        assertEquals(4, results.size());
        for (int i = 0; i < 4; i++) {
            JsonObject item = results.get(i).getAsJsonObject();
            assertTrue(item.get("ok").getAsBoolean());
            assertEquals(coords.get(i).x(), item.get("pixelX").getAsInt());
            assertEquals(coords.get(i).y(), item.get("pixelY").getAsInt());
            assertTrue(item.getAsJsonObject("gpu").get("isSky").getAsBoolean());
        }
    }

    @Test
    void collectKeyedArenaSlicesDeduplicatesIdenticalAndSharedSectionSlicesAcrossStreams() {
        FakeArenaMetaLookup arena = new FakeArenaMetaLookup(16_384);
        arena.putSection(
                3,
                new VmaRegionArena.ResidentSection(
                        new VmaRegionArena.SectionKey(1, 2, 3), 3, 100, 16, 0, 0, 1L),
                new SectionMetaLayout.SectionMeta(
                        1,
                        2,
                        3,
                        100,
                        16,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packLodAndFlags(0, true, false),
                        4,
                        0,
                        0,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packUniformLightAndBiomeSlot(0, 15, 2)));
        arena.putSection(
                5,
                new VmaRegionArena.ResidentSection(
                        new VmaRegionArena.SectionKey(4, 2, 5), 5, 0, 0, 20, 8, 1L),
                new SectionMetaLayout.SectionMeta(
                        4,
                        2,
                        5,
                        0,
                        0,
                        20,
                        8,
                        0,
                        SectionMetaLayout.packLodAndFlags(1, true, false, false, true, false),
                        -1,
                        0,
                        0,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packUniformLightAndBiomeSlot(
                                0, 15, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE)));

        // 1. Two pixels hitting the exact same (ownerSlot=3, localIdx=7) static voxel quad -> 4
        // slices, not 8
        Map<String, CaptureRequest.BufferSliceSpec> sameQuad = new LinkedHashMap<>();
        long vox37a = VisBuffer64.pack(0.40f, PrimId.packStaticVoxel40(3, 7));
        long vox37b = VisBuffer64.pack(0.35f, PrimId.packStaticVoxel40(3, 7));
        PixelXRayBatchHelper.collectKeyedArenaSlices(sameQuad, vox37a, arena);
        PixelXRayBatchHelper.collectKeyedArenaSlices(sameQuad, vox37b, arena);
        assertEquals(Set.of("meta_3", "lg_4", "bp_2", "vq_3_7"), sameQuad.keySet());
        assertEquals(EngineGraphResource.SECTION_METAS, sameQuad.get("meta_3").resource());
        assertEquals(3L * SectionMetaLayout.BYTE_SIZE, sameQuad.get("meta_3").byteOffset());
        assertEquals(EngineGraphResource.LIGHT_GRID_WORDS, sameQuad.get("lg_4").resource());
        assertEquals(
                4L * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION,
                sameQuad.get("lg_4").byteOffset());
        assertEquals(EngineGraphResource.BIOME_PALETTES, sameQuad.get("bp_2").resource());
        assertEquals(
                2L * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION,
                sameQuad.get("bp_2").byteOffset());
        assertEquals(EngineGraphResource.QUADS, sameQuad.get("vq_3_7").resource());
        assertEquals((100L + 7L) * QuadData.BYTE_SIZE, sameQuad.get("vq_3_7").byteOffset());

        // 2. Same ownerSlot=3 with different localIdx=7 and localIdx=9 -> shared meta/lg/bp + 2
        // distinct vq slices
        long vox39 = VisBuffer64.pack(0.30f, PrimId.packStaticVoxel40(3, 9));
        PixelXRayBatchHelper.collectKeyedArenaSlices(sameQuad, vox39, arena);
        assertEquals(Set.of("meta_3", "lg_4", "bp_2", "vq_3_7", "vq_3_9"), sameQuad.keySet());
        assertEquals((100L + 9L) * QuadData.BYTE_SIZE, sameQuad.get("vq_3_9").byteOffset());

        // 3. Static general quad -> emits meta_5 + gq_5_2 without sidecar slices
        Map<String, CaptureRequest.BufferSliceSpec> genSlices = new LinkedHashMap<>();
        long gen52 = VisBuffer64.pack(0.25f, PrimId.packStaticGeneral40(5, 2));
        PixelXRayBatchHelper.collectKeyedArenaSlices(genSlices, gen52, arena);
        assertEquals(Set.of("meta_5", "gq_5_2"), genSlices.keySet());
        assertEquals(EngineGraphResource.STATIC_GENERAL_QUADS, genSlices.get("gq_5_2").resource());
        assertEquals(
                (20L + 2L) * GeneralQuadLayout.BYTE_SIZE, genSlices.get("gq_5_2").byteOffset());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, genSlices.get("gq_5_2").byteLength());

        // 4. Dynamic general quad -> emits dq_<dynIdx> and NO meta_ slice
        Map<String, CaptureRequest.BufferSliceSpec> dynSlices = new LinkedHashMap<>();
        long dyn11 = VisBuffer64.pack(0.50f, PrimId.packDynamic40(11));
        PixelXRayBatchHelper.collectKeyedArenaSlices(dynSlices, dyn11, arena);
        PixelXRayBatchHelper.collectKeyedArenaSlices(dynSlices, dyn11, arena);
        assertEquals(Set.of("dq_11"), dynSlices.keySet());
        assertEquals(EngineGraphResource.DYNAMIC_GENERAL_QUADS, dynSlices.get("dq_11").resource());
        assertEquals(11L * GeneralQuadLayout.BYTE_SIZE, dynSlices.get("dq_11").byteOffset());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, dynSlices.get("dq_11").byteLength());
    }

    @Test
    void populateKeyedArenaSlicesAttachesCutoutMaskFromArenaMetaLookup() {
        FakeArenaMetaLookup arena = new FakeArenaMetaLookup(16_384);
        int[] maskWords = new int[MacroMaskHeaderLayout.wordCountForGrid(16, 16)];
        Arrays.fill(maskWords, 0x55555555); // every 2-bit cell = STATE_SOLID (1)
        int maskId =
                arena.macroMaskRegistry()
                        .registerPrebaked(
                                "test:leaf",
                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                16,
                                16,
                                1,
                                maskWords);
        assertTrue(maskId > 0);

        int ownerSlot = 2;
        int localIdx = 0;
        long vis = VisBuffer64.pack(0.05f / 4.0f, PrimId.packStaticGeneral40(ownerSlot, localIdx));
        SectionMetaLayout.SectionMeta meta =
                new SectionMetaLayout.SectionMeta(
                        0,
                        0,
                        -1,
                        0,
                        0,
                        0,
                        1,
                        0,
                        SectionMetaLayout.packLodAndFlags(0, true, false, false, true, false),
                        -1,
                        0,
                        0,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packUniformLightAndBiomeSlot(
                                9, 14, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE));
        int packedMeta =
                GeneralQuadLayout.LAYER_CUTOUT
                        | (GeneralQuadLayout.ALPHA_CUTOFF_0_5 << 2)
                        | GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT
                        | (12 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        GeneralQuadLayout.GeneralQuad gq =
                new GeneralQuadLayout.GeneralQuad(
                        0.0f,
                        0.0f,
                        13.0f,
                        packedMeta,
                        2.0f,
                        0.0f,
                        0.0f,
                        0xFFFFFFFF,
                        0.0f,
                        2.0f,
                        0.0f,
                        GeneralQuadLayout.packCutoutMaskAndOct16(maskId, 128, 128),
                        0.0f,
                        0.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        0,
                        0);

        CaptureSnapshot snapB =
                new CaptureSnapshot(
                        "mask_p2",
                        CapturePreset.RAW_SLICE,
                        2L,
                        VP_W,
                        VP_H,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        Map.of(),
                        Map.of(),
                        "present_transition",
                        null,
                        0L,
                        null,
                        Map.of("meta_2", serializeMeta(meta), "gq_2_0", serializeGeneralQuad(gq)));

        float[] vpMat = perspectiveLookNegZ(1.0f, 70.0f, 0.05f);
        PixelXRaySnapshot.Builder sb =
                new PixelXRaySnapshot.Builder(VP_W, VP_H, vpMat)
                        .cameraSection(0, 0, 0)
                        .cameraFrac(1.0f, 1.0f, 1.0f)
                        .visCenterOnly(vis);
        PixelXRayBatchHelper.populateKeyedArenaSlices(sb, vis, snapB, arena, null);

        PixelXRayReport report = PixelXRayAnalyzer.analyze(sb.build(), 8, 8, VP_W, VP_H);
        assertTrue(report.ok(), report.error());
        assertEquals(
                MacroMaskHeaderLayout.MaskClassification.OPAQUE, report.cutoutMaskClassification());
        assertEquals(maskId, report.cutoutMaskId());
    }

    @Test
    void
            fullTwoPassBatchDecodesAllStreamsAndRoundTripsThroughProbeCommandExtractBatchResultObjects()
                    throws Exception {
        float[] vpMat = perspectiveLookNegZ(1.0f, 70.0f, 0.05f);
        FakeArenaMetaLookup arena = new FakeArenaMetaLookup(16_384);

        // Slot 1: Stream 0 static voxel (LOD 0, lightGridSlot=0, biomePaletteSlot=0)
        SectionMetaLayout.SectionMeta meta1 =
                new SectionMetaLayout.SectionMeta(
                        0,
                        0,
                        -1,
                        10,
                        4,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packLodAndFlags(0, true, false),
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packUniformLightAndBiomeSlot(0, 15, 0));
        arena.putSection(
                1,
                new VmaRegionArena.ResidentSection(
                        new VmaRegionArena.SectionKey(0, 0, -1), 1, 10, 4, 0, 0, 1L),
                meta1);

        // Slot 2: Stream 1 static general (LOD 1, uniform light, no lightGrid/biomePalette)
        SectionMetaLayout.SectionMeta meta2 =
                new SectionMetaLayout.SectionMeta(
                        0,
                        0,
                        -1,
                        0,
                        0,
                        4,
                        2,
                        0,
                        SectionMetaLayout.packLodAndFlags(1, true, false, false, true, false),
                        -1,
                        0,
                        0,
                        0,
                        0,
                        0,
                        SectionMetaLayout.packUniformLightAndBiomeSlot(
                                4, 13, SectionMetaLayout.BIOME_PALETTE_SLOT_NONE));
        arena.putSection(
                2,
                new VmaRegionArena.ResidentSection(
                        new VmaRegionArena.SectionKey(0, 0, -1), 2, 0, 0, 4, 2, 1L),
                meta2);

        List<PixelXRayBatchHelper.PixelCoord> coords =
                List.of(
                        new PixelXRayBatchHelper.PixelCoord(1, 1), // Pixel 0: Sky
                        new PixelXRayBatchHelper.PixelCoord(
                                4, 5), // Pixel 1: Stream 0 static voxel (slot=1, idx=0, lod=0)
                        new PixelXRayBatchHelper.PixelCoord(
                                8, 8), // Pixel 2: Stream 1 static general (slot=2, idx=0, lod=1)
                        new PixelXRayBatchHelper.PixelCoord(
                                12, 11) // Pixel 3: Stream 2 dynamic general (dynIdx=5)
                        );

        byte[] visBytes = new byte[1024 * VisBuffer64.BYTE_SIZE];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        putVisPixel(vb, 1, 1, VisBuffer64.EMPTY_VIS_ENTRY);
        putVisPixel(vb, 4, 5, VisBuffer64.pack(0.05f / 4.0f, PrimId.packStaticVoxel40(1, 0)));
        putVisPixel(vb, 8, 8, VisBuffer64.pack(0.05f / 4.0f, PrimId.packStaticGeneral40(2, 0)));
        putVisPixel(vb, 12, 11, VisBuffer64.pack(0.05f / 2.0f, PrimId.packDynamic40(5)));

        byte[] trans = new byte[VP_W * VP_H * 4];
        // Pixel 1 (x=4, screenY=5 -> gpuY=10): distinct RGBA8 (51, 153, 204, 255) == [0.2, 0.6,
        // 0.8, 1.0]
        int p1GpuY = VP_H - 1 - 5;
        int p1Off = (p1GpuY * VP_W + 4) * 4;
        trans[p1Off] = (byte) 51;
        trans[p1Off + 1] = (byte) 153;
        trans[p1Off + 2] = (byte) 204;
        trans[p1Off + 3] = (byte) 255;

        byte[] uFrame = packUFrame(vpMat, 0, 0, 0, 4, 1.0f, 1.0f, 1.0f);
        byte[] secOrder = new byte[16];
        ByteBuffer.wrap(secOrder).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 1).putInt(4, 2);

        CaptureSnapshot snapA =
                new CaptureSnapshot(
                        "batch_p1",
                        CapturePreset.STAGE_STRIP,
                        99L,
                        VP_W,
                        VP_H,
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
                                ClientPixelXRayService.SLICE_U_FRAME, uFrame,
                                ClientPixelXRayService.SLICE_SECTION_ORDER, secOrder));

        // Real Pass-B Arena + Dynamic slices matching exact requested keys
        QuadData voxQuad =
                new QuadData(0, 0, 12, 2, 2, QuadDirection.SOUTH, 3, 3, 2, 1, true, 17, false, 3);
        byte[] lg0 = new byte[SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION];
        Arrays.fill(lg0, (byte) ((14 << 4) | 7));
        byte[] bp0 = new byte[SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION];
        ByteBuffer.wrap(bp0).order(ByteOrder.LITTLE_ENDIAN).putInt(3 * 4, 0xFF55AA33);

        int genMeta =
                GeneralQuadLayout.LAYER_CUTOUT
                        | (GeneralQuadLayout.ALPHA_CUTOFF_0_5 << 2)
                        | (29 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        GeneralQuadLayout.GeneralQuad genQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0.0f,
                        0.0f,
                        13.0f,
                        genMeta,
                        2.0f,
                        0.0f,
                        0.0f,
                        0xFFFFFFFF,
                        0.0f,
                        2.0f,
                        0.0f,
                        (12 << 8) | 6,
                        0.0f,
                        0.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        0,
                        0);

        int dynMeta =
                GeneralQuadLayout.LAYER_OPAQUE
                        | GeneralQuadLayout.META_IS_CAMERA_RELATIVE
                        | (19 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        GeneralQuadLayout.GeneralQuad dynQuad =
                new GeneralQuadLayout.GeneralQuad(
                        -1.0f,
                        -1.0f,
                        -2.0f,
                        dynMeta,
                        2.0f,
                        0.0f,
                        0.0f,
                        0xFFCC8844,
                        0.0f,
                        2.0f,
                        0.0f,
                        (11 << 8) | 5,
                        0.0f,
                        0.0f,
                        1.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        0,
                        0);

        Map<String, byte[]> passBSlices =
                Map.of(
                        "meta_1", serializeMeta(meta1),
                        "vq_1_0", serializeQuadData(voxQuad),
                        "lg_0", lg0,
                        "bp_0", bp0,
                        "meta_2", serializeMeta(meta2),
                        "gq_2_0", serializeGeneralQuad(genQuad),
                        "dq_5", serializeGeneralQuad(dynQuad));

        List<CaptureRequest> capturedRequests = new ArrayList<>();
        Function<CaptureRequest, CompletableFuture<CaptureSnapshot>> armer =
                req -> {
                    capturedRequests.add(req);
                    if (capturedRequests.size() == 1) {
                        return CompletableFuture.completedFuture(snapA);
                    }
                    Map<String, byte[]> requestedData = new LinkedHashMap<>();
                    for (CaptureRequest.BufferSliceSpec spec : req.extraSlices()) {
                        byte[] bytes = passBSlices.get(spec.key());
                        assertNotNull(
                                bytes, "Unexpected Pass-B slice key requested: " + spec.key());
                        requestedData.put(spec.key(), bytes);
                    }
                    CaptureSnapshot snapB =
                            new CaptureSnapshot(
                                    "batch_p2",
                                    CapturePreset.RAW_SLICE,
                                    103L,
                                    VP_W,
                                    VP_H,
                                    ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                                    1,
                                    false,
                                    false,
                                    Map.of(),
                                    Map.of(),
                                    null,
                                    null,
                                    Map.of(),
                                    Map.of(),
                                    "present_transition",
                                    null,
                                    0L,
                                    null,
                                    requestedData);
                    return CompletableFuture.completedFuture(snapB);
                };

        String batchJson =
                PixelXRayBatchHelper.executeBatchWithArmer(
                                coords,
                                VP_W,
                                VP_H,
                                new int[] {VP_W, VP_H},
                                vpMat,
                                0,
                                0,
                                0,
                                1.0f,
                                1.0f,
                                1.0f,
                                arena,
                                null,
                                armer,
                                () -> ClientPixelXRayService.TextureDimsSnapshot.EMPTY,
                                PixelXRayBatchExecutionTest::syncRunner)
                        .join();

        assertEquals(
                2,
                capturedRequests.size(),
                "Mixed sky + geometry batch must arm Pass-A and Pass-B exactly once each");
        assertEquals(CapturePreset.STAGE_STRIP, capturedRequests.get(0).preset());
        assertEquals(CapturePreset.RAW_SLICE, capturedRequests.get(1).preset());

        Set<String> passBKeys =
                capturedRequests.get(1).extraSlices().stream()
                        .map(CaptureRequest.BufferSliceSpec::key)
                        .collect(Collectors.toSet());
        assertEquals(
                Set.of("meta_1", "vq_1_0", "lg_0", "bp_0", "meta_2", "gq_2_0", "dq_5"), passBKeys);

        JsonObject root = JsonParser.parseString(batchJson).getAsJsonObject();
        assertTrue(root.get("ok").getAsBoolean());
        assertTrue(root.get("batch").getAsBoolean());
        assertEquals(4, root.get("count").getAsInt());
        JsonArray results = root.getAsJsonArray("results");
        assertEquals(4, results.size());

        // Pixel 0: Sky
        JsonObject gpu0 = results.get(0).getAsJsonObject().getAsJsonObject("gpu");
        assertTrue(gpu0.get("isSky").getAsBoolean());
        assertEquals(-1, gpu0.getAsJsonObject("lodProbe").get("clipmapLod").getAsInt());

        // Pixel 1: Stream 0 static voxel (LOD 0) + AFTER_TRANSLUCENT RGBA
        JsonObject gpu1 = results.get(1).getAsJsonObject().getAsJsonObject("gpu");
        assertTrue(gpu1.get("ok").getAsBoolean());
        assertFalse(gpu1.get("isSky").getAsBoolean());
        assertEquals(PrimId.STREAM_STATIC_VOXEL_8B, gpu1.get("streamType").getAsInt());
        assertEquals(0, gpu1.getAsJsonObject("lodProbe").get("clipmapLod").getAsInt());
        assertEquals(17, gpu1.get("materialId").getAsInt());
        assertEquals(14, gpu1.get("skyLight").getAsInt());
        assertEquals(7, gpu1.get("blockLight").getAsInt());
        assertEquals("0xFF55AA33", gpu1.get("biomeTintArgbHex").getAsString());
        JsonArray rgba1 = gpu1.getAsJsonObject("stageColors").getAsJsonArray("4_after_translucent");
        assertNotNull(rgba1, "Pixel 1 must decode 4_after_translucent RGBA");
        assertEquals(4, rgba1.size());
        assertEquals(0.2, rgba1.get(0).getAsDouble(), 1e-3);
        assertEquals(0.6, rgba1.get(1).getAsDouble(), 1e-3);
        assertEquals(0.8, rgba1.get(2).getAsDouble(), 1e-3);
        assertEquals(1.0, rgba1.get(3).getAsDouble(), 1e-3);

        // Pixel 2: Stream 1 static general (LOD 1) + sidecar
        JsonObject gpu2 = results.get(2).getAsJsonObject().getAsJsonObject("gpu");
        assertTrue(gpu2.get("ok").getAsBoolean());
        assertFalse(gpu2.get("isSky").getAsBoolean());
        assertEquals(PrimId.STREAM_STATIC_GENERAL_80B, gpu2.get("streamType").getAsInt());
        assertEquals(1, gpu2.getAsJsonObject("lodProbe").get("clipmapLod").getAsInt());
        assertEquals(29, gpu2.get("materialId").getAsInt());
        assertEquals(0, gpu2.get("lodProfileId").getAsInt());
        assertEquals(12, gpu2.get("skyLight").getAsInt());
        assertEquals(6, gpu2.get("blockLight").getAsInt());

        // Pixel 3: Stream 2 dynamic general
        JsonObject gpu3 = results.get(3).getAsJsonObject().getAsJsonObject("gpu");
        assertTrue(gpu3.get("ok").getAsBoolean());
        assertFalse(gpu3.get("isSky").getAsBoolean());
        assertEquals(PrimId.STREAM_DYNAMIC_GENERAL_80B, gpu3.get("streamType").getAsInt());
        assertEquals(5, gpu3.get("localOrDynamicIndex").getAsInt());
        assertTrue(gpu3.get("tierInfo").getAsString().contains("bindlessSlot=19"));
        assertEquals(11, gpu3.get("skyLight").getAsInt());
        assertEquals(5, gpu3.get("blockLight").getAsInt());

        // Round-trip contract through compiled ProbeCommand.extractBatchResultObjects(batchJson)
        @SuppressWarnings("unchecked")
        List<String> extracted =
                (List<String>) extractBatchResultObjectsMethod.invoke(null, batchJson);
        assertEquals(
                4,
                extracted.size(),
                "ProbeCommand.extractBatchResultObjects must extract all 4 batch pixel objects");

        boolean[] expectedSky = {true, false, false, false};
        int[] expectedLod = {-1, 0, 1, -1};
        for (int i = 0; i < 4; i++) {
            JsonObject parsedItem = JsonParser.parseString(extracted.get(i)).getAsJsonObject();
            JsonObject gpu = parsedItem.getAsJsonObject("gpu");
            assertEquals(
                    expectedSky[i],
                    gpu.get("isSky").getAsBoolean(),
                    "Round-trip isSky mismatch at index " + i);
            assertEquals(
                    expectedLod[i],
                    gpu.getAsJsonObject("lodProbe").get("clipmapLod").getAsInt(),
                    "Round-trip clipmapLod mismatch at index " + i);
        }
    }

    private static CompletableFuture<PixelXRayBatchHelper.BatchPassBPlan> syncRunner(
            Supplier<PixelXRayBatchHelper.BatchPassBPlan> supplier) {
        return CompletableFuture.completedFuture(supplier.get());
    }

    private static void putVisPixel(ByteBuffer vb, int screenX, int screenY, long visEntry) {
        int gpuY = VP_H - 1 - screenY;
        int idx = VisBuffer64.tileSubblockIndex(screenX, gpuY, VP_W);
        vb.putLong(idx * VisBuffer64.BYTE_SIZE, visEntry);
    }

    private static byte[] packUFrame(
            float[] vpMat,
            int secX,
            int secY,
            int secZ,
            int activeSlots,
            float fracX,
            float fracY,
            float fracZ) {
        byte[] bytes = new byte[FrameUniformsLayout.BYTE_SIZE];
        ByteBuffer fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            fb.putFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4, vpMat[i]);
        }
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS, secX);
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 4, secY);
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 8, secZ);
        fb.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, activeSlots);
        fb.putFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST, fracX);
        fb.putFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 4, fracY);
        fb.putFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 8, fracZ);
        return bytes;
    }

    private static byte[] serializeMeta(SectionMetaLayout.SectionMeta meta) {
        byte[] bytes = new byte[SectionMetaLayout.BYTE_SIZE];
        SectionMetaLayout.writeTo(meta, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), 0);
        return bytes;
    }

    private static byte[] serializeQuadData(QuadData quad) {
        byte[] bytes = new byte[QuadData.BYTE_SIZE];
        quad.writeTo(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), 0);
        return bytes;
    }

    private static byte[] serializeGeneralQuad(GeneralQuadLayout.GeneralQuad quad) {
        byte[] bytes = new byte[GeneralQuadLayout.BYTE_SIZE];
        GeneralQuadLayout.writeTo(quad, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), 0);
        return bytes;
    }

    private static float[] perspectiveLookNegZ(float aspect, float fovYDeg, float near) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(fovYDeg * 0.5)));
        float[] m = new float[16];
        m[0] = f / aspect;
        m[5] = -f;
        m[10] = 0.0f;
        m[11] = -1.0f;
        m[14] = near;
        return m;
    }

    private static final class FakeArenaMetaLookup implements PixelXRayBatchHelper.ArenaMetaLookup {
        private final int maxResidentSections;
        private final Map<Integer, VmaRegionArena.ResidentSection> sections = new HashMap<>();
        private final Map<Integer, SectionMetaLayout.SectionMeta> metas = new HashMap<>();
        private final MacroMaskRegistry macroMaskRegistry = new MacroMaskRegistry();

        FakeArenaMetaLookup(int maxResidentSections) {
            this.maxResidentSections = maxResidentSections;
        }

        void putSection(
                int slot,
                VmaRegionArena.ResidentSection section,
                SectionMetaLayout.SectionMeta meta) {
            sections.put(slot, section);
            metas.put(slot, meta);
        }

        @Override
        public int maxResidentSections() {
            return maxResidentSections;
        }

        @Override
        public VmaRegionArena.ResidentSection residentSectionAtSlot(int slot) {
            return sections.get(slot);
        }

        @Override
        public SectionMetaLayout.SectionMeta sectionMetaAtSlot(int slot) {
            return metas.get(slot);
        }

        @Override
        public MacroMaskRegistry macroMaskRegistry() {
            return macroMaskRegistry;
        }
    }
}
