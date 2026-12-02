package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link MicroLodConfig} and {@link MicroLodProfile}:
 * built-in defaults, overlay merging, blacklists, overrides, and GPU table compilation.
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
    void mergesProgrammaticOverlaysWithBlacklistsOverridesAndRemeshDetection() {
        MicroLodConfig.Overlay resourcePackOverlay = new MicroLodConfig.Overlay(
                Map.of(
                        "crop_grid", patch(null, 30, 55, 95, null, null, Set.of("minecraft:nether_wart")),
                        "stained_glass_outer", patch(null, null, null, null, 120, 6, Set.of())
                ),
                Set.of("minecraft:barrier"),
                Map.of(
                        "mod:custom_fern", "cross_plant",
                        "#mod:hanging_curtains", "chain_1d"
                )
        );
        MicroLodConfig.Overlay userOverrideOverlay = new MicroLodConfig.Overlay(
                Map.of(
                        "crop_grid", patch(null, 40, null, null, null, null, Set.of("minecraft:pitcher_crop")),
                        "chain_1d", patch(false, null, null, null, null, null, Set.of())
                ),
                Set.of("#minecraft:shulker_boxes", "minecraft:tinted_glass"),
                Map.of("mod:custom_fern", "protected")
        );

        MicroLodConfig merged = MicroLodConfig.defaults()
                .merge(resourcePackOverlay)
                .merge(userOverrideOverlay);

        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:barrier", Set.of(), GeneralQuadLayout.CUTOUT_LOD_SHELL_0));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:tinted_glass", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:blue_shulker_box", Set.of("#minecraft:shulker_boxes"),
                        GeneralQuadLayout.CUTOUT_LOD_SHELL_0));

        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("mod:custom_fern", Set.of(), GeneralQuadLayout.CUTOUT_LOD_CLUTTER));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_VINE,
                merged.resolveProfileId("mod:silk_drape", Set.of("#mod:hanging_curtains"),
                        GeneralQuadLayout.CUTOUT_LOD_OVERLAY));

        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:nether_wart", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_CROP_GRID));
        assertEquals(GeneralQuadLayout.CUTOUT_LOD_PROTECTED,
                merged.resolveProfileId("minecraft:pitcher_crop", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_CROP_GRID));
        assertEquals(GeneralQuadLayout.LOD_PROFILE_CROP_GRID,
                merged.resolveProfileId("minecraft:wheat", Set.of(),
                        GeneralQuadLayout.LOD_PROFILE_CROP_GRID));

        LodProfileLayout.LodProfileGpu[] table = merged.compileGpuTable();
        LodProfileLayout.LodProfileGpu cropGpu = table[GeneralQuadLayout.LOD_PROFILE_CROP_GRID];
        assertEquals(40, cropGpu.stageDistances() & 0xFF);
        assertEquals(55, (cropGpu.stageDistances() >>> 8) & 0xFF);
        assertEquals(95, (cropGpu.stageDistances() >>> 24) & 0xFF);
        assertEquals(0, table[GeneralQuadLayout.CUTOUT_LOD_VINE].actionFlags() & LodProfileLayout.ACTION_ENABLED);

        MicroLodConfig distOnlyEdit = merged.merge(new MicroLodConfig.Overlay(
                Map.of("crop_grid", patch(null, 45, null, null, null, null, Set.of())),
                Set.of(),
                Map.of()
        ));
        assertFalse(merged.requiresRemeshComparedTo(distOnlyEdit));

        MicroLodConfig blacklistEdit = merged.merge(new MicroLodConfig.Overlay(
                Map.of(),
                Set.of("minecraft:oak_leaves"),
                Map.of()
        ));
        assertTrue(merged.requiresRemeshComparedTo(blacklistEdit));
    }

    private static MicroLodProfile.Patch patch(
            Boolean enabled,
            Integer stage1Dist,
            Integer stage2Dist,
            Integer farCullDist,
            Integer solidifyDist,
            Integer subpixelMaxPx,
            Set<String> excludeBlocks
    ) {
        return new MicroLodProfile.Patch(
                null, enabled, null, stage1Dist, stage2Dist, null, farCullDist,
                solidifyDist, subpixelMaxPx, null, null, null, null, null, excludeBlocks);
    }
}
