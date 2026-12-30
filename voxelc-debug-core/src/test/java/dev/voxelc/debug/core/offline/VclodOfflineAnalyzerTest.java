package dev.voxelc.debug.core.offline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 unit &amp; synthetic fault-injection tests for {@link VclodPackReader} and {@link
 * VclodOfflineAnalyzer}.
 */
final class VclodOfflineAnalyzerTest {

    private static VclodV5Codec.PageNodeEntry makeSectionNode(
            int lodLevel,
            int nodeShift,
            int originCx,
            int originSy,
            int originCz,
            byte uniformLight,
            boolean fine1m,
            boolean waterSurface,
            double localCellYIndex) {
        long nk =
                PackedNodeKey.pack(
                        nodeShift,
                        originCx >> nodeShift,
                        originCz >> nodeShift,
                        originSy >> nodeShift);
        int qy = Math.clamp((int) Math.floor(localCellYIndex), 0, 15);
        int w0 = QuadData.packWord0Raw(0, qy, 0, 16, 16, QuadDirection.UP.dir(), 0, waterSurface);
        int matId = waterSurface ? 2 : 1;
        int w1 = QuadData.packWord1Raw(matId, waterSurface, false, 0, 0);
        // Encode directly using materialIds 1/2 which we'll write via encodeRawPage's lookup
        return new VclodV5Codec.PageNodeEntry(
                nk,
                (byte) lodLevel,
                (byte) 0xFF,
                uniformLight,
                (short) 0x7FFF,
                (short) (originSy * 16),
                (short) (originSy * 16 + (16 << nodeShift) - 1),
                new int[] {w0, w1},
                new int[0],
                new int[] {0, waterSurface ? 0x803F76E4 : 0xFF4F8F32},
                new byte[0],
                fine1m);
    }

    private static byte[] encodeSegmentRecord(
            int lodLevel,
            int pageX,
            int pageZ,
            int geometryEpoch,
            long opticalPolicyHash,
            List<VclodV5Codec.PageNodeEntry> nodes) {
        VclodCodec.ReusableByteBuffer raw = new VclodCodec.ReusableByteBuffer(16_384);
        VclodCodec.MaterialKeyLookup matLookup =
                id ->
                        id == 2
                                ? new VclodCodec.MaterialKey(
                                        "minecraft:block/water_still",
                                        VclodCodec.MaterialKey.ROLE_FLUID)
                                : (id == 1
                                        ? new VclodCodec.MaterialKey(
                                                "minecraft:block/grass_block_top",
                                                VclodCodec.MaterialKey.ROLE_TOP)
                                        : VclodCodec.MaterialKey.SENTINEL);
        int rawLen = VclodV5Codec.encodeRawPage(nodes, matLookup, raw);
        ByteBuffer rawWrap = ByteBuffer.wrap(raw.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        int crc32 = VclodV5Codec.computeCrc32(rawWrap, 0, rawLen);
        LZ4Compressor comp = LZ4Factory.fastestInstance().fastCompressor();
        byte[] compBytes = comp.compress(raw.array(), 0, rawLen);
        int totalLen =
                geometryEpoch >= VclodV5SegmentFormat.TRAILER_CRC_MIN_GEOMETRY_EPOCH
                        ? (int) VclodV5SegmentFormat.totalRecordBytes(compBytes.length)
                        : (VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES + compBytes.length);
        ByteBuffer out = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeRecordPrefix(
                out, 0, VclodV5Codec.packPageKey(lodLevel, pageX, pageZ), compBytes.length);
        VclodV5Codec.writeHeader(
                out,
                VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                geometryEpoch,
                opticalPolicyHash,
                nodes.size(),
                rawLen,
                crc32);
        out.position(VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES);
        out.put(compBytes);
        if (geometryEpoch >= VclodV5SegmentFormat.TRAILER_CRC_MIN_GEOMETRY_EPOCH) {
            int trailerCrc =
                    VclodV5SegmentFormat.computeRecordTrailerCrc32(out, 0, compBytes.length);
            VclodV5SegmentFormat.writeRecordTrailerCrc32(out, 0, compBytes.length, trailerCrc);
        }
        return out.array();
    }

    private static void writePackFile(Path dir, String fileName, List<byte[]> records)
            throws IOException {
        Files.createDirectories(dir);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (byte[] r : records) {
            baos.writeBytes(r);
        }
        Files.write(dir.resolve(fileName), baos.toByteArray());
    }

    @Test
    void healthyPackPassesAuditWithZeroDefectsAndAccurateSummary(@TempDir Path dir)
            throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        List<VclodV5Codec.PageNodeEntry> l1Nodes = new ArrayList<>();
        // Small 3x3 columns at cx=0..2, cz=0..2 with continuous strata sy=3,4 and flat water sy=3
        // top (62.888m)
        for (int cz = 0; cz <= 2; cz++) {
            for (int cx = 0; cx <= 2; cx++) {
                l1Nodes.add(makeSectionNode(1, 0, cx, 3, cz, (byte) 0xF0, false, true, 7));
                l1Nodes.add(makeSectionNode(1, 0, cx, 2, cz, (byte) 0x50, false, false, 7));
            }
        }
        // Matching L2 rollup at (px=0, pz=0): nodeShift=2 covers cx=0..3, cz=0..3, sy=0..3 (topY =
        // 64 - inset = 63.888m).
        List<VclodV5Codec.PageNodeEntry> l2Nodes =
                List.of(makeSectionNode(2, 2, 0, 0, 0, (byte) 0xF0, false, true, 15));

        byte[] rec1Old =
                encodeSegmentRecord(
                        1, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1Nodes.subList(0, 2));
        byte[] rec1Live =
                encodeSegmentRecord(1, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1Nodes);
        byte[] rec2Live =
                encodeSegmentRecord(2, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l2Nodes);
        writePackFile(pyramid, "pack_0000.vclod5", List.of(rec1Old, rec1Live, rec2Live));

        VclodPackReader.PackIndex index = VclodPackReader.readDirectory(dir);
        assertEquals(2, index.latestPages().size());
        assertEquals(3, index.totalRecordCount());

        VclodOfflineAnalyzer.SummaryReport summary = VclodOfflineAnalyzer.summarize(index);
        assertTrue(summary.deadBytes() > 0, "Superseded rec1Old must count as dead bytes");
        assertTrue(summary.fragmentationRatio() > 0.0);
        assertEquals(0, summary.staleEpochPageCount());

        VclodOfflineAnalyzer.AuditReport audit = VclodOfflineAnalyzer.audit(index, 1L);
        assertEquals(0, audit.staleEpochCount());
        assertEquals(0, audit.verticalStrataBreakCount());
        assertEquals(0, audit.crossLodWaterElevationStepCount());
        assertEquals(0, audit.rollupOrphanCount());
        assertEquals(0, audit.zeroLightSurfaceCount());
        assertEquals(0, audit.isolatedEmptyColumnCount());
        assertEquals(0, audit.subterraneanFullSkyCount());
        assertEquals(0, audit.unloadedRimWallAsymmetryCount());
        assertEquals(0, audit.l2CheckerboardSkyGridCount());

        // Column inspect
        String colJson = VclodOfflineAnalyzer.inspectColumnJson(index, 1, 1);
        JsonObject colObj = JsonParser.parseString(colJson).getAsJsonObject();
        assertTrue(colObj.get("ok").getAsBoolean());
        assertTrue(colObj.getAsJsonArray("sections").size() >= 2);
        assertTrue(colJson.contains("water_still"));

        // Page inspect
        String pageJson = VclodOfflineAnalyzer.inspectPageJson(index, 1, 0, 0);
        JsonObject pageObj = JsonParser.parseString(pageJson).getAsJsonObject();
        assertTrue(pageObj.get("ok").getAsBoolean());
        assertEquals(l1Nodes.size(), pageObj.get("entryCount").getAsInt());

        // Map JSON + PNG export
        Path pngOut = dir.resolve("lod_map.png");
        String mapJson = VclodOfflineAnalyzer.exportMapJsonAndPng(index, pngOut);
        JsonObject mapObj = JsonParser.parseString(mapJson).getAsJsonObject();
        assertTrue(mapObj.get("ok").getAsBoolean());
        assertTrue(Files.size(pngOut) > 64);
        byte[] pngHead = Files.readAllBytes(pngOut);
        assertEquals((byte) 0x89, pngHead[0]);
        assertEquals('P', (char) pngHead[1]);
    }

    @Test
    void auditDetectsAllFiveSyntheticCorruptionDefectClasses(@TempDir Path dir) throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        List<VclodV5Codec.PageNodeEntry> l1Page0 = new ArrayList<>();
        // Populate 3x3 ring around (6, 6) leaving (6, 6) completely empty -> isolatedEmptyColumn
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                l1Page0.add(
                        makeSectionNode(1, 0, 6 + dx, 4, 6 + dz, (byte) 0xF0, dx == -1, false, 5));
            }
        }
        // Vertical strata break in (5, 5): upper section sy=6 occupied, sy=5 missing, sy=4 present
        l1Page0.add(makeSectionNode(1, 0, 5, 6, 5, (byte) 0xF0, false, false, 4));

        // Zero-light top surface section at (1, 1) sy=4 with uniformLight=0
        l1Page0.add(makeSectionNode(1, 0, 1, 4, 1, (byte) 0x00, false, false, 7));

        // Cross-LOD water elevation step at (3, 3): L1 water at sy=3, qy=7 -> topY ~ 63.888
        l1Page0.add(makeSectionNode(1, 0, 3, 3, 3, (byte) 0xF0, false, true, 7));
        // L2 rollup at (px=0, pz=0) has L2 water at sy=0, qy=14 -> 60 - inset (~59.888, delta =
        // 4.0m > 0.15m!)
        List<VclodV5Codec.PageNodeEntry> l2Page0 =
                List.of(makeSectionNode(2, 2, 0, 0, 0, (byte) 0xF0, false, true, 14));

        // Rollup orphan: L1 page at (px=2, pz=0) with ZERO L2/L3/L4 page covering (px=2, pz=0)
        List<VclodV5Codec.PageNodeEntry> l1OrphanPage =
                List.of(makeSectionNode(1, 0, 32, 4, 0, (byte) 0xF0, false, false, 5));

        // Stale epoch: page encoded with CURRENT_GEOMETRY_EPOCH - 1 must be flagged by header epoch
        // validation.
        List<VclodV5Codec.PageNodeEntry> staleNodes =
                List.of(makeSectionNode(2, 2, -64, 0, 0, (byte) 0xF0, false, false, 5));

        writePackFile(
                pyramid,
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                1, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1Page0),
                        encodeSegmentRecord(
                                2, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l2Page0),
                        encodeSegmentRecord(
                                1, 2, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1OrphanPage),
                        encodeSegmentRecord(
                                2,
                                -1,
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH - 1,
                                1L,
                                staleNodes)));

        VclodPackReader.PackIndex index = VclodPackReader.readDirectory(dir);
        VclodOfflineAnalyzer.AuditReport audit = VclodOfflineAnalyzer.audit(index, 1L);

        assertTrue(audit.staleEpochCount() >= 1, "Must detect stale epoch page");
        assertTrue(
                audit.isolatedEmptyColumnCount() >= 1,
                "Must detect isolated empty column at (6,6)");
        assertTrue(
                audit.verticalStrataBreakCount() >= 1,
                "Must detect vertical strata break at (5,5)");
        assertTrue(audit.rollupOrphanCount() >= 1, "Must detect rollup orphan at (px=2,pz=0)");
        assertTrue(
                audit.crossLodWaterElevationStepCount() >= 1,
                "Must detect >0.15m cross-LOD water step at (3,3)");
        assertTrue(
                audit.zeroLightSurfaceCount() >= 1,
                "Must detect sunlit uniformLight==0 surface at (1,1)");
        assertFalse(audit.passed());

        // Verify VclodInspectCli + VclodOfflineHttpRouter parity
        ByteArrayOutputStream cliOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
        int rcStrict =
                VclodInspectCli.run(
                        new String[] {"audit", dir.toString(), "--strict"},
                        new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                        new PrintStream(cliErr, true, StandardCharsets.UTF_8));
        assertEquals(1, rcStrict, "Strict CLI audit must exit 1 on synthetic defects");
        String cliSummaryJson =
                VclodOfflineHttpRouter.handleOfflineRequest("summary", new JsonObject(), dir);
        assertTrue(
                JsonParser.parseString(cliSummaryJson).getAsJsonObject().get("ok").getAsBoolean());
    }

    @Test
    void auditIgnoresSubterraneanCaveWaterBuriedUnderSolidSuperNodeSurface(@TempDir Path dir)
            throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        // L1 column (0,0) has open-sky surface water at sy=3, qy=7 (topY=63.888m)
        List<VclodV5Codec.PageNodeEntry> l1Page0 =
                List.of(makeSectionNode(1, 0, 0, 3, 0, (byte) 0xF0, false, true, 7));
        // L2 super-node (originSy=0, nodeShift=2, span 64m) has sunlit solid surface at qy=15
        // (y=64.0m)
        // AND buried cave water at qy=5 (y=23.888m) — must NOT trigger a 40m cross-LOD water step.
        long nkL2 = PackedNodeKey.pack(2, 0, 0, 0);
        int surfW0 = QuadData.packWord0Raw(0, 15, 0, 16, 16, QuadDirection.UP.dir(), 0, false);
        int surfW1 = QuadData.packWord1Raw(1, false, false, 0, 0);
        int caveWaterW0 = QuadData.packWord0Raw(0, 5, 0, 16, 16, QuadDirection.UP.dir(), 0, true);
        int caveWaterW1 = QuadData.packWord1Raw(2, true, false, 0, 0);
        VclodV5Codec.PageNodeEntry l2Super =
                new VclodV5Codec.PageNodeEntry(
                        nkL2,
                        (byte) 2,
                        (byte) 0xFF,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 0,
                        (short) 63,
                        new int[] {surfW0, surfW1, caveWaterW0, caveWaterW1},
                        new int[0],
                        new int[] {0, 0xFF4F8F32, 0x803F76E4},
                        new byte[0],
                        false);

        writePackFile(
                pyramid,
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                1, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1Page0),
                        encodeSegmentRecord(
                                2,
                                0,
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                1L,
                                List.of(l2Super))));

        VclodPackReader.PackIndex index = VclodPackReader.readDirectory(dir);
        VclodOfflineAnalyzer.AuditReport audit = VclodOfflineAnalyzer.audit(index, 1L);
        assertEquals(
                0,
                audit.crossLodWaterElevationStepCount(),
                "Buried cave water under sunlit super-node solid roof must not be flagged as open-sky water step");
    }

    @Test
    void auditAllowsSparseOverhangingTreeCanopyAboveSunlitSurfaceWhileDetectingRealStrataBreaks(
            @TempDir Path dir) throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        // Reproduce column (5, 56): open-sky river/grass surface at sy=3 (skyLight=15),
        // empty air at sy=4, and sparse non-opaque jungle vine/canopy overhang at sy=5 (14 quads,
        // opaque8=0).
        int[] sparseCanopyQuads = new int[14 * 2];
        for (int i = 0; i < 14; i++) {
            sparseCanopyQuads[i * 2] =
                    QuadData.packWord0Raw(
                            i & 7, 3, (i >>> 3) & 7, 1, 1, QuadDirection.UP.dir(), 0, false);
            sparseCanopyQuads[i * 2 + 1] = QuadData.packWord1Raw(1, false, false, 0, 0);
        }
        VclodV5Codec.PageNodeEntry canopyNode =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.packLod0(5, 5, 56),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 80,
                        (short) 95,
                        sparseCanopyQuads,
                        new int[0],
                        new int[] {0, 0xFF4F8F32},
                        new byte[0],
                        false);
        List<VclodV5Codec.PageNodeEntry> l1Nodes =
                List.of(
                        makeSectionNode(1, 0, 5, 2, 56, (byte) 0x00, false, false, 7),
                        makeSectionNode(1, 0, 5, 3, 56, (byte) 0xF0, false, true, 7),
                        canopyNode);
        List<VclodV5Codec.PageNodeEntry> l2Nodes =
                List.of(makeSectionNode(2, 2, 4, 0, 56, (byte) 0xF0, false, true, 15));

        writePackFile(
                pyramid,
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                1, 0, 3, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1Nodes),
                        encodeSegmentRecord(
                                2, 0, 3, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l2Nodes)));

        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(VclodPackReader.readDirectory(dir), 1L);
        assertEquals(
                0,
                audit.verticalStrataBreakCount(),
                "Sparse non-opaque canopy overhang above skyLight=15 surface must not trigger VERTICAL_STRATA_BREAK");
    }

    @Test
    void
            auditTreatsAirtightBuriedSolidStubAndExplicitCavernTombstoneAsContinuousWhileFlaggingAbsentSection(
                    @TempDir Path dir) throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        // 1. Column (22, 20): airtight 0xFF buried solid stone stub at sy=3 (vq=0) between sy=2 and
        // sy=4 -> 0 breaks.
        VclodV5Codec.PageNodeEntry buriedSolidSy3 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.packLod0(22, 3, 20),
                        (byte) 1,
                        (byte) 0xFF,
                        (byte) 0x00,
                        (short) 0x0000,
                        (short) 48,
                        (short) 63,
                        new int[0],
                        new int[0],
                        new int[] {0},
                        new byte[0],
                        false);
        // 2. Column (23, 20): open dripstone cavern — explicit 0x00 air tombstone persisted at sy=4
        // between
        //    cavern floor sy=3 and dripstone ceiling sy=5 (mirroring @148,7,147 under L-1a FR-5) ->
        // 0 breaks.
        VclodV5Codec.PageNodeEntry openCavernAirTombstoneSy4 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.packLod0(23, 4, 20),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0x00,
                        (short) 0x0000,
                        (short) 64,
                        (short) 79,
                        new int[0],
                        new int[0],
                        new int[0],
                        new byte[0],
                        false);
        // 3. Column (24, 20): sy=3 is genuinely ABSENT from the .vclod5 page (not archived as a
        // tombstone)
        //    between sy=2 and sy=4 next to sunlit column (23, 20) -> must strictly flag 1
        // VERTICAL_STRATA_BREAK!
        List<VclodV5Codec.PageNodeEntry> l1Nodes =
                List.of(
                        makeSectionNode(1, 0, 21, 3, 20, (byte) 0xF0, false, true, 14),
                        makeSectionNode(1, 0, 22, 2, 20, (byte) 0x00, false, false, 7),
                        buriedSolidSy3,
                        makeSectionNode(1, 0, 22, 4, 20, (byte) 0xF0, false, true, 7),
                        makeSectionNode(1, 0, 23, 3, 20, (byte) 0xF0, false, false, 7),
                        openCavernAirTombstoneSy4,
                        makeSectionNode(1, 0, 23, 5, 20, (byte) 0x90, false, false, 7),
                        makeSectionNode(1, 0, 23, 6, 20, (byte) 0xF0, false, false, 7),
                        makeSectionNode(1, 0, 24, 2, 20, (byte) 0x00, false, false, 7),
                        makeSectionNode(1, 0, 24, 4, 20, (byte) 0xF0, false, true, 7));
        List<VclodV5Codec.PageNodeEntry> l2Nodes =
                List.of(makeSectionNode(2, 2, 20, 0, 20, (byte) 0xF0, false, true, 15));

        writePackFile(
                pyramid,
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                1, 1, 1, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1Nodes),
                        encodeSegmentRecord(
                                2, 1, 1, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l2Nodes)));

        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(VclodPackReader.readDirectory(dir), 1L);
        assertEquals(
                1,
                audit.verticalStrataBreakCount(),
                "0xFF buried stub (22,3,20) and explicit 0x00 cavern tombstone (23,4,20) must pass, "
                        + "while genuinely absent section at (24,3,20) must fail: "
                        + audit.sampleDefects());
        assertEquals(
                24,
                audit.sampleDefects().stream()
                        .filter(d -> "VERTICAL_STRATA_BREAK".equals(d.kind()))
                        .findFirst()
                        .orElseThrow()
                        .cx());
    }

    @Test
    void deltaHistogramComputesBinsAndEvaluatesL3GoNoGoAndLegacyGracefully(@TempDir Path dir)
            throws Exception {
        // 1. Go case: >= 30% of L3/L4 non-empty nodes satisfy delta_y >= 2 * delta_xz
        Path goDir = dir.resolve("go_cache");
        List<VclodV5Codec.PageNodeEntry> goL3Nodes =
                List.of(
                        makeSectionNodeWithDelta(3, 3, 0, 0, 0, 2, 6, true),
                        makeSectionNodeWithDelta(3, 3, 8, 0, 0, 1, 4, true),
                        makeSectionNodeWithDelta(3, 3, 0, 0, 8, 4, 2, true),
                        makeSectionNodeWithDelta(3, 3, 8, 0, 8, 8, 4, true));
        List<VclodV5Codec.PageNodeEntry> goL4Nodes =
                List.of(makeSectionNodeWithDelta(4, 4, 0, 0, 0, 2, 8, true));
        writePackFile(
                goDir.resolve("pyramid_v5"),
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                3, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, goL3Nodes),
                        encodeSegmentRecord(
                                4, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, goL4Nodes)));

        VclodPackReader.PackIndex goIdx = VclodPackReader.readDirectory(goDir);
        VclodOfflineAnalyzer.DeltaHistogramReport goRep =
                VclodOfflineAnalyzer.analyzeDeltaHistogram(goIdx);
        assertTrue(goRep.schemaHasDeltaFields());
        assertEquals(5, goRep.l3l4NonEmptyNodeCount());
        assertEquals(3, goRep.l3l4AnisoEligibleCount());
        assertEquals(0.60, goRep.l3l4AnisoEligibleRatio(), 1e-6);
        assertTrue(goRep.projectedStream0QuadSavings() > 0L);
        assertTrue(
                goRep.l3GoNoGo().go(),
                "60% eligible L3/L4 nodes must trigger L-3 GO: " + goRep.toJson());
        assertTrue(goRep.byLod().containsKey(3) && goRep.byLod().containsKey(4));
        assertFalse(goRep.byLod().get(3).histogram2d().isEmpty());

        // CLI delta-histogram --out test
        Path outReport = dir.resolve("delta_hist_report.json");
        ByteArrayOutputStream cliOut = new ByteArrayOutputStream();
        ByteArrayOutputStream cliErr = new ByteArrayOutputStream();
        int rc =
                VclodInspectCli.run(
                        new String[] {
                            "delta-histogram", goDir.toString(), "--out", outReport.toString()
                        },
                        new PrintStream(cliOut, true, StandardCharsets.UTF_8),
                        new PrintStream(cliErr, true, StandardCharsets.UTF_8));
        assertEquals(
                0,
                rc,
                "CLI delta-histogram must exit 0: " + cliErr.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(outReport));
        assertTrue(
                JsonParser.parseString(Files.readString(outReport))
                        .getAsJsonObject()
                        .getAsJsonObject("l3GoNoGo")
                        .get("go")
                        .getAsBoolean());

        // HTTP router /api/offline/delta-histogram parity
        String httpJson =
                VclodOfflineHttpRouter.handleOfflineRequest(
                        "delta-histogram", new JsonObject(), goDir);
        assertTrue(
                JsonParser.parseString(httpJson)
                        .getAsJsonObject()
                        .getAsJsonObject("l3GoNoGo")
                        .get("go")
                        .getAsBoolean());

        // 2. No-Go case: < 30% of L3/L4 non-empty nodes satisfy delta_y >= 2 * delta_xz
        Path noGoDir = dir.resolve("nogo_cache");
        List<VclodV5Codec.PageNodeEntry> noGoL3Nodes =
                List.of(
                        makeSectionNodeWithDelta(3, 3, 0, 0, 0, 2, 6, true),
                        makeSectionNodeWithDelta(3, 3, 8, 0, 0, 6, 2, true),
                        makeSectionNodeWithDelta(3, 3, 0, 0, 8, 8, 2, true),
                        makeSectionNodeWithDelta(3, 3, 8, 0, 8, 10, 4, true));
        writePackFile(
                noGoDir.resolve("pyramid_v5"),
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                3, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, noGoL3Nodes)));
        VclodOfflineAnalyzer.DeltaHistogramReport noGoRep =
                VclodOfflineAnalyzer.analyzeDeltaHistogram(VclodPackReader.readDirectory(noGoDir));
        assertTrue(noGoRep.schemaHasDeltaFields());
        assertEquals(0.25, noGoRep.l3l4AnisoEligibleRatio(), 1e-6);
        assertFalse(noGoRep.l3GoNoGo().go(), "25% < 30% must trigger L-3 NO-GO");

        // 3. Legacy pre-Epoch-5 cache without delta fields or 4B trailer CRC
        Path legacyDir = dir.resolve("legacy_cache");
        List<VclodV5Codec.PageNodeEntry> legacyNodes =
                List.of(makeSectionNodeWithDelta(3, 3, 0, 0, 0, 0, 0, false));
        writePackFile(
                legacyDir.resolve("pyramid_v5"),
                "pack_0000.vclod5",
                List.of(encodeSegmentRecord(3, 0, 0, 4, 1L, legacyNodes)));
        VclodOfflineAnalyzer.DeltaHistogramReport legacyRep =
                VclodOfflineAnalyzer.analyzeDeltaHistogram(
                        VclodPackReader.readDirectory(legacyDir));
        assertFalse(
                legacyRep.schemaHasDeltaFields(),
                "Legacy Epoch-4 cache must report schemaHasDeltaFields=false");
        assertEquals(1, legacyRep.legacyNodeCount());
        assertFalse(legacyRep.l3GoNoGo().go());
    }

    @Test
    void auditDetectsSubterraneanFullSkyUnloadedRimAsymmetryAndL2CheckerboardGrid(@TempDir Path dir)
            throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        List<VclodV5Codec.PageNodeEntry> l1Nodes = new ArrayList<>();

        // 1. Buried columns (cx=0..7, cz=0..7) with >=2 airtight 0xFF strata (sy=-3,-2) above
        // sy=-4:
        //    - column (0,0) sy=-4 carries poisoned sky4=15 on an UP quad -> SUBTERRANEAN_FULL_SKY
        //    - page (0,0) buried sy=-4 has 256 WEST quads vs 0 EAST quads ->
        // UNLOADED_RIM_WALL_ASYMMETRY
        for (int cz = 0; cz < 8; cz++) {
            for (int cx = 0; cx < 8; cx++) {
                // Airtight buried strata at sy=-3 and sy=-2
                l1Nodes.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -3, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -48,
                                (short) -33,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                l1Nodes.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -2, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -32,
                                (short) -17,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                l1Nodes.add(makeSectionNode(1, 0, cx, 4, cz, (byte) 0xF0, false, false, 7));

                // sy=-4: add 4 WEST wall quads per column (64 * 4 = 256 WEST quads vs 0 EAST
                // quads),
                // and for (0,0) add a poisoned sky=15 UP quad.
                int qCount = (cx == 0 && cz == 0) ? 5 : 4;
                int[] vq = new int[qCount * 2];
                for (int k = 0; k < 4; k++) {
                    vq[k * 2] =
                            QuadData.packWord0Raw(
                                    0, k * 2, 0, 2, 2, QuadDirection.WEST.dir(), 0x00, false);
                    vq[k * 2 + 1] = QuadData.packWord1Raw(1, false, false, 0, 0);
                }
                if (cx == 0 && cz == 0) {
                    vq[8] =
                            QuadData.packWord0Raw(
                                    0, 0, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false);
                    vq[9] = QuadData.packWord1Raw(1, false, false, 0, 0);
                }
                l1Nodes.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -4, cz),
                                (byte) 1,
                                (byte) 0x00,
                                (byte) 0x00,
                                (short) 0x7FFF,
                                (short) -64,
                                (short) -49,
                                vq,
                                new int[0],
                                new int[] {0, 0xFF808080},
                                new byte[0],
                                false));
            }
        }

        // 2. L2 super-node (shift=2, oy=-4) with 16m checkerboard UP sky grid at cy=0:
        //    border cells (cx % 4 == 0 || cz % 4 == 0) have sky=15; interior cells have sky=0.
        int[] checkerQuads = new int[16 * 16 * 2];
        int qi = 0;
        for (int cz = 0; cz < 16; cz++) {
            for (int cx = 0; cx < 16; cx++) {
                boolean border = (cx % 4 == 0) || (cz % 4 == 0);
                int packedLight = border ? 0xF0 : 0x00;
                checkerQuads[qi++] =
                        QuadData.packWord0Raw(
                                cx, 0, cz, 1, 1, QuadDirection.UP.dir(), packedLight, false);
                checkerQuads[qi++] = QuadData.packWord1Raw(1, false, false, 0, 0);
            }
        }
        VclodV5Codec.PageNodeEntry l2Checker =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.pack(2, 0, 0, -1),
                        (byte) 2,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) -64,
                        (short) -1,
                        checkerQuads,
                        new int[0],
                        new int[] {0, 0xFF808080},
                        new byte[0],
                        false);

        writePackFile(
                pyramid,
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                1, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, l1Nodes),
                        encodeSegmentRecord(
                                2,
                                0,
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                1L,
                                List.of(l2Checker))));

        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(VclodPackReader.readDirectory(dir), 1L);
        assertTrue(
                audit.subterraneanFullSkyCount() >= 1,
                "Must detect poisoned sky=15 at sy=-4 under >=2 0xFF strata: " + audit.toJson());
        assertTrue(
                audit.unloadedRimWallAsymmetryCount() >= 1,
                "Must detect unilateral 256 WEST vs 0 EAST buried unload-rim wall explosion: "
                        + audit.toJson());
        assertTrue(
                audit.l2CheckerboardSkyGridCount() >= 1,
                "Must detect L2 16m checkerboard border-sky=15 / interior-sky=0 grid: "
                        + audit.toJson());
        assertFalse(
                audit.passed(),
                "Audit must fail when any of the 3 subterranean/checkerboard defects occur");
    }

    @Test
    void auditIgnoresInteriorSlantedCaveWallsWhileStillFlaggingOuterBorderRimAsymmetry(
            @TempDir Path dir) throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        List<VclodV5Codec.PageNodeEntry> interiorCaveL1 = new ArrayList<>();
        List<VclodV5Codec.PageNodeEntry> outerRimL1 = new ArrayList<>();

        for (int cz = 0; cz < 8; cz++) {
            for (int cx = 0; cx < 8; cx++) {
                // Page (0,0): slanted interior lush-cave walls at cx0=3 (strictly interior, NOT
                // chunk border cx0==0)
                interiorCaveL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -2, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -32,
                                (short) -17,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                interiorCaveL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -1, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -16,
                                (short) -1,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                interiorCaveL1.add(makeSectionNode(1, 0, cx, 4, cz, (byte) 0xF0, false, false, 7));
                int[] interiorVq = new int[4 * 2];
                for (int k = 0; k < 4; k++) {
                    interiorVq[k * 2] =
                            QuadData.packWord0Raw(
                                    3, k * 2, 2, 2, 2, QuadDirection.WEST.dir(), 0x00, false);
                    interiorVq[k * 2 + 1] = QuadData.packWord1Raw(1, false, false, 0, 0);
                }
                interiorCaveL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -3, cz),
                                (byte) 1,
                                (byte) 0x00,
                                (byte) 0x00,
                                (short) 0x7FFF,
                                (short) -48,
                                (short) -33,
                                interiorVq,
                                new int[0],
                                new int[] {0, 0xFF808080},
                                new byte[0],
                                false));

                // Page (1,0): true unilateral outer chunk-border EAST walls at cx0=7 (gridDim - 1)
                int ox = 16 + cx;
                outerRimL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(ox, -2, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -32,
                                (short) -17,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                outerRimL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(ox, -1, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -16,
                                (short) -1,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                outerRimL1.add(makeSectionNode(1, 0, ox, 4, cz, (byte) 0xF0, false, false, 7));
                int[] rimVq = new int[4 * 2];
                for (int k = 0; k < 4; k++) {
                    rimVq[k * 2] =
                            QuadData.packWord0Raw(
                                    7, k * 2, 2, 2, 2, QuadDirection.EAST.dir(), 0x00, false);
                    rimVq[k * 2 + 1] = QuadData.packWord1Raw(1, false, false, 0, 0);
                }
                outerRimL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(ox, -3, cz),
                                (byte) 1,
                                (byte) 0x00,
                                (byte) 0x00,
                                (short) 0x7FFF,
                                (short) -48,
                                (short) -33,
                                rimVq,
                                new int[0],
                                new int[] {0, 0xFF808080},
                                new byte[0],
                                false));
            }
        }

        writePackFile(
                pyramid,
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                1, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, interiorCaveL1),
                        encodeSegmentRecord(
                                1, 1, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, outerRimL1),
                        encodeSegmentRecord(
                                2,
                                0,
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                1L,
                                List.of(
                                        makeSectionNode(
                                                2, 2, 0, 0, 0, (byte) 0xF0, false, false, 15))),
                        encodeSegmentRecord(
                                2,
                                1,
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                1L,
                                List.of(
                                        makeSectionNode(
                                                2, 2, 16, 0, 0, (byte) 0xF0, false, false, 15)))));

        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(VclodPackReader.readDirectory(dir), 1L);
        assertEquals(
                1,
                audit.unloadedRimWallAsymmetryCount(),
                "Interior slanted cave walls (page 0,0) must not false-positive, while outer-border EAST rim (page 1,0) must fail: "
                        + audit.toJson());
    }

    @Test
    void auditIgnoresTinyOneByOneLushCaveBorderOpeningsWhileFlaggingSolidUnloadRimWalls(
            @TempDir Path dir) throws Exception {
        Path pyramid = dir.resolve("pyramid_v5");
        List<VclodV5Codec.PageNodeEntry> tinyCaveL1 = new ArrayList<>();
        List<VclodV5Codec.PageNodeEntry> solidRimL1 = new ArrayList<>();

        for (int cz = 0; cz < 8; cz++) {
            for (int cx = 0; cx < 8; cx++) {
                // Page (0,0): fine1m lush-cave border nibbles (4 x 1x1m = 4 m^2/sec, 256 m^2 total)
                // on loaded EAST vs 0 WEST
                tinyCaveL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -2, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -32,
                                (short) -17,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                tinyCaveL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -1, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -16,
                                (short) -1,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                tinyCaveL1.add(makeSectionNode(1, 0, cx, 4, cz, (byte) 0xF0, false, false, 7));
                int[] nibbleVq = new int[4 * 2];
                for (int k = 0; k < 4; k++) {
                    nibbleVq[k * 2] =
                            QuadData.packWord0Raw(
                                    15, k * 2, k, 1, 1, QuadDirection.EAST.dir(), 0x00, false);
                    nibbleVq[k * 2 + 1] = QuadData.packWord1Raw(1, false, false, 0, 0);
                }
                tinyCaveL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(cx, -3, cz),
                                (byte) 1,
                                (byte) 0x00,
                                (byte) 0x00,
                                (short) 0x7FFF,
                                (short) -48,
                                (short) -33,
                                nibbleVq,
                                new int[0],
                                new int[] {0, 0xFF808080},
                                new byte[0],
                                true));

                // Page (1,0): true solid unload-rim walls (4 x 2x2 at 2m = 64 m^2/sec, 4096 m^2
                // total) on WEST vs 0 EAST
                int ox = 16 + cx;
                solidRimL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(ox, -2, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -32,
                                (short) -17,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                solidRimL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(ox, -1, cz),
                                (byte) 1,
                                (byte) 0xFF,
                                (byte) 0x00,
                                (short) 0,
                                (short) -16,
                                (short) -1,
                                new int[0],
                                new int[0],
                                new int[] {0},
                                new byte[0],
                                false));
                solidRimL1.add(makeSectionNode(1, 0, ox, 4, cz, (byte) 0xF0, false, false, 7));
                int[] wallVq = new int[4 * 2];
                for (int k = 0; k < 4; k++) {
                    wallVq[k * 2] =
                            QuadData.packWord0Raw(
                                    0, k * 2, 0, 2, 2, QuadDirection.WEST.dir(), 0x00, false);
                    wallVq[k * 2 + 1] = QuadData.packWord1Raw(1, false, false, 0, 0);
                }
                solidRimL1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.packLod0(ox, -3, cz),
                                (byte) 1,
                                (byte) 0x00,
                                (byte) 0x00,
                                (short) 0x7FFF,
                                (short) -48,
                                (short) -33,
                                wallVq,
                                new int[0],
                                new int[] {0, 0xFF808080},
                                new byte[0],
                                false));
            }
        }

        writePackFile(
                pyramid,
                "pack_0000.vclod5",
                List.of(
                        encodeSegmentRecord(
                                1, 0, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, tinyCaveL1),
                        encodeSegmentRecord(
                                1, 1, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 1L, solidRimL1),
                        encodeSegmentRecord(
                                2,
                                0,
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                1L,
                                List.of(
                                        makeSectionNode(
                                                2, 2, 0, 0, 0, (byte) 0xF0, false, false, 15))),
                        encodeSegmentRecord(
                                2,
                                1,
                                0,
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                1L,
                                List.of(
                                        makeSectionNode(
                                                2, 2, 16, 0, 0, (byte) 0xF0, false, false, 15)))));

        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(VclodPackReader.readDirectory(dir), 1L);
        assertEquals(
                1,
                audit.unloadedRimWallAsymmetryCount(),
                "Tiny 1x1 lush-cave openings on loaded E border (page 0,0) must pass while solid 64 m^2/sec unload walls (page 1,0) fail: "
                        + audit.toJson());
    }

    private static VclodV5Codec.PageNodeEntry makeSectionNodeWithDelta(
            int lodLevel,
            int nodeShift,
            int ox,
            int oy,
            int oz,
            int deltaXzU8,
            int deltaYU8,
            boolean hasDeltaFields) {
        long nk = PackedNodeKey.pack(nodeShift, ox >> nodeShift, oz >> nodeShift, oy >> nodeShift);
        int w0 = QuadData.packWord0Raw(0, 7, 0, 16, 16, QuadDirection.UP.dir(), 0, false);
        int w1 = QuadData.packWord1Raw(1, false, false, 0, 0);
        return new VclodV5Codec.PageNodeEntry(
                nk,
                (byte) lodLevel,
                (byte) 0xFF,
                (byte) 0xF0,
                (short) 0x7FFF,
                (short) (oy * 16),
                (short) (oy * 16 + (16 << nodeShift) - 1),
                new int[] {w0, w1},
                new int[0],
                new int[] {0, 0xFF4F8F32},
                new byte[0],
                false,
                deltaXzU8,
                deltaYU8,
                hasDeltaFields);
    }
}
