package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.MaterialEntryLayout;
import java.util.List;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Unit tests for {@link BlockMaterialRegistry} dual-layer face tint detection and primary quad selection.
 */
final class BlockMaterialRegistryTest {

    private static BakedQuad makeQuad(int tintIndex) {
        BakedQuad.MaterialInfo info = new BakedQuad.MaterialInfo(
                null, null, null, null, null, tintIndex, null, 0);
        return new BakedQuad(
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0),
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                0L, 0L, 0L, 0L,
                Direction.NORTH,
                info);
    }

    private static BlockStateModelPart partWithQuads(Direction dir, List<BakedQuad> quads) {
        return new BlockStateModelPart() {
            @Override
            public List<BakedQuad> getQuads(Direction d) {
                return d == dir ? quads : List.of();
            }

            @Override
            public boolean useAmbientOcclusion() {
                return true;
            }

            @Override
            public Material.Baked particleMaterial() {
                return null;
            }

            @Override
            public int materialFlags() {
                return 0;
            }
        };
    }

    @Test
    void detectFaceTintSelectsGrassSideWhenUntintedPrecedesTinted() {
        BakedQuad dirtQuad = makeQuad(-1);
        BakedQuad overlayQuad = makeQuad(0);
        List<BlockStateModelPart> parts = List.of(partWithQuads(Direction.NORTH, List.of(dirtQuad, overlayQuad)));

        BlockMaterialRegistry.DetectedFaceTint detected =
                BlockMaterialRegistry.detectFaceTint(parts, Direction.NORTH, _ -> true);

        assertEquals(MaterialEntryLayout.TINT_GRASS_SIDE, detected.tintType());
        assertEquals(0, detected.tintIndex());
    }

    @Test
    void detectFaceTintSelectsGrassSideWhenTintedPrecedesUntinted() {
        BakedQuad overlayQuad = makeQuad(0);
        BakedQuad dirtQuad = makeQuad(-1);
        List<BlockStateModelPart> parts = List.of(partWithQuads(Direction.NORTH, List.of(overlayQuad, dirtQuad)));

        BlockMaterialRegistry.DetectedFaceTint detected =
                BlockMaterialRegistry.detectFaceTint(parts, Direction.NORTH, _ -> true);

        assertEquals(MaterialEntryLayout.TINT_GRASS_SIDE, detected.tintType());
        assertEquals(0, detected.tintIndex());
    }

    @Test
    void detectFaceTintSelectsSingleLayerGrassWhenAllQuadsAreTinted() {
        BakedQuad grassTop = makeQuad(0);
        List<BlockStateModelPart> parts = List.of(partWithQuads(Direction.UP, List.of(grassTop)));

        BlockMaterialRegistry.DetectedFaceTint detected =
                BlockMaterialRegistry.detectFaceTint(parts, Direction.UP, _ -> true);

        assertEquals(MaterialEntryLayout.TINT_GRASS, detected.tintType());
        assertEquals(0, detected.tintIndex());
        assertNull(detected.overlayUv());
    }

    @Test
    void findFirstQuadPrefersUntintedPrimaryWhenTintTypeIsGrassSide() {
        BakedQuad overlayQuad = makeQuad(0);
        BakedQuad dirtQuad = makeQuad(-1);
        List<BlockStateModelPart> parts = List.of(partWithQuads(Direction.NORTH, List.of(overlayQuad, dirtQuad)));

        BakedQuad primary = BlockMaterialRegistry.findFirstQuad(
                parts, Direction.NORTH, MaterialEntryLayout.TINT_GRASS_SIDE);

        assertSame(dirtQuad, primary);
    }
}
