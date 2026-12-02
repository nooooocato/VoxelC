package dev.voxelc.adapter.config;

import dev.voxelc.core.layout.GeneralQuadLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for two-tier {@link MicroLodConfigLoader} (resource-pack base presets +
 * highest-priority {@code config/voxelc_micro_lod.json} user override + remesh detection).
 */
final class MicroLodConfigLoaderTest {

    @Test
    void mergesResourcePackBaseWithUserConfigOverrideAndDetectsRemeshNeed(@TempDir Path tempDir)
            throws Exception {
        MicroLodConfigLoader loader = new MicroLodConfigLoader();
        String packJson = """
                {
                  "disabledBlocks": ["minecraft:barrier"],
                  "profiles": {
                    "crop_grid": { "stage1Dist": 32, "stage2Dist": 60 }
                  }
                }
                """;
        Path userFile = tempDir.resolve("voxelc_micro_lod.json");
        Files.writeString(userFile, """
                {
                  "disabledBlocks": ["minecraft:tinted_glass"],
                  "profiles": {
                    "crop_grid": { "stage1Dist": 44 }
                  }
                }
                """, StandardCharsets.UTF_8);

        MicroLodConfigLoader.ReloadResult first = loader.reload(List.of(packJson), userFile);
        assertTrue(first.requiresRemesh(), "Adding blacklists must require section remesh");
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                first.config().resolveProfileId("minecraft:tinted_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
        assertEquals(44, loader.activeGpuTable()[GeneralQuadLayout.LOD_PROFILE_CROP_GRID].stageDistances() & 0xFF);
        assertEquals(60, (loader.activeGpuTable()[GeneralQuadLayout.LOD_PROFILE_CROP_GRID].stageDistances() >>> 8) & 0xFF);

        // Distance-only change in user config must NOT require remesh (zero-remesh GPU table update).
        Files.writeString(userFile, """
                {
                  "disabledBlocks": ["minecraft:tinted_glass"],
                  "profiles": {
                    "crop_grid": { "stage1Dist": 50 }
                  }
                }
                """, StandardCharsets.UTF_8);
        MicroLodConfigLoader.ReloadResult second = loader.reload(List.of(packJson), userFile);
        assertFalse(second.requiresRemesh(), "Pure distance tuning must not trigger section remesh");
        assertEquals(50, loader.activeGpuTable()[GeneralQuadLayout.LOD_PROFILE_CROP_GRID].stageDistances() & 0xFF);
    }
}
