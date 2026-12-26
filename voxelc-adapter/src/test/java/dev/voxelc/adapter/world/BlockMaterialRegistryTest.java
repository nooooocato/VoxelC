package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.QuadDirection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.joml.Vector3f;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link BlockMaterialRegistry} dual-layer face tint detection and primary quad
 * selection.
 */
final class BlockMaterialRegistryTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static BakedQuad makeQuad(int tintIndex) {
        BakedQuad.MaterialInfo info =
                new BakedQuad.MaterialInfo(null, null, null, null, null, tintIndex, null, 0);
        return new BakedQuad(
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0),
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                0L,
                0L,
                0L,
                0L,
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
        List<BlockStateModelPart> parts =
                List.of(partWithQuads(Direction.NORTH, List.of(dirtQuad, overlayQuad)));

        BlockMaterialRegistry.DetectedFaceTint detected =
                BlockMaterialRegistry.detectFaceTint(parts, Direction.NORTH, _ -> true);

        assertEquals(MaterialEntryLayout.TINT_GRASS_SIDE, detected.tintType());
        assertEquals(0, detected.tintIndex());
    }

    @Test
    void detectFaceTintSelectsGrassSideWhenTintedPrecedesUntinted() {
        BakedQuad overlayQuad = makeQuad(0);
        BakedQuad dirtQuad = makeQuad(-1);
        List<BlockStateModelPart> parts =
                List.of(partWithQuads(Direction.NORTH, List.of(overlayQuad, dirtQuad)));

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
        List<BlockStateModelPart> parts =
                List.of(partWithQuads(Direction.NORTH, List.of(overlayQuad, dirtQuad)));

        BakedQuad primary =
                BlockMaterialRegistry.findFirstQuad(
                        parts, Direction.NORTH, MaterialEntryLayout.TINT_GRASS_SIDE);

        assertSame(dirtQuad, primary);
    }

    @Test
    void findFirstQuadAndDetectFaceTintFallbackToSideDirectionsForCustom3DModels() {
        BakedQuad eastTintedQuad = makeQuad(0);
        // Custom 3D resource-pack model whose quads are strictly culled on EAST (zero on UP and
        // zero on null).
        List<BlockStateModelPart> parts =
                List.of(partWithQuads(Direction.EAST, List.of(eastTintedQuad)));

        BakedQuad primary =
                BlockMaterialRegistry.findFirstQuad(
                        parts, Direction.UP, MaterialEntryLayout.TINT_NONE);
        assertSame(
                eastTintedQuad,
                primary,
                "findFirstQuad must fall back to populated cardinal side quads when requested face and null are empty");

        BlockMaterialRegistry.DetectedFaceTint detected =
                BlockMaterialRegistry.detectFaceTint(parts, Direction.UP, _ -> true);
        assertEquals(
                MaterialEntryLayout.TINT_GRASS,
                detected.tintType(),
                "detectFaceTint must inspect fallback side quads when requested face and null are empty");
        assertEquals(0, detected.tintIndex());
    }

    @Test
    void resetPreservesDefaultSentinelEntrySoFirstOverlayNeverGetsZeroId() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        int initialCount = registry.entryCount();
        assertEquals(1, initialCount);

        int preReloadId =
                registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0f, 0f, 0.5f, 0.5f);
        assertEquals(1, preReloadId);

        registry.reset();
        assertEquals(
                1,
                registry.entryCount(),
                "reset() must preserve sentinel entry 0 (0 = no overlay)");

        int overlayId =
                registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0f, 0f, 0.25f, 0.25f);
        assertEquals(
                1,
                overlayId,
                "First overlay registered after reset() must receive non-zero ID (>= 1)");
        int sideId =
                registry.registerDirect(
                        MaterialEntryLayout.TINT_GRASS_SIDE,
                        overlayId,
                        List.of(
                                MaterialTable.WeightedVariantInput.blockAtlas(
                                        0.25f, 0f, 0.5f, 0.25f, 0, 1)));
        assertEquals(2, sideId);
        assertEquals(overlayId, registry.entry(sideId).overlayMatId());
    }

    @Test
    void freshRegistrySentinelEntryHasTierBBlockAtlasHandle() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        MaterialEntryLayout.MaterialEntry sentinel = registry.entry(0);
        assertNotNull(sentinel);
        assertEquals(
                PackedTextureHandle.blockAtlas(),
                sentinel.colorTexHandle(),
                "Sentinel entry 0 must have Tier B block-atlas handle");
    }

    @Test
    void registerDirectAndSentinelAssignTierBBlockAtlasHandlesToUploadedVariants() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        int matId = registry.registerDirect(MaterialEntryLayout.TINT_GRASS, 0.1f, 0.2f, 0.3f, 0.4f);
        ByteBuffer[] captured = new ByteBuffer[2];
        registry.uploadTo(
                new ArenaPoolBackend() {
                    @Override
                    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {}

                    @Override
                    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer data) {
                        byte[] copy = new byte[data.remaining()];
                        data.duplicate().get(copy);
                        ByteBuffer wrapped = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
                        if (pool == ArenaPoolId.MATERIAL_TABLE) {
                            captured[0] = wrapped;
                        } else if (pool == ArenaPoolId.MATERIAL_VARIANTS) {
                            captured[1] = wrapped;
                        }
                    }

                    @Override
                    public void destroyAll() {}
                });
        assertNotNull(captured[0]);
        assertNotNull(captured[1]);
        PackedTextureHandle expectedTierB = PackedTextureHandle.blockAtlas();
        for (int id : new int[] {0, matId}) {
            MaterialEntryLayout.MaterialEntry entry =
                    MaterialEntryLayout.readFrom(captured[0], id * MaterialEntryLayout.BYTE_SIZE);
            assertEquals(
                    expectedTierB,
                    entry.colorTexHandle(),
                    "MaterialEntry " + id + " must carry Tier B block-atlas handle");
            MaterialVariantLayout.MaterialVariant variant =
                    MaterialVariantLayout.readFrom(
                            captured[1], entry.variantOffset() * MaterialVariantLayout.BYTE_SIZE);
            assertEquals(
                    expectedTierB,
                    variant.colorTexHandle(),
                    "MaterialVariant for entry "
                            + id
                            + " must carry Tier B block-atlas handle (not unbound Tier A 0)");
        }
    }

    @Test
    void
            stableKeyPrefersTintedMaterialOverPriorUntintedRegistrationWhilePreservingUntintedStateKey() {
        VclodCodec.MaterialKey grassTopKey =
                new VclodCodec.MaterialKey(
                        "minecraft:block/grass_block_top", VclodCodec.MaterialKey.ROLE_TOP);
        BlockState snowyGrass =
                Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, true);
        BlockState dryGrass =
                Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, false);

        // Order A (vanilla BlockState registry order): snowy=true (TINT_NONE) registers before
        // snowy=false (TINT_GRASS).
        BlockMaterialRegistry regSnowyFirst = new BlockMaterialRegistry();
        int snowyId =
                regSnowyFirst.registerFaceForTest(
                        snowyGrass,
                        QuadDirection.UP,
                        MaterialEntryLayout.TINT_NONE,
                        -1,
                        "minecraft:block/grass_block_top");
        int dryId =
                regSnowyFirst.registerFaceForTest(
                        dryGrass,
                        QuadDirection.UP,
                        MaterialEntryLayout.TINT_GRASS,
                        0,
                        "minecraft:block/grass_block_top");

        assertNotEquals(snowyId, dryId);
        assertEquals(MaterialEntryLayout.TINT_NONE, regSnowyFirst.entry(snowyId).tintType());
        assertEquals(MaterialEntryLayout.TINT_GRASS, regSnowyFirst.entry(dryId).tintType());

        int resolvedByStableKey = regSnowyFirst.resolveMaterialIdByStableKey(grassTopKey);
        assertEquals(
                dryId,
                resolvedByStableKey,
                "Stable-key lookup must upgrade TINT_NONE -> TINT_GRASS so flora-splat grass_block_top stays biome-tinted");
        assertEquals(
                MaterialEntryLayout.TINT_GRASS,
                regSnowyFirst.entry(resolvedByStableKey).tintType());
        assertEquals(
                snowyId,
                regSnowyFirst.resolveMaterialId(snowyGrass, QuadDirection.UP),
                "Untinted blockstate (snowy=true) must keep its own TINT_NONE L0 material ID");
        assertEquals(dryId, regSnowyFirst.resolveMaterialId(dryGrass, QuadDirection.UP));

        // Order B: TINT_GRASS registers first; subsequent TINT_NONE must NOT downgrade the
        // stable-key mapping.
        BlockMaterialRegistry regDryFirst = new BlockMaterialRegistry();
        int dryFirstId =
                regDryFirst.registerFaceForTest(
                        dryGrass,
                        QuadDirection.UP,
                        MaterialEntryLayout.TINT_GRASS,
                        0,
                        "minecraft:block/grass_block_top");
        int snowySecondId =
                regDryFirst.registerFaceForTest(
                        snowyGrass,
                        QuadDirection.UP,
                        MaterialEntryLayout.TINT_NONE,
                        -1,
                        "minecraft:block/grass_block_top");

        assertEquals(
                dryFirstId,
                regDryFirst.resolveMaterialIdByStableKey(grassTopKey),
                "Subsequent TINT_NONE registration must not overwrite an existing tinted stable-key entry");
        assertEquals(snowySecondId, regDryFirst.resolveMaterialId(snowyGrass, QuadDirection.UP));
        assertEquals(
                regDryFirst.computeResourcePackHash(),
                regSnowyFirst.computeResourcePackHash(),
                "Resource-pack hash over stable keys must remain invariant regardless of registration order");
    }
}
