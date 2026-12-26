package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class PrimIdAndVisBuffer64Test {

    @Test
    void primIdStaticVoxelAndGeneralRoundTrip() {
        int voxelId = PrimId.packStaticVoxel(16_383, 65_535);
        assertEquals(PrimId.STREAM_STATIC_VOXEL_8B, PrimId.streamType(voxelId));
        assertEquals(16_383, PrimId.ownerSlot(voxelId));
        assertEquals(65_535, PrimId.localIndex(voxelId));
        assertFalse(PrimId.isEmpty(voxelId));
        assertFalse(PrimId.isDynamic(voxelId));

        int generalId = PrimId.packStaticGeneral(42, 1_337);
        assertEquals(PrimId.STREAM_STATIC_GENERAL_80B, PrimId.streamType(generalId));
        assertEquals(42, PrimId.ownerSlot(generalId));
        assertEquals(1_337, PrimId.localIndex(generalId));
        assertFalse(PrimId.isDynamic(generalId));
    }

    @Test
    void primIdDynamicRoundTripAndEmptySentinel() {
        int dynMax = PrimId.packDynamic(PrimId.MAX_DYNAMIC_INDEX);
        assertEquals(PrimId.STREAM_DYNAMIC_GENERAL_80B, PrimId.streamType(dynMax));
        assertEquals(PrimId.MAX_DYNAMIC_INDEX, PrimId.dynamicIndex(dynMax));
        assertTrue(PrimId.isDynamic(dynMax));
        assertFalse(PrimId.isEmpty(dynMax));

        assertEquals(0xFFFFFFFF, PrimId.EMPTY_PRIM_ID);
        assertTrue(PrimId.isEmpty(PrimId.EMPTY_PRIM_ID));
        assertEquals(PrimId.STREAM_RESERVED, PrimId.streamType(PrimId.EMPTY_PRIM_ID));
    }

    @Test
    void primIdRejectsOwnerSlotOverflowAbove14Bits() {
        assertEquals(16_384, PrimId.MAX_RESIDENT_SECTIONS);
        assertThrows(IllegalArgumentException.class, () -> PrimId.packStaticVoxel(16_384, 0));
        assertThrows(IllegalArgumentException.class, () -> PrimId.packStaticGeneral(16_384, 0));
        assertThrows(IllegalArgumentException.class, () -> PrimId.packStaticVoxel(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> PrimId.packStaticVoxel(0, 65_536));
        assertThrows(IllegalArgumentException.class, () -> PrimId.packStaticVoxel(0, -1));
        assertThrows(IllegalArgumentException.class, () -> PrimId.packDynamic(-1));
        assertThrows(
                IllegalArgumentException.class,
                () -> PrimId.packDynamic(PrimId.MAX_DYNAMIC_INDEX + 1));
    }

    @Test
    void visBuffer64PackingSkyPredicateAndUnsignedMaxOrdering() {
        assertEquals(8, VisBuffer64.BYTE_SIZE);
        assertEquals(8, VisBuffer64.ALIGNMENT);
        assertEquals(0L, VisBuffer64.EMPTY_VIS_ENTRY);
        assertTrue(VisBuffer64.isSkyVis(VisBuffer64.EMPTY_VIS_ENTRY));

        long primNear = PrimId.packStaticVoxel40(10, 1);
        long primFar = PrimId.packStaticGeneral40(20, 2);
        long primHighBit = PrimId.packDynamic40(1234); // stream=2 -> bit 39 = 1

        long farEntry = VisBuffer64.pack(0.25f, primFar);
        long nearEntry = VisBuffer64.pack(0.75f, primNear);
        long maxEntry = VisBuffer64.pack(1.0f, primHighBit);
        long negZeroEntry = VisBuffer64.pack(-0.0f, primHighBit);

        assertFalse(VisBuffer64.isSkyVis(farEntry));
        assertFalse(VisBuffer64.isSkyVis(nearEntry));
        assertTrue(VisBuffer64.isSkyVis(negZeroEntry));

        assertEquals(0.25f, VisBuffer64.unpackRevZ(farEntry));
        assertEquals(primFar, VisBuffer64.unpackPayload40(farEntry));
        assertEquals(1.0f, VisBuffer64.unpackRevZ(maxEntry));
        assertEquals(primHighBit, VisBuffer64.unpackPayload40(maxEntry));

        // Monotonic unsigned max ordering: sky < far < near < 1.0
        assertTrue(VisBuffer64.compareUnsigned(VisBuffer64.EMPTY_VIS_ENTRY, farEntry) < 0);
        assertTrue(VisBuffer64.compareUnsigned(farEntry, nearEntry) < 0);
        assertTrue(VisBuffer64.compareUnsigned(nearEntry, maxEntry) < 0);
        assertEquals(nearEntry, VisBuffer64.maxUnsigned(farEntry, nearEntry));
        assertEquals(maxEntry, VisBuffer64.maxUnsigned(nearEntry, maxEntry));
        assertEquals(farEntry, VisBuffer64.maxUnsigned(VisBuffer64.EMPTY_VIS_ENTRY, farEntry));

        // Equal depth: higher unsigned 40-bit payload wins under InterlockedMax
        long sameDepthLow = VisBuffer64.pack(0.5f, primNear);
        long sameDepthHigh = VisBuffer64.pack(0.5f, primHighBit);
        assertTrue(VisBuffer64.compareUnsigned(sameDepthLow, sameDepthHigh) < 0);
        assertEquals(sameDepthHigh, VisBuffer64.maxUnsigned(sameDepthLow, sameDepthHigh));
    }

    @Test
    void quadDirectionCanonicalBasisAndBlitStMapping() {
        assertEquals(6, QuadDirection.values().length);

        assertDirection(QuadDirection.EAST, 0, 1, 0, 0, 1, 0, 0, 0, 0, 1, 0, 1, 0, -1, -1);
        assertDirection(QuadDirection.WEST, 1, -1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1, 0, 1, -1);
        assertDirection(QuadDirection.UP, 2, 0, 1, 0, 0, 1, 0, 1, 0, 0, 0, 0, 1, 1, 1);
        assertDirection(QuadDirection.DOWN, 3, 0, -1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 1, -1);
        assertDirection(QuadDirection.SOUTH, 4, 0, 0, 1, 0, 0, 1, 1, 0, 0, 0, 1, 0, 1, -1);
        assertDirection(QuadDirection.NORTH, 5, 0, 0, -1, 0, 0, 0, 1, 0, 0, 0, 1, 0, -1, -1);

        assertEquals(0.75f, QuadDirection.EAST.mapBlitS(0.25f), 1e-6f);
        assertEquals(0.60f, QuadDirection.EAST.mapBlitT(0.40f), 1e-6f);
        assertEquals(0.25f, QuadDirection.UP.mapBlitS(0.25f), 1e-6f);
        assertEquals(0.40f, QuadDirection.UP.mapBlitT(0.40f), 1e-6f);
        assertEquals(0.75f, QuadDirection.NORTH.mapBlitS(0.25f), 1e-6f);
        assertEquals(0.60f, QuadDirection.NORTH.mapBlitT(0.40f), 1e-6f);

        assertThrows(IllegalArgumentException.class, () -> QuadDirection.fromDir(-1));
        assertThrows(IllegalArgumentException.class, () -> QuadDirection.fromDir(6));
    }

    @Test
    void quadDataBitfieldsAndCcwCornerAoRoundTrip() {
        assertEquals(8, QuadData.BYTE_SIZE);
        assertEquals(8, QuadData.ALIGNMENT);

        QuadData quad =
                new QuadData(
                        15, 7, 3, 16, 4, QuadDirection.NORTH, 0, 1, 2, 3, true, 0xBEEF, true, 0xA5);

        int word0 = quad.packWord0();
        int word1 = quad.packWord1();

        assertEquals(15, word0 & 0xF);
        assertEquals(7, (word0 >>> 4) & 0xF);
        assertEquals(3, (word0 >>> 8) & 0xF);
        assertEquals(15, (word0 >>> 12) & 0xF);
        assertEquals(3, (word0 >>> 16) & 0xF);
        assertEquals(5, (word0 >>> 20) & 0x7);
        // CCW corner AO: [24:23]=ao0, [26:25]=ao1, [28:27]=ao2, [30:29]=ao3
        assertEquals(0, (word0 >>> 23) & 0x3);
        assertEquals(1, (word0 >>> 25) & 0x3);
        assertEquals(2, (word0 >>> 27) & 0x3);
        assertEquals(3, (word0 >>> 29) & 0x3);
        assertEquals(1, (word0 >>> 31) & 0x1);

        assertEquals(0xBEEF, word1 & 0xFFFF);
        assertEquals(1, (word1 >>> 16) & 0x1);
        assertEquals(0xA5, (word1 >>> 24) & 0xFF);

        ByteBuffer buf = ByteBuffer.allocate(QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        quad.writeTo(buf, 0);
        assertEquals(word0, buf.getInt(QuadData.OFFSET_WORD0));
        assertEquals(word1, buf.getInt(QuadData.OFFSET_WORD1));
        assertEquals(quad, QuadData.readFrom(buf, 0));
    }

    private static void assertDirection(
            QuadDirection d,
            int dir,
            int nx,
            int ny,
            int nz,
            int ox,
            int oy,
            int oz,
            int tux,
            int tuy,
            int tuz,
            int tvx,
            int tvy,
            int tvz,
            int stSignX,
            int stSignY) {
        assertEquals(dir, d.dir());
        assertEquals(d, QuadDirection.fromDir(dir));
        assertEquals(nx, d.normalX());
        assertEquals(ny, d.normalY());
        assertEquals(nz, d.normalZ());
        assertEquals(ox, d.planeOriginOffsetX());
        assertEquals(oy, d.planeOriginOffsetY());
        assertEquals(oz, d.planeOriginOffsetZ());
        assertEquals(tux, d.tangentUX());
        assertEquals(tuy, d.tangentUY());
        assertEquals(tuz, d.tangentUZ());
        assertEquals(tvx, d.tangentVX());
        assertEquals(tvy, d.tangentVY());
        assertEquals(tvz, d.tangentVZ());
        assertEquals(stSignX, d.blitStSignX());
        assertEquals(stSignY, d.blitStSignY());
    }
}
