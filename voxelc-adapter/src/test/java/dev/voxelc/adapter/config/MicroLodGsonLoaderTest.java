package dev.voxelc.adapter.config;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.LodGlobalTuning;
import dev.voxelc.core.lod.LodSlangTableGenerator;
import dev.voxelc.core.lod.ModelPrototype;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for Gson-backed {@link MicroLodGsonLoader}: two-tier loading of V3
 * {@code default.json} + user overrides (including {@code globalTuning}, ordered {@code rules},
 * blacklists, remesh detection, and dynamic {@link CompiledLodTable} generation).
 */
final class MicroLodGsonLoaderTest {

    @Test
    void loadsDefaultSchemaAndAppliesUserGlobalTuningAndRuleOverrides(@TempDir Path tempDir)
            throws Exception {
        MicroLodGsonLoader loader = new MicroLodGsonLoader();
        String baseDefaultJson = MicroLodGsonLoader.readClasspathDefaultJson();
        Path userConfig = tempDir.resolve("voxelc_micro_lod.json");
        Files.writeString(userConfig, """
                {
                  "globalTuning": {
                    "elevGainMin": 0.85,
                    "elevGainMax": 1.45,
                    "foliageHoleBlurNearDist": 45.0,
                    "foliageHoleBlurFarDist": 165.0
                  },
                  "disabledBlocks": ["minecraft:barrier"],
                  "blockOverrides": {
                    "mod:special_fern": "cross_plant"
                  },
                  "rules": [
                    {
                      "name": "crop_grid",
                      "stage1Dist": 38,
                      "farCullDist": 104
                    },
                    {
                      "name": "custom_glow_bloom",
                      "enabled": true,
                      "match": {
                        "blocks": ["mod:glow_bloom"],
                        "renderLayers": ["CUTOUT"]
                      },
                      "actions": ["far_cull"],
                      "farCullDist": 77
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MicroLodGsonLoader.ReloadResult first = loader.reload(List.of(baseDefaultJson), userConfig);
        CompiledLodTable table = first.table();

        assertTrue(first.requiresRemesh(), "Adding blacklist/custom rule must trigger section remesh");
        assertEquals(0.85f, table.globalTuning().elevGainMin(), 1e-5f);
        assertEquals(1.45f, table.globalTuning().elevGainMax(), 1e-5f);
        assertEquals(45.0f, table.globalTuning().foliageHoleBlurNearDist(), 1e-5f);
        assertEquals(165.0f, table.globalTuning().foliageHoleBlurFarDist(), 1e-5f);

        int cropSlot = table.ruleNameToSlot().get("crop_grid");
        assertEquals(38, table.gpuProfiles()[cropSlot].stageDistances() & 0xFF);
        assertEquals(104, (table.gpuProfiles()[cropSlot].stageDistances() >>> 24) & 0xFF);
        assertTrue(table.ruleNameToSlot().containsKey("custom_glow_bloom"));
        int customSlot = table.ruleNameToSlot().get("custom_glow_bloom");
        assertTrue(customSlot >= 1 && customSlot <= 15);
        assertEquals(customSlot, table.resolveSlot(new CompiledLodTable.MatchInput(
                "mod:glow_bloom", Set.of(), ModelPrototype.UNKNOWN, "CUTOUT", false, false, 0)));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED, table.resolveSlot(new CompiledLodTable.MatchInput(
                "minecraft:barrier", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0)));

        // Distance / globalTuning-only edit requires shader overlay change, NOT section remesh!
        String prevDigest = LodSlangTableGenerator.generateOverlay(table).contentDigest();
        Files.writeString(userConfig, """
                {
                  "globalTuning": {
                    "elevGainMin": 0.92,
                    "elevGainMax": 1.45,
                    "foliageHoleBlurNearDist": 45.0,
                    "foliageHoleBlurFarDist": 165.0
                  },
                  "disabledBlocks": ["minecraft:barrier"],
                  "blockOverrides": {
                    "mod:special_fern": "cross_plant"
                  },
                  "rules": [
                    {
                      "name": "crop_grid",
                      "stage1Dist": 46,
                      "farCullDist": 112
                    },
                    {
                      "name": "custom_glow_bloom",
                      "enabled": true,
                      "match": {
                        "blocks": ["mod:glow_bloom"],
                        "renderLayers": ["CUTOUT"]
                      },
                      "actions": ["far_cull"],
                      "farCullDist": 77
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MicroLodGsonLoader.ReloadResult second = loader.reload(List.of(baseDefaultJson), userConfig);
        assertFalse(second.requiresRemesh(),
                "Distance and globalTuning tweaks must only require shader overlay recompile, not remesh");
        assertTrue((second.table().gpuProfiles()[cropSlot].actionFlags() & LodProfileLayout.ACTION_ENABLED) != 0);
        String nextDigest = LodSlangTableGenerator.generateOverlay(second.table()).contentDigest();
        assertNotEquals(prevDigest, nextDigest);
    }
}
