package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link MicroLodConfig}, {@link MicroLodProfile}, and {@link MicroLodConfigParser}:
 * built-in defaults, two-tier JSON overlay merging, block/tag blacklists, overrides, and GPU compilation.
 */
final class MicroLodConfigTest {

    @Test
    void defaultsCompileValidGpuTableAndResolveAutoProfileWhenNotBlacklisted() {
        MicroLodConfig defaults = MicroLodConfig.defaults();
        LodProfileLayout.LodProfileGpu[] table = defaults.compileGpuTable();
        assertEquals(LodProfileLayout.MAX_PROFILES, table.length);
        assertEquals(0, table[GeneralQuadLayout.CUTOUT_LOD_PROTECTED].actionFlags());
        assertTrue((table[GeneralQuadLayout.LOD_PROFILE_CROP_GRID].actionFlags()
                & LodProfileLayout.ACTION_PLANE_COLLAPSE) != 0);
        assertEquals(GeneralQuadLayout.LOD_PROFILE_CROP_GRID,
                defaults.resolveProfileId("minecraft:wheat", Set.of("#minecraft:crops"),
                        GeneralQuadLayout.LOD_PROFILE_CROP_GRID));
    }

    @Test
    void parsesTwoTierJsonOverlayWithGlobalAndPerProfileBlacklistsAndOverrides() {
        String resourcePackJson = """
                {
                  "disabledBlocks": ["minecraft:barrier"],
                  "blockOverrides": {
                    "mod:custom_fern": "cross_plant",
                    "#mod:hanging_curtains": "chain_1d"
                  },
                  "profiles": {
                    "crop_grid": {
                      "stage1Dist": 30,
                      "stage2Dist": 55,
                      "farCullDist": 95,
                      "excludeBlocks": ["minecraft:nether_wart"]
                    },
                    "stained_glass_outer": {
                      "solidifyDist": 120,
                      "subpixelMaxPx": 6
                    }
                  }
                }
                """;
        String userOverrideJson = """
                {
                  "disabledBlocks": ["#minecraft:shulker_boxes", "minecraft:tinted_glass"],
                  "blockOverrides": {
                    "mod:custom_fern": "protected"
                  },
                  "profiles": {
                    "crop_grid": {
                      "stage1Dist": 40,
                      "excludeBlocks": ["minecraft:pitcher_crop"]
                    },
                    "chain_1d": {
                      "enabled": false
                    }
                  }
                }
                """;

        MicroLodConfig merged = MicroLodConfig.defaults()
                .merge(MicroLodConfigParser.parseOverlay(resourcePackJson))
                .merge(MicroLodConfigParser.parseOverlay(userOverrideJson));

        // 1. Global blacklist (exact ID & #tag) beats everything -> PROTECTED (0)
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:barrier", Set.of(), GeneralQuadLayout.CUTOUT_LOD_SHELL_0));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:tinted_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:blue_shulker_box", Set.of("#minecraft:shulker_boxes"),
                        GeneralQuadLayout.CUTOUT_LOD_SHELL_0));

        // 2. User override beats resource-pack override
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("mod:custom_fern", Set.of(), GeneralQuadLayout.CUTOUT_LOD_CLUTTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE,
                merged.resolveProfileId("mod:silk_drape", Set.of("#mod:hanging_curtains"),
                        GeneralQuadLayout.CUTOUT_LOD_OVERLAY));

        // 3. Per-profile excludeBlocks (merged from both tiers) falls back to PROTECTED (0)
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:nether_wart", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_CROP_GRID));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:pitcher_crop", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_CROP_GRID));
        assertEquals(GeneralQuadLayout.LOD_PROFILE_CROP_GRID,
                merged.resolveProfileId("minecraft:wheat", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_CROP_GRID));

        // 4. GPU table reflects user distance override (40), preserved base fields (55, 95), and disabled chain_1d
        LodProfileLayout.LodProfileGpu[] table = merged.compileGpuTable();
        LodProfileLayout.LodProfileGpu cropGpu = table[GeneralQuadLayout.LOD_PROFILE_CROP_GRID];
        assertEquals(40, cropGpu.stageDistances() & 0xFF);
        assertEquals(55, (cropGpu.stageDistances() >>> 8) & 0xFF);
        assertEquals(95, (cropGpu.stageDistances() >>> 24) & 0xFF);
        assertEquals(0, table[GeneralQuadLayout.CUTOUT_LOD_VINE].actionFlags() & LodProfileLayout.ACTION_ENABLED);

        // 5. Distance-only edit does NOT require remesh; blacklist edit DOES require remesh
        MicroLodConfig distOnlyEdit = merged.merge(MicroLodConfigParser.parseOverlay("""
                {"profiles": {"crop_grid": {"stage1Dist": 45}}}
                """));
        assertFalse(merged.requiresRemeshComparedTo(distOnlyEdit));

        MicroLodConfig blacklistEdit = merged.merge(MicroLodConfigParser.parseOverlay("""
                {"disabledBlocks": ["minecraft:oak_leaves"]}
                """));
        assertTrue(merged.requiresRemeshComparedTo(blacklistEdit));
    }
}
