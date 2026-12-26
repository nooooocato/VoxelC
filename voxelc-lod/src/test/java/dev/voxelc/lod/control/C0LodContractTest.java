package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.BakeDictionaryCodec;
import dev.voxelc.lod.storage.BlockCompressor;
import dev.voxelc.lod.storage.TestBlockCompressors;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L0 contract tests freezing Track {@code L-0} {@code C-0} {@code :voxelc-lod} contracts ({@link
 * BlockCompressor}, {@link HorizonArenaPort}, {@link CutSetDelta}, {@link ArenaPressureSnapshot},
 * {@link UploadTicket}, and {@link BakeDictionaryCodec#FORMAT_VERSION}).
 */
final class C0LodContractTest {

    @Test
    void blockCompressorSpiRoundTripsDirectAndHeapBuffersWithoutMutatingCursor() {
        byte[] payload = new byte[2048];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i / 16) * 7 + (i & 3));
        }

        for (BlockCompressor compressor :
                List.of(TestBlockCompressors.identity(), TestBlockCompressors.deflate())) {
            int maxComp = compressor.maxCompressedLength(payload.length);
            assertTrue(maxComp >= payload.length);

            // Direct ByteBuffer with non-zero offsets; verify pos/limit untouched.
            ByteBuffer srcDirect = ByteBuffer.allocateDirect(payload.length + 32);
            srcDirect.put(16, payload);
            srcDirect.position(5).limit(20);
            ByteBuffer compDirect = ByteBuffer.allocateDirect(maxComp + 24);
            compDirect.position(3).limit(11);
            int compLen =
                    compressor.compress(srcDirect, 16, payload.length, compDirect, 12, maxComp);
            assertTrue(compLen > 0 && compLen <= maxComp);
            assertEquals(5, srcDirect.position());
            assertEquals(20, srcDirect.limit());
            assertEquals(3, compDirect.position());
            assertEquals(11, compDirect.limit());

            ByteBuffer dstDirect = ByteBuffer.allocateDirect(payload.length + 32);
            int decompLen =
                    compressor.decompress(compDirect, 12, compLen, dstDirect, 8, payload.length);
            assertEquals(payload.length, decompLen);
            byte[] actual = new byte[payload.length];
            dstDirect.get(8, actual);
            assertArrayEquals(payload, actual);

            // byte[] convenience overloads round-trip identically.
            byte[] compArr = new byte[maxComp];
            int arrCompLen = compressor.compress(payload, 0, payload.length, compArr, 0, maxComp);
            byte[] outArr = new byte[payload.length];
            int arrDecompLen =
                    compressor.decompress(compArr, 0, arrCompLen, outArr, 0, payload.length);
            assertEquals(payload.length, arrDecompLen);
            assertArrayEquals(payload, outArr);
        }
    }

    @Test
    void cutSetDeltaUploadTicketAndPressureSnapshotEnforceImmutabilityAndWatermarks() {
        long canonical = PackedNodeKey.fromSection(1, 32, 4, -48);
        long tiered = PackedNodeKey.withTier(canonical, ResidencyTier.SUPER);
        UploadTicket ticket = new UploadTicket(tiered, 2, 1, false, false, false, 120, 16, 42L);
        assertEquals(canonical, ticket.canonicalDiskKey());
        assertEquals(ResidencyTier.SUPER, ticket.residencyTier());

        List<UploadTicket> mutableUploads = new ArrayList<>();
        mutableUploads.add(ticket);
        long[] hide = {PackedNodeKey.withTier(PackedNodeKey.pack(2, 1, 2, 0), ResidencyTier.SUPER)};
        long[] unhide = {
            PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 1, 0), ResidencyTier.SUPER)
        };
        long[] retire = {
            PackedNodeKey.withTier(PackedNodeKey.pack(0, 4, 5, 2), ResidencyTier.L1_2M)
        };

        CutSetDelta delta = new CutSetDelta(42L, 7L, mutableUploads, hide, unhide, retire);
        // Mutate caller inputs after construction: CutSetDelta must remain immutable.
        mutableUploads.clear();
        hide[0] = 0L;
        unhide[0] = 0L;
        retire[0] = 0L;

        assertFalse(delta.isEmpty());
        assertEquals(1, delta.uploads().size());
        assertEquals(1, delta.hideCount());
        assertEquals(1, delta.unhideCount());
        assertEquals(1, delta.retireCount());
        assertTrue(delta.hideKeys()[0] != 0L);
        assertThrows(UnsupportedOperationException.class, () -> delta.uploads().clear());

        // Mutating returned array copies must not affect subsequent reads.
        long[] returnedHide = delta.hideKeys();
        long origHide = returnedHide[0];
        returnedHide[0] = -1L;
        assertEquals(origHide, delta.hideKeys()[0]);
        assertTrue(CutSetDelta.EMPTY.isEmpty());

        // ArenaPressureSnapshot separates P_evict (resident) from P_admit (resident +
        // netNewInflight).
        ArenaPressureSnapshot pressure =
                new ArenaPressureSnapshot(
                        42L, 700L, 1000L, 500L, 1000L, 750, 1000, 400, 1000, 300, 1000, 160L, 50L,
                        100, 25, 1.25);
        assertEquals(0.75, pressure.pEvict(), 1e-6);
        assertEquals(0.86, pressure.pAdmit(), 1e-6);
        assertEquals(150, pressure.sectionSlotHeadroom());

        // Smoke-check HorizonArenaPort implementation contract.
        HorizonArenaPort stubPort =
                new HorizonArenaPort() {
                    private long epoch;

                    @Override
                    public ApplyResult applyDelta(CutSetDelta d) {
                        return new ApplyResult(
                                d.uploads().size(),
                                d.hideCount(),
                                d.unhideCount(),
                                d.retireCount(),
                                0);
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return pressure;
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return 3;
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {
                        this.epoch = newWorldEpoch;
                    }
                };
        HorizonArenaPort.ApplyResult res = stubPort.applyDelta(delta);
        assertEquals(new HorizonArenaPort.ApplyResult(1, 1, 1, 1, 0), res);
        assertEquals(3, stubPort.drainQuarantine(45L));
        stubPort.resetForEpoch(8L);
    }

    @Test
    void bakeDictionaryCodecFormatVersionIsV3ForTrackL2() {
        assertEquals(
                3,
                BakeDictionaryCodec.FORMAT_VERSION,
                "Track L-2 upgrades BakeDictionaryCodec.FORMAT_VERSION from 2 to 3");
    }
}
