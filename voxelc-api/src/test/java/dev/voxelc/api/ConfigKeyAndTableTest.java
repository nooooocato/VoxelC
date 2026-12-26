package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Unit tests for pure-JDK {@link ReloadImpact}, {@link ConfigKey}, and {@link ConfigTable}. */
final class ConfigKeyAndTableTest {

    @Test
    void configKeyCatalogIsClosedBoundedUniqueAndRestrictsPackLayerToThreeKeys() {
        assertTrue(ConfigKey.COUNT <= Long.SIZE, "ConfigKey must fit in 64-bit masks");
        assertNull(ConfigKey.byApiKey("texLodScale"), "Duplicate texLodScale must not exist");

        Set<String> apiKeys = new HashSet<>();
        Set<String> jsonPaths = new HashSet<>();
        Set<ConfigKey> packWritable = new HashSet<>();
        for (ConfigKey key : ConfigKey.values()) {
            assertTrue(apiKeys.add(key.apiKey()), "Duplicate apiKey: " + key.apiKey());
            assertSame(key, ConfigKey.byApiKey(key.apiKey()));
            if (key.jsonPath() != null) {
                assertTrue(jsonPaths.add(key.jsonPath()), "Duplicate jsonPath: " + key.jsonPath());
                assertSame(key, ConfigKey.byJsonPath(key.jsonPath()));
            }
            if (key.isAllowedInLayer(ConfigKey.LAYER_PACK)) {
                packWritable.add(key);
            }
        }

        assertEquals(
                Set.of(
                        ConfigKey.SAMPLER_MIP_LOD_BIAS,
                        ConfigKey.MICRO_LOD_SCALE,
                        ConfigKey.CLIPMAP_LOD_SCALE),
                packWritable,
                "PACK layer must strictly permit only the 3 optical art multipliers");
        assertEquals(
                ConfigKey.SAMPLER_MIP_LOD_BIAS.bit()
                        | ConfigKey.MICRO_LOD_SCALE.bit()
                        | ConfigKey.CLIPMAP_LOD_SCALE.bit(),
                ConfigKey.PACK_WRITABLE_MASK);

        // Debug/session-only keys must never persist to client.json
        assertNull(ConfigKey.VIEW_MODE.jsonPath());
        assertNull(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS.jsonPath());
        assertNull(ConfigKey.DETAILED_F3_MODE.jsonPath());
        assertFalse(ConfigKey.VIEW_MODE.isPersistable());
        assertTrue(ConfigKey.VIEW_MODE.isSessionMutable());

        // Startup-only keys must reject SESSION mutations
        assertTrue(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.isStartupOnly());
        assertTrue(ConfigKey.MAX_RESIDENT_SECTIONS.isStartupOnly());
        assertTrue(ConfigKey.MESHER_THREADS.isStartupOnly());
        assertFalse(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.isSessionMutable());
    }

    @Test
    void configTableCanonicalizesNegativeZeroEnforcesBoundsAndComputesBitwiseDiffImpact() {
        ConfigTable base = ConfigTable.defaults();
        ConfigTable edited = base.copy();

        // Canonicalize -0.0f -> +0.0f so bitwise equality & diffImpact never trigger false reloads
        edited.setFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS, -0.0f, ConfigKey.LAYER_SESSION);
        assertEquals(Float.floatToRawIntBits(0.0f), edited.rawBits(ConfigKey.SAMPLER_MIP_LOD_BIAS));
        assertEquals(ReloadImpact.NONE, base.diffImpact(edited));

        // Sampler change triggers SAMPLER impact (never ARENA/REMESH)
        edited.setFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS, -0.5f, ConfigKey.LAYER_SESSION);
        assertEquals(ReloadImpact.SAMPLER, base.diffImpact(edited));
        assertEquals(-0.5f, edited.getFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS));
        assertEquals(ConfigKey.LAYER_SESSION, edited.sourceLayer(ConfigKey.SAMPLER_MIP_LOD_BIAS));

        // Arena key dominates over SAMPLER
        edited.setInt(ConfigKey.MAX_RESIDENT_SECTIONS, 8_192, ConfigKey.LAYER_USER);
        assertEquals(ReloadImpact.ARENA, base.diffImpact(edited));

        // Bounds and minExclusive checks
        assertThrows(
                IllegalArgumentException.class,
                () -> edited.setFloat(ConfigKey.NEAR_EPSILON, 0.001f, ConfigKey.LAYER_SESSION));
        assertThrows(
                IllegalArgumentException.class,
                () -> edited.setFloat(ConfigKey.NEAR_EPSILON, Float.NaN, ConfigKey.LAYER_SESSION));
        assertThrows(
                IllegalArgumentException.class,
                () -> edited.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 512, ConfigKey.LAYER_SESSION));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        edited.setInt(
                                ConfigKey.QUAD_ARENA_CAPACITY_SLOTS,
                                1024,
                                ConfigKey.LAYER_SESSION));

        // Atomic raw patch rejects invalid entries without mutating existing state
        ConfigTable target = ConfigTable.defaults();
        int[] badPatch = target.snapshotRawBits();
        badPatch[ConfigKey.MAX_FRUSTUM_DISTANCE.ordinal()] = 64;
        badPatch[ConfigKey.NEAR_EPSILON.ordinal()] = Float.floatToRawIntBits(0.001f);
        long patchMask = ConfigKey.MAX_FRUSTUM_DISTANCE.bit() | ConfigKey.NEAR_EPSILON.bit();
        assertThrows(
                IllegalArgumentException.class,
                () -> target.applyRawPatch(badPatch, patchMask, ConfigKey.LAYER_SESSION));
        assertEquals(
                ConfigKey.MAX_FRUSTUM_DISTANCE.defaultInt(),
                target.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));

        // Vanilla suppression semantics
        target.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        assertTrue(target.isVanillaSuppressionEffective());
        target.setViewMode(DebugViewMode.WIREFRAME, ConfigKey.LAYER_SESSION);
        assertFalse(target.isVanillaSuppressionEffective());
        target.setBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS, true, ConfigKey.LAYER_SESSION);
        assertTrue(target.isVanillaSuppressionEffective());
    }
}
