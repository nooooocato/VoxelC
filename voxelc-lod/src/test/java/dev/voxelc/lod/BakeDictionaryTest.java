package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** L0 tests for {@link BakeDictionaryCodec} and {@link VclodInboxBatchCodec} ({@code FR-5}). */
final class BakeDictionaryTest {

    @Test
    void roundTripsNamePropsFlagsMacroCard16SpecsAndSwampDarkForestBiomes() {
        List<VclodCodec.MaterialKey> mats =
                List.of(
                        VclodCodec.MaterialKey.SENTINEL,
                        new VclodCodec.MaterialKey(
                                "minecraft:block/oak_leaves", VclodCodec.MaterialKey.ROLE_TOP),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/oak_log", VclodCodec.MaterialKey.ROLE_SIDE),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/oak_planks#fence_lod1",
                                VclodCodec.MaterialKey.ROLE_SIDE),
                        new VclodCodec.MaterialKey(
                                "minecraft:block/glass", VclodCodec.MaterialKey.ROLE_TOP));

        long fenceSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P1_FENCE_GRATE,
                        3,
                        64,
                        0x05,
                        true,
                        false,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        MacroCard16.BIAS_NONE,
                        0,
                        0,
                        0,
                        false,
                        false,
                        0);
        long glassSpec =
                BakeDictionaryCodec.packMacroCardSpec(
                        true,
                        MacroCard16.PRIO_P0_GLASS_PORTAL,
                        4,
                        64,
                        0x3F,
                        false,
                        false,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        MacroCard16.BIAS_HULL_OUTSET,
                        0,
                        0,
                        0,
                        false,
                        false,
                        0);

        List<BakeDictionaryCodec.StateEntry> states =
                List.of(
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:oak_leaves[distance=1,persistent=false]",
                                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                                        | BlockStateFlagBit.NATURAL_LEAVES.mask()
                                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                                0,
                                1,
                                180,
                                new int[] {1, 1, 1, 1, 1, 1},
                                0x3F,
                                0,
                                0xFF48B518,
                                0x00,
                                -1L,
                                0L),
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:oak_log[axis=y]",
                                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                                        | BlockStateFlagBit.VERTICAL_LOG.mask()
                                        | BlockStateFlagBit.THIN_SHELL_CANDIDATE.mask(),
                                0,
                                0,
                                255,
                                new int[] {2, 2, 1, 1, 2, 2},
                                0,
                                0,
                                0xFF6B5132,
                                0x00,
                                -1L,
                                0L),
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:oak_fence[east=false,north=true,south=true,west=false]",
                                DecoArchetype.packIntoFlags(
                                        BlockStateFlagBit.WOODEN_FENCE.mask()
                                                | BlockStateFlagBit.CUTOUT.mask(),
                                        DecoArchetype.CONNECTED_PROP),
                                0,
                                2,
                                90,
                                new int[] {3, 3, 3, 3, 3, 3},
                                0,
                                0,
                                0xFFA2824E,
                                0x0F,
                                0x0660_0660_0660_0660L,
                                fenceSpec),
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:glass",
                                BlockStateFlagBit.GLASS_SHELL.mask()
                                        | BlockStateFlagBit.TRANSLUCENT.mask(),
                                0,
                                0,
                                64,
                                new int[] {4, 4, 4, 4, 4, 4},
                                0,
                                0,
                                0x80DDEEFF,
                                0x00,
                                -1L,
                                glassSpec),
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:lantern",
                                BlockStateFlagBit.EMISSIVE_FIXTURE.mask()
                                        | BlockStateFlagBit.CUTOUT.mask(),
                                15,
                                1,
                                90,
                                new int[] {1, 2, 3, 4, 5, 6},
                                0b000100,
                                0,
                                0xFFFFCC66,
                                0x00,
                                0x0000_0660_0660_0000L,
                                0L));

        List<BakeDictionaryCodec.BiomeColorEntry> biomes =
                List.of(
                        new BakeDictionaryCodec.BiomeColorEntry(
                                "minecraft:swamp",
                                0xFF6A7039,
                                0xFF6A7039,
                                0xFF617B64,
                                BakeDictionaryCodec.BIOME_FLAG_SWAMP),
                        new BakeDictionaryCodec.BiomeColorEntry(
                                "minecraft:dark_forest",
                                0xFF79C05A,
                                0xFF59AE30,
                                0xFF3F76E4,
                                BakeDictionaryCodec.BIOME_FLAG_DARK_FOREST));

        assertEquals(3, BakeDictionaryCodec.FORMAT_VERSION, "BakeDictionary.bin must bump to v3");
        assertNotEquals(
                0x56434C44_3434_000AL,
                VclodCodec.MACRO_GEOMETRY_ABI_SALT,
                "Track L-2 must bump optical policy salt for soft-serve STALE_OPTICAL_POLICY rebake");
        BakeDictionaryCodec.BakedDictionary original =
                new BakeDictionaryCodec.BakedDictionary(
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0xCAFE_BABE_1234L,
                        0x9988_7766L,
                        mats,
                        states,
                        biomes);
        byte[] encoded = BakeDictionaryCodec.encode(original);

        // Verify 0 B/state overhead when packing DecoArchetype in flags64[63:36] vs zeroed upper
        // flags.
        List<BakeDictionaryCodec.StateEntry> unannotatedStates =
                states.stream()
                        .map(s ->
                                new BakeDictionaryCodec.StateEntry(
                                        s.canonicalKey(),
                                        s.flags64()
                                                & ~BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_MASK,
                                        s.lightEmission(),
                                        s.lodProfileId(),
                                        s.opaqueRatioU8(),
                                        s.faceMat6(),
                                        s.faceTintMask6(),
                                        s.overlayMaterialId(),
                                        s.proxyArgb(),
                                        s.floraHeightAndRough(),
                                        s.modelMask4x4x4(),
                                        s.macroCardSpec()))
                        .toList();
        byte[] unannotatedBytes =
                BakeDictionaryCodec.encode(
                        new BakeDictionaryCodec.BakedDictionary(
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                0xCAFE_BABE_1234L,
                                0x9988_7766L,
                                mats,
                                unannotatedStates,
                                biomes));
        assertEquals(
                unannotatedBytes.length,
                encoded.length,
                "BakeDictionary v3 DecoArchetype packing in flags64[63:36] must add 0 B/state");

        BakeDictionaryCodec.BakedDictionary decoded =
                BakeDictionaryCodec.decode(encoded, 0xCAFE_BABE_1234L);
        assertEquals(VclodV5Codec.CURRENT_GEOMETRY_EPOCH, decoded.geometryEpoch());
        assertEquals(0x9988_7766L, decoded.opticalPolicyHash());

        int leavesId =
                decoded.resolveStateId(
                        "minecraft:oak_leaves", Map.of("persistent", "false", "distance", "1"));
        int logId = decoded.resolveStateId("minecraft:oak_log", Map.of("axis", "y"));
        int fenceId =
                decoded.resolveStateId(
                        "minecraft:oak_fence",
                        Map.of("north", "true", "south", "true", "east", "false", "west", "false"));
        int glassId = decoded.resolveStateId("minecraft:glass", Map.of());
        int lanternId = decoded.resolveStateId("minecraft:lantern", Map.of());
        assertTrue(leavesId > 0 && logId > 0 && fenceId > 0 && glassId > 0 && lanternId > 0);
        assertEquals(0, decoded.resolveStateId("minecraft:air", Map.of()));

        BlockStateDescriptorTable desc = decoded.toDescriptorTable();
        assertTrue(desc.hasFlag(leavesId, BlockStateFlagBit.NATURAL_LEAVES));
        assertTrue(desc.hasFlag(logId, BlockStateFlagBit.VERTICAL_LOG));
        assertTrue(desc.hasFlag(logId, BlockStateFlagBit.THIN_SHELL_CANDIDATE));
        assertTrue(desc.hasFlag(fenceId, BlockStateFlagBit.WOODEN_FENCE));
        assertEquals(DecoArchetype.CONNECTED_PROP, desc.decoArchetype(fenceId));
        assertTrue(desc.hasBakedConnectionMask(fenceId));
        assertEquals(0x05, desc.connectionMask(fenceId));
        assertTrue(desc.hasFlag(lanternId, BlockStateFlagBit.EMISSIVE_FIXTURE));
        assertEquals(1, desc.faceMat(lanternId, 0));
        assertEquals(3, desc.faceMat(lanternId, 2));
        assertEquals(6, desc.faceMat(lanternId, 5));
        assertEquals(0b000100, desc.faceTintMask6(lanternId));
        assertEquals(0x0000_0660_0660_0000L, desc.modelMask4x4x4(lanternId));
        assertEquals(0x0660_0660_0660_0660L, desc.modelMask4x4x4(fenceId));
        assertEquals(
                "minecraft:block/oak_planks#fence_lod1",
                decoded.toMaterialKeyLookup().keyForMaterialId(3).spriteKey());

        // Legacy v1/v2 header versions must be rejected cleanly
        byte[] legacyV1 = encoded.clone();
        legacyV1[4] = 0;
        legacyV1[5] = 1;
        assertThrows(
                IllegalArgumentException.class, () -> BakeDictionaryCodec.decode(legacyV1, null));
        byte[] legacyV2 = encoded.clone();
        legacyV2[4] = 0;
        legacyV2[5] = 2;
        assertThrows(
                IllegalArgumentException.class, () -> BakeDictionaryCodec.decode(legacyV2, null));

        long decFenceSpec = decoded.macroCardSpec(fenceId);
        assertTrue(BakeDictionaryCodec.specHasCard(decFenceSpec));
        assertEquals(
                MacroCard16.PRIO_P1_FENCE_GRATE,
                BakeDictionaryCodec.specPriorityClass(decFenceSpec));
        assertEquals(3, BakeDictionaryCodec.specCardMaterialId(decFenceSpec));
        assertEquals(1.0f, BakeDictionaryCodec.specFloraHeightBlocks(decFenceSpec), 1e-4f);
        assertEquals(0x05, BakeDictionaryCodec.specConnectionMask(decFenceSpec));

        int[] dfColors = new int[3];
        decoded.resolveBiomeColors("minecraft:dark_forest", 16, 16, dfColors);
        assertEquals(
                0xFF000000 | ((((0x79C05A & 0xFEFEFE) + 0x28340A) >>> 1) & 0xFFFFFF),
                dfColors[0],
                "Dark forest grass must apply vanilla darkening blend");

        int[] swampA = new int[3];
        int[] swampB = new int[3];
        decoded.resolveBiomeColors("minecraft:swamp", 0, 0, swampA);
        decoded.resolveBiomeColors("minecraft:swamp", 200, 0, swampB);
        assertNotEquals(
                swampA[0], swampB[0], "Swamp grass must alternate dual-tone patches by world XZ");

        // Modset/resource-pack hash mismatch and bit corruption must both be rejected cleanly.
        assertThrows(
                IllegalArgumentException.class,
                () -> BakeDictionaryCodec.decode(encoded, 0xDEADBEEFL));
        byte[] corrupted = encoded.clone();
        corrupted[corrupted.length - 1] ^= 0x55;
        assertThrows(
                IllegalArgumentException.class, () -> BakeDictionaryCodec.decode(corrupted, null));
    }

    @Test
    void inboxBatchCodecValidatesCrcAndGeometryEpoch() {
        byte[] dummyV5 = new byte[VclodV5Codec.HEADER_BYTES + 12];
        VclodV5Codec.writeHeader(
                ByteBuffer.wrap(dummyV5).order(ByteOrder.LITTLE_ENDIAN),
                0,
                1,
                0x1234L,
                2,
                64,
                0xABCD);
        byte[] batch =
                VclodInboxBatchCodec.encode(
                        1,
                        0x1234L,
                        List.of(new VclodInboxBatchCodec.EncodedPageRecord(1, -2, 3, dummyV5)));

        VclodInboxBatchCodec.DecodedBatch dec = VclodInboxBatchCodec.decode(batch, 1);
        assertEquals(1, dec.pages().size());
        assertEquals(-2, dec.pages().getFirst().pageX());
        assertEquals(3, dec.pages().getFirst().pageZ());
        assertEquals(dummyV5.length, dec.pages().getFirst().v5HeaderAndCompressedPayload().length);

        assertThrows(IllegalArgumentException.class, () -> VclodInboxBatchCodec.decode(batch, 2));
        byte[] bad = batch.clone();
        bad[bad.length - 1] ^= 0x01;
        assertThrows(IllegalArgumentException.class, () -> VclodInboxBatchCodec.decode(bad, 1));
    }
}
