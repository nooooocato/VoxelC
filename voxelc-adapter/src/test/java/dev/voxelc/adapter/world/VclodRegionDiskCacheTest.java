package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.MacroVoxelDownsampler;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and integration tests for Phase 4 ({@code FR-5}) {@link VclodRegionDiskCache}: 4-layer SSD
 * wear protection (write-behind coalescing, time/size batching, per-minute rate limit, deterministic
 * CRC skip + atomic rename), world/dimension scope isolation, and live {@code LOD >= 1} Arena V3 upload.
 */
final class VclodRegionDiskCacheTest {

    @Test
    void enforcesFourLayerSsdWearProtectionAndDeterministicCloseFlush(@TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        long ageThreshold = 30_000_000_000L; // 30s
        int byteThreshold = 64 * 1024;       // 64 KiB
        long rateCap = 4096L;                // 4 KiB/min for testing Layer 3 cap

        long key0 = ChunkResidencyTable.packSectionPos(1, 4, 2); // region (0, 0)
        long key1 = ChunkResidencyTable.packSectionPos(9, 4, 2); // region (1, 0)
        int[] quads = new int[256];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = 0x00AA0000 | i;
        }
        int[] pal = {0xFFFFFFFF, 0xFF33AA44};

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, ageThreshold, byteThreshold, rateCap)) {
            // Layer 1: 10 repeated edits to same (section, lod) coalesce with 0 physical disk writes.
            for (int i = 0; i < 10; i++) {
                cache.putEntry(new VclodCodec.RegionEntry(key0, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        t0 + i * 1_000_000L);
            }
            assertEquals(1, cache.pendingDirtyRegionCount());
            assertEquals(0, cache.totalDiskWrites());

            // Layer 2: Before 30s and < 64 KiB -> flushDueRegions performs 0 disk writes!
            assertEquals(0, cache.flushDueRegions(t0 + 10_000_000_000L));
            assertEquals(0, cache.totalDiskWrites());

            // After 30s -> Layer 2 triggers flush -> 1 atomic disk write, zero lingering .tmp files!
            assertEquals(1, cache.flushDueRegions(t0 + ageThreshold + 1L));
            assertEquals(1, cache.totalDiskWrites());
            assertTrue(Files.isRegularFile(cache.regionPath(0, 0)));
            assertFalse(Files.exists(tempDir.resolve("r.0.0.vclod.tmp")));

            // Layer 4: Re-putting identical content and flushing skips physical SSD write via CRC32 match!
            cache.putEntry(new VclodCodec.RegionEntry(key0, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    t0 + ageThreshold + 10L);
            assertEquals(1, cache.flushDueRegions(t0 + 2 * ageThreshold + 20L));
            assertEquals(1, cache.totalDiskWrites(), "Unchanged region CRC32 must skip physical SSD write");
            assertEquals(1, cache.skippedUnchangedWrites());

            // Stage region (1, 0) without waiting for 30s -> close() MUST deterministically flushAllSync!
            cache.putEntry(new VclodCodec.RegionEntry(key1, (byte) 3, (short) 0x1234, (byte) 0xE2, quads, pal),
                    t0 + 2 * ageThreshold + 50L);
            assertEquals(1, cache.pendingDirtyRegionCount());
        }

        // Verify fresh cache instance after restart loads BOTH regions cleanly!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> r0 = reopened.loadRegion(0, 0);
            List<VclodCodec.RegionEntry> r1 = reopened.loadRegion(1, 0);
            assertEquals(1, r0.size());
            assertEquals(key0, r0.get(0).sectionKey());
            assertArrayEquals(quads, r0.get(0).packedVoxelQuads());
            assertEquals(1, r1.size());
            assertEquals(key1, r1.get(0).sectionKey());
            assertEquals(3, r1.get(0).lodLevel());
            assertNotNull(reopened.findSection(key0, (byte) 2));
            assertNull(reopened.findSection(key0, (byte) 3));
        }
    }

    @Test
    void enforcesLayer3PerMinuteRateBudgetWorldScopeIsolationAndDeterministicMultiEntryCrc(@TempDir Path tempDir) {
        long t0 = 5_000_000_000L;
        int[] bigQuads = new int[512];
        for (int i = 0; i < bigQuads.length; i++) {
            bigQuads[i] = i * 0x9E3779B9;
        }
        int[] pal = {0xFFFFFFFF};

        // Layer 3 (m4): tiny 1 KiB/min rate cap allows at most 1 background region flush per minute window!
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, 0L, 1, 1024L)) {
            cache.switchWorldScope("sp_worldA__minecraft:overworld");
            for (int r = 0; r < 4; r++) {
                long k = ChunkResidencyTable.packSectionPos(r * 8 + 1, 4, 1);
                cache.putEntry(new VclodCodec.RegionEntry(k, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal), t0);
            }
            int firstTickFlushed = cache.flushDueRegions(t0 + 1L);
            assertEquals(1, firstTickFlushed, "Layer-3 per-minute write cap must stop after crossing 1 KiB budget");
            assertEquals(3, cache.pendingDirtyRegionCount());

            // Within same 60s window, subsequent background ticks write 0 more regions!
            assertEquals(0, cache.flushDueRegions(t0 + 10_000_000_000L));
            assertEquals(3, cache.pendingDirtyRegionCount());

            // Switching world/dimension scope (M1) flushes Overworld deterministically & isolates Nether!
            cache.switchWorldScope("sp_worldA__minecraft:the_nether");
            assertEquals(0, cache.pendingDirtyRegionCount(), "switchWorldScope must flush previous scope");
            long overworldKey = ChunkResidencyTable.packSectionPos(1, 4, 1);
            assertNull(cache.findSection(overworldKey, (byte) 2),
                    "Nether scope must never read Overworld .vclod region entries");

            // M3: Multiple entries & negative section coords (no XOR collision + deterministic sort CRC skip!)
            long negA = ChunkResidencyTable.packSectionPos(-2, -1, -3);
            long negB = ChunkResidencyTable.packSectionPos(-1, -1, -3);
            cache.putEntry(new VclodCodec.RegionEntry(negA, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal), t0);
            cache.putEntry(new VclodCodec.RegionEntry(negA, (byte) 3, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal), t0);
            cache.putEntry(new VclodCodec.RegionEntry(negB, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal), t0);
            assertEquals(1, cache.flushAllSync());
            long writesBefore = cache.totalDiskWrites();

            // Re-insert identical 3 entries in reverse order -> deterministic sort produces identical CRC32 -> 0 writes!
            cache.putEntry(new VclodCodec.RegionEntry(negB, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal), t0);
            cache.putEntry(new VclodCodec.RegionEntry(negA, (byte) 3, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal), t0);
            cache.putEntry(new VclodCodec.RegionEntry(negA, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal), t0);
            assertEquals(1, cache.flushAllSync());
            assertEquals(writesBefore, cache.totalDiskWrites(),
                    "Deterministic entry sort must keep Layer-4a CRC skip exact across insertion orders");
            assertNotNull(cache.findSection(negA, (byte) 2));
            assertNotNull(cache.findSection(negA, (byte) 3));
            assertNotNull(cache.findSection(negB, (byte) 2));

            // Switch back to Overworld -> all 4 flushed regions are intact!
            cache.switchWorldScope("sp_worldA__minecraft:overworld");
            assertNotNull(cache.findSection(overworldKey, (byte) 2));
        }
    }

    @Test
    void macroLodPipelinePacksCachesAndUploadsLodSectionWithZeroLightGridVram(@TempDir Path tempDir) {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        b.set(1, BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(), 0, 0, 1.0f, 10, 0, 0xFF808080, 0f, 0f);
        BlockStateDescriptorTable table = b.build();

        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = 1;
                }
            }
        }
        VoxelSectionSnapshot snap = new VoxelSectionSnapshot(
                2, 4, -3, 1L, 1L, false, states,
                new byte[VoxelSectionSnapshot.HALO_VOLUME], new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection downsampled =
                MacroVoxelDownsampler.downsampleSectionSnapshot(snap, 2, table, 0xFF45B040);

        long key = ChunkResidencyTable.packSectionPos(2, 4, -3);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 4096, 64)) {
            cache.putDownsampledSection(key, downsampled, (short) 0x7FFF, (byte) 0xF2, 1_000L);
            cache.flushAllSync();

            VclodCodec.RegionEntry cached = cache.findSection(key, (byte) 2);
            assertNotNull(cached);
            BackgroundSectionPacker.PackedSectionPayload packed = BackgroundSectionPacker.packVclodEntry(cached);
            assertEquals(2, packed.lodLevel());
            assertEquals(0, packed.lightGrid().length, "LOD >= 1 packed payload must carry 0 LightGrid bytes");
            assertTrue(packed.voxelQuadCount() > 0);
            assertTrue(packed.stream0Hints().uniformLight());
            assertEquals(0xF2, packed.stream0Hints().uniformLightByte());

            VmaRegionArena.ResidentSection resident = arena.uploadSection(
                    dev.voxelc.core.arena.SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(2, 4, -3), 1L, _ -> true, _ -> 10)
                            .voxelQuads(ByteBuffer.wrap(packed.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN),
                                    packed.voxelQuadCount())
                            .biomePalette(ByteBuffer.wrap(packed.biomePalette()).order(ByteOrder.LITTLE_ENDIAN))
                            .visibilityMask(packed.visibilityMask())
                            .stream0Hints(packed.stream0Hints())
                            .lodLevel(packed.lodLevel())
                            .build());
            assertNotNull(resident);
            SectionMetaLayout.SectionMeta meta = SectionMetaLayout.readFrom(
                    backend.poolBuffer(ArenaPoolId.SECTION_META),
                    resident.sectionSlot() * SectionMetaLayout.BYTE_SIZE);
            assertEquals(2, SectionMetaLayout.unpackLod(meta.lodAndFlags()),
                    "Uploaded macro section must carry Clipmap LOD 2 in SectionMeta");
            assertEquals(-1, meta.lightGridSlot(),
                    "LOD >= 1 section must allocate 0 LightGrid slots in Arena V3");
        }
    }

    @Test
    void reopenedDiskCacheIndexesRegionsWithoutSyscallsAndCollectsColumnBestLodTopDown(@TempDir Path tempDir) {
        int[] quads = {0x11223344, 0x55667788};
        int[] pal = {0xFFFFFFFF};
        long colBottom = ChunkResidencyTable.packSectionPos(20, -2, -18);
        long colMid = ChunkResidencyTable.packSectionPos(20, 4, -18);
        long colTop = ChunkResidencyTable.packSectionPos(20, 7, -18);

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.switchWorldScope("sp_horizon__minecraft:overworld");
            writer.putEntry(new VclodCodec.RegionEntry(colBottom, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 10L);
            writer.putEntry(new VclodCodec.RegionEntry(colMid, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 10L);
            writer.putEntry(new VclodCodec.RegionEntry(colMid, (byte) 3, (short) 0x7FFF, (byte) 0xF0, quads, pal), 10L);
            writer.putEntry(new VclodCodec.RegionEntry(colTop, (byte) 3, (short) 0x7FFF, (byte) 0xF0, quads, pal), 10L);
            assertEquals(1, writer.flushAllSync());
        }

        // Freshly reopened cache must discover on-disk region (rx=2, rz=-3) on switchWorldScope!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.switchWorldScope("sp_horizon__minecraft:overworld");
            assertTrue(reopened.hasRegionData(20 >> VclodRegionDiskCache.REGION_SHIFT, -18 >> VclodRegionDiskCache.REGION_SHIFT));
            assertFalse(reopened.hasRegionData(99, -99));

            // Nearest LOD fallback when exact LOD 2 is missing on colTop (stored at LOD 3)
            VclodCodec.RegionEntry nearestTop = reopened.findNearestLodSection(colTop, (byte) 2);
            assertNotNull(nearestTop);
            assertEquals(3, nearestTop.lodLevel());

            java.util.List<VclodCodec.RegionEntry> topDown = new java.util.ArrayList<>();
            assertEquals(3, reopened.collectColumnBestLodEntries(20, -18, (byte) 3, topDown));
            assertEquals(7, ChunkResidencyTable.unpackY(topDown.get(0).sectionKey()), "Highest sy=7 must come first");
            assertEquals(4, ChunkResidencyTable.unpackY(topDown.get(1).sectionKey()), "Middle sy=4 must come second");
            assertEquals(3, topDown.get(1).lodLevel(), "sy=4 must pick preferred LOD 3 over LOD 2");
            assertEquals(-2, ChunkResidencyTable.unpackY(topDown.get(2).sectionKey()), "Deep sy=-2 must come last");
            assertEquals(2, topDown.get(2).lodLevel(), "sy=-2 must fall back to available LOD 2");
        }

        // Distinct Unicode/Chinese world names of equal length must NEVER collide into sp_______!
        String scopeCnA = VclodRegionDiskCache.sanitizeScopeId("sp_新的世界__minecraft:overworld");
        String scopeCnB = VclodRegionDiskCache.sanitizeScopeId("sp_测试存档__minecraft:overworld");
        assertTrue(scopeCnA.contains("新的世界"));
        assertTrue(scopeCnB.contains("测试存档"));
        assertFalse(scopeCnA.equals(scopeCnB), "Chinese world names must never collide in .vclod scope directories");
    }

    @Test
    void asyncLoadAndFlushKeepRenderThreadWaitFreeAndSuppressFarSealedDarkCaves(@TempDir Path tempDir) throws Exception {
        int[] quads = new int[128];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = 0x55000000 | i;
        }
        int[] pal = {0xFFFFFFFF};

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            for (int r = 0; r < 16; r++) {
                long k = ChunkResidencyTable.packSectionPos(r * 8 + 2, 4, -3);
                writer.putEntry(new VclodCodec.RegionEntry(k, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 100L);
            }
            // Non-blocking world-unload handoff; close() drains async I/O deterministically.
            writer.flushAllAsync();
        }

        long coldKey = ChunkResidencyTable.packSectionPos(2, 4, -3);
        try (VclodRegionDiskCache reader = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reader.hasRegionData(0, -1));
            assertFalse(reader.isRegionLoadedInRam(0, -1), "Cold region must not load synchronously on open");
            assertNull(reader.findSectionInRam(coldKey, (byte) 2),
                    "Render-thread findSectionInRam must never perform synchronous disk I/O on cold region");

            reader.requestAsyncRegionLoad(0, -1);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!reader.isRegionLoadedInRam(0, -1) && System.nanoTime() < deadline) {
                Thread.sleep(5L);
            }
            assertTrue(reader.isRegionLoadedInRam(0, -1), "Background I/O worker must warm cold region into RAM");
            assertNotNull(reader.findSectionInRam(coldKey, (byte) 2));
        }

        // Verify far LOD >= 2 suppresses sealed zero-skylight caves (even with glow lichen) while keeping Nether/oceans.
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        b.set(1, BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(), 0, 0, 1.0f, 10, 0, 0xFF808080, 0f, 0f);
        b.set(2, BlockStateFlagBit.THIN_OVERLAY.mask(), 7, 0, 0.2f, 11, 0, 0xFF99BB88, 0.3f, 0.1f);
        BlockStateDescriptorTable table = b.build();

        int[] caveStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    boolean tunnel = (x >= 6 && x <= 9 && y >= 6 && y <= 9);
                    caveStates[VoxelSectionSnapshot.index(x, y, z)] = tunnel ? (y == 6 && x == 6 ? 2 : 0) : 1;
                }
            }
        }
        byte[] zeroSkyLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        VoxelSectionSnapshot overworldSealedCave = new VoxelSectionSnapshot(
                0, -2, 0, 1L, 1L, false, 0x3F, true,
                caveStates, zeroSkyLight, new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection suppressed =
                MacroVoxelDownsampler.downsampleSectionSnapshot(overworldSealedCave, 2, table, 0xFF45B040);
        assertEquals(0, suppressed.quadCount(), "Sealed dark Overworld cave at LOD >= 2 must emit 0 floating quads");

        VoxelSectionSnapshot netherCavern = new VoxelSectionSnapshot(
                0, 4, 0, 1L, 1L, false, 0x3F, false,
                caveStates, zeroSkyLight, new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection netherOut =
                MacroVoxelDownsampler.downsampleSectionSnapshot(netherCavern, 2, table, 0xFF45B040);
        assertTrue(netherOut.quadCount() > 0, "Nether caverns (authoritativeSkyLight=false) must remain intact");
    }
}
