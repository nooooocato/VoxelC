package dev.voxelc.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 unit tests for {@link ConfigKey} horizon/policy keys, {@link ReloadImpact#POLICY},
 * {@link ConfigTable#diffImpact(ConfigTable)}, and the {@code COUNT = 64} bitmask wrap fix.
 */
final class ConfigTableTest {

    @Test
    void horizonAndPolicyKeysHaveExpectedBoundsDefaultsAndPolicyImpact() {
        assertEquals(256, ConfigKey.HORIZON_MAX_DISTANCE.defaultInt());
        assertEquals(2, ConfigKey.HORIZON_MAX_DISTANCE.minBits());
        assertEquals(2048, ConfigKey.HORIZON_MAX_DISTANCE.maxBits());
        assertEquals(ReloadImpact.POLICY, ConfigKey.HORIZON_MAX_DISTANCE.impact());
        assertEquals(ReloadImpact.POLICY, ConfigKey.LOD_PRESET.impact());
        assertEquals(ReloadImpact.POLICY, ConfigKey.HORIZON_BACKEND_MODE.impact());

        assertEquals(24, ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS.defaultInt());
        assertEquals(0, ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS.minBits());
        assertEquals(128, ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS.maxBits());
        assertEquals(ReloadImpact.POLICY, ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS.impact());
        assertTrue(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS.isSessionMutable());

        assertEquals(ConfigKey.Kind.INT, ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.kind());
        assertEquals("lodFine1mDiskCapMib", ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.apiKey());
        assertEquals("lod.fine1mDiskCapMib", ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.jsonPath());
        assertEquals(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, ConfigKey.byApiKey("lodFine1mDiskCapMib"));
        assertEquals(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, ConfigKey.byJsonPath("lod.fine1mDiskCapMib"));
        assertEquals(1024, ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.defaultInt());
        assertEquals(128, ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.minBits());
        assertEquals(4096, ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.maxBits());
        assertEquals(ReloadImpact.POLICY, ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.impact());
        assertTrue(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.isSessionMutable());
        assertTrue(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB.isPersistable());

        ConfigTable base = ConfigTable.defaults();
        ConfigTable edited = base.copy();
        assertEquals(256, edited.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(24, edited.getInt(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS));
        assertEquals(1024, edited.getInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB));
        assertEquals(128, edited.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));

        edited.setInt(ConfigKey.HORIZON_MAX_DISTANCE, 512, ConfigKey.LAYER_SESSION);
        assertEquals(ReloadImpact.POLICY, base.diffImpact(edited));
        assertEquals(128, edited.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE),
                "Changing HORIZON_MAX_DISTANCE must leave MAX_FRUSTUM_DISTANCE independent");

        edited.setInt(ConfigKey.LOD_PRESET, 3, ConfigKey.LAYER_SESSION);
        edited.setInt(ConfigKey.HORIZON_BACKEND_MODE, 2, ConfigKey.LAYER_SESSION);
        assertEquals(ReloadImpact.POLICY, base.diffImpact(edited));

        // Higher severity impacts dominate POLICY
        edited.setFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS, -0.5f, ConfigKey.LAYER_SESSION);
        assertEquals(ReloadImpact.SAMPLER, base.diffImpact(edited));

        assertThrows(IllegalArgumentException.class,
                () -> edited.setInt(ConfigKey.HORIZON_MAX_DISTANCE, 1, ConfigKey.LAYER_SESSION));
        assertThrows(IllegalArgumentException.class,
                () -> edited.setInt(ConfigKey.HORIZON_MAX_DISTANCE, 2049, ConfigKey.LAYER_SESSION));
        edited.setInt(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS, 0, ConfigKey.LAYER_SESSION);
        assertEquals(0, edited.getInt(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS));
        edited.setInt(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS, 128, ConfigKey.LAYER_SESSION);
        assertEquals(128, edited.getInt(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS));
        assertThrows(IllegalArgumentException.class,
                () -> edited.setInt(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS, -1, ConfigKey.LAYER_SESSION));
        assertThrows(IllegalArgumentException.class,
                () -> edited.setInt(ConfigKey.HORIZON_PREFETCH_LOOKAHEAD_CHUNKS, 129, ConfigKey.LAYER_SESSION));

        ConfigTable capEdited = base.copy();
        capEdited.setInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, 128, ConfigKey.LAYER_SESSION);
        assertEquals(128, capEdited.getInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB));
        assertEquals(ReloadImpact.POLICY, base.diffImpact(capEdited));
        capEdited.setInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, 4096, ConfigKey.LAYER_SESSION);
        assertEquals(4096, capEdited.getInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB));
        assertThrows(IllegalArgumentException.class,
                () -> capEdited.setInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, 127, ConfigKey.LAYER_SESSION));
        assertThrows(IllegalArgumentException.class,
                () -> capEdited.setInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, 4097, ConfigKey.LAYER_SESSION));
    }

    @Test
    void allKeysMaskAndStartupOnlyMaskNeverWrapAtCount64() {
        assertEquals(0L, ConfigKey.allKeysMask(0));
        assertEquals(0xFFFF_FFFF_FFFF_FFFFL, ConfigKey.allKeysMask(64));
        assertEquals((1L << 27) - 1L, ConfigKey.allKeysMask(27));
        assertEquals(ConfigKey.allKeysMask(ConfigKey.COUNT), ConfigKey.ALL_KEYS_MASK);
        assertEquals(ConfigKey.ALL_KEYS_MASK, ConfigTable.defaults().presentMask());
        assertNotEquals(0L, ConfigKey.STARTUP_ONLY_MASK);
        assertTrue((ConfigKey.STARTUP_ONLY_MASK & ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.bit()) != 0L);
        assertEquals(0L, ConfigKey.STARTUP_ONLY_MASK & ConfigKey.SESSION_WRITABLE_MASK);
    }
}
