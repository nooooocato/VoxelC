package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Phase 1 red-lock contract tests for {@link VclodV5Codec} sentinel-only palette defense ({@code
 * palCount == 1 && vqCount > 0}) and positive compatibility controls.
 */
final class VclodSentinelPaletteDefenseTest {

    private static VclodV5Codec.PageNodeEntry singleVoxelQuadNode(
            long nodeKey, int lod, int matId) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(matId, false, false, 0, 3, 0);
        return new VclodV5Codec.PageNodeEntry(
                nodeKey,
                (byte) lod,
                (byte) 0,
                (byte) 0xF0,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (short) 64,
                (short) 79,
                new int[] {w0, w1},
                new int[0],
                new int[] {0xFFFFFFFF});
    }

    /**
     * Hand-crafts a raw uncompressed {@code .vclod} v5 page payload with {@code palCount == 1}
     * ({@link VclodCodec.MaterialKey#SENTINEL} only) and one non-empty voxel node ({@code vqCount
     * == 1}) referencing palette slot {@code 0}, simulating a legacy/tampered sentinel-only page.
     */
    private static ByteBuffer craftSentinelOnlyRawPage(long nodeKey, int lod) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(0, false, false, 0, 3, 0);
        int rawLen = 4 + (2 + 0 + 1) + 4 + 4 + 24 + QuadData.BYTE_SIZE;
        ByteBuffer raw = ByteBuffer.allocateDirect(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        // Material palette: palCount = 1, entry 0 = MaterialKey.SENTINEL ("", role=0).
        raw.putInt(1);
        raw.putShort((short) 0);
        raw.put(VclodCodec.MaterialKey.ROLE_TOP);
        // Shared biome palette: biomeCount = 1, slot 0 = 0xFFFFFFFF.
        raw.putInt(1);
        raw.putInt(0xFFFFFFFF);
        // Node 0 header (24 B): vqCount = 1, mcCount = 0.
        raw.putLong(PackedNodeKey.stripTier(nodeKey));
        raw.put((byte) (lod & 0x7F));
        raw.put((byte) 0);
        raw.put((byte) 0xF0);
        raw.put((byte) 0);
        raw.putShort(SectionVisibilityBuilder.ALL_VISIBLE);
        raw.putShort((short) 64);
        raw.putShort((short) 79);
        raw.putShort((short) 1);
        raw.putShort((short) 0);
        raw.put((byte) 0);
        raw.put((byte) 0);
        // Voxel quad 0 referencing palette slot 0 ([SENTINEL]).
        raw.putInt(w0);
        raw.putInt(w1);
        raw.flip();
        return raw;
    }

    @Test
    void encodeRawPageRejectsAllSentinelNonEmptyVoxelPageFromZeroMatId() {
        VclodV5Codec.PageNodeEntry zeroMatNode =
                singleVoxelQuadNode(PackedNodeKey.fromSection(0, 2, 4, 2), 1, 0);
        VclodCodec.ReusableByteBuffer out = new VclodCodec.ReusableByteBuffer(1024);

        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                VclodV5Codec.encodeRawPage(
                                        List.of(zeroMatNode), VclodCodec.IDENTITY_KEY_LOOKUP, out),
                        "Encoding non-empty voxel page with only [SENTINEL] (matId == 0 -> palCount == 1 && vqCount > 0) must throw IllegalArgumentException");
        assertNotNull(ex.getMessage());
        assertFalse(
                ex.getMessage().isBlank(),
                "Sentinel-only encode rejection must carry a diagnostic message");
    }

    @Test
    void encodeRawPageRejectsAllSentinelNonEmptyVoxelPageWhenLookupMapsAllToNullOrSentinel() {
        VclodV5Codec.PageNodeEntry node =
                singleVoxelQuadNode(PackedNodeKey.fromSection(0, 3, 4, 2), 1, 15);
        VclodCodec.ReusableByteBuffer out = new VclodCodec.ReusableByteBuffer(1024);

        IllegalArgumentException nullLookupEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> VclodV5Codec.encodeRawPage(List.of(node), _ -> null, out),
                        "Encoding non-empty voxel page when MaterialKeyLookup returns null for all materials (palCount == 1 && vqCount > 0) must throw IllegalArgumentException");
        assertNotNull(nullLookupEx.getMessage());
        assertFalse(nullLookupEx.getMessage().isBlank());

        IllegalArgumentException sentinelLookupEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                VclodV5Codec.encodeRawPage(
                                        List.of(node), _ -> VclodCodec.MaterialKey.SENTINEL, out),
                        "Encoding non-empty voxel page when MaterialKeyLookup returns SENTINEL for all materials (palCount == 1 && vqCount > 0) must throw IllegalArgumentException");
        assertNotNull(sentinelLookupEx.getMessage());
        assertFalse(sentinelLookupEx.getMessage().isBlank());
    }

    @Test
    void decodeRawPageAndOffHeapRejectTamperedSentinelOnlyNonEmptyVoxelPayload() {
        ByteBuffer tamperedRaw = craftSentinelOnlyRawPage(PackedNodeKey.fromSection(0, 2, 4, 2), 1);
        int rawLen = tamperedRaw.remaining();

        IllegalArgumentException heapEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                VclodV5Codec.decodeRawPage(
                                        tamperedRaw, 0, rawLen, 1, VclodCodec.IDENTITY_ID_RESOLVER),
                        "decodeRawPage must reject tampered sentinel-only non-empty voxel payload (palCount == 1 && vqCount > 0)");
        assertNotNull(heapEx.getMessage());
        assertFalse(heapEx.getMessage().isBlank());

        VclodV5Codec.OffHeapPageDecodeScratch scratchExpand =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        IllegalArgumentException offHeapEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                VclodV5Codec.decodeRawPageIntoOffHeap(
                                        tamperedRaw,
                                        0,
                                        rawLen,
                                        1,
                                        VclodCodec.IDENTITY_ID_RESOLVER,
                                        null,
                                        scratchExpand),
                        "decodeRawPageIntoOffHeap must reject tampered sentinel-only non-empty voxel payload (palCount == 1 && vqCount > 0)");
        assertNotNull(offHeapEx.getMessage());
        assertFalse(offHeapEx.getMessage().isBlank());

        VclodV5Codec.OffHeapPageDecodeScratch scratchNoExpand =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        IllegalArgumentException offHeapNoExpandEx =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                VclodV5Codec.decodeRawPageIntoOffHeap(
                                        tamperedRaw,
                                        0,
                                        rawLen,
                                        1,
                                        VclodCodec.IDENTITY_ID_RESOLVER,
                                        null,
                                        scratchNoExpand,
                                        false),
                        "decodeRawPageIntoOffHeap(expandGeneralQuads=false) must also reject tampered sentinel-only non-empty voxel payload");
        assertNotNull(offHeapNoExpandEx.getMessage());
        assertFalse(offHeapNoExpandEx.getMessage().isBlank());
    }

    @Test
    void emptyPageWithZeroVoxelQuadsAndSentinelOnlyPaletteEncodesAndDecodesCleanly() {
        VclodCodec.ReusableByteBuffer out = new VclodCodec.ReusableByteBuffer(1024);

        // 1. Zero-entry empty page (palCount == 1, vqCount == 0).
        int emptyLen = VclodV5Codec.encodeRawPage(List.of(), VclodCodec.IDENTITY_KEY_LOOKUP, out);
        ByteBuffer emptyDirect = ByteBuffer.allocateDirect(emptyLen).order(ByteOrder.LITTLE_ENDIAN);
        emptyDirect.put(out.array(), 0, emptyLen).flip();
        VclodV5Codec.DecodedPage decodedEmpty =
                VclodV5Codec.decodeRawPage(
                        emptyDirect, 0, emptyLen, 0, VclodCodec.IDENTITY_ID_RESOLVER);
        assertTrue(decodedEmpty.nodes().isEmpty());
        VclodV5Codec.OffHeapPageDecodeScratch emptyScratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(1024, 1024);
        assertEquals(
                0,
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        emptyDirect,
                        0,
                        emptyLen,
                        0,
                        VclodCodec.IDENTITY_ID_RESOLVER,
                        null,
                        emptyScratch));

        // 2. Occupied buried-solid stub node with vqCount == 0 and mcCount == 0 (palCount == 1,
        // vqCount == 0).
        VclodV5Codec.PageNodeEntry buriedStub =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 4, 2, 4),
                        (byte) 1,
                        (byte) 0xFF,
                        (byte) 0x00,
                        (short) 0,
                        (short) 32,
                        (short) 47,
                        new int[0],
                        new int[0],
                        new int[] {0xFFFFFFFF});
        int stubLen =
                VclodV5Codec.encodeRawPage(
                        List.of(buriedStub), VclodCodec.IDENTITY_KEY_LOOKUP, out);
        ByteBuffer stubDirect = ByteBuffer.allocateDirect(stubLen).order(ByteOrder.LITTLE_ENDIAN);
        stubDirect.put(out.array(), 0, stubLen).flip();

        VclodV5Codec.DecodedPage decodedStub =
                VclodV5Codec.decodeRawPage(
                        stubDirect, 0, stubLen, 1, VclodCodec.IDENTITY_ID_RESOLVER);
        assertEquals(1, decodedStub.nodes().size());
        assertEquals(0, decodedStub.nodes().getFirst().voxelQuadCount());
        assertEquals((byte) 0xFF, decodedStub.nodes().getFirst().nodeFullOpaque8());

        VclodV5Codec.OffHeapPageDecodeScratch stubScratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(1024, 1024);
        assertEquals(
                1,
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        stubDirect,
                        0,
                        stubLen,
                        1,
                        VclodCodec.IDENTITY_ID_RESOLVER,
                        null,
                        stubScratch));
        assertEquals(0, stubScratch.entryVoxelQuadCount(0));
    }

    @Test
    void multiEntryPaletteWithSingleUnresolvedMaterialStillDecodesStream0FallbackToZero() {
        int w0A = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1A = QuadData.packWord1Raw(12, false, false, 0, 3, 0);
        int w0B = QuadData.packWord0Raw(4, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1B = QuadData.packWord1Raw(34, false, false, 0, 3, 0);
        VclodV5Codec.PageNodeEntry node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 2, 4, 2),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        new int[] {w0A, w1A, w0B, w1B},
                        new int[0],
                        new int[] {0xFFFFFFFF});

        VclodCodec.MaterialKeyLookup lookup =
                matId ->
                        switch (matId) {
                            case 12 ->
                                    new VclodCodec.MaterialKey(
                                            "test:stone", VclodCodec.MaterialKey.ROLE_TOP);
                            case 34 ->
                                    new VclodCodec.MaterialKey(
                                            "test:removed_mod_block",
                                            VclodCodec.MaterialKey.ROLE_TOP);
                            default -> VclodCodec.MaterialKey.SENTINEL;
                        };
        VclodCodec.MaterialIdResolver resolver =
                key ->
                        switch (key.spriteKey()) {
                            case "test:stone" -> 77;
                            case "test:removed_mod_block" -> -1;
                            default -> 0;
                        };

        VclodCodec.ReusableByteBuffer out = new VclodCodec.ReusableByteBuffer(1024);
        int rawLen = VclodV5Codec.encodeRawPage(List.of(node), lookup, out);
        ByteBuffer rawDirect = ByteBuffer.allocateDirect(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        rawDirect.put(out.array(), 0, rawLen).flip();

        VclodV5Codec.OffHeapPageDecodeScratch scratch =
                new VclodV5Codec.OffHeapPageDecodeScratch(4096, 4096);
        int decodedCount =
                VclodV5Codec.decodeRawPageIntoOffHeap(
                        rawDirect, 0, rawLen, 1, resolver, null, scratch);
        assertEquals(1, decodedCount);
        assertEquals(2, scratch.entryVoxelQuadCount(0));
        int decodedMatA = scratch.voxelQuadBuffer().getInt(4) & 0xFFFF;
        int decodedMatB = scratch.voxelQuadBuffer().getInt(12) & 0xFFFF;
        assertEquals(
                77,
                decodedMatA,
                "Valid material key in multi-entry palette must decode to its live runtime ID");
        assertEquals(
                0,
                decodedMatB,
                "Single unresolved (-1) material in valid multi-entry palette (palCount >= 2) must preserve Stream-0 liveMat == 0 fallback");
    }
}
