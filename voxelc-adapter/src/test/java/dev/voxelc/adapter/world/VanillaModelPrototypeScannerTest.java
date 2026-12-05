package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.ModelPrototype;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests for {@link VanillaModelPrototypeScanner}: validates lightweight Gson scanning of
 * {@code models/block/*.json} {@code parent} inheritance chains and prototype resolution across
 * vanilla botanical, multiplane, sheet, volumetric, and glass archetypes plus mod inheritance.
 */
final class VanillaModelPrototypeScannerTest {

    @Test
    void resolvesStandardParentInheritanceChainsIncludingMultiHopAndCycles() {
        Map<String, String> modelJsons = Map.ofEntries(
                Map.entry("minecraft:block/dandelion", """
                        {"parent": "minecraft:block/cross", "textures": {"cross": "minecraft:block/dandelion"}}
                        """),
                Map.entry("minecraft:block/fern", """
                        {"parent": "minecraft:block/tinted_cross", "textures": {"cross": "minecraft:block/fern"}}
                        """),
                Map.entry("minecraft:block/wheat_stage7", """
                        {"parent": "minecraft:block/crop", "textures": {"crop": "minecraft:block/wheat_stage7"}}
                        """),
                Map.entry("minecraft:block/fire_floor0", """
                        {"parent": "minecraft:block/template_fire_floor"}
                        """),
                Map.entry("minecraft:block/oak_leaves", """
                        {"parent": "minecraft:block/leaves", "textures": {"all": "minecraft:block/oak_leaves"}}
                        """),
                Map.entry("minecraft:block/leaves", """
                        {"parent": "minecraft:block/cube_all"}
                        """),
                Map.entry("minecraft:block/red_stained_glass", """
                        {"parent": "minecraft:block/cube_all", "textures": {"all": "minecraft:block/red_stained_glass"}}
                        """),
                Map.entry("minecraft:block/cube_all_inner_faces", """
                        {"parent": "minecraft:block/cube_all", "elements": []}
                        """),
                Map.entry("minecraft:block/spawner", """
                        {"parent": "minecraft:block/cube_all_inner_faces"}
                        """),
                Map.entry("minecraft:block/cube_bottom_top_inner_faces", """
                        {"parent": "minecraft:block/cube_bottom_top", "elements": []}
                        """),
                Map.entry("minecraft:block/trial_spawner", """
                        {"parent": "minecraft:block/cube_bottom_top_inner_faces"}
                        """),
                Map.entry("minecraft:block/vine_1", """
                        {"parent": "minecraft:block/vine"}
                        """),
                Map.entry("minecraft:block/rail", """
                        {"parent": "minecraft:block/rail_flat", "textures": {"rail": "minecraft:block/rail"}}
                        """),
                Map.entry("minecraft:block/redstone_dust_side0", """
                        {"parent": "minecraft:block/redstone_dust_side"}
                        """),
                Map.entry("minecraft:block/pointed_dripstone", """
                        {"elements": [{"from": [0.8, 0, 8], "to": [15.2, 16, 8], "rotation": {"origin": [8, 8, 8], "axis": "y", "angle": 45}}]}
                        """),
                Map.entry("minecraft:block/sulfur_spike_up_base", """
                        {"parent": "minecraft:block/pointed_dripstone"}
                        """),
                Map.entry("minecraft:block/bamboo1_age0", """
                        {"elements": [{"from": [7, 0, 7], "to": [9, 16, 9]}]}
                        """),
                Map.entry("mod:block/custom_shrub", """
                        {"parent": "mod:block/shrub_base"}
                        """),
                Map.entry("mod:block/shrub_base", """
                        {"parent": "minecraft:block/tinted_cross"}
                        """),
                Map.entry("mod:block/cycle_a", """
                        {"parent": "mod:block/cycle_b"}
                        """),
                Map.entry("mod:block/cycle_b", """
                        {"parent": "mod:block/cycle_a"}
                        """)
        );

        VanillaModelPrototypeScanner scanner = VanillaModelPrototypeScanner.fromModelJsons(modelJsons);

        assertEquals(ModelPrototype.CROSS, scanner.resolveModelPrototype("minecraft:block/dandelion"));
        assertEquals(ModelPrototype.CROSS, scanner.resolveModelPrototype("minecraft:block/fern"));
        assertEquals(ModelPrototype.CROP_GRID, scanner.resolveModelPrototype("minecraft:block/wheat_stage7"));
        assertEquals(ModelPrototype.FIRE_MULTIPLANE, scanner.resolveModelPrototype("minecraft:block/fire_floor0"));
        assertEquals(ModelPrototype.CUBE_VOLUMETRIC, scanner.resolveModelPrototype("minecraft:block/oak_leaves"));
        assertEquals(ModelPrototype.CUBE_GLASS, scanner.resolveModelPrototype("minecraft:block/red_stained_glass"));
        assertEquals(ModelPrototype.UNKNOWN, scanner.resolveModelPrototype("minecraft:block/spawner"));
        assertEquals(ModelPrototype.UNKNOWN, scanner.resolveModelPrototype("minecraft:block/trial_spawner"));
        assertEquals(ModelPrototype.FLAT_SHEET, scanner.resolveModelPrototype("minecraft:block/vine_1"));
        assertEquals(ModelPrototype.FLAT_SHEET, scanner.resolveModelPrototype("minecraft:block/rail"));
        assertEquals(ModelPrototype.FLAT_SHEET, scanner.resolveModelPrototype("minecraft:block/redstone_dust_side0"));
        assertEquals(ModelPrototype.CROSS, scanner.resolveModelPrototype("minecraft:block/pointed_dripstone"));
        assertEquals(ModelPrototype.CROSS, scanner.resolveModelPrototype("minecraft:block/sulfur_spike_up_base"));
        assertEquals(ModelPrototype.FLAT_SHEET, scanner.resolveModelPrototype("minecraft:block/bamboo1_age0"));
        assertEquals(ModelPrototype.CROSS, scanner.resolveModelPrototype("mod:block/custom_shrub"));
        assertEquals(ModelPrototype.UNKNOWN, scanner.resolveModelPrototype("mod:block/cycle_a"));
        assertEquals(ModelPrototype.UNKNOWN, scanner.resolveModelPrototype("mod:block/missing"));
    }
}
