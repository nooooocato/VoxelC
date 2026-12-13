package dev.voxelc.adapter.world;

import dev.voxelc.api.contract.PackedTextureHandle;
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

    @Test
    void findFirstQuadAndDetectFaceTintFallbackToSideDirectionsForCustom3DModels() {
        BakedQuad eastTintedQuad = makeQuad(0);
        // Custom 3D resource-pack model whose quads are strictly culled on EAST (zero on UP and zero on null).
        List<BlockStateModelPart> parts = List.of(partWithQuads(Direction.EAST, List.of(eastTintedQuad)));

        BakedQuad primary = BlockMaterialRegistry.findFirstQuad(
                parts, Direction.UP, MaterialEntryLayout.TINT_NONE);
        assertSame(eastTintedQuad, primary,
                "findFirstQuad must fall back to populated cardinal side quads when requested face and null are empty");

        BlockMaterialRegistry.DetectedFaceTint detected = BlockMaterialRegistry.detectFaceTint(
                parts, Direction.UP, _ -> true);
        assertEquals(MaterialEntryLayout.TINT_GRASS, detected.tintType(),
                "detectFaceTint must inspect fallback side quads when requested face and null are empty");
        assertEquals(0, detected.tintIndex());
    }

    @Test
    void resetPreservesDefaultSentinelEntrySoFirstOverlayNeverGetsZeroId() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        int initialCount = registry.entryCount();
        assertEquals(1, initialCount);

        int preReloadId = registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0f, 0f, 0.5f, 0.5f);
        assertEquals(1, preReloadId);

        registry.reset();
        assertEquals(1, registry.entryCount(), "reset() must preserve sentinel entry 0 (0 = no overlay)");

        int overlayId = registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0f, 0f, 0.25f, 0.25f);
        assertEquals(1, overlayId, "First overlay registered after reset() must receive non-zero ID (>= 1)");
        int sideId = registry.registerDirect(
                MaterialEntryLayout.TINT_GRASS_SIDE,
                overlayId,
                java.util.List.of(dev.voxelc.core.material.MaterialTable.WeightedVariantInput.blockAtlas(
                        0.25f, 0f, 0.5f, 0.25f, 0, 1)));
        assertEquals(2, sideId);
        assertEquals(overlayId, registry.entry(sideId).overlayMatId());
    }

    @Test
    void freshRegistrySentinelEntryHasTierBBlockAtlasHandle() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        MaterialEntryLayout.MaterialEntry sentinel = registry.entry(0);
        org.junit.jupiter.api.Assertions.assertNotNull(sentinel);
        assertEquals(PackedTextureHandle.blockAtlas(), sentinel.colorTexHandle(),
                "Sentinel entry 0 must have Tier B block-atlas handle");
    }

    @Test
    void registerDirectAndSentinelAssignTierBBlockAtlasHandlesToUploadedVariants() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        int matId = registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0.1f, 0.2f, 0.3f, 0.4f);
        java.nio.ByteBuffer[] captured = new java.nio.ByteBuffer[2];
        registry.uploadTo(new dev.voxelc.core.arena.ArenaPoolBackend() {
            @Override
            public void allocatePool(dev.voxelc.core.arena.ArenaPoolId pool, long byteSize, int usageFlags) {
            }

            @Override
            public void writePool(dev.voxelc.core.arena.ArenaPoolId pool, long dstByteOffset, java.nio.ByteBuffer data) {
                byte[] copy = new byte[data.remaining()];
                data.duplicate().get(copy);
                java.nio.ByteBuffer wrapped = java.nio.ByteBuffer.wrap(copy).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                if (pool == dev.voxelc.core.arena.ArenaPoolId.MATERIAL_TABLE) {
                    captured[0] = wrapped;
                } else if (pool == dev.voxelc.core.arena.ArenaPoolId.MATERIAL_VARIANTS) {
                    captured[1] = wrapped;
                }
            }

            @Override
            public void destroyAll() {
            }
        });
        org.junit.jupiter.api.Assertions.assertNotNull(captured[0]);
        org.junit.jupiter.api.Assertions.assertNotNull(captured[1]);
        PackedTextureHandle expectedTierB = PackedTextureHandle.blockAtlas();
        for (int id : new int[]{0, matId}) {
            MaterialEntryLayout.MaterialEntry entry = MaterialEntryLayout.readFrom(
                    captured[0], id * MaterialEntryLayout.BYTE_SIZE);
            assertEquals(expectedTierB, entry.colorTexHandle(),
                    "MaterialEntry " + id + " must carry Tier B block-atlas handle");
            dev.voxelc.core.layout.MaterialVariantLayout.MaterialVariant variant =
                    dev.voxelc.core.layout.MaterialVariantLayout.readFrom(
                            captured[1], entry.variantOffset() * dev.voxelc.core.layout.MaterialVariantLayout.BYTE_SIZE);
            assertEquals(expectedTierB, variant.colorTexHandle(),
                    "MaterialVariant for entry " + id + " must carry Tier B block-atlas handle (not unbound Tier A 0)");
        }
    }
}
