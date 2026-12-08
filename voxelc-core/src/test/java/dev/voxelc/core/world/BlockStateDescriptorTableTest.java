package dev.voxelc.core.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies FR-2 {@link BlockStateDescriptorTable} flat primitive SoA storage, full 4-bit
 * {@code lightEmission}, {@code MacroMaskRegistry} {@code opaqueRatio}, optical flora/overlay/BE/glass/portal
 * proxies, {@code lodProxyMaterialId}, and O(1) {@code requiresFrapiEmit} routing for P3.5.
 */
final class BlockStateDescriptorTableTest {

    @Test
    void storesFull4BitLightEmissionOpaqueRatioOpticalProxiesAndFrapiGateInFlatPrimitiveSoA() {
        BlockStateDescriptorTable table = new BlockStateDescriptorTable.Builder(16)
                .set(0, BlockStateFlagBit.AIR.mask(), 0, 0, 0.0f, 0, 0, 0, 0.0f, 0.0f)
                .set(1, BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                                | BlockStateFlagBit.BIOME_TINTED.mask()
                                | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                        0, 0, 1.0f, 12, 13, 0xFF79C05A, 0.0f, 0.8f)
                .set(2, BlockStateFlagBit.CUTOUT.mask() | BlockStateFlagBit.SURFACE_FLORA.mask(),
                        0, 3, 0.42f, 25, 0, 0xCCDCBB65, 0.75f, 0.9f)
                .set(3, BlockStateFlagBit.CUTOUT.mask() | BlockStateFlagBit.REQUIRES_FRAPI_EMIT.mask(),
                        14, 2, 0.65f, 30, 0, 0xFFFFD870, 0.5f, 0.25f) // torch / lantern (emission 14)
                .set(4, BlockStateFlagBit.TRANSLUCENT.mask() | BlockStateFlagBit.GLASS_SHELL.mask(),
                        0, 0, 0.15f, 40, 0, 0x40A0D8FF, 0.0f, 0.1f)
                .set(5, BlockStateFlagBit.TRANSLUCENT.mask() | BlockStateFlagBit.PORTAL_EMISSIVE.mask(),
                        11, 0, 0.50f, 41, 0, 0xD08B2BE2, 0.0f, 0.2f)
                .set(6, BlockStateFlagBit.STATIC_BE_PROXY.mask() | BlockStateFlagBit.REQUIRES_FRAPI_EMIT.mask(),
                        4, 1, 0.90f, 42, 0, 0xFFA56E38, 0.875f, 0.6f) // chest / BE >64m proxy
                .build();

        assertEquals(7, table.size());
        assertTrue(table.hasFlag(0, BlockStateFlagBit.AIR));
        assertFalse(table.requiresFrapiEmit(1));

        assertTrue(table.hasFlag(1, BlockStateFlagBit.GRASS_SIDE_OVERLAY));
        assertEquals(12, table.lodProxyMaterialId(1));
        assertEquals(13, table.overlayMaterialId(1));
        assertEquals(1.0f, table.opaqueRatio(1), 1.0f / 255.0f);

        assertTrue(table.hasFlag(2, BlockStateFlagBit.SURFACE_FLORA));
        assertEquals(0.42f, table.opaqueRatio(2), 1.0f / 255.0f);
        assertEquals(0xCCDCBB65, table.proxyArgb(2));
        assertEquals(0xCC / 255.0f, table.floraTopCoverage(2), 1e-4f);
        assertEquals(0.75f, table.floraAvgHeightBlocks(2), 1.0f / 16.0f);

        // Full 4-bit lightEmission (0..15) — fixes legacy >=15 torch omission
        assertEquals(14, table.lightEmission(3));
        assertTrue(table.requiresFrapiEmit(3));
        assertEquals(2, table.lodProfileId(3));

        assertTrue(table.hasFlag(4, BlockStateFlagBit.GLASS_SHELL));
        assertTrue(table.hasFlag(5, BlockStateFlagBit.PORTAL_EMISSIVE));
        assertEquals(11, table.lightEmission(5));
        assertTrue(table.hasFlag(6, BlockStateFlagBit.STATIC_BE_PROXY));
        assertEquals(4, table.lightEmission(6));
        assertTrue(table.requiresFrapiEmit(6));

        // Out-of-bounds stateId returns safe zero/air defaults without throwing
        assertEquals(0, table.flags(999_999));
        assertEquals(0, table.lightEmission(999_999));
        assertFalse(table.requiresFrapiEmit(-1));

        // Verify all BlockStateFlagBit ordinals fit in 32-bit int mask and static trait bits round-trip
        assertTrue(BlockStateFlagBit.values().length <= 32, "BlockStateFlagBit must stay within 32-bit mask");
        int staticTraitsMask = BlockStateFlagBit.BLOCK_ENTITY.mask()
                | BlockStateFlagBit.LIGHT_PERMEABLE.mask()
                | BlockStateFlagBit.FLUID_SOLID_OCCLUDES.mask()
                | BlockStateFlagBit.BLOCKS_MOTION.mask()
                | BlockStateFlagBit.EMISSIVE_RENDERING.mask();
        BlockStateDescriptorTable traitTable = new BlockStateDescriptorTable.Builder(2)
                .set(1, staticTraitsMask, 3, 0, 1.0f, 1, 0, 0xFFFFFFFF, 1.0f, 0.7f)
                .build();
        assertTrue(traitTable.hasFlag(1, BlockStateFlagBit.BLOCK_ENTITY));
        assertTrue(traitTable.hasFlag(1, BlockStateFlagBit.LIGHT_PERMEABLE));
        assertTrue(traitTable.hasFlag(1, BlockStateFlagBit.FLUID_SOLID_OCCLUDES));
        assertTrue(traitTable.hasFlag(1, BlockStateFlagBit.BLOCKS_MOTION));
        assertTrue(traitTable.hasFlag(1, BlockStateFlagBit.EMISSIVE_RENDERING));
        assertEquals(3, traitTable.lightEmission(1));
    }
}
