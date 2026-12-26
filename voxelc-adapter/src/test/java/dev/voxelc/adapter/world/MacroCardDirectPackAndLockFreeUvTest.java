package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * TDD tests for Task 4:
 *
 * <ul>
 *   <li>Bit-exact parity of zero-record {@link MacroCard16#expandToPackedGeneralBytes} vs {@link
 *       MacroCard16#expandToStream1QuadList} + {@link GeneralQuadLayout#writeTo};
 *   <li>Wait-free {@link BlockMaterialRegistry#isTierAMaterial} and {@link
 *       BlockMaterialRegistry#resolveFirstVariantAtlasUv} immune to registry monitor contention.
 * </ul>
 */
final class MacroCardDirectPackAndLockFreeUvTest {

    @Test
    void directMacroCardPackMatchesLegacyStream1QuadListBitForBit() {
        // Unsorted mix of finite dSurv, always-keep (0), cardinal translucent, diagonal cutout, and
        // matId=0 skip.
        int[] cards = {
            // Card 0: cutout finite dSurv=100, matId=5
            MacroCard16.packW0(4, 8, 12, 0, MacroCard16.BIAS_NONE),
            MacroCard16.packW1(8, 4, 5, GeneralQuadLayout.LAYER_CUTOUT, true, false),
            MacroCard16.packW2(0x79C05A, MacroCard16.encodeSurvivalDistMeters(180.0f)),
            MacroCard16.packW3(
                    15,
                    2,
                    0,
                    1,
                    0,
                    MacroCard16.PRIO_P3_CROP_FLORA,
                    1,
                    false,
                    false,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5),
            // Card 1: diagonal cutout finite dSurv=240, matId=7
            MacroCard16.packW0(10, 4, 6, MacroCard16.ORIENT_DIAGONAL_A, MacroCard16.BIAS_CROP_LIFT),
            MacroCard16.packW1(12, 8, 7, GeneralQuadLayout.LAYER_CUTOUT, true, true),
            MacroCard16.packW2(0x55AA33, MacroCard16.encodeSurvivalDistMeters(350.0f)),
            MacroCard16.packW3(
                    14,
                    0,
                    0,
                    0,
                    0,
                    MacroCard16.PRIO_P2_BAMBOO_VINE,
                    0,
                    false,
                    false,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5),
            // Card 2: matId=0 sentinel -> must be skipped
            MacroCard16.packW0(0, 0, 0, 2, MacroCard16.BIAS_NONE),
            MacroCard16.packW1(4, 4, 0, GeneralQuadLayout.LAYER_CUTOUT, false, false),
            MacroCard16.packW2(0xFFFFFF, 0),
            MacroCard16.packW3(
                    15, 0, 0, 0, 0, MacroCard16.PRIO_P0_GLASS_PORTAL, 0, false, false, 0),
            // Card 3: cardinal translucent always-keep (dSurv=0 -> 0xFF), matId=9
            MacroCard16.packW0(2, 16, 2, 2, MacroCard16.BIAS_HULL_OUTSET),
            MacroCard16.packW1(16, 16, 9, GeneralQuadLayout.LAYER_TRANSLUCENT, false, false),
            MacroCard16.packW2(0x3F76E4, 0),
            MacroCard16.packW3(
                    15,
                    0,
                    0,
                    0,
                    0,
                    MacroCard16.PRIO_P0_GLASS_PORTAL,
                    2,
                    false,
                    false,
                    GeneralQuadLayout.ALPHA_CUTOFF_NONE),
            // Card 4: cardinal translucent finite dSurv=50, matId=11
            MacroCard16.packW0(16, 8, 0, 4, MacroCard16.BIAS_INSET),
            MacroCard16.packW1(8, 12, 11, GeneralQuadLayout.LAYER_TRANSLUCENT, true, false),
            MacroCard16.packW2(0xAABBCC, MacroCard16.encodeSurvivalDistMeters(120.0f)),
            MacroCard16.packW3(
                    12,
                    8,
                    0,
                    0,
                    0,
                    MacroCard16.PRIO_P0_GLASS_PORTAL,
                    0,
                    true,
                    false,
                    GeneralQuadLayout.ALPHA_CUTOFF_NONE)
        };
        MacroVoxelDownsampler.MaterialUvLookup uvLookup =
                (matId, out) -> {
                    out[0] = (matId % 16) / 16.0f;
                    out[1] = 0.25f;
                    out[2] = out[0] + 0.0625f;
                    out[3] = 0.3125f;
                    return true;
                };

        // Reference via Stream1QuadList + GeneralQuadLayout.writeTo
        Stream1QuadList refList = MacroCard16.expandToStream1QuadList(cards, 5, id -> id, uvLookup);
        byte[] refBytes = new byte[refList.size() * GeneralQuadLayout.BYTE_SIZE];
        ByteBuffer refBuf = ByteBuffer.wrap(refBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < refList.size(); i++) {
            GeneralQuadLayout.writeTo(
                    refList.quads().get(i), refBuf, i * GeneralQuadLayout.BYTE_SIZE);
        }

        // Direct zero-record expansion
        MacroCard16.ExpandedGeneralBytes direct =
                MacroCard16.expandToPackedGeneralBytes(cards, 5, uvLookup);
        assertEquals(refList.size(), direct.generalQuadCount());
        assertTrue(direct.hasTranslucent());
        assertArrayEquals(
                refBytes,
                direct.generalQuads(),
                "Direct zero-record MacroCard16 expansion must match Stream1QuadList byte-for-byte");

        // Verify SectionPayloadPacker.packVclodEntry & packSuperNodeEntry produce identical bytes!
        int[] vq = {(2 << 20), 1};
        int[] pal = {0xFFFFFFFF};
        VclodCodec.RegionEntry regionEntry =
                new VclodCodec.RegionEntry(
                        PackedNodeKey.packLod0(1, 4, 1),
                        (byte) 1,
                        (short) 0x7FFF,
                        (byte) 0xF0,
                        vq,
                        pal,
                        cards);
        PackedSectionPayload packedLod1 =
                SectionPayloadPacker.packVclodEntry(regionEntry, uvLookup);
        assertEquals(refList.size(), packedLod1.generalQuadCount());
        assertTrue(packedLod1.hasTranslucent());
        assertArrayEquals(refBytes, packedLod1.generalQuads());

        VclodV5Codec.PageNodeEntry superEntry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(2, 0, 4, 0),
                        (byte) 2,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 64,
                        (short) 128,
                        vq,
                        cards,
                        pal);
        PackedSectionPayload packedSuper =
                SectionPayloadPacker.packSuperNodeEntry(superEntry, uvLookup);
        assertEquals(refList.size(), packedSuper.generalQuadCount());
        assertTrue(packedSuper.hasTranslucent());
        assertArrayEquals(refBytes, packedSuper.generalQuads());
    }

    @Test
    void blockMaterialRegistryAtlasUvAndTierAChecksAreWaitFreeUnderMonitorContention()
            throws Exception {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        int tierBId =
                registry.registerDirect(
                        MaterialEntryLayout.TINT_NONE, 0.125f, 0.25f, 0.1875f, 0.3125f);
        int tierAId =
                registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0.5f, 0.5f, 0.75f, 0.75f);
        assertFalse(registry.isTierAMaterial(tierBId));
        assertFalse(registry.isTierAMaterial(tierAId));

        PackedTextureHandle tierAHandle = PackedTextureHandle.tierA(1, 3);
        assertTrue(
                registry.upgradeMaterialToTierA(
                        tierAId, null, tierAHandle, PackedTextureHandle.alphaNone(), 0, 0));
        assertTrue(registry.isTierAMaterial(tierAId));

        // Hold synchronized(registry) on another thread to prove Render Thread / workers NEVER
        // block!
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder =
                new Thread(
                        () -> {
                            synchronized (registry) {
                                locked.countDown();
                                try {
                                    release.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException _) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        },
                        "test-mat-reg-lock-holder");
        holder.start();
        assertTrue(locked.await(3, TimeUnit.SECONDS));

        try {
            float[] uv = new float[4];
            long t0 = System.nanoTime();
            assertFalse(registry.isTierAMaterial(tierBId));
            assertTrue(registry.isTierAMaterial(tierAId));
            assertTrue(CowSectionStreamDriver.resolveMaterialAtlasUv(registry, tierBId, uv));
            assertEquals(0.125f, uv[0], 1e-6f);
            assertEquals(0.25f, uv[1], 1e-6f);
            assertEquals(0.1875f, uv[2], 1e-6f);
            assertEquals(0.3125f, uv[3], 1e-6f);

            assertTrue(CowSectionStreamDriver.resolveMaterialAtlasUv(registry, tierAId, uv));
            assertEquals(0.0f, uv[0], 1e-6f);
            assertEquals(0.0f, uv[1], 1e-6f);
            assertEquals(1.0f, uv[2], 1e-6f);
            assertEquals(1.0f, uv[3], 1e-6f);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(
                    elapsedMs < 50L,
                    "isTierAMaterial and resolveMaterialAtlasUv must be wait-free, took "
                            + elapsedMs
                            + " ms");
        } finally {
            release.countDown();
            holder.join(3000);
        }

        // After reset(), stale fast cache entries must clear cleanly.
        registry.reset();
        assertFalse(registry.isTierAMaterial(tierAId));
        assertFalse(registry.resolveFirstVariantAtlasUv(tierBId, new float[4]));
    }
}
