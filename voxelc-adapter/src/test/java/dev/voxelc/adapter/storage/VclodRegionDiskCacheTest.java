package dev.voxelc.adapter.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.storage.VclodAsyncIoWorker;
import dev.voxelc.lod.storage.VclodPyramidDiskStore;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.lod.storage.VclodSuperNodePageCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit and integration tests for Phase 4 ({@code FR-5}) {@link VclodRegionDiskCache}: 4-layer SSD
 * wear protection (write-behind coalescing, time/size batching, per-minute rate limit,
 * deterministic CRC skip + atomic rename), world/dimension scope isolation, and live {@code LOD >=
 * 1} Arena V3 upload.
 */
final class VclodRegionDiskCacheTest {

    @Test
    void enforcesFourLayerSsdWearProtectionAndDeterministicCloseFlush(@TempDir Path tempDir)
            throws Exception {
        long t0 = 1_000_000_000L;
        long ageThreshold = 30_000_000_000L; // 30s
        int byteThreshold = 64 * 1024; // 64 KiB
        long rateCap = 4096L; // 4 KiB/min for testing Layer 3 cap

        long key0 = PackedNodeKey.packLod0(1, 4, 2); // region (0, 0)
        long key1 = PackedNodeKey.packLod0(9, 4, 2); // region (1, 0)
        int[] quads = new int[256];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = 0x00AA0000 | i;
        }
        int[] pal = {0xFFFFFFFF, 0xFF33AA44};

        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(tempDir, ageThreshold, byteThreshold, rateCap)) {
            // Layer 1: 10 repeated edits to same (section, lod) coalesce with 0 physical disk
            // writes.
            for (int i = 0; i < 10; i++) {
                cache.putEntry(
                        new VclodCodec.RegionEntry(
                                key0, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        t0 + i * 1_000_000L);
            }
            assertEquals(1, cache.pendingDirtyRegionCount());
            assertEquals(0, cache.totalDiskWrites());

            // Layer 2: Before 30s and < 64 KiB -> flushDueRegions performs 0 disk writes!
            assertEquals(0, cache.flushDueRegions(t0 + 10_000_000_000L));
            assertEquals(0, cache.totalDiskWrites());

            // After 30s -> Layer 2 triggers flush -> 1 pyramid_v5 write, zero legacy r.*.vclod
            // files!
            assertEquals(1, cache.flushDueRegions(t0 + ageThreshold + 1L));
            assertEquals(1, cache.totalDiskWrites());
            assertTrue(Files.isDirectory(cache.pyramidDir()));
            assertTrue(cache.pyramidStore().hasPage(2, 0, 0));
            assertFalse(Files.exists(tempDir.resolve("r.0.0.vclod")));
            assertFalse(Files.exists(tempDir.resolve("r.0.0.vclod.tmp")));

            // Layer 4: Re-putting identical content and flushing skips physical SSD write via CRC32
            // match!
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            key0, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    t0 + ageThreshold + 10L);
            assertEquals(1, cache.flushDueRegions(t0 + 2 * ageThreshold + 20L));
            assertEquals(
                    1,
                    cache.totalDiskWrites(),
                    "Unchanged region CRC32 must skip physical SSD write");
            assertEquals(1, cache.skippedUnchangedWrites());

            // Stage region (1, 0) without waiting for 30s -> close() MUST deterministically
            // flushAllSync!
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            key1, (byte) 3, (short) 0x1234, (byte) 0xE2, quads, pal),
                    t0 + 2 * ageThreshold + 50L);
            assertEquals(1, cache.pendingDirtyRegionCount());
        }

        // Verify fresh cache instance after restart loads BOTH regions cleanly!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> r0 = reopened.loadRegion(0, 0);
            List<VclodCodec.RegionEntry> r1 = reopened.loadRegion(1, 0);
            assertEquals(1, r0.size());
            assertEquals(key0, r0.getFirst().sectionKey());
            assertArrayEquals(quads, r0.getFirst().packedVoxelQuads());
            assertEquals(1, r1.size());
            assertEquals(key1, r1.getFirst().sectionKey());
            assertEquals(3, r1.getFirst().lodLevel());
            // findSection is strictly RAM-only until warmed via async load:
            assertNull(reopened.findSection(key0, (byte) 2));
            reopened.requestAsyncRegionLoad(0, 0);
            long dl = System.nanoTime() + 3_000_000_000L;
            while (!reopened.isRegionLoadedInRam(0, 0) && System.nanoTime() < dl) {
                Thread.onSpinWait();
            }
            assertNotNull(reopened.findSection(key0, (byte) 2));
            assertNull(reopened.findSection(key0, (byte) 3));
        }
    }

    @Test
    void enforcesLayer3PerMinuteRateBudgetWorldScopeIsolationAndDeterministicMultiEntryCrc(
            @TempDir Path tempDir) {
        long t0 = 5_000_000_000L;
        int[] bigQuads = new int[512];
        for (int i = 0; i < bigQuads.length; i++) {
            bigQuads[i] = i * 0x9E3779B9;
        }
        int[] pal = {0xFFFFFFFF};

        // Deleted 8 MiB/min rate throttle: all 4 due regions flush immediately without lagging
        // behind flight!
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, 0L, 1, 0L)) {
            cache.switchWorldScope("sp_worldA__minecraft:overworld");
            for (int r = 0; r < 4; r++) {
                long k = PackedNodeKey.packLod0(r * 8 + 1, 4, 1);
                cache.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal),
                        t0);
            }
            int firstTickFlushed = cache.flushDueRegions(t0 + 1L);
            assertEquals(
                    4,
                    firstTickFlushed,
                    "Unthrottled due flush must keep pace with all 4 dirty regions");
            assertEquals(0, cache.pendingDirtyRegionCount());

            // Switching world/dimension scope (M1) flushes Overworld deterministically & isolates
            // Nether!
            cache.switchWorldScope("sp_worldA__minecraft:the_nether");
            assertEquals(
                    0,
                    cache.pendingDirtyRegionCount(),
                    "switchWorldScope must flush previous scope");
            long overworldKey = PackedNodeKey.packLod0(1, 4, 1);
            assertNull(
                    cache.findSection(overworldKey, (byte) 2),
                    "Nether scope must never read Overworld .vclod region entries");

            // M3: Multiple entries & negative section coords (no XOR collision + deterministic sort
            // CRC skip!)
            long negA = PackedNodeKey.packLod0(-2, -1, -3);
            long negB = PackedNodeKey.packLod0(-1, -1, -3);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            negA, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal),
                    t0);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            negA, (byte) 3, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal),
                    t0);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            negB, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal),
                    t0);
            assertEquals(1, cache.flushAllSync());
            long writesBefore = cache.totalDiskWrites();

            // Re-insert identical 3 entries in reverse order -> deterministic sort produces
            // identical CRC32 -> 0 writes!
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            negB, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal),
                    t0);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            negA, (byte) 3, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal),
                    t0);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            negA, (byte) 2, (short) 0x7FFF, (byte) 0xF0, bigQuads, pal),
                    t0);
            assertEquals(1, cache.flushAllSync());
            assertEquals(
                    writesBefore,
                    cache.totalDiskWrites(),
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
    void macroLodPipelinePacksCachesAndUploadsLodSectionWithZeroLightGridVram(
            @TempDir Path tempDir) {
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
        VoxelSectionSnapshot snap =
                new VoxelSectionSnapshot(
                        2,
                        4,
                        -3,
                        1L,
                        1L,
                        false,
                        states,
                        new byte[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection downsampled =
                MacroVoxelDownsampler.downsampleSectionSnapshot(snap, 2, table, 0xFF45B040);

        long key = PackedNodeKey.packLod0(2, 4, -3);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
                VmaRegionArena arena = new VmaRegionArena(backend, 4096, 64)) {
            cache.putDownsampledSection(key, downsampled, (short) 0x7FFF, (byte) 0xF2, 1_000L);
            cache.flushAllSync();

            VclodCodec.RegionEntry cached = cache.findSection(key, (byte) 2);
            assertNotNull(cached);
            PackedSectionPayload packed = SectionPayloadPacker.packVclodEntry(cached);
            assertEquals(2, packed.lodLevel());
            assertEquals(
                    0,
                    packed.lightGrid().length,
                    "LOD >= 1 packed payload must carry 0 LightGrid bytes");
            assertTrue(packed.voxelQuadCount() > 0);
            assertTrue(packed.stream0Hints().uniformLight());
            assertEquals(0xF2, packed.stream0Hints().uniformLightByte());

            VmaRegionArena.ResidentSection resident =
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(2, 4, -3),
                                            1L,
                                            _ -> true,
                                            _ -> 10)
                                    .voxelQuads(
                                            ByteBuffer.wrap(packed.voxelQuads())
                                                    .order(ByteOrder.LITTLE_ENDIAN),
                                            packed.voxelQuadCount())
                                    .biomePalette(
                                            ByteBuffer.wrap(packed.biomePalette())
                                                    .order(ByteOrder.LITTLE_ENDIAN))
                                    .visibilityMask(packed.visibilityMask())
                                    .stream0Hints(packed.stream0Hints())
                                    .lodLevel(packed.lodLevel())
                                    .build());
            assertNotNull(resident);
            SectionMetaLayout.SectionMeta meta =
                    SectionMetaLayout.readFrom(
                            backend.poolBuffer(ArenaPoolId.SECTION_META),
                            resident.sectionSlot() * SectionMetaLayout.BYTE_SIZE);
            assertEquals(
                    2,
                    SectionMetaLayout.unpackLod(meta.lodAndFlags()),
                    "Uploaded macro section must carry Clipmap LOD 2 in SectionMeta");
            assertEquals(
                    -1,
                    meta.lightGridSlot(),
                    "LOD >= 1 section must allocate 0 LightGrid slots in Arena V3");
        }
    }

    @Test
    void reopenedDiskCacheIndexesRegionsWithoutSyscallsAndCollectsColumnBestLodTopDown(
            @TempDir Path tempDir) {
        int[] quads = {0x11223344, 0x55667788};
        int[] pal = {0xFFFFFFFF};
        long colBottom = PackedNodeKey.packLod0(20, -2, -18);
        long colMid = PackedNodeKey.packLod0(20, 4, -18);
        long colTop = PackedNodeKey.packLod0(20, 7, -18);

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.switchWorldScope("sp_horizon__minecraft:overworld");
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            colBottom, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    10L);
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            colMid, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    10L);
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            colMid, (byte) 3, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    10L);
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            colTop, (byte) 3, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    10L);
            assertEquals(1, writer.flushAllSync());
        }

        // Freshly reopened cache must discover on-disk region (rx=2, rz=-3) on switchWorldScope!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.switchWorldScope("sp_horizon__minecraft:overworld");
            assertTrue(
                    reopened.hasRegionData(
                            20 >> VclodRegionDiskCache.REGION_SHIFT,
                            -18 >> VclodRegionDiskCache.REGION_SHIFT));
            assertFalse(reopened.hasRegionData(99, -99));

            // Warm region from disk first, then verify RAM-only nearest-LOD lookup + top-down
            // collection.
            List<VclodCodec.RegionEntry> topDown = new ArrayList<>();
            assertEquals(3, reopened.collectColumnBestLodEntries(20, -18, (byte) 3, topDown));
            VclodCodec.RegionEntry nearestTop = reopened.findNearestLodSection(colTop, (byte) 2);
            assertNotNull(nearestTop);
            assertEquals(3, nearestTop.lodLevel());
            assertEquals(
                    7,
                    PackedNodeKey.ny(topDown.get(0).sectionKey()),
                    "Highest sy=7 must come first");
            assertEquals(
                    4,
                    PackedNodeKey.ny(topDown.get(1).sectionKey()),
                    "Middle sy=4 must come second");
            assertEquals(3, topDown.get(1).lodLevel(), "sy=4 must pick preferred LOD 3 over LOD 2");
            assertEquals(
                    -2, PackedNodeKey.ny(topDown.get(2).sectionKey()), "Deep sy=-2 must come last");
            assertEquals(2, topDown.get(2).lodLevel(), "sy=-2 must fall back to available LOD 2");
        }

        // Distinct Unicode/Chinese world names of equal length must NEVER collide into sp_______!
        String scopeCnA = VclodRegionDiskCache.sanitizeScopeId("sp_新的世界__minecraft:overworld");
        String scopeCnB = VclodRegionDiskCache.sanitizeScopeId("sp_测试存档__minecraft:overworld");
        assertTrue(scopeCnA.contains("新的世界"));
        assertTrue(scopeCnB.contains("测试存档"));
        assertFalse(
                scopeCnA.equals(scopeCnB),
                "Chinese world names must never collide in .vclod scope directories");
    }

    @Test
    void asyncLoadAndFlushKeepRenderThreadWaitFreeAndSuppressFarSealedDarkCaves(
            @TempDir Path tempDir) throws Exception {
        int[] quads = new int[128];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = 0x55000000 | i;
        }
        int[] pal = {0xFFFFFFFF};

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            for (int r = 0; r < 16; r++) {
                long k = PackedNodeKey.packLod0(r * 8 + 2, 4, -3);
                writer.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        100L);
            }
            // Non-blocking world-unload handoff; close() drains async I/O deterministically.
            writer.flushAllAsync();
        }

        long coldKey = PackedNodeKey.packLod0(2, 4, -3);
        try (VclodRegionDiskCache reader = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reader.hasRegionData(0, -1));
            assertFalse(
                    reader.isRegionLoadedInRam(0, -1),
                    "Cold region must not load synchronously on open");
            assertNull(
                    reader.findSectionInRam(coldKey, (byte) 2),
                    "Render-thread findSectionInRam must never perform synchronous disk I/O on cold region");

            reader.requestAsyncRegionLoad(0, -1);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!reader.isRegionLoadedInRam(0, -1) && System.nanoTime() < deadline) {
                Thread.sleep(5L);
            }
            assertTrue(
                    reader.isRegionLoadedInRam(0, -1),
                    "Background I/O worker must warm cold region into RAM");
            assertNotNull(reader.findSectionInRam(coldKey, (byte) 2));
        }

        // Verify far LOD >= 2 preserves caves/tunnels with maxSkyLight == 0 (never erasing
        // caves/ravines)
        // while still culling 100% buried solid rock to 0 quads.
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        b.set(1, BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(), 0, 0, 1.0f, 10, 0, 0xFF808080, 0f, 0f);
        b.set(2, BlockStateFlagBit.THIN_OVERLAY.mask(), 7, 0, 0.2f, 11, 0, 0xFF99BB88, 0.3f, 0.1f);
        BlockStateDescriptorTable table = b.build();

        int[] caveStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    boolean tunnel = (x >= 6 && x <= 9 && y >= 6 && y <= 9);
                    caveStates[VoxelSectionSnapshot.index(x, y, z)] =
                            tunnel ? (y == 6 && x == 6 ? 2 : 0) : 1;
                }
            }
        }
        byte[] zeroSkyLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        VoxelSectionSnapshot overworldCave =
                new VoxelSectionSnapshot(
                        0,
                        -2,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        caveStates,
                        zeroSkyLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection caveOut =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        overworldCave, 2, table, 0xFF45B040);
        assertTrue(
                caveOut.quadCount() > 0,
                "Dark Overworld cave/ravine at LOD >= 2 must preserve geometry");

        int[] solidRockStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(solidRockStates, 1);
        VoxelSectionSnapshot solidRock =
                new VoxelSectionSnapshot(
                        0,
                        -2,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        solidRockStates,
                        zeroSkyLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection buriedCulled =
                MacroVoxelDownsampler.downsampleSectionSnapshot(solidRock, 2, table, 0xFF45B040);
        assertEquals(
                0,
                buriedCulled.quadCount(),
                "100% buried solid rock at LOD >= 2 must emit 0 quads");

        VoxelSectionSnapshot netherCavern =
                new VoxelSectionSnapshot(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        false,
                        caveStates,
                        zeroSkyLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME]);
        MacroVoxelDownsampler.DownsampledSection netherOut =
                MacroVoxelDownsampler.downsampleSectionSnapshot(netherCavern, 2, table, 0xFF45B040);
        assertTrue(
                netherOut.quadCount() > 0,
                "Nether caverns (authoritativeSkyLight=false) must remain intact");
    }

    @Test
    void ramOnlyFindSectionTwoDequePreemptionQuiescentRdPlus2FlushAndAdapterEdgeLz4(
            @TempDir Path tempDir) throws Exception {
        // (d) VclodCodec in voxelc-core must contain ZERO pure-Java LZ4 byte-loop methods!
        for (var m : VclodCodec.class.getDeclaredMethods()) {
            assertFalse(
                    "lz4Compress".equals(m.getName()) || "lz4Decompress".equals(m.getName()),
                    "Pure-Java LZ4 byte loops must be removed from voxelc-core VclodCodec: "
                            + m.getName());
        }

        // (b) Dual-pool VclodAsyncIoWorker: concurrent reads must NOT be blocked by a slow writer
        // flush!
        try (VclodAsyncIoWorker worker = new VclodAsyncIoWorker(2)) {
            CountDownLatch flushStarted = new CountDownLatch(1);
            CountDownLatch releaseFlush = new CountDownLatch(1);
            CountDownLatch readsDone = new CountDownLatch(2);
            List<String> events = new CopyOnWriteArrayList<>();

            worker.submitFlush(() -> {
                flushStarted.countDown();
                try {
                    releaseFlush.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                events.add("flush-done");
            });
            assertTrue(flushStarted.await(2, TimeUnit.SECONDS));

            // While the writer thread is stalled inside a flush, both read tasks must finish
            // immediately!
            worker.submitLoad(() -> {
                events.add("load-1");
                readsDone.countDown();
            });
            worker.submitLoad(() -> {
                events.add("load-2");
                readsDone.countDown();
            });
            assertTrue(
                    readsDone.await(2, TimeUnit.SECONDS),
                    "Read pool must execute concurrently without being blocked by an active writer flush");
            assertFalse(
                    events.contains("flush-done"),
                    "Reads must finish while the writer flush is still blocked");

            releaseFlush.countDown();
            assertTrue(
                    worker.drainPendingSync(TimeUnit.SECONDS.toNanos(3)),
                    "drainPendingSync must wait for both reader and writer pools");
            assertTrue(events.contains("flush-done"));
        }

        // (c) Quiescent RD+2 flush + MC lz4-java compression (>50% shrink on repetitive quads) + no
        // 8 MiB/min throttle!
        int[] repeatedQuads = new int[4096];
        for (int i = 0; i < repeatedQuads.length; i += 2) {
            repeatedQuads[i] = 0x12345678;
            repeatedQuads[i + 1] = 0x00010005;
        }
        int[] pal = {0xFFFFFFFF};
        long nearKey = PackedNodeKey.packLod0(2, 4, 2); // region (0, 0) -> inside RD=12
        long farKey = PackedNodeKey.packLod0(120, 4, 2); // region (15, 0) -> outside RD+2=14!

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.updateCameraBounds(0, 0, 12);
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            nearKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, repeatedQuads, pal),
                    100L);
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            farKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, repeatedQuads, pal),
                    100L);

            // Immediate due flush with camera at (0,0), RD=12: ONLY quiescent region (15,0) outside
            // RD+2 flushes!
            assertEquals(1, writer.flushDueRegions(101L));
            assertTrue(
                    writer.pyramidStore().hasPage(2, 15 >> 1, 0),
                    "Quiescent region outside RD+2 must flush into pyramid_v5 without waiting 30s");
            assertFalse(
                    writer.pyramidStore().hasPage(2, 0, 0),
                    "Active region inside RD+2 must remain coalesced in RAM");
            assertFalse(
                    Files.exists(tempDir.resolve("r.15.0.vclod")),
                    "Pure-v5 cache must never write legacy r.*.vclod files");
            long compressedPageBytes = writer.pyramidStore().pageCompressedBytes(2, 15 >> 1, 0);
            assertTrue(
                    compressedPageBytes > 0 && compressedPageBytes < repeatedQuads.length * 4 / 2,
                    "Adapter-edge lz4-java must compress repetitive quads by >50%, got "
                            + compressedPageBytes);
        }

        // (a) Worker findSection must be strictly RAM-only (NEVER loads cold region from disk or
        // waits on ioMonitor)!
        try (VclodRegionDiskCache reader = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reader.hasRegionData(15, 0));
            assertFalse(reader.isRegionLoadedInRam(15, 0));
            assertNull(
                    reader.findSection(farKey, (byte) 2),
                    "Worker findSection must be strictly RAM-only and never perform sync disk I/O");
            assertFalse(
                    reader.isRegionLoadedInRam(15, 0),
                    "Calling findSection on a cold region must NOT trigger synchronous disk loading");
        }
    }

    @Test
    void enforcesHard128DirtyRegionCapAndBoundsCloseExitUnder250Ms(@TempDir Path tempDir) {
        int[] quads = new int[2048];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = i * 0x9E3779B9;
        }
        int[] pal = {0xFFFFFFFF};

        VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
        // Stage 160 distinct dirty regions -> hard cap (128) must trigger forced async backpressure
        // flush
        // for the 32 oldest regions instead of silently dropping them (Track U3 FR-4)!
        for (int r = 0; r < 160; r++) {
            long k = PackedNodeKey.packLod0(r * 8 + 1, 4, 1);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            k, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    1_000L + r * 1_000L);
        }
        assertTrue(
                cache.pendingDirtyRegionCount() <= VclodRegionDiskCache.MAX_DIRTY_RAM_REGIONS,
                "Dirty RAM region count must never exceed hard cap 128, got "
                        + cache.pendingDirtyRegionCount());
        assertEquals(
                32L,
                cache.backpressureFlushedRegions(),
                "Exceeding 128 dirty regions must queue forced async backpressure flush for the 32 oldest regions");
        assertEquals(
                0L,
                cache.evictedDirtyRegions(),
                "Backpressure flush must replace silent dirty-region drops");
        assertTrue(
                cache.hasRegionData(0, 0),
                "Backpressure-flushed oldest region (0, 0) must remain tracked instead of silently dropped");
        assertNotNull(cache.findSectionInRam(PackedNodeKey.packLod0(159 * 8 + 1, 4, 1), (byte) 2));

        // Close with full 128-region dirty backlog MUST complete in <= 250 ms!
        long startNs = System.nanoTime();
        cache.close();
        double closeMs = (System.nanoTime() - startNs) / 1_000_000.0;
        assertTrue(
                closeMs <= 250.0,
                "Bounded VclodRegionDiskCache.close() under full 128-region dirty backlog must complete <= 250 ms, took "
                        + closeMs
                        + " ms");
    }

    @Test
    void legacyV4RegionFilesAreIgnoredAndAutoPurgedOnOpen(@TempDir Path tempDir) throws Exception {
        Path legacyFile = tempDir.resolve("r.0.0.vclod");
        Path legacyTmp = tempDir.resolve("r.0.0.vclod.tmp");
        Files.write(legacyFile, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        Files.write(legacyTmp, new byte[] {9, 10, 11, 12});

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertFalse(
                    reopened.hasRegionData(0, 0),
                    "Pure-v5 cache must ignore legacy r.*.vclod files when indexing known regions");
            assertTrue(
                    reopened.loadRegion(0, 0).isEmpty(),
                    "Pure-v5 loadRegion must never decode legacy r.*.vclod files");
            reopened.flushAllSync();
            assertFalse(
                    Files.exists(legacyFile),
                    "Retired legacy r.*.vclod must be auto-purged on scope activation");
            assertFalse(
                    Files.exists(legacyTmp),
                    "Retired legacy r.*.vclod.tmp must be auto-purged on scope activation");
        }
    }

    @Test
    void preExistingWarmRegionCoalescesSmallDeltasOutsideRdUntilAgeDue(@TempDir Path tempDir) {
        long key0 = PackedNodeKey.packLod0(1, 4, 2); // region (0, 0)
        long key1 = PackedNodeKey.packLod0(2, 4, 2); // region (0, 0)
        int[] quads = new int[256];
        for (int i = 1; i < quads.length; i += 2) {
            quads[i] = 1;
        }
        int[] pal = {0xFFFFFFFF};
        long t0 = 1_000_000_000L;

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            key0, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    t0);
            assertEquals(1, writer.flushAllSync());
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.updateCameraBounds(200, 200, 12); // Region (0,0) is far outside RD + 2
            reopened.putEntry(
                    new VclodCodec.RegionEntry(
                            key1, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    t0 + 10L);
            // Small < 128 KiB edit on pre-existing region does NOT immediately rewrite on quiescent
            // RD+2:
            assertEquals(
                    0,
                    reopened.flushDueRegions(t0 + 1_000_000_000L),
                    "Small warm delta on pre-existing disk region must coalesce until ageDue");
            // Once 30s flush age expires, it flushes once cleanly:
            assertEquals(
                    1,
                    reopened.flushDueRegions(
                            t0 + VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS + 100L));
        }
    }

    @Test
    void preExistingLargeWarmRegionDefersRewriteUntilDirtyMatchesDiskSizeKeepingWriteAmpLow(
            @TempDir Path tempDir) throws Exception {
        int[] pal = {0xFFFFFFFF, 0xFF33AA44, 0xFF887766, 0xFF2244AA};
        long t0 = 1_000_000_000L;

        // Pre-seed an incompressible ~384 KB pre-existing warm LOD 1 quadrant (0, 0) on disk across
        // 48 distinct entries.
        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            for (int e = 0; e < 48; e++) {
                int[] quads = new int[2048];
                int seed = e * 0x45D9F3B + 1;
                for (int i = 0; i < quads.length; i++) {
                    seed ^= seed << 13;
                    seed ^= seed >>> 17;
                    seed ^= seed << 5;
                    quads[i] = seed;
                }
                long k = PackedNodeKey.packLod0(e & 7, (e >>> 3) - 2, (e >>> 3) & 7);
                writer.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        t0);
            }
            assertEquals(1, writer.flushAllSync());
            assertTrue(writer.pyramidStore().sumLod1CompressedBytesForPage(0, 0) > 200_000L);
        }

        // Reopen warm cache, add ~135 KiB (> 128 KiB legacy threshold, but < pre-existing disk
        // bytes) outside RD+2:
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.updateCameraBounds(200, 200, 12);
            int[] deltaQuads = new int[2048];
            for (int i = 0; i < deltaQuads.length; i++) {
                deltaQuads[i] = i * 0x9E3779B9;
            }
            for (int i = 0; i < 18; i++) {
                long k = PackedNodeKey.packLod0(i & 7, 10 + (i >>> 3), (i >>> 3) & 7);
                reopened.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 1, (short) 0x7FFF, (byte) 0xF0, deltaQuads, pal),
                        t0 + 100L);
            }
            assertTrue(reopened.totalBytesGenerated() > 128 * 1024);
            assertEquals(
                    0,
                    reopened.flushDueRegions(t0 + 2_000_000_000L),
                    "Warm quiescent rewrite must stay deferred while dirty bytes < existing disk archive size so vclodWriteAmp <= 3.0");
            assertEquals(0L, reopened.totalBytesWritten());
        }
    }

    @Test
    void collectLoadedColumnEnforcesMaxAllowedLodAndColumnUniformity(@TempDir Path tempDir)
            throws Exception {
        int[] quads = {0x11223344, 0x55667788};
        int[] pal = {0xFFFFFFFF};
        long k3 = PackedNodeKey.packLod0(10, 3, 12);
        long k4 = PackedNodeKey.packLod0(10, 4, 12);
        long k5 = PackedNodeKey.packLod0(10, 5, 12);

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            k3, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    1L);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            k3, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    1L);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            k4, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    1L);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            k5, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    1L);

            List<VclodCodec.RegionEntry> out = new ArrayList<>();
            // Under Track U1 (maxAllowedLod = 1): LOD 2 entries must NEVER leak!
            assertEquals(1, cache.collectLoadedColumnBestLodEntries(10, 12, (byte) 1, 1, out));
            assertEquals(1, out.getFirst().lodLevel());
            assertNull(
                    cache.findNearestLodSection(k4, (byte) 1, 1),
                    "findNearestLodSection with maxAllowedLod=1 must never return LOD 2");

            // Under maxAllowedLod = 2 with incomplete LOD 1 (1/3 sections) vs full LOD 2 (3/3):
            // must return strictly column-uniform LOD 2 with zero mixed LOD 1+2 patchwork!
            assertEquals(3, cache.collectLoadedColumnBestLodEntries(10, 12, (byte) 1, 2, out));
            for (VclodCodec.RegionEntry e : out) {
                assertEquals(
                        2, e.lodLevel(), "Column lookup must stay uniform across all sections");
            }
        }
    }

    @Test
    void closeStopsAsyncFlushWorkerBeforeReturningSoCacheDirectoryIsImmediatelyDeletable(
            @TempDir Path tempDir) throws Exception {
        int[] quads = new int[512];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = 0x33000000 | i;
        }
        int[] pal = {0xFFFFFFFF};
        for (int iter = 0; iter < 3; iter++) {
            Path subDir = tempDir.resolve("iter_" + iter);
            try (VclodRegionDiskCache cache = new VclodRegionDiskCache(subDir)) {
                for (int r = 0; r < 16; r++) {
                    long k = PackedNodeKey.packLod0(r * 8 + 1, 4, -3);
                    cache.putEntry(
                            new VclodCodec.RegionEntry(
                                    k, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                            100L + r);
                }
                cache.flushAllAsync();
            }
            // If voxelc-vclod-io outlived close(), recursive deletion fails on Windows with
            // AccessDenied/DirectoryNotEmpty.
            try (var walk = Files.walk(subDir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
            assertFalse(
                    Files.exists(subDir),
                    "Closed .vclod cache must leave zero active writers in " + subDir);
        }
    }

    @Test
    void evictsInactiveWorldScopeRamOnCrossWorldSwitchWhilePreservingSameWorldDimensionsAndDiskData(
            @TempDir Path tempDir) throws Exception {
        int[] quads = new int[512];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = 0x55000000 | i;
        }
        int[] pal = {0xFFFFFFFF};
        long t0 = 1_000_000_000L;

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, 0L, 1, 0L)) {
            cache.switchWorldScope("sp_worldA__minecraft:overworld");
            long keyAOverworld = PackedNodeKey.packLod0(1, 4, 1);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            keyAOverworld, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    t0);

            // Dimension switch within the SAME world must keep Overworld RAM warm for fast portal
            // returns.
            cache.switchWorldScope("sp_worldA__minecraft:the_nether");
            long keyANether = PackedNodeKey.packLod0(9, 4, 1);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            keyANether, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    t0);
            assertEquals(
                    2,
                    cache.retainedScopeCount(),
                    "Same-world dimensions should remain retained in RAM");
            assertEquals(
                    2,
                    cache.retainedRamRegionCount(),
                    "Both Overworld and Nether regions should remain resident within the same world");

            // Switching to a DIFFERENT world must flush all previous-world scopes and evict their
            // RAM regions!
            cache.switchWorldScope("sp_worldB__minecraft:overworld");
            cache.flushAllSync();
            assertEquals(
                    1,
                    cache.retainedScopeCount(),
                    "Cross-world switch must evict inactive world scopes from scopesById");
            assertEquals(
                    0,
                    cache.retainedRamRegionCount(),
                    "Cross-world switch must release previous world's clean/dirty RAM regions");

            // Switching back to worldA must still discover and load persisted .vclod files from
            // disk!
            cache.switchWorldScope("sp_worldA__minecraft:overworld");
            assertTrue(
                    cache.hasRegionData(0, 0),
                    "Evicted worldA region must remain discoverable on disk after cross-world switch");
            List<VclodCodec.RegionEntry> reloadedA = cache.loadRegion(0, 0);
            assertTrue(
                    reloadedA.stream()
                            .anyMatch(e -> e.sectionKey() == keyAOverworld && e.lodLevel() == 1),
                    "Evicted worldA dirty LOD 1 region must have been flushed cleanly to pyramid_v5 before RAM release");
        }
    }

    @Test
    void prefersRequestedLod1OverExtraCanopyLod2SectionAndPreservesSameScopePyramidStore(
            @TempDir Path tempDir) throws Exception {
        int[] quads = {0x11223344, 0x55667788};
        int[] pal = {0xFFFFFFFF};
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.switchWorldScope("sp_forest__minecraft:overworld");
            // Simulate a forest column where LOD 1 has 9 sections (sy=-4..4) and LOD 2 has 10
            // (sy=-4..5 due to tau_2 < tau_1).
            for (int sy = -4; sy <= 4; sy++) {
                long k = PackedNodeKey.packLod0(10, sy, 10);
                cache.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        1L);
                cache.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        1L);
            }
            long topK = PackedNodeKey.packLod0(10, 5, 10);
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            topK, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    1L);

            List<VclodCodec.RegionEntry> out = new ArrayList<>();
            assertEquals(9, cache.collectLoadedColumnBestLodEntries(10, 10, (byte) 1, 4, out));
            for (VclodCodec.RegionEntry e : out) {
                assertEquals(
                        1,
                        e.lodLevel(),
                        "Complete 9/10 LOD 1 column must beat 10/10 LOD 2 when preferredLod==1");
            }

            // Same-scope switchWorldScope must be a true no-op (never retiring active pyramidStore
            // segments!).
            VclodPyramidDiskStore store =
                    new VclodPyramidDiskStore(
                            tempDir.resolve("pyr"),
                            64L * 1024L,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            1L);
            cache.setPyramidStore(store);
            cache.switchWorldScope("sp_forest__minecraft:overworld");
            assertEquals(
                    0,
                    store.pendingRetiredSegmentCount(),
                    "Redundant same-scope switchWorldScope must not retire active pyramid segments");
            assertEquals(store, cache.pyramidStore());

            // Cross-scope switch must retire and queue old store for quiescence close (0 handle
            // leak).
            cache.switchWorldScope("sp_other__minecraft:overworld");
            assertNull(cache.pyramidStore());
            for (long f = 1L; f <= 10L; f++) {
                cache.onRenderFrameEpoch(f);
            }
        }
    }

    @Test
    void livePartialUnloadMergesInsteadOfOverwritingPreBakedPyramidPageAndLoadsLod1ThroughLod4(
            @TempDir Path tempDir) throws Exception {
        String scopeId = "sp_rmw_pyramid__minecraft:overworld";
        Path scopeDir = tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId));
        Path pyramidDir = scopeDir.resolve("pyramid_v5");

        // Top (+Y, dir=2) 4x4 macro quad at (0, 0, 0), materialId = 1.
        int[] sampleQuads = {
            (2 << 20) | (3 << 16) | (3 << 12), 1 | (3 << QuadData.POROSITY_AO2_SHIFT)
        };
        int[] sampleCards = {
            MacroCard16.packW0(4, 4, 4, 0, 0),
            MacroCard16.packW1(4, 4, 2, 1, true, false),
            MacroCard16.packW2(0xFFFFFF, 0xFF),
            MacroCard16.packW3(15, 0, 0, 0, 0, 3, 0, false, false, 1)
        };
        int[] pal = {0xFFFFFFFF};

        // 1. Seed a pre-baked 256 m page (0, 0) containing 4 chunks (0..3, 0) + rolled-up LOD 2..4.
        try (VclodPyramidDiskStore seedStore =
                new VclodPyramidDiskStore(
                        pyramidDir, 128L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
            for (int cx = 0; cx < 4; cx++) {
                long nk = PackedNodeKey.fromSection(0, cx, 4, 0);
                int[] cards = (cx == 0) ? sampleCards : new int[0];
                nodes.add(
                        new VclodV5Codec.PageNodeEntry(
                                nk,
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                (short) 0x7FFF,
                                (short) 64,
                                (short) 79,
                                sampleQuads,
                                cards,
                                pal));
            }
            assertEquals(
                    4,
                    seedStore.seedLod1PageAndRollupParents(
                            0, 0, 0, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP));
        }

        // 2. Open cache, stage a SINGLE partial live-unloaded chunk (4, 0) into the same page (0,
        // 0), and close.
        try (VclodRegionDiskCache live = new VclodRegionDiskCache(tempDir)) {
            live.switchWorldScope(scopeId);
            live.updateCameraBounds(0, 0, 12);
            MacroVoxelDownsampler.DownsampledSection deltaSec =
                    new MacroVoxelDownsampler.DownsampledSection(
                            1,
                            sampleQuads,
                            1,
                            pal,
                            1,
                            0,
                            (byte) 0xF0,
                            (short) 0x7FFF,
                            Stream1QuadList.EMPTY,
                            new int[0],
                            null,
                            List.of());
            live.putDownsampledSection(
                    PackedNodeKey.packLod0(4, 4, 0), deltaSec, (short) 0x7FFF, (byte) 0xF0, 10L);
            live.scheduleDueFlushesAsync(System.nanoTime() + 10_000_000_000L);
            live.flushAllSync();
        }

        // 3. Reopen cold cache and confirm zero legacy r.*.vclod exists while pyramid_v5 kept all 5
        // chunks + MacroCard16 + LOD 2..4!
        assertFalse(
                Files.exists(scopeDir.resolve("r.0.0.vclod")),
                "Pure-v5 cache must never create legacy r.*.vclod files");
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.switchWorldScope(scopeId);
            List<VclodCodec.RegionEntry> out = new ArrayList<>();
            for (int cx = 0; cx <= 4; cx++) {
                assertTrue(
                        reopened.collectColumnBestLodEntries(cx, 0, (byte) 1, out) > 0,
                        "Chunk ("
                                + cx
                                + ", 0) must survive live partial unload RMW merge in pyramid_v5");
                assertEquals(1, out.getFirst().lodLevel());
                if (cx == 0) {
                    assertEquals(
                            4,
                            out.getFirst().macroCards16().length,
                            "Pre-baked MacroCard16 proxies must survive pyramid_v5 RMW merge and RAM import");
                }
            }
            // Verify rolled-up LOD 2, LOD 3, and LOD 4 pages are ALSO loaded alongside LOD 1 (never
            // shadowed by early return).
            assertTrue(reopened.collectColumnBestLodEntries(0, 0, (byte) 2, out) > 0);
            assertEquals(2, out.getFirst().lodLevel(), "Pyramid LOD 2 must load alongside LOD 1");
            assertTrue(reopened.collectColumnBestLodEntries(0, 0, (byte) 3, out) > 0);
            assertEquals(3, out.getFirst().lodLevel(), "Pyramid LOD 3 must load alongside LOD 1");
            assertTrue(reopened.collectColumnBestLodEntries(0, 0, (byte) 4, out) > 0);
            assertEquals(4, out.getFirst().lodLevel(), "Pyramid LOD 4 must load alongside LOD 1");

            // Confirm flushing dirty LOD 1 NEVER polluted LOD 2..4 pages on disk with shift=0
            // sliced nodes!
            VclodPyramidDiskStore verifyStore = reopened.pyramidStore();
            VclodPyramidDiskStore.MutablePageLoadOutcome outcome =
                    new VclodPyramidDiskStore.MutablePageLoadOutcome();
            for (int lod = 2; lod <= 4; lod++) {
                assertTrue(
                        verifyStore.loadPageIntoOffHeapScratch(
                                        lod, 0, 0, VclodCodec.IDENTITY_ID_RESOLVER, null, outcome)
                                && outcome.hit());
                var sc = verifyStore.offHeapScratch();
                assertTrue(sc.decodedEntryCount() > 0);
                for (int i = 0; i < sc.decodedEntryCount(); i++) {
                    assertTrue(
                            PackedNodeKey.nodeShift(sc.entryNodeKey(i)) > 0,
                            "LOD "
                                    + lod
                                    + " page must contain strictly canonical shift>0 super-nodes after live LOD 1 flush");
                }
            }
        }
    }

    @Test
    void untintedMacroSectionSkipsBiomePaletteAndCoarsePreferredLodIsNeverHijacked(
            @TempDir Path tempDir) {
        // Untinted stone quad (FLAG_BIOME_TINT == 0, biomeIdx == 0) with non-white page palette
        // must allocate 0 biome bytes!
        int[] untintedQuads = {(2 << 20), 1};
        int[] tintedQuads = {(2 << 20) | QuadData.FLAG_BIOME_TINT, (1 << 24) | 1};
        int[] nonWhitePagePal = {0xFFFFFFFF, 0xFF79C05A, 0xFF3F76E4};

        var untintedEntry =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(2, 1, 2),
                        (byte) 1,
                        (short) 0x7FFF,
                        (byte) 0xF0,
                        untintedQuads,
                        nonWhitePagePal);
        var tintedEntry =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(2, 4, 2),
                        (byte) 1,
                        (short) 0x7FFF,
                        (byte) 0xF0,
                        tintedQuads,
                        nonWhitePagePal);
        assertEquals(
                0,
                SectionPayloadPacker.packVclodEntry(untintedEntry).biomePaletteBytes(),
                "Untinted macro section must NOT burn a BIOME_PALETTE VRAM slot");
        assertTrue(
                SectionPayloadPacker.packVclodEntry(tintedEntry).biomePaletteBytes() > 0,
                "Tinted macro section must retain its biome palette bytes");

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            for (int sy = 0; sy < 6; sy++) {
                cache.putEntry(
                        new VclodCodec.RegionEntry(
                                PackedNodeKey.packLod0(4, sy, 4),
                                (byte) 2,
                                (short) 0x7FFF,
                                (byte) 0xF0,
                                untintedQuads,
                                nonWhitePagePal),
                        1L);
            }
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(4, 5, 4),
                            (byte) 4,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            untintedQuads,
                            nonWhitePagePal),
                    1L);
            List<VclodCodec.RegionEntry> out = new ArrayList<>();
            assertEquals(1, cache.collectLoadedColumnBestLodEntries(4, 4, (byte) 4, 4, out));
            assertEquals(
                    4,
                    out.getFirst().lodLevel(),
                    "Requested coarse LOD 4 must NOT be hijacked to LOD 2 just because LOD 2 has more vertical sy slices");
        }
    }

    @Test
    void superNodePageCacheLoadsCanonicalShiftNodesWithoutSlicingNotifiesAndPacksLod2MacroCards(
            @TempDir Path tempDir) throws Exception {
        String scopeId = "sp_supernode_cache__minecraft:overworld";
        Path scopeDir = tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId));
        Path pyramidDir = scopeDir.resolve("pyramid_v5");

        int[] sampleQuads = {
            (2 << 20) | (3 << 16) | (3 << 12), 1 | (3 << QuadData.POROSITY_AO2_SHIFT)
        };
        int[] sampleCards = {
            MacroCard16.packW0(4, 4, 4, 0, 0),
            MacroCard16.packW1(8, 8, 2, 1, true, false),
            MacroCard16.packW2(0xFFFFFF, 0xFF),
            MacroCard16.packW3(15, 0, 0, 0, 0, MacroCard16.PRIO_P1_FENCE_GRATE, 0, false, false, 1)
        };
        int[] pal = {0xFFFFFFFF};

        try (VclodPyramidDiskStore seedStore =
                new VclodPyramidDiskStore(
                        pyramidDir, 128L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
            for (int cx = 0; cx < 4; cx++) {
                long nk = PackedNodeKey.fromSection(0, cx, 4, 0);
                nodes.add(
                        new VclodV5Codec.PageNodeEntry(
                                nk,
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                (short) 0x7FFF,
                                (short) 64,
                                (short) 79,
                                sampleQuads,
                                cx == 0 ? sampleCards : new int[0],
                                pal));
            }
            assertEquals(
                    4,
                    seedStore.seedLod1PageAndRollupParents(
                            0, 0, 0, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP));
        }

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.switchWorldScope(scopeId);
            long[] coords = cache.knownPyramidPageCoordsSnapshot();
            assertEquals(1, coords.length);
            assertEquals(VclodRegionDiskCache.packRegionKey(0, 0), coords[0]);
            for (int lod = 1; lod <= 4; lod++) {
                assertTrue(cache.hasPyramidPage(lod, 0, 0), "Expected pyramid page at LOD " + lod);
            }
            assertFalse(cache.isSuperNodePageLoaded(4, 0, 0));
            assertNull(cache.getSuperNodePageEntries(4, 0, 0));

            assertTrue(cache.requestAsyncSuperNodePageLoad(4, 0, 0));
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (!cache.isSuperNodePageLoaded(4, 0, 0) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(
                    cache.isSuperNodePageLoaded(4, 0, 0),
                    "Async LOD 4 super-node page must finish loading");
            assertFalse(
                    cache.isRegionLoadedInRam(0, 0),
                    "Loading LOD 4 super-node page must NOT trigger full LOD 1 region RAM decode");

            List<Long> notified = new ArrayList<>();
            assertTrue(cache.drainRecentlyLoadedSuperNodePages(notified::add) >= 1);
            assertTrue(notified.contains(VclodV5Codec.packPageKey(4, 0, 0)));

            List<VclodV5Codec.PageNodeEntry> lod4Entries = cache.getSuperNodePageEntries(4, 0, 0);
            assertNotNull(lod4Entries);
            assertFalse(lod4Entries.isEmpty());
            for (var e : lod4Entries) {
                assertEquals(4, e.lodLevel());
                assertEquals(4, PackedNodeKey.nodeShift(e.nodeKey()));
            }

            List<VclodV5Codec.PageNodeEntry> lod2Entries = cache.loadSuperNodePageSync(2, 0, 0);
            assertFalse(lod2Entries.isEmpty());
            boolean anyLod2CardPacked = false;
            for (var e : lod2Entries) {
                assertEquals(2, e.lodLevel());
                assertEquals(2, PackedNodeKey.nodeShift(e.nodeKey()));
                var packed = SectionPayloadPacker.packSuperNodeEntry(e, null);
                assertTrue(packed.voxelQuadCount() > 0 || packed.generalQuadCount() > 0);
                if (packed.generalQuadCount() > 0) {
                    anyLod2CardPacked = true;
                }
            }
            assertTrue(
                    anyLod2CardPacked,
                    "LOD 2 super-node entry must retain & pack MacroCard16 Stream-1 proxies");
        }
    }

    @Test
    void sustainedLongFlightBoundsCleanLod1RamRegionsAndReloadsEvictedRegion(@TempDir Path tempDir)
            throws Exception {
        assertTrue(
                VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS <= 128,
                "Clean LOD 1 RAM region cap must stay bounded (<= 128) so long flight never leaks GBs of heap");
        String scopeId = "sp_long_flight__minecraft:overworld";
        Path pyramidDir =
                tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId))
                        .resolve("pyramid_v5");
        int[] sampleQuads = {(2 << 20) | (3 << 16) | (3 << 12), 1};
        int[] pal = {0xFFFFFFFF};
        int totalPages = (VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS / 2) + 20;
        try (VclodPyramidDiskStore seedStore =
                new VclodPyramidDiskStore(
                        pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            for (int px = 0; px < totalPages; px++) {
                List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
                // Populate all 4 sibling 8x8 regions inside each 16x16 page (rx = 2*px, 2*px+1; rz
                // = 0, 1).
                for (int dz = 0; dz < 16; dz += 8) {
                    for (int dx = 0; dx < 16; dx += 8) {
                        int cx = (px << 4) + dx;
                        long nk = PackedNodeKey.fromSection(0, cx, 4, dz);
                        nodes.add(
                                new VclodV5Codec.PageNodeEntry(
                                        nk,
                                        (byte) 1,
                                        (byte) 0,
                                        (byte) 0xF0,
                                        (short) 0x7FFF,
                                        (short) 64,
                                        (short) 79,
                                        sampleQuads,
                                        new int[0],
                                        pal));
                    }
                }
                seedStore.seedLod1PageAndRollupParents(
                        px, 0, px << 4, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP);
            }
        }

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.switchWorldScope(scopeId);
            for (int px = 0; px < totalPages; px++) {
                cache.updateCameraBounds(px << 4, 0, 12);
                cache.requestAsyncLod1RegionLoad(px << 1, 0);
                long deadline = System.nanoTime() + 2_000_000_000L;
                while (cache.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
            }
            assertTrue(
                    cache.loadedRamRegionCount() <= VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS + 4,
                    "Sustained flight must trim clean LOD 1 regions in RAM, got "
                            + cache.loadedRamRegionCount());
            assertTrue(
                    cache.hasRegionData(0, 0),
                    "Evicted far region must remain indexed on disk for clean reload on revisit");
            cache.updateCameraBounds(0, 0, 12);
            cache.requestAsyncLod1RegionLoad(0, 0);
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (!cache.isRegionLoadedInRam(0, 0) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(
                    cache.isRegionLoadedInRam(0, 0),
                    "Evicted far region must reload cleanly from disk");
        }
    }

    @Test
    void concurrentReadersSurviveSingleWriterOverwritesAndLiveSegmentCompaction(
            @TempDir Path tempDir) throws Exception {
        Path pyramidDir = tempDir.resolve("pyramid_v5");
        int[] pal = {0xFFFFFFFF};
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        pyramidDir, 64L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            int pageCount = 8;
            for (int px = 0; px < pageCount; px++) {
                int[] quads = {(2 << 20) | (3 << 16) | (3 << 12), 1 + px};
                long nk = PackedNodeKey.fromSection(0, px << 4, 4, 0);
                var entry =
                        new VclodV5Codec.PageNodeEntry(
                                nk,
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                (short) 0x7FFF,
                                (short) 64,
                                (short) 79,
                                quads,
                                new int[0],
                                pal);
                assertTrue(
                        store.seedLod1PageAndRollupParentsUnbounded(
                                        px,
                                        0,
                                        List.of(entry),
                                        VclodCodec.IDENTITY_KEY_LOOKUP,
                                        () -> false)
                                >= 1);
            }

            AtomicBoolean running = new AtomicBoolean(true);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicInteger totalReads = new AtomicInteger(0);
            AtomicInteger successfulHits = new AtomicInteger(0);

            Thread[] readers = new Thread[2];
            for (int r = 0; r < readers.length; r++) {
                final int readerIdx = r;
                readers[r] =
                        new Thread(
                                () -> {
                                    VclodPyramidDiskStore.ReaderScratch scratch =
                                            new VclodPyramidDiskStore.ReaderScratch();
                                    int iter = 0;
                                    while (running.get() && failure.get() == null) {
                                        int px = (iter + readerIdx) % pageCount;
                                        int lod = 1 + (iter % 4);
                                        int ux = lod == 1 ? (px * 2) : px;
                                        try {
                                            boolean ok =
                                                    store.loadPageConcurrent(
                                                            lod,
                                                            ux,
                                                            0,
                                                            VclodCodec.IDENTITY_ID_RESOLVER,
                                                            null,
                                                            false,
                                                            scratch);
                                            totalReads.incrementAndGet();
                                            if (ok) {
                                                if (!scratch.outcome().hit()
                                                        || scratch.decoded().decodedEntryCount()
                                                                <= 0) {
                                                    failure.compareAndSet(
                                                            null,
                                                            new AssertionError(
                                                                    "Corrupt concurrent read outcome at lod="
                                                                            + lod
                                                                            + " px="
                                                                            + px));
                                                    return;
                                                }
                                                successfulHits.incrementAndGet();
                                            }
                                        } catch (Throwable t) {
                                            failure.compareAndSet(null, t);
                                            return;
                                        }
                                        iter++;
                                    }
                                },
                                "test-pyramid-reader-" + r);
                readers[r].start();
            }

            // Single writer overwrites pages with new quads and repeatedly compacts & reclaims
            // quiesced segments.
            long epoch = 1L;
            for (int round = 0; round < 16 && failure.get() == null; round++) {
                int px = round % pageCount;
                int[] updatedQuads = {(2 << 20) | (3 << 16) | (3 << 12), 100 + round};
                long nk = PackedNodeKey.fromSection(0, px << 4, 4, 0);
                var entry =
                        new VclodV5Codec.PageNodeEntry(
                                nk,
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                (short) 0x7FFF,
                                (short) 64,
                                (short) 79,
                                updatedQuads,
                                new int[0],
                                pal);
                store.seedLod1PageAndRollupParentsUnbounded(
                        px, 0, List.of(entry), VclodCodec.IDENTITY_KEY_LOOKUP, () -> false);
                store.advanceRenderEpoch(epoch);
                if (round % 3 == 2) {
                    store.compactIfFragmented(true);
                }
                store.acknowledgeRenderEpoch(epoch);
                store.reclaimQuiescedSegmentsOnIoThread();
                epoch++;
            }

            running.set(false);
            for (Thread reader : readers) {
                reader.join(3000L);
                assertFalse(reader.isAlive(), "Concurrent reader thread must terminate cleanly");
            }
            assertNull(failure.get(), () -> "Concurrent read failure: " + failure.get());
            assertTrue(
                    totalReads.get() > 50,
                    "Expected concurrent reads to execute during writes/compaction");
            assertEquals(
                    totalReads.get(),
                    successfulHits.get(),
                    "Compaction retry in loadPageConcurrent must prevent spurious cache misses");
        }
    }

    @Test
    void priorityReadQueueOrdersByTierAndLiveAnchorAndDropsStaleBehindCameraReads()
            throws Exception {
        try (VclodAsyncIoWorker worker = new VclodAsyncIoWorker(1)) {
            CountDownLatch gateEntered = new CountDownLatch(1);
            CountDownLatch releaseGate = new CountDownLatch(1);
            List<String> executed = new CopyOnWriteArrayList<>();
            List<String> expired = new CopyOnWriteArrayList<>();

            // Hold the single reader thread while we queue mixed priorities & distances.
            worker.submitLoad(() -> {
                gateEntered.countDown();
                try {
                    releaseGate.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(gateEntered.await(2, TimeUnit.SECONDS));

            // Initial anchor at (0, 0), radius cap = 40 chunks.
            worker.updateReadAnchor(0, 0, 0, 0, 40);
            worker.submitPrioritizedLoad(
                    4, 4, 0, null, () -> executed.add("lod1-near"), () -> expired.add("lod1-near"));
            worker.submitPrioritizedLoad(
                    1,
                    30,
                    0,
                    null,
                    () -> executed.add("lod4-east"),
                    () -> expired.add("lod4-east"));
            worker.submitPrioritizedLoad(
                    1,
                    -30,
                    0,
                    null,
                    () -> executed.add("lod4-west"),
                    () -> expired.add("lod4-west"));
            worker.submitPrioritizedLoad(
                    2, 10, 0, null, () -> executed.add("lod3-mid"), () -> expired.add("lod3-mid"));
            worker.submitPrioritizedLoad(
                    1,
                    -120,
                    0,
                    null,
                    () -> executed.add("lod4-stale"),
                    () -> expired.add("lod4-stale"));

            // Shift live look-ahead anchor east to (+32, 0) BEFORE releasing the gate!
            // lod4-east (dist=2) must jump ahead of lod4-west (dist=62), and lod4-stale (dist>40
            // from both cam & anchor) must expire!
            worker.updateReadAnchor(0, 0, 32, 0, 40);
            releaseGate.countDown();
            assertTrue(worker.drainPendingSync(TimeUnit.SECONDS.toNanos(3)));

            assertEquals(
                    List.of("lod4-east", "lod4-west", "lod3-mid", "lod1-near"),
                    executed,
                    "Reader queue must prioritize LOD 4 > 3 > 1 and re-order by live anchor distance");
            assertEquals(
                    List.of("lod4-stale"),
                    expired,
                    "Stale reads beyond maxReadRadiusChunks from both camera and anchor must expire and run cleanup");
            assertTrue(worker.droppedStaleReads() >= 1L);
        }
    }

    @Test
    void urgentNearCameraBandAndBandPriorityPreemptDistantLod4AndCorridorPrefetch()
            throws Exception {
        try (VclodAsyncIoWorker worker = new VclodAsyncIoWorker(1)) {
            CountDownLatch gateEntered = new CountDownLatch(1);
            CountDownLatch releaseGate = new CountDownLatch(1);
            List<String> executed = new CopyOnWriteArrayList<>();

            worker.submitLoad(() -> {
                gateEntered.countDown();
                try {
                    releaseGate.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(gateEntered.await(2, TimeUnit.SECONDS));

            // Configure urgent near-camera handover radius = 12 chunks around (0, 0).
            worker.updateReadAnchor(0, 0, 100, 0, 300, 12);
            // Flood queue with speculative corridor prefetch (Band 5) and visible outer LOD 4 (Band
            // 1).
            for (int i = 0; i < 64; i++) {
                final int idx = i;
                worker.submitPrioritizedLoad(
                        VclodAsyncIoWorker.BAND_SPECULATIVE_PREFETCH,
                        96 + (i % 16),
                        0,
                        null,
                        () -> executed.add("prefetch-" + idx),
                        null);
            }
            worker.submitPrioritizedLoad(
                    VclodAsyncIoWorker.BAND_HORIZON_LOD4,
                    40,
                    0,
                    null,
                    () -> executed.add("horizon-lod4-40c"),
                    null);
            // Submit a near-camera LOD 1 read at (4, 0) inside urgentNearRadiusChunks (12c) ->
            // dynamically promoted to Band 0!
            worker.submitPrioritizedLoad(
                    VclodAsyncIoWorker.BAND_HORIZON_LOD1,
                    4,
                    0,
                    null,
                    () -> executed.add("near-lod1-4c"),
                    null);

            releaseGate.countDown();
            assertTrue(worker.drainPendingSync(TimeUnit.SECONDS.toNanos(3)));

            assertEquals(
                    "near-lod1-4c",
                    executed.get(0),
                    "Urgent near-camera LOD 1 read inside R_1 must preempt ALL outer LOD 4 and corridor prefetches");
            assertEquals(
                    "horizon-lod4-40c",
                    executed.get(1),
                    "Active visible horizon Band 1..4 must always preempt Band 5 speculative corridor prefetch");
        }
    }

    @Test
    void superNodeBackgroundPrepackingReusesPayloadOnMatchingUvEpochAndRepacksOnInvalidation(
            @TempDir Path tempDir) throws Exception {
        String scopeId = "sp_prepack_test__minecraft:overworld";
        Path pyramidDir =
                tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId))
                        .resolve("pyramid_v5");
        int[] sampleQuads = {(2 << 20) | (3 << 16) | (3 << 12), 1};
        int[] sampleCards = {
            MacroCard16.packW0(4, 4, 4, 0, 0),
            MacroCard16.packW1(8, 8, 2, 1, true, false),
            MacroCard16.packW2(0xFFFFFF, 0xFF),
            MacroCard16.packW3(15, 0, 0, 0, 0, MacroCard16.PRIO_P1_FENCE_GRATE, 0, false, false, 1)
        };
        int[] pal = {0xFFFFFFFF};
        try (VclodPyramidDiskStore seedStore =
                new VclodPyramidDiskStore(
                        pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            long nk = PackedNodeKey.fromSection(0, 0, 4, 0);
            var entry =
                    new VclodV5Codec.PageNodeEntry(
                            nk,
                            (byte) 1,
                            (byte) 0,
                            (byte) 0xF0,
                            (short) 0x7FFF,
                            (short) 64,
                            (short) 79,
                            sampleQuads,
                            sampleCards,
                            pal);
            seedStore.seedLod1PageAndRollupParentsUnbounded(
                    0, 0, List.of(entry), VclodCodec.IDENTITY_KEY_LOOKUP, () -> false);
        }

        AtomicInteger uvCalls = new AtomicInteger(0);
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.switchWorldScope(scopeId);
            cache.setMaterialUvLookup((matId, outUv4) -> {
                uvCalls.incrementAndGet();
                outUv4[0] = 0.25f;
                outUv4[1] = 0.25f;
                outUv4[2] = 0.5f;
                outUv4[3] = 0.5f;
                return true;
            });
            assertTrue(cache.requestAsyncSuperNodePageLoad(2, 0, 0));
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (!cache.isSuperNodePageLoaded(2, 0, 0) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            VclodSuperNodePageCache.CachedSuperNodePage cached =
                    cache.getCachedSuperNodePage(2, 0, 0);
            assertNotNull(cached);
            assertFalse(
                    cached.prepacked().isEmpty(), "Reader thread must pre-pack LOD 2 super-nodes");
            int uvCallsAfterBgLoad = uvCalls.get();
            assertTrue(
                    uvCallsAfterBgLoad > 0,
                    "Background pre-pack must resolve MacroCard16 UVs off the Render Thread");

            // Render Thread consumption at matching uvEpoch must reuse pre-packed payloads with
            // ZERO UV calls!
            VclodPyramidDataSource source = new VclodPyramidDataSource(cache);
            long sampleKey = cached.entries().getFirst().nodeKey();
            var pre = source.findPrepackedSuperNode(sampleKey);
            assertNotNull(pre);
            assertEquals(
                    uvCallsAfterBgLoad,
                    uvCalls.get(),
                    "Matching uvEpoch must reuse background pre-packed super-node payloads with 0 RT re-packing");
            assertTrue(
                    pre.usedTierBCardUv(),
                    "Pre-packed Tier-B UV flag must propagate on PrepackedSuperNode");

            // Invalidating uvEpoch (e.g. after Tier-A promotion) must invalidate cached pre-pack
            // cleanly!
            cache.invalidateMaterialUvEpoch();
            assertNull(
                    source.findPrepackedSuperNode(sampleKey),
                    "Advancing uvEpoch must bypass stale pre-packed super-node payloads");
        }
    }

    @Test
    void backpressureFlushFencesCoarseningAndReflushesConcurrentSiblingQuadrantWithoutDropping(
            @TempDir Path tempDir) throws Exception {
        int[] quads = {(2 << 20) | (3 << 16) | (3 << 12), 1};
        int[] pal = {0xFFFFFFFF};
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Stage 130 distinct dirty regions starting with page (0,0)'s quadrant (0,0) as oldest.
            for (int r = 0; r < 130; r++) {
                long k = PackedNodeKey.packLod0(r * 8 + 1, 4, 1);
                cache.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        1_000L + r * 1_000L);
            }
            // Immediately dirty sibling quadrant (0, 1) inside page (0,0) while page (0,0)
            // backpressure flush may be in-flight,
            // plus push more regions to trigger backpressure again on page (0,0)!
            long siblingKey = PackedNodeKey.packLod0(1, 4, 9); // rx=0, rz=1 -> same page (0,0)
            cache.putEntry(
                    new VclodCodec.RegionEntry(
                            siblingKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    500L); // older timestamp so backpressure picks page (0,0) again!
            for (int r = 130; r < 145; r++) {
                long k = PackedNodeKey.packLod0(r * 8 + 1, 4, 1);
                cache.putEntry(
                        new VclodCodec.RegionEntry(
                                k, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        1_000L + r * 1_000L);
            }
            cache.flushAllSync();
            assertFalse(cache.isRegionDirty(0, 0));
            assertFalse(cache.isRegionDirty(0, 1));
            assertFalse(cache.isPageRollupPending(0, 0));
            assertTrue(
                    cache.isQuadrantRolledUpOnDisk(0, 0),
                    "Oldest quadrant (0,0) must be persisted & rolled up");
            assertTrue(
                    cache.isQuadrantRolledUpOnDisk(0, 1),
                    "Concurrent sibling quadrant (0,1) must NEVER be dropped during backpressure re-flush");
        }
        // Reopen cold from disk and verify BOTH quadrants (0,0) and (0,1) survived on disk!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertFalse(
                    reopened.loadRegion(0, 0).isEmpty(),
                    "Quadrant (0,0) must exist on disk after reopen");
            assertFalse(
                    reopened.loadRegion(0, 1).isEmpty(),
                    "Sibling quadrant (0,1) must exist on disk after reopen");
        }
    }

    @Test
    void parallelRollupAndLz4PreEncodingCommitsAllMultiPageLevelsCleanlyOffSingleWriter(
            @TempDir Path tempDir) throws Exception {
        int[] quads = {(2 << 20) | (3 << 16) | (3 << 12), 1};
        int[] pal = {0xFFFFFFFF};
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Camera at (0,0), RD=8 -> pages px = 4..15 (cx = 64..255) are all outside RD+2!
            cache.updateCameraBounds(0, 0, 8);
            long t0 = 10_000_000_000L;
            for (int px = 4; px < 16; px++) {
                for (int dz = 0; dz < 16; dz += 8) {
                    for (int dx = 0; dx < 16; dx += 8) {
                        long secKey = PackedNodeKey.packLod0((px << 4) + dx, 4, dz);
                        cache.putEntry(
                                new VclodCodec.RegionEntry(
                                        secKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                                t0);
                    }
                }
            }
            cache.scheduleDueFlushesAsync(t0 + 2_000_000_000L);
            // Wait up to 3s for all 12 parallel page encodes + single-writer commits to finish!
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (cache.pendingDirtyRegionCount() > 0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(
                    0,
                    cache.pendingDirtyRegionCount(),
                    "Parallel due-page encoder must drain all 12 pages outside RD+2 cleanly");
            for (int px = 4; px < 16; px++) {
                assertFalse(cache.isPageRollupPending(px, 0));
                for (int lod = 1; lod <= 4; lod++) {
                    assertTrue(
                            cache.hasPyramidPage(lod, px, 0),
                            "Page (" + px + ",0) must have rolled-up LOD " + lod + " on disk");
                }
            }
        }
        // Reopen cold from disk and verify every single rolled-up LOD 4 super-node decodes cleanly!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            for (int px = 4; px < 16; px++) {
                assertFalse(
                        reopened.loadSuperNodePageSync(4, px, 0).isEmpty(),
                        "Reopened parallel-encoded page ("
                                + px
                                + ",0) must have valid LOD 4 super-nodes");
            }
        }
    }
}
