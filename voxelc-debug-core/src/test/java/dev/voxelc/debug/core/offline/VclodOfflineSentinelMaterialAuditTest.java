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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-lock contract tests verifying {@link VclodOfflineAnalyzer#audit} catches voxel quads
 * referencing sentinel palette slot {@code 0} ({@code materialId == 0}) inside multi-entry {@code
 * .vclod5} pages.
 */
@Tag("fast")
final class VclodOfflineSentinelMaterialAuditTest {

    private static final long OPTICAL_POLICY_HASH = 1L;
    private static final int NODE_HEADER_BYTES = 24;

    @Test
    void offlineAuditFailsWhenMultiEntryVclod5PageContainsZeroMaterialVoxelQuad(@TempDir Path dir)
            throws Exception {
        int[] l1QuadsWithSentinel =
                new int[] {
                    QuadData.packWord0Raw(0, 7, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(1, false, false, 0, 0),
                    QuadData.packWord0Raw(0, 6, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(0, false, false, 0, 0)
                };
        int[] l2HealthyQuads =
                new int[] {
                    QuadData.packWord0Raw(0, 15, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(1, false, false, 0, 0)
                };

        byte[] l1Record =
                buildHandCraftedSingleNodeRecord(
                        1,
                        0,
                        0,
                        PackedNodeKey.packLod0(0, 3, 0),
                        (short) 48,
                        (short) 63,
                        l1QuadsWithSentinel);
        byte[] l2Record =
                buildHandCraftedSingleNodeRecord(
                        2,
                        0,
                        0,
                        PackedNodeKey.pack(2, 0, 0, 0),
                        (short) 0,
                        (short) 63,
                        l2HealthyQuads);
        writePackFile(dir.resolve("pyramid_v5"), "pack_0000.vclod5", List.of(l1Record, l2Record));

        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(VclodPackReader.readDirectory(dir), OPTICAL_POLICY_HASH);

        assertEquals(0, audit.staleEpochCount());
        assertEquals(0, audit.crcMismatchCount());
        assertEquals(0, audit.rollupOrphanCount());
        assertEquals(0, audit.verticalStrataBreakCount());
        assertEquals(0, audit.crossLodWaterElevationStepCount());
        assertEquals(0, audit.zeroLightSurfaceCount());
        assertEquals(0, audit.isolatedEmptyColumnCount());
        assertEquals(0, audit.subterraneanFullSkyCount());
        assertEquals(0, audit.unloadedRimWallAsymmetryCount());
        assertEquals(0, audit.l2CheckerboardSkyGridCount());

        assertFalse(
                audit.passed(),
                "Offline audit must fail when any non-empty voxel quad references sentinel"
                        + " materialId == 0");

        JsonObject json = JsonParser.parseString(audit.toJson()).getAsJsonObject();
        assertTrue(
                json.has("sentinelMaterialQuadCount"),
                "Audit report JSON must expose sentinelMaterialQuadCount: " + json);
        assertTrue(
                json.get("sentinelMaterialQuadCount").getAsInt() >= 1,
                "sentinelMaterialQuadCount must be >= 1, got: " + json);
        assertTrue(
                audit.sampleDefects().stream()
                        .anyMatch(d -> "SENTINEL_MATERIAL_QUAD".equals(d.kind())),
                "sampleDefects must include SENTINEL_MATERIAL_QUAD, got: " + audit.sampleDefects());
    }

    @Test
    void offlineAuditPassesHealthyPackWithZeroSentinelMaterialQuads(@TempDir Path dir)
            throws Exception {
        int[] l1HealthyQuads =
                new int[] {
                    QuadData.packWord0Raw(0, 7, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(1, false, false, 0, 0),
                    QuadData.packWord0Raw(0, 6, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(1, false, false, 0, 0)
                };
        int[] l2HealthyQuads =
                new int[] {
                    QuadData.packWord0Raw(0, 15, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(1, false, false, 0, 0)
                };

        byte[] l1Record =
                buildHandCraftedSingleNodeRecord(
                        1,
                        0,
                        0,
                        PackedNodeKey.packLod0(0, 3, 0),
                        (short) 48,
                        (short) 63,
                        l1HealthyQuads);
        byte[] l2Record =
                buildHandCraftedSingleNodeRecord(
                        2,
                        0,
                        0,
                        PackedNodeKey.pack(2, 0, 0, 0),
                        (short) 0,
                        (short) 63,
                        l2HealthyQuads);
        writePackFile(dir.resolve("pyramid_v5"), "pack_0000.vclod5", List.of(l1Record, l2Record));

        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(VclodPackReader.readDirectory(dir), OPTICAL_POLICY_HASH);

        assertTrue(
                audit.passed(),
                "Healthy pack where all voxel quads use valid non-zero palette indices must pass");
        JsonObject json = JsonParser.parseString(audit.toJson()).getAsJsonObject();
        assertTrue(
                json.has("sentinelMaterialQuadCount"),
                "Healthy audit report JSON must expose sentinelMaterialQuadCount: " + json);
        assertEquals(
                0,
                json.get("sentinelMaterialQuadCount").getAsInt(),
                "Healthy pack must report sentinelMaterialQuadCount == 0");
        assertTrue(
                audit.sampleDefects().isEmpty(),
                "Healthy pack must have zero sampleDefects, got: " + audit.sampleDefects());
    }

    /**
     * Hand-crafts an Epoch-current {@code .vclod5} append-segment record with a 2-entry material
     * palette ({@code slot 0 = SENTINEL}, {@code slot 1 = ("minecraft:stone", ROLE_TOP)}), valid
     * raw CRC32, LZ4 block compression, and valid 4-byte trailing CRC32.
     */
    private static byte[] buildHandCraftedSingleNodeRecord(
            int lodLevel,
            int pageX,
            int pageZ,
            long nodeKey,
            short minWorldY,
            short maxWorldY,
            int[] packedVoxelQuads) {
        byte[] stoneUtf8 = "minecraft:stone".getBytes(StandardCharsets.UTF_8);
        int vqCount = packedVoxelQuads.length >>> 1;
        int matPaletteBytes = 4 + (2 + 1) + (2 + stoneUtf8.length + 1);
        int biomePaletteBytes = 4 + (2 * Integer.BYTES);
        int rawLen =
                matPaletteBytes
                        + biomePaletteBytes
                        + NODE_HEADER_BYTES
                        + (packedVoxelQuads.length * Integer.BYTES);

        ByteBuffer raw = ByteBuffer.allocate(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        raw.putInt(2); // palCount == 2 (bypasses palCount == 1 sentinel-only guard)
        raw.putShort((short) 0);
        raw.put(VclodCodec.MaterialKey.SENTINEL.faceRole());
        raw.putShort((short) stoneUtf8.length);
        raw.put(stoneUtf8);
        raw.put(VclodCodec.MaterialKey.ROLE_TOP);

        raw.putInt(2); // shared biomePalette count
        raw.putInt(0);
        raw.putInt(0xFF808080);

        raw.putLong(PackedNodeKey.stripTier(nodeKey));
        raw.put((byte) (lodLevel & 0x7F));
        raw.put((byte) 0xFF); // nodeFullOpaque8
        raw.put((byte) 0xF0); // uniformLight (skyLight=15)
        raw.put((byte) 0); // nodeFlags
        raw.putShort((short) 0x7FFF); // visibilityMask
        raw.putShort(minWorldY);
        raw.putShort(maxWorldY);
        raw.putShort((short) vqCount);
        raw.putShort((short) 0); // macroCardCount
        raw.put((byte) 0); // deltaXzU8
        raw.put((byte) 0); // deltaYU8
        for (int word : packedVoxelQuads) {
            raw.putInt(word);
        }
        assertEquals(0, raw.remaining(), "Hand-crafted raw v5 page byte count must match layout");

        byte[] rawBytes = raw.array();
        int crc32 =
                VclodV5Codec.computeCrc32(
                        ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN), 0, rawLen);
        LZ4Compressor comp = LZ4Factory.fastestInstance().fastCompressor();
        byte[] compBytes = comp.compress(rawBytes, 0, rawLen);
        int totalLen = (int) VclodV5SegmentFormat.totalRecordBytes(compBytes.length);

        ByteBuffer out = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeRecordPrefix(
                out, 0, VclodV5Codec.packPageKey(lodLevel, pageX, pageZ), compBytes.length);
        VclodV5Codec.writeHeader(
                out,
                VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                OPTICAL_POLICY_HASH,
                1,
                rawLen,
                crc32);
        out.position(VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES);
        out.put(compBytes);
        int trailerCrc = VclodV5SegmentFormat.computeRecordTrailerCrc32(out, 0, compBytes.length);
        VclodV5SegmentFormat.writeRecordTrailerCrc32(out, 0, compBytes.length, trailerCrc);
        return out.array();
    }

    private static void writePackFile(Path dir, String fileName, List<byte[]> records)
            throws IOException {
        Files.createDirectories(dir);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (byte[] record : records) {
            baos.writeBytes(record);
        }
        Files.write(dir.resolve(fileName), baos.toByteArray());
    }
}
