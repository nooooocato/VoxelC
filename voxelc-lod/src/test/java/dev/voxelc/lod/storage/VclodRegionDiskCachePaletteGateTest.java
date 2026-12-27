package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 1 red-lock contract tests for {@link VclodRegionDiskCache}, {@link
 * VclodPyramidPageFlusher}, and {@link VclodPyramidPageDecoder}:
 *
 * <ul>
 *   <li>All-{@code [SENTINEL]} non-empty voxel page write refusal, RMW merge protection, and parent
 *       {@code LOD 2..4} rollup isolation;
 *   <li>Production strict palette-adapter gate ({@link
 *       VclodRegionDiskCache#setRequireMaterialPaletteAdapter(boolean)});
 *   <li>Positive compatibility controls for default unenforced cache construction.
 * </ul>
 */
final class VclodRegionDiskCachePaletteGateTest {

    private static final String WORLD_SCOPE = "test_world__minecraft_overworld";
    private static final long VALID_PACK_HASH = 0x5643_4C44_CAFE_1234L;
    private static final int MAT_STONE = 15;
    private static final int MAT_OAK_PLANKS = 22;
    private static final int MAT_UNMAPPED = 999;

    private static final VclodCodec.MaterialKeyLookup CUSTOM_LOOKUP =
            matId ->
                    switch (matId) {
                        case MAT_STONE ->
                                new VclodCodec.MaterialKey(
                                        "custom:stone", VclodCodec.MaterialKey.ROLE_TOP);
                        case MAT_OAK_PLANKS ->
                                new VclodCodec.MaterialKey(
                                        "custom:oak_planks", VclodCodec.MaterialKey.ROLE_TOP);
                        default -> null;
                    };

    private static final VclodCodec.MaterialIdResolver CUSTOM_RESOLVER =
            key -> {
                if (key == null) {
                    return -1;
                }
                return switch (key.spriteKey()) {
                    case "custom:stone" -> MAT_STONE;
                    case "custom:oak_planks" -> MAT_OAK_PLANKS;
                    default -> -1;
                };
            };

    private static VclodCodec.RegionEntry lod1Entry(int sx, int sy, int sz, int matId) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(matId, false, false, 0, 3, 0);
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                new int[] {w0, w1},
                new int[] {0xFFFFFFFF});
    }

    private static boolean hasZeroMaterialQuad(int[] packedVoxelQuads) {
        for (int i = 0; i + 1 < packedVoxelQuads.length; i += 2) {
            if ((packedVoxelQuads[i + 1] & 0xFFFF) == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes an authentic legacy {@code pack_0000.vclod5} append segment containing a single
     * corrupt sentinel-only ({@code palCount == 1 && vqCount == 1}) page record with valid
     * compression, {@code CURRENT_GEOMETRY_EPOCH}, optical hash, and record/payload CRC32s.
     */
    private static void writeLegacySentinelOnlySegmentFile(
            Path pyramidDir,
            int lodLevel,
            int unitX,
            int unitZ,
            long nodeKey,
            long opticalPolicyHash)
            throws IOException {
        Files.createDirectories(pyramidDir);
        int w0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(0, false, false, 0, 3, 0);
        int rawLen = 4 + (2 + 0 + 1) + 4 + 4 + 24 + QuadData.BYTE_SIZE;
        byte[] rawBytes = new byte[rawLen];
        ByteBuffer raw = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN);
        raw.putInt(1); // palCount == 1 ([SENTINEL] only)
        raw.putShort((short) 0);
        raw.put(VclodCodec.MaterialKey.ROLE_TOP);
        raw.putInt(1); // biomeCount == 1
        raw.putInt(0xFFFFFFFF);
        raw.putLong(PackedNodeKey.stripTier(nodeKey));
        raw.put((byte) (lodLevel & 0x7F));
        raw.put((byte) 0);
        raw.put((byte) 0xF0);
        raw.put((byte) 0);
        raw.putShort(SectionVisibilityBuilder.ALL_VISIBLE);
        raw.putShort((short) 64);
        raw.putShort((short) 79);
        raw.putShort((short) 1); // vqCount == 1
        raw.putShort((short) 0); // mcCount == 0
        raw.put((byte) 0);
        raw.put((byte) 0);
        raw.putInt(w0);
        raw.putInt(w1);

        int rawCrc32 = VclodV5Codec.computeCrc32(ByteBuffer.wrap(rawBytes), 0, rawLen);
        BlockCompressor compressor = BlockCompressors.discoverFast();
        byte[] compBuf = new byte[compressor.maxCompressedLength(rawLen)];
        int compLen = compressor.compress(rawBytes, 0, rawLen, compBuf, 0, compBuf.length);

        long totalRecBytes = VclodV5SegmentFormat.totalRecordBytes(compLen);
        byte[] fileBytes = new byte[(int) totalRecBytes];
        ByteBuffer rec = ByteBuffer.wrap(fileBytes).order(ByteOrder.LITTLE_ENDIAN);
        long pageKey = VclodV5Codec.packPageKey(lodLevel, unitX, unitZ);
        VclodV5SegmentFormat.writeDeferredPrefixMetadata(rec, 0, pageKey, compLen);
        VclodV5Codec.writeHeader(
                rec,
                VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                opticalPolicyHash,
                1,
                rawLen,
                rawCrc32);
        rec.position(VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES);
        rec.put(compBuf, 0, compLen);
        int trailerCrc =
                VclodV5SegmentFormat.computeRecordTrailerCrc32(rec, 0, compLen, new CRC32());
        VclodV5SegmentFormat.writeRecordTrailerCrc32(rec, 0, compLen, trailerCrc);
        VclodV5SegmentFormat.commitRecordMagic(rec, 0);

        Files.write(pyramidDir.resolve(VclodV5SegmentFormat.packFileName(0)), fileBytes);
    }

    @Test
    void flushingSentinelOnlyPageRefusesDiskWriteAndPreservesExistingValidPageOnRmw(
            @TempDir Path tempDir) {
        Path freshDir = tempDir.resolve("fresh_sentinel");
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(freshDir)) {
            cache.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            cache.switchWorldScope(WORLD_SCOPE);
            // MAT_UNMAPPED maps to null -> [SENTINEL] only (palCount == 1 && vqCount == 1).
            cache.putEntry(lod1Entry(2, 4, 2, MAT_UNMAPPED), 10L, true);
            cache.flushAllSync();
            assertEquals(
                    0L,
                    cache.totalDiskWrites(),
                    "Flushing an all-[SENTINEL] non-empty voxel page must write 0 pages to disk");
            assertFalse(
                    cache.hasPyramidPage(2, 0, 0),
                    "All-[SENTINEL] LOD 1 flush must not produce LOD 2 parent rollup");
        }
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(freshDir)) {
            reopened.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            reopened.switchWorldScope(WORLD_SCOPE);
            assertTrue(
                    reopened.loadRegion(0, 0).isEmpty(),
                    "Reopened store must contain zero persisted sentinel-only entries");
            assertFalse(reopened.hasPyramidPage(2, 0, 0));
        }

        // RMW overwrite protection: seed valid MAT_STONE, then attempt to overwrite with
        // all-sentinel replacement.
        Path rmwDir = tempDir.resolve("rmw_sentinel");
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(rmwDir)) {
            seeder.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            seeder.switchWorldScope(WORLD_SCOPE);
            seeder.putEntry(lod1Entry(2, 4, 2, MAT_STONE), 10L, true);
            seeder.flushAllSync();
            assertTrue(seeder.totalDiskWrites() > 0L);
            assertTrue(seeder.hasPyramidPage(2, 0, 0));
        }

        try (VclodRegionDiskCache poisoner = new VclodRegionDiskCache(rmwDir)) {
            poisoner.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            poisoner.switchWorldScope(WORLD_SCOPE);
            // Replace the sole entry in quadrant (0, 0) with an all-[SENTINEL] entry (matId == 0).
            poisoner.putEntry(lod1Entry(2, 4, 2, 0), 20L, true);
            poisoner.flushAllSync();
            assertEquals(
                    0L,
                    poisoner.totalDiskWrites(),
                    "RMW flush producing an all-[SENTINEL] page must refuse to overwrite valid disk data");
        }

        try (VclodRegionDiskCache verifier = new VclodRegionDiskCache(rmwDir)) {
            verifier.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            verifier.switchWorldScope(WORLD_SCOPE);
            List<VclodCodec.RegionEntry> entries = verifier.loadRegion(0, 0);
            VclodCodec.RegionEntry lod1 =
                    entries.stream()
                            .filter(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(2, 4, 2))
                            .findFirst()
                            .orElseThrow(() ->
                                    new AssertionError(
                                            "Valid persisted LOD 1 entry must survive rejected sentinel-only RMW overwrite"));
            assertFalse(
                    hasZeroMaterialQuad(lod1.packedVoxelQuads()),
                    "Persisted LOD 1 entry must retain valid MAT_STONE and never be poisoned with liveMat == 0");
            assertEquals(MAT_STONE, lod1.packedVoxelQuads()[1] & 0xFFFF);

            List<VclodV5Codec.PageNodeEntry> lod2Nodes = verifier.loadSuperNodePageSync(2, 0, 0);
            assertFalse(
                    lod2Nodes.isEmpty(),
                    "Valid LOD 2 parent rollup must remain intact after rejected sentinel-only RMW");
            for (VclodV5Codec.PageNodeEntry n : lod2Nodes) {
                assertFalse(
                        hasZeroMaterialQuad(n.packedVoxelQuads()),
                        "LOD 2 parent rollup must contain zero liveMat == 0 sentinel quads");
            }
        }
    }

    @Test
    void legacyCorruptSentinelOnlyDiskPageIsDroppedOnReadRmwAndParentRollup(@TempDir Path tempDir)
            throws Exception {
        long corruptNodeKey = PackedNodeKey.packLod0(10, 4, 2); // quadrant (1, 0) in page (0, 0)
        writeLegacySentinelOnlySegmentFile(
                tempDir.resolve(WORLD_SCOPE).resolve("pyramid_v5"),
                1,
                1,
                0,
                corruptNodeKey,
                VALID_PACK_HASH);

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            cache.switchWorldScope(WORLD_SCOPE);

            // 1. Direct read of corrupt sentinel-only quadrant (1, 0) must drop it.
            List<VclodCodec.RegionEntry> direct = cache.loadRegion(1, 0);
            assertTrue(
                    direct.stream().noneMatch(e -> hasZeroMaterialQuad(e.packedVoxelQuads())),
                    "Direct loadRegion must reject/drop legacy sentinel-only page instead of emitting liveMat == 0");
            assertTrue(
                    direct.isEmpty(),
                    "Legacy sentinel-only quadrant (1, 0) must decode as empty/dropped");

            // 2. Column read into RAM must not load corrupt sentinel-only geometry.
            List<VclodCodec.RegionEntry> colEntries = new ArrayList<>();
            cache.collectColumnBestLodEntries(10, 2, (byte) 1, colEntries);
            assertTrue(
                    colEntries.isEmpty(),
                    "collectColumnBestLodEntries must not serve liveMat == 0 geometry from legacy sentinel-only page");

            // 3. Stage valid sibling in quadrant (0, 0) AND valid delta in same quadrant (1, 0),
            // triggering both RMW merge on (1, 0) and parent LOD 2..4 rollup across page (0, 0).
            cache.putEntry(lod1Entry(2, 4, 2, MAT_STONE), 10L, true);
            cache.putEntry(lod1Entry(11, 4, 2, MAT_OAK_PLANKS), 11L, true);
            cache.flushAllSync();
        }

        // Reopen and verify zero sentinel contamination survived RMW merge or parent LOD 2..4
        // rollup.
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            reopened.switchWorldScope(WORLD_SCOPE);

            List<VclodCodec.RegionEntry> q1 = reopened.loadRegion(1, 0);
            assertTrue(
                    q1.stream()
                            .noneMatch(e -> e.lodLevel() == 1 && e.sectionKey() == corruptNodeKey),
                    "RMW merge on quadrant (1, 0) must drop corrupt legacy sentinel-only node instead of re-persisting it");
            assertTrue(
                    q1.stream()
                            .anyMatch(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(11, 4, 2)
                                            && (e.packedVoxelQuads()[1] & 0xFFFF)
                                                    == MAT_OAK_PLANKS),
                    "Valid delta node in quadrant (1, 0) must persist cleanly after dropping corrupt sentinel sibling");
            for (VclodCodec.RegionEntry e : q1) {
                assertFalse(
                        hasZeroMaterialQuad(e.packedVoxelQuads()),
                        "Quadrant (1, 0) must contain zero liveMat == 0 quads after RMW");
            }

            // Check LOD 2..4 parent rollup pages for page (0, 0).
            assertTrue(
                    reopened.hasPyramidPage(2, 0, 0),
                    "Valid LOD 1 siblings must still produce a LOD 2 parent rollup");
            for (int lod = 2; lod <= 4; lod++) {
                List<VclodV5Codec.PageNodeEntry> superNodes =
                        reopened.loadSuperNodePageSync(lod, 0, 0);
                for (VclodV5Codec.PageNodeEntry sn : superNodes) {
                    assertFalse(
                            hasZeroMaterialQuad(sn.packedVoxelQuads()),
                            "Parent LOD "
                                    + lod
                                    + " rollup must NOT be contaminated with liveMat == 0 from dropped sentinel child");
                }
            }
        }
    }

    @Test
    void strictPaletteAdapterGateBlocksFlushPreReloadAndDiskReadWhenUninitialized(
            @TempDir Path tempDir) {
        // Pre-seed valid persisted quadrant (0, 0) on disk.
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            seeder.switchWorldScope(WORLD_SCOPE);
            seeder.putEntry(lod1Entry(2, 4, 2, MAT_STONE), 1L, true);
            seeder.flushAllSync();
            assertTrue(seeder.totalDiskWrites() > 0L);
        }

        // Open with strict gate enabled and default uninitialized state (hash=0L, IDENTITY_*).
        try (VclodRegionDiskCache strictCache = new VclodRegionDiskCache(tempDir)) {
            strictCache.setRequireMaterialPaletteAdapter(true);
            strictCache.switchWorldScope(WORLD_SCOPE);
            assertTrue(strictCache.isRequireMaterialPaletteAdapter());

            // Disk reads must be blocked while uninitialized.
            assertTrue(
                    strictCache.loadRegion(0, 0).isEmpty(),
                    "Strict palette gate must block loadRegion while adapter is uninitialized");
            List<VclodCodec.RegionEntry> colOut = new ArrayList<>();
            assertEquals(
                    0,
                    strictCache.collectColumnBestLodEntries(2, 2, (byte) 1, colOut),
                    "Strict palette gate must block disk-backed column load while adapter is uninitialized");
            assertTrue(colOut.isEmpty());

            // Disk flushes (sync, due, dirty, and close) must all be blocked while uninitialized.
            strictCache.putEntry(lod1Entry(18, 4, 2, MAT_OAK_PLANKS), 10L, true); // quadrant (2, 0)
            strictCache.flushDirtyPagesSync();
            strictCache.flushAllSync();
            strictCache.flushDueRegions(Long.MAX_VALUE);
            assertEquals(
                    0L,
                    strictCache.totalDiskWrites(),
                    "Strict palette gate must block all disk writes while uninitialized");
            assertEquals(
                    0L,
                    strictCache.totalBytesWritten(),
                    "Strict palette gate must write 0 bytes while uninitialized");
            assertTrue(
                    strictCache.pyramidStore() == null
                            || !strictCache.pyramidStore().hasPage(1, 2, 0),
                    "Unadapted quadrant (2, 0) must NOT be persisted to disk under strict gate");
        }

        // Also verify pre-reload flush inside setMaterialPaletteAdapter does NOT bypass strict gate
        // when transitioning from uninitialized (0L + IDENTITY_*) to a valid adapter.
        try (VclodRegionDiskCache transitionCache = new VclodRegionDiskCache(tempDir)) {
            transitionCache.setRequireMaterialPaletteAdapter(true);
            transitionCache.switchWorldScope(WORLD_SCOPE);
            transitionCache.putEntry(
                    lod1Entry(34, 4, 2, MAT_OAK_PLANKS), 20L, true); // quadrant (4, 0)
            transitionCache.setMaterialPaletteAdapter(
                    VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            assertEquals(
                    0L,
                    transitionCache.totalDiskWrites(),
                    "Transitioning from uninitialized 0L/IDENTITY state to valid adapter under strict gate must NOT flush unadapted dirty pages");
        }

        // Verify persisted disk state with a valid adapter: pre-seeded (0,0) intact, unadapted
        // (2,0) & (4,0) absent.
        try (VclodRegionDiskCache verifier = new VclodRegionDiskCache(tempDir)) {
            verifier.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            verifier.switchWorldScope(WORLD_SCOPE);
            assertFalse(
                    verifier.loadRegion(0, 0).isEmpty(),
                    "Pre-seeded valid quadrant (0, 0) must remain intact on disk");
            assertTrue(
                    verifier.loadRegion(2, 0).isEmpty(),
                    "Blocked uninitialized flush for (2, 0) must never appear on disk (including on close)");
            assertTrue(
                    verifier.loadRegion(4, 0).isEmpty(),
                    "Blocked pre-reload flush for (4, 0) must never appear on disk");
        }
    }

    @Test
    void strictPaletteAdapterGateBlocksZeroHashOrIdentityLookupOrIdentityResolver(
            @TempDir Path tempDir) {
        assertStrictRejectsInvalidAdapter(
                tempDir.resolve("zero_hash"),
                "zero resourcePackHash",
                0L,
                CUSTOM_LOOKUP,
                CUSTOM_RESOLVER);
        assertStrictRejectsInvalidAdapter(
                tempDir.resolve("identity_lookup"),
                "IDENTITY_KEY_LOOKUP",
                VALID_PACK_HASH,
                VclodCodec.IDENTITY_KEY_LOOKUP,
                CUSTOM_RESOLVER);
        assertStrictRejectsInvalidAdapter(
                tempDir.resolve("identity_resolver"),
                "IDENTITY_ID_RESOLVER",
                VALID_PACK_HASH,
                CUSTOM_LOOKUP,
                VclodCodec.IDENTITY_ID_RESOLVER);
    }

    private static void assertStrictRejectsInvalidAdapter(
            Path dir,
            String caseLabel,
            long invalidHash,
            VclodCodec.MaterialKeyLookup lookup,
            VclodCodec.MaterialIdResolver resolver) {
        // Seed valid pre-existing quadrant (0, 0) on disk.
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(dir)) {
            seeder.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            seeder.switchWorldScope(WORLD_SCOPE);
            seeder.putEntry(lod1Entry(2, 4, 2, MAT_STONE), 1L, true);
            seeder.flushAllSync();
            assertTrue(seeder.totalDiskWrites() > 0L);
        }

        // Open with strict gate + invalid partial adapter config.
        try (VclodRegionDiskCache strictCache = new VclodRegionDiskCache(dir)) {
            strictCache.setRequireMaterialPaletteAdapter(true);
            strictCache.setMaterialPaletteAdapter(invalidHash, lookup, resolver);
            strictCache.switchWorldScope(WORLD_SCOPE);

            assertTrue(
                    strictCache.loadRegion(0, 0).isEmpty(),
                    "Strict gate with " + caseLabel + " must block disk loadRegion");

            // Attempt RMW on pre-existing (0, 0) and fresh write on (2, 0).
            strictCache.putEntry(lod1Entry(3, 4, 2, MAT_OAK_PLANKS), 10L, true);
            strictCache.putEntry(lod1Entry(18, 4, 2, MAT_OAK_PLANKS), 11L, true);
            strictCache.flushDirtyPagesSync();
            strictCache.flushAllSync();
            assertEquals(
                    0L,
                    strictCache.totalDiskWrites(),
                    "Strict gate with " + caseLabel + " must block all disk flush & RMW writes");
        }

        // Verify disk was untouched by the invalid adapter (including on close()).
        try (VclodRegionDiskCache verifier = new VclodRegionDiskCache(dir)) {
            verifier.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            verifier.switchWorldScope(WORLD_SCOPE);
            List<VclodCodec.RegionEntry> q0 = verifier.loadRegion(0, 0);
            assertEquals(
                    1,
                    q0.stream().filter(e -> e.lodLevel() == 1).count(),
                    "Strict gate with "
                            + caseLabel
                            + " must not allow RMW merge to modify pre-seeded quadrant (0, 0)");
            assertTrue(
                    q0.stream()
                            .anyMatch(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(2, 4, 2)));
            assertTrue(
                    verifier.loadRegion(2, 0).isEmpty(),
                    "Strict gate with "
                            + caseLabel
                            + " must not persist fresh quadrant (2, 0) on flush or close");
        }
    }

    @Test
    void strictPaletteAdapterGateAllowsFlushReadAndRmwOnceValidAdapterInstalled(
            @TempDir Path tempDir) {
        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.setRequireMaterialPaletteAdapter(true);
            writer.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            writer.switchWorldScope(WORLD_SCOPE);
            writer.putEntry(lod1Entry(2, 4, 2, MAT_STONE), 10L, true);
            writer.flushAllSync();
            assertTrue(
                    writer.totalDiskWrites() > 0L,
                    "Strict gate must allow disk writes once valid non-zero hash and non-identity lookup/resolver are installed");
            assertTrue(writer.hasPyramidPage(2, 0, 0));
        }

        try (VclodRegionDiskCache rmw = new VclodRegionDiskCache(tempDir)) {
            rmw.setRequireMaterialPaletteAdapter(true);
            rmw.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            rmw.switchWorldScope(WORLD_SCOPE);
            List<VclodCodec.RegionEntry> loaded = rmw.loadRegion(0, 0);
            assertTrue(
                    loaded.stream()
                            .anyMatch(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(2, 4, 2)
                                            && (e.packedVoxelQuads()[1] & 0xFFFF) == MAT_STONE),
                    "Strict gate must allow disk reads once valid adapter is installed");

            rmw.putEntry(lod1Entry(3, 4, 2, MAT_OAK_PLANKS), 20L, true);
            rmw.flushAllSync();
            assertTrue(
                    rmw.totalDiskWrites() > 0L,
                    "Strict gate must allow RMW flush once valid adapter is installed");
        }

        try (VclodRegionDiskCache verifier = new VclodRegionDiskCache(tempDir)) {
            verifier.setRequireMaterialPaletteAdapter(true);
            verifier.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            verifier.switchWorldScope(WORLD_SCOPE);
            List<VclodCodec.RegionEntry> merged = verifier.loadRegion(0, 0);
            assertEquals(
                    2,
                    merged.stream().filter(e -> e.lodLevel() == 1).count(),
                    "RMW merge under strict mode with valid adapter must preserve both entries");
            assertTrue(
                    merged.stream()
                            .anyMatch(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(2, 4, 2)
                                            && (e.packedVoxelQuads()[1] & 0xFFFF) == MAT_STONE));
            assertTrue(
                    merged.stream()
                            .anyMatch(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(3, 4, 2)
                                            && (e.packedVoxelQuads()[1] & 0xFFFF)
                                                    == MAT_OAK_PLANKS));
            assertTrue(verifier.hasPyramidPage(2, 0, 0));
        }
    }

    @Test
    void defaultUnenforcedCachePreservesZeroHashAndIdentityAdapterCompatibility(
            @TempDir Path tempDir) {
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            assertFalse(
                    cache.isRequireMaterialPaletteAdapter(),
                    "Default VclodRegionDiskCache must keep requireMaterialPaletteAdapter == false for unit test compatibility");
            cache.putEntry(lod1Entry(2, 4, 2, 12), 10L, true);
            cache.flushAllSync();
            assertTrue(
                    cache.totalDiskWrites() > 0L,
                    "Default unenforced cache must continue flushing with resourcePackHash == 0L and IDENTITY_*");
            assertTrue(cache.hasPyramidPage(2, 0, 0));
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertFalse(reopened.isRequireMaterialPaletteAdapter());
            List<VclodCodec.RegionEntry> entries = reopened.loadRegion(0, 0);
            assertTrue(
                    entries.stream()
                            .anyMatch(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(2, 4, 2)
                                            && (e.packedVoxelQuads()[1] & 0xFFFF) == 12),
                    "Default unenforced cache must continue reading persisted pages with resourcePackHash == 0L and IDENTITY_*");
        }
    }
}
