package dev.voxelc.adapter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.lod.CompiledLodPolicyTable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link GsonConfigStore}: deepMerge, pack lod.json restriction, sparse nested
 * persistence, malformed client.json .bak guard, one-time VoxelCoptions.txt migration, and JVM
 * props.
 */
final class GsonConfigStoreTest {

    @Test
    void deepMergeAndPackLodLayerAcceptOnlyThreeOpticalMultipliers() {
        JsonObject base =
                JsonParser.parseString(
                                """
                                {
                                  "sampler": { "mipLodBias": -0.25, "maxAnisotropy": 16 },
                                  "microLod": { "scale": 1.2 },
                                  "threading": { "mesherThreads": 32 },
                                  "arena": { "quadCapacitySlots": 9999999 }
                                }
                                """)
                        .getAsJsonObject();
        JsonObject overlay =
                JsonParser.parseString(
                                """
                                {
                                  "sampler": { "mipLodBias": -0.75 },
                                  "clipmapLod": { "scale": 1.5 }
                                }
                                """)
                        .getAsJsonObject();

        JsonObject merged = GsonConfigStore.deepMerge(base, overlay);
        assertEquals(-0.75f, merged.getAsJsonObject("sampler").get("mipLodBias").getAsFloat());
        assertEquals(1.2f, merged.getAsJsonObject("microLod").get("scale").getAsFloat());
        assertEquals(1.5f, merged.getAsJsonObject("clipmapLod").get("scale").getAsFloat());

        ConfigTable packLayer =
                GsonConfigStore.loadPackLodLayer(List.of(base.toString(), overlay.toString()));
        assertTrue(packLayer.isPresent(ConfigKey.SAMPLER_MIP_LOD_BIAS));
        assertTrue(packLayer.isPresent(ConfigKey.MICRO_LOD_SCALE));
        assertTrue(packLayer.isPresent(ConfigKey.CLIPMAP_LOD_SCALE));
        assertEquals(-0.75f, packLayer.getFloat(ConfigKey.SAMPLER_MIP_LOD_BIAS));
        assertEquals(1.2f, packLayer.getFloat(ConfigKey.MICRO_LOD_SCALE));
        assertEquals(1.5f, packLayer.getFloat(ConfigKey.CLIPMAP_LOD_SCALE));

        // Resource pack must NEVER hijack anisotropy, thread counts, or arena capacities
        assertFalse(packLayer.isPresent(ConfigKey.SAMPLER_MAX_ANISOTROPY));
        assertFalse(packLayer.isPresent(ConfigKey.MESHER_THREADS));
        assertFalse(packLayer.isPresent(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS));
    }

    @Test
    void sparseClientJsonRoundTripNeverPersistsDebugKeysAndBacksUpCorruptFile(@TempDir Path tmp)
            throws Exception {
        Path clientJson = tmp.resolve("config/voxelc/client.json");
        ConfigTable user = ConfigTable.emptyLayer();
        user.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 72, ConfigKey.LAYER_USER);
        user.setFloat(ConfigKey.QUALITY_ERROR_PX, 2.0f, ConfigKey.LAYER_USER);
        user.setViewMode(DebugViewMode.WIREFRAME, ConfigKey.LAYER_SESSION);
        user.setBool(ConfigKey.DETAILED_F3_MODE, true, ConfigKey.LAYER_SESSION);

        GsonConfigStore.saveUserLayer(clientJson, user);
        String saved = Files.readString(clientJson, StandardCharsets.UTF_8);
        assertFalse(saved.contains("viewMode"), "Debug keys must never persist to client.json");
        assertFalse(
                saved.contains("detailedF3Mode"), "Debug keys must never persist to client.json");

        ConfigTable reloaded = GsonConfigStore.loadFileLayer(clientJson, ConfigKey.LAYER_USER);
        assertTrue(reloaded.isPresent(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(72, reloaded.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(2.0f, reloaded.getFloat(ConfigKey.QUALITY_ERROR_PX));
        assertFalse(reloaded.isPresent(ConfigKey.VIEW_MODE));

        // Corrupt JSON must be copied to client.json.bak without wiping client.json
        String corruptText = "{ not valid json !!!";
        Files.writeString(clientJson, corruptText, StandardCharsets.UTF_8);
        ConfigTable afterCorrupt = GsonConfigStore.loadFileLayer(clientJson, ConfigKey.LAYER_USER);
        assertEquals(0L, afterCorrupt.presentMask());
        Path backup = clientJson.resolveSibling("client.json.bak");
        assertTrue(Files.isRegularFile(backup), "Corrupt client.json must be backed up to .bak");
        assertEquals(corruptText, Files.readString(backup, StandardCharsets.UTF_8));
        assertEquals(corruptText, Files.readString(clientJson, StandardCharsets.UTF_8));
    }

    @Test
    void migratesLegacyVoxelCOptionsTxtOnceAndLoadsJvmLayer(@TempDir Path gameDir)
            throws Exception {
        Path legacy = gameDir.resolve("VoxelCoptions.txt");
        Files.writeString(
                legacy,
                """
                # Legacy VoxelCoptions.txt
                mesherThreads:5
                maxQueuedSections=2048
                textureEncodeThreads:4
                enableStreamingTextureCompile:false
                """,
                StandardCharsets.UTF_8);

        Path clientJson = gameDir.resolve("config/voxelc/client.json");
        assertTrue(GsonConfigStore.migrateLegacyVoxelCOptionsIfPresent(gameDir, clientJson));
        assertTrue(Files.isRegularFile(clientJson));
        // Second call is a no-op once client.json exists
        assertFalse(GsonConfigStore.migrateLegacyVoxelCOptionsIfPresent(gameDir, clientJson));

        ConfigTable migrated = GsonConfigStore.loadFileLayer(clientJson, ConfigKey.LAYER_USER);
        assertEquals(5, migrated.getInt(ConfigKey.MESHER_THREADS));
        assertEquals(2048, migrated.getInt(ConfigKey.MAX_QUEUED_SECTIONS));
        assertEquals(4, migrated.getInt(ConfigKey.TEXTURE_ENCODE_THREADS));
        assertFalse(migrated.getBool(ConfigKey.ENABLE_STREAMING_TEXTURE_COMPILE));

        Map<String, String> props =
                Map.of(
                        "voxelc.mesher.threads", "6",
                        "voxelc.texture.encode.threads", "2",
                        "voxelc.texture.streaming", "true");
        ConfigTable jvmLayer = GsonConfigStore.loadJvmLayer(props::get);
        assertEquals(6, jvmLayer.getInt(ConfigKey.MESHER_THREADS));
        assertEquals(2, jvmLayer.getInt(ConfigKey.TEXTURE_ENCODE_THREADS));
        assertTrue(jvmLayer.getBool(ConfigKey.ENABLE_STREAMING_TEXTURE_COMPILE));
    }

    @Test
    void coldReloadsLodPolicyJsonEnforcesK3bClampingAndBacksUpCorruptPolicyFile(@TempDir Path tmp)
            throws Exception {
        Path policyPath = tmp.resolve(GsonConfigStore.POLICY_RELATIVE_PATH);
        Files.createDirectories(policyPath.getParent());
        Files.writeString(
                policyPath,
                """
                {
                  "solidifyDistMeters": 60.0,
                  "innerCullDistMeters": 44.0,
                  "liveLod0MaxRadiusChunks": 32,
                  "allowNetherHeightfield": true,
                  "disableWatertight": true,
                  "tiers": [
                    { "lod": 1, "activeInRuntime": true, "cellShift": 1, "nodeShift": 0, "maxRadiusBlocks": 512.0, "representation": "BAKED_VOXEL" },
                    { "lod": 5, "activeInRuntime": true, "cellShift": 4, "nodeShift": 2, "maxRadiusBlocks": 2048.0, "representation": "FAR_HEIGHTFIELD" }
                  ]
                }
                """,
                StandardCharsets.UTF_8);

        var compiled = GsonConfigStore.loadLodPolicy(policyPath, 16, true);
        assertTrue(compiled.hadRejections());
        assertEquals(
                44.0f,
                compiled.table().solidifyDistMeters(),
                "K3b clamps solidifyDist <= innerCullDist");
        assertEquals(
                16, compiled.table().liveLod0MaxRadiusChunks(), "Clamps LIVE_HYBRID <= Vanilla RD");
        assertFalse(compiled.table().netherHeightfieldEnabled());
        assertTrue(compiled.table().watertightEnforced());
        assertFalse(compiled.table().isActive(5), "Nether heightfield tier must be deactivated");

        String corrupt = "{ bad policy json";
        Files.writeString(policyPath, corrupt, StandardCharsets.UTF_8);
        var fallback = GsonConfigStore.loadLodPolicy(policyPath, 12, false);
        assertEquals(
                CompiledLodPolicyTable.DEFAULT_SOLIDIFY_DIST_METERS,
                fallback.table().solidifyDistMeters());
        assertTrue(Files.isRegularFile(policyPath.resolveSibling("lod_policy.json.bak")));
    }
}
