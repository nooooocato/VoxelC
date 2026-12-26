package dev.voxelc.core.material;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.testutil.RecordingBindlessBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MaterialRegistriesTest {

    @Test
    void macroMaskRegistryBakesTwoBitCellsAndMixedHdIndeterminate() {
        MacroMaskRegistry registry = new MacroMaskRegistry();

        // 16x16 left-half solid, right-half empty -> 2x2 grid (cellSize=8): (0,0) OPAQUE, (1,0)
        // EMPTY
        byte[] vanillaAlpha = new byte[16 * 16];
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                vanillaAlpha[y * 16 + x] = (x < 8) ? (byte) 255 : (byte) 0;
            }
        }
        int id =
                registry.registerOrGet(
                        "block/oak_leaves",
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        16,
                        16,
                        vanillaAlpha,
                        false);
        assertEquals(1, id);
        // Deduplication
        assertEquals(
                1,
                registry.registerOrGet(
                        "block/oak_leaves",
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        16,
                        16,
                        vanillaAlpha,
                        false));
        // Animated sprites return 0
        assertEquals(
                0,
                registry.registerOrGet(
                        "block/fire",
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        16,
                        16,
                        vanillaAlpha,
                        true));

        MacroMaskHeaderLayout.MacroMaskEntry mask = registry.getEntry(id);
        assertEquals(MacroMaskHeaderLayout.MaskClassification.OPAQUE, mask.classifyCell(0, 0));
        assertEquals(MacroMaskHeaderLayout.MaskClassification.EMPTY, mask.classifyCell(1, 0));

        // 32x32 HD sprite with mixed cell (0,0) -> INDETERMINATE
        byte[] hdAlpha = new byte[32 * 32];
        hdAlpha[0] = (byte) 255;
        int hdId =
                registry.registerOrGet(
                        "block/hd_leaves",
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        32,
                        32,
                        hdAlpha,
                        false);
        assertEquals(2, hdId);
        MacroMaskHeaderLayout.MacroMaskEntry hdMask = registry.getEntry(hdId);
        assertEquals(
                MacroMaskHeaderLayout.MaskClassification.INDETERMINATE, hdMask.classifyCell(0, 0));
        assertEquals(MacroMaskHeaderLayout.MaskClassification.EMPTY, hdMask.classifyCell(1, 0));

        // Clear on pack reload resets IDs
        registry.clear();
        assertEquals(0, registry.size());
    }

    @Test
    void macroMaskRegistryIsThreadSafeUnderConcurrentRegistrationAndDirtyUpload() throws Exception {
        MacroMaskRegistry registry = new MacroMaskRegistry();
        int threads = 8;
        int spritesPerThread = 150;
        byte[] alpha = new byte[16 * 16];
        for (int i = 0; i < alpha.length; i++) {
            alpha[i] = (i & 1) == 0 ? (byte) 255 : (byte) 0;
        }

        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
        AtomicInteger totalUploaded = new AtomicInteger();
        AtomicBoolean writersDone = new AtomicBoolean(false);

        List<Future<?>> writerFutures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            writerFutures.add(
                    pool.submit(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < spritesPerThread; i++) {
                                // Mix shared keys and thread-unique keys to stress deduplication +
                                // growth.
                                String key =
                                        (i % 3 == 0)
                                                ? ("shared_" + (i % 25))
                                                : ("t" + tid + "_" + i);
                                int id =
                                        registry.registerOrGet(
                                                key,
                                                GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                                16,
                                                16,
                                                alpha,
                                                false);
                                assertTrue(id > 0, "Expected positive mask ID");
                                MacroMaskHeaderLayout.MacroMaskEntry mask = registry.getEntry(id);
                                assertEquals(2, mask.header().gridW());
                            }
                        } catch (Throwable ex) {
                            errors.add(ex);
                        }
                    }));
        }

        Future<?> uploader =
                pool.submit(() -> {
                    try {
                        start.await();
                        ByteBuffer buf =
                                ByteBuffer.allocate(
                                                MacroMaskHeaderLayout.MAX_MASKS
                                                        * MacroMaskHeaderLayout.BYTE_SIZE)
                                        .order(ByteOrder.LITTLE_ENDIAN);
                        ByteBuffer wordBuf =
                                ByteBuffer.allocate(MacroMaskHeaderLayout.MAX_WORDS * Integer.BYTES)
                                        .order(ByteOrder.LITTLE_ENDIAN);
                        while (!writersDone.get()) {
                            int uploaded = registry.writeDirtyHeadersTo(buf, 0);
                            registry.writeDirtyWordsTo(wordBuf, 0);
                            if (uploaded > 0) {
                                registry.markClean();
                                totalUploaded.addAndGet(uploaded);
                            }
                            Thread.yield();
                        }
                        int finalUploaded = registry.writeDirtyHeadersTo(buf, 0);
                        registry.writeDirtyWordsTo(wordBuf, 0);
                        if (finalUploaded > 0) {
                            registry.markClean();
                            totalUploaded.addAndGet(finalUploaded);
                        }
                    } catch (Throwable ex) {
                        errors.add(ex);
                    }
                });

        start.countDown();
        for (Future<?> f : writerFutures) {
            f.get(5, TimeUnit.SECONDS);
        }
        writersDone.set(true);
        uploader.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

        assertTrue(errors.isEmpty(), "Concurrent registry access threw errors: " + errors);
        assertEquals(
                registry.size(),
                totalUploaded.get(),
                "Uploaded dirty mask count must match total registered masks");
    }

    @Test
    void materialTableGcdExpansionD4JacobianAndReloadReset() {
        MaterialTable table = new MaterialTable();
        // GCD(6, 4) = 2 -> expands to 3 + 2 = 5 variants
        int matId =
                table.registerMaterial(
                        MaterialEntryLayout.TINT_GRASS,
                        MaterialEntryLayout.packFlags(false, false, 0, 0),
                        0,
                        PackedTextureHandle.blockAtlas(),
                        0,
                        0,
                        List.of(
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0f, 0f, 0.5f, 0.5f, 0, 6),
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0.5f, 0f, 1f, 0.5f, 0, 4)));
        assertEquals(0, matId);
        assertEquals(5, table.entry(matId).variantCount());
        assertEquals(5, table.variantCount());

        // Capped at <= 64 variants even with large weights
        int bigMat =
                table.registerMaterial(
                        0,
                        0,
                        0,
                        PackedTextureHandle.blockAtlas(),
                        0,
                        0,
                        List.of(
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0f, 0f, 1f, 1f, 0, 100),
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0f, 0f, 1f, 1f, 0, 99)));
        assertTrue(table.entry(bigMat).variantCount() <= MaterialTable.MAX_EXPANDED_VARIANTS);

        // Reject ALPHA_HANDLE_NONE as colorTexHandle on both WeightedVariantInput and
        // registerMaterial
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new MaterialTable.WeightedVariantInput(
                                0f, 0f, 1f, 1f, 0, PackedTextureHandle.alphaNone(), 1));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        table.registerMaterial(
                                0,
                                0,
                                0,
                                PackedTextureHandle.alphaNone(),
                                0,
                                0,
                                List.of(
                                        MaterialTable.WeightedVariantInput.blockAtlas(
                                                0f, 0f, 1f, 1f, 0, 1))));

        // D4 Jacobian: mirrored UV (det < 0) sets flipU
        int identity = MaterialTable.classifyD4Transform(1f, 0f, 0f, 1f);
        assertEquals(0, MaterialVariantLayout.rot90(identity));
        assertFalse(MaterialVariantLayout.flipU(identity));

        int mirrored = MaterialTable.classifyD4Transform(-1f, 0f, 0f, 1f);
        assertTrue(MaterialVariantLayout.flipU(mirrored));

        // Reset on resource-pack reload eliminates orphan growth
        table.reset();
        assertEquals(0, table.entryCount());
        assertEquals(0, table.variantCount());
    }

    @Test
    void bindlessTextureRegistryAndDynamicAnimRegistryContracts() {
        RecordingBindlessBackend backend = new RecordingBindlessBackend();
        BindlessTextureRegistry bindless = new BindlessTextureRegistry(backend);

        // Slot 0 pinned to uBlockAtlas; 0L handles rejected with INVALID_SLOT (-1) without
        // poisoning cache
        bindless.pinBlockAtlas(100L, 200L);
        assertEquals(
                BindlessTextureRegistry.INVALID_SLOT,
                bindless.registerOrUpdate("entity/null", 0L, 200L));
        assertEquals(
                BindlessTextureRegistry.INVALID_SLOT,
                bindless.registerOrUpdate("entity/null", 100L, 0L));

        // Slot exhaustion also returns INVALID_SLOT (-1) rather than silently aliasing slot 0
        BindlessTextureRegistry fullRegistry =
                new BindlessTextureRegistry(new RecordingBindlessBackend());
        for (int i = 1; i < BindlessTextureRegistry.MAX_SLOTS; i++) {
            assertEquals(i, fullRegistry.registerOrUpdate("tex/" + i, 1000L + i, 2000L + i));
        }
        assertEquals(
                BindlessTextureRegistry.INVALID_SLOT,
                fullRegistry.registerOrUpdate("tex/overflow", 99_999L, 88_888L));

        int s1 = bindless.registerOrUpdate("entity/creeper", 101L, 201L);
        assertEquals(1, s1);
        // Same handle -> no duplicate update
        int updateCount = backend.updates().size();
        assertEquals(1, bindless.registerOrUpdate("entity/creeper", 101L, 201L));
        assertEquals(updateCount, backend.updates().size());
        // Changed handle -> updates same slot
        assertEquals(1, bindless.registerOrUpdate("entity/creeper", 102L, 201L));
        assertEquals(updateCount + 1, backend.updates().size());

        // Deferred 3-frame reclamation on reload
        bindless.beginResourceReload(10L);
        int s2 = bindless.registerOrUpdate("entity/creeper", 103L, 201L);
        assertNotEquals(s1, s2);
        bindless.reclaimRetiredSlots(12L); // not yet 10 + 3
        assertEquals(1, bindless.pendingReclamationCount());
        bindless.reclaimRetiredSlots(13L);
        assertEquals(0, bindless.pendingReclamationCount());

        // DynamicAnimRegistry: 1-based slot
        DynamicAnimRegistry anims = new DynamicAnimRegistry();
        var frame =
                new DynamicAnimFrameLayout.DynamicAnimFrame(0f, 0f, 0f, 0.1f, 0.1f, 0.1f, 0.25f, 1);
        int slot = anims.register("block/water_still", frame);
        assertEquals(1, slot);
        ByteBuffer buf =
                ByteBuffer.allocate(DynamicAnimFrameLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        anims.writeAllTo(buf, 0);
        assertEquals(frame, DynamicAnimFrameLayout.readFrom(buf, 0));
    }

    @Test
    void expandedVariantCountsAndMacroMaskCellSizePackingContracts() {
        List<MaterialTable.WeightedVariantInput> weighted =
                List.of(
                        MaterialTable.WeightedVariantInput.blockAtlas(0f, 0f, 0.5f, 0.5f, 0, 6),
                        MaterialTable.WeightedVariantInput.blockAtlas(0.5f, 0f, 1f, 0.5f, 0, 2));
        int[] counts = MaterialTable.expandedVariantCounts(weighted);
        assertArrayEquals(new int[] {3, 1}, counts);

        // Default cellSize=8 encodes upper 16 bits as 0 for backward compatibility
        int defaultPacked = MacroMaskHeaderLayout.packMipAndCellSize(1, 8);
        assertEquals(1, defaultPacked);
        assertEquals(1, MacroMaskHeaderLayout.unpackMaxMipThreshold(defaultPacked));
        assertEquals(8, MacroMaskHeaderLayout.unpackCellSize(defaultPacked));

        // Custom cellSize=4 and 16 round-trip via MacroMaskHeaderLayout & MacroMaskRegistry
        int packed4 = MacroMaskHeaderLayout.packMipAndCellSize(2, 4);
        assertEquals(2, MacroMaskHeaderLayout.unpackMaxMipThreshold(packed4));
        assertEquals(4, MacroMaskHeaderLayout.unpackCellSize(packed4));

        MacroMaskRegistry registry = new MacroMaskRegistry();
        int id =
                registry.registerPrebaked(
                        "test:custom_cell", 2, 4, 4, 1, 16, new int[] {0x55555555}, 1.0f);
        assertTrue(id > 0);
        MacroMaskHeaderLayout.MacroMaskHeader hdr = registry.getHeader(id);
        assertEquals(1, hdr.unpackedMaxMipThreshold());
        assertEquals(16, hdr.cellSize());
    }

    @Test
    void transposedMacroMaskSwapsGridAxesAndPreservesCellStatesAndHeaderMetadata() {
        MacroMaskRegistry registry = new MacroMaskRegistry();
        // Asymmetric 4x2 grid (gridW=4, gridH=2): top row has [EMPTY, SOLID, MIXED, EMPTY],
        // bottom row has [SOLID, EMPTY, EMPTY, MIXED].
        int word0 =
                (MacroMaskHeaderLayout.STATE_EMPTY)
                        | (MacroMaskHeaderLayout.STATE_SOLID << 2)
                        | (MacroMaskHeaderLayout.STATE_MIXED << 4)
                        | (MacroMaskHeaderLayout.STATE_EMPTY << 6)
                        | (MacroMaskHeaderLayout.STATE_SOLID << 8)
                        | (MacroMaskHeaderLayout.STATE_EMPTY << 10)
                        | (MacroMaskHeaderLayout.STATE_EMPTY << 12)
                        | (MacroMaskHeaderLayout.STATE_MIXED << 14);
        int baseId =
                registry.registerPrebaked(
                        "minecraft:block/oxeye_daisy", 2, 4, 2, 1, 2, new int[] {word0}, 0.375f);
        assertTrue(baseId > 0);
        assertEquals(0, registry.findOrCreateTransposedMaskId("minecraft:block/missing", 2));

        int transId = registry.findOrCreateTransposedMaskId("minecraft:block/oxeye_daisy", 2);
        assertTrue(transId > 0 && transId != baseId);
        assertEquals(
                transId, registry.findOrCreateTransposedMaskId("minecraft:block/oxeye_daisy", 2));
        assertEquals(baseId, registry.findMaskId("minecraft:block/oxeye_daisy", 2));
        assertEquals(
                0,
                registry.findMaskId(
                        "minecraft:block/oxeye_daisy" + MacroMaskRegistry.TRANSPOSED_KEY_SUFFIX, 2),
                "Transposed keys must use structured key flag without colliding with raw '#T' string keys");

        MacroMaskHeaderLayout.MacroMaskEntry baseEntry = registry.getEntry(baseId);
        MacroMaskHeaderLayout.MacroMaskEntry transEntry = registry.getEntry(transId);
        assertEquals(2, transEntry.header().gridW());
        assertEquals(4, transEntry.header().gridH());
        assertEquals(baseEntry.header().maxMipThreshold(), transEntry.header().maxMipThreshold());
        assertEquals(0.375f, registry.opaqueRatio(transId), 1e-6f);
        for (int cy = 0; cy < 2; cy++) {
            for (int cx = 0; cx < 4; cx++) {
                assertEquals(
                        baseEntry.classifyCell(cx, cy),
                        transEntry.classifyCell(cy, cx),
                        "Transposed cell ("
                                + cy
                                + ","
                                + cx
                                + ") must match original ("
                                + cx
                                + ","
                                + cy
                                + ")");
            }
        }
    }
}
