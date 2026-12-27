package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.baker.HeadlessMcaBakerMain;
import dev.voxelc.lod.storage.BlockCompressors;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VclodPaletteIntegrityGuard} and {@link HeadlessMcaBakerMain} strict
 * dictionary validation.
 */
final class VclodPaletteIntegrityGuardTest {

    @Test
    void productionAdapterReadinessRequiresNonZeroHashAndNonIdentityAdapters() {
        VclodCodec.MaterialKeyLookup customLookup =
                id ->
                        id == 1
                                ? new VclodCodec.MaterialKey(
                                        "minecraft:block/stone", VclodCodec.MaterialKey.ROLE_TOP)
                                : VclodCodec.MaterialKey.SENTINEL;
        VclodCodec.MaterialIdResolver customResolver =
                k -> "minecraft:block/stone".equals(k.spriteKey()) ? 1 : -1;

        assertTrue(
                VclodPaletteIntegrityGuard.isProductionPaletteAdapterReady(
                        0x1234L, customLookup, customResolver));
        assertFalse(
                VclodPaletteIntegrityGuard.isProductionPaletteAdapterReady(
                        0L, customLookup, customResolver));
        assertFalse(
                VclodPaletteIntegrityGuard.isProductionPaletteAdapterReady(
                        0x1234L, VclodCodec.IDENTITY_KEY_LOOKUP, customResolver));
        assertFalse(
                VclodPaletteIntegrityGuard.isProductionPaletteAdapterReady(
                        0x1234L, customLookup, VclodCodec.IDENTITY_ID_RESOLVER));
        assertFalse(VclodPaletteIntegrityGuard.isMaterialKeyValid(null));
        assertFalse(
                VclodPaletteIntegrityGuard.isMaterialKeyValid(
                        new VclodCodec.MaterialKey("", VclodCodec.MaterialKey.ROLE_SIDE)));
    }

    @Test
    void headlessBakerRejectsZeroOpticalHashAndSentinelOnlyBakeDictionary(@TempDir Path tempDir)
            throws Exception {
        Path regionDir = tempDir.resolve("region");
        Path inboxDir = tempDir.resolve("inbox");
        Files.createDirectories(regionDir);

        List<BakeDictionaryCodec.StateEntry> states =
                List.of(
                        new BakeDictionaryCodec.StateEntry(
                                "minecraft:stone",
                                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                                0,
                                0,
                                255,
                                new int[] {1, 1, 1, 1, 1, 1},
                                0,
                                0,
                                0xFF808080,
                                0,
                                -1L,
                                0L));
        List<BakeDictionaryCodec.BiomeColorEntry> biomes =
                List.of(
                        new BakeDictionaryCodec.BiomeColorEntry(
                                "minecraft:plains", 0xFF91BD59, 0xFF77AB2F, 0xFF3F76E4, 0));

        // 1. opticalPolicyHash == 0L must be rejected.
        Path zeroHashDict = tempDir.resolve("zero_hash.bin");
        Files.write(
                zeroHashDict,
                BakeDictionaryCodec.encode(
                        new BakeDictionaryCodec.BakedDictionary(
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                0x1111L,
                                0L,
                                List.of(
                                        VclodCodec.MaterialKey.SENTINEL,
                                        new VclodCodec.MaterialKey(
                                                "minecraft:block/stone",
                                                VclodCodec.MaterialKey.ROLE_TOP)),
                                states,
                                biomes)));
        HeadlessMcaBakerMain.BakeJobConfig zeroHashCfg =
                new HeadlessMcaBakerMain.BakeJobConfig(
                        regionDir,
                        zeroHashDict,
                        inboxDir,
                        null,
                        null,
                        null,
                        0L,
                        1,
                        0,
                        0,
                        64,
                        -1,
                        true,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x1111L);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        HeadlessMcaBakerMain.bakeRegions(
                                zeroHashCfg, BlockCompressors.discoverFast(), () -> false, null));

        // 2. [SENTINEL]-only materialKeys must be rejected.
        Path sentinelOnlyDict = tempDir.resolve("sentinel_only.bin");
        Files.write(
                sentinelOnlyDict,
                BakeDictionaryCodec.encode(
                        new BakeDictionaryCodec.BakedDictionary(
                                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                                0x1111L,
                                0x2222L,
                                List.of(VclodCodec.MaterialKey.SENTINEL),
                                states,
                                biomes)));
        HeadlessMcaBakerMain.BakeJobConfig sentinelCfg =
                new HeadlessMcaBakerMain.BakeJobConfig(
                        regionDir,
                        sentinelOnlyDict,
                        inboxDir,
                        null,
                        null,
                        null,
                        0L,
                        1,
                        0,
                        0,
                        64,
                        -1,
                        true,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x1111L);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        HeadlessMcaBakerMain.bakeRegions(
                                sentinelCfg, BlockCompressors.discoverFast(), () -> false, null));
    }
}
