package dev.voxelc.adapter;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.BlockStateDescriptorBaker;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code T0} CPU deterministic invariants for Phase 4 ({@code [DEC-20261209-01]}):
 *
 * <ol>
 *   <li>{@code waterlogged=true} leaves must NEVER be flagged {@code FLUID}/{@code TRANSLUCENT} or
 *       routed into fluid sprite resolution, must preserve {@code FOLIAGE_CANOPY} and {@code
 *       BIOME_TINTED}, and must not poison {@code waterlogged=false} leaves.
 *   <li>{@link VoxelCClientRuntime} resource reload DAG must execute Tier-A clear/rebuild strictly
 *       BEFORE {@link ResourcePackAssetContext#reload} + {@link BlockStateDescriptorBaker} so
 *       freshly ingested sprite bindings survive reload intact (driven GREEN by Task 4.2).
 * </ol>
 */
final class WaterloggedLeafAndReloadDagT0Test {

    private static final HostGraphicsPort HEADLESS_PORT =
            new HostGraphicsPort() {
                @Override
                public boolean isVulkanBackendActive() {
                    return false;
                }

                @Override
                public long physicalDeviceHandle() {
                    return 0L;
                }

                @Override
                public long deviceHandle() {
                    return 0L;
                }

                @Override
                public long currentCommandBufferHandle() {
                    return 0L;
                }

                @Override
                public Set<String> enabledFeatures() {
                    return Set.of();
                }

                @Override
                public boolean isBufferInt64AtomicsEnabled() {
                    return false;
                }

                @Override
                public boolean isSharedInt64AtomicsEnabled() {
                    return false;
                }

                @Override
                public boolean isBindlessTexturesEnabled() {
                    return false;
                }

                @Override
                public boolean isSubgroupSizeControlEnabled() {
                    return false;
                }
            };

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void t0WaterloggedLeavesPreserveFoliageBiomeTintAndNeverReceiveFluidOrTranslucentFlags() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        BlockStateDescriptorTable table =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());

        BlockState waterloggedOak =
                Blocks.OAK_LEAVES
                        .defaultBlockState()
                        .setValue(LeavesBlock.WATERLOGGED, Boolean.TRUE);
        BlockState dryOak =
                Blocks.OAK_LEAVES
                        .defaultBlockState()
                        .setValue(LeavesBlock.WATERLOGGED, Boolean.FALSE);
        BlockState waterloggedJungle =
                Blocks.JUNGLE_LEAVES
                        .defaultBlockState()
                        .setValue(LeavesBlock.WATERLOGGED, Boolean.TRUE);
        BlockState pureWater = Blocks.WATER.defaultBlockState();

        int wlOakId = Block.BLOCK_STATE_REGISTRY.getId(waterloggedOak);
        int dryOakId = Block.BLOCK_STATE_REGISTRY.getId(dryOak);
        int wlJungleId = Block.BLOCK_STATE_REGISTRY.getId(waterloggedJungle);
        int waterId = Block.BLOCK_STATE_REGISTRY.getId(pureWater);

        // Pure water must remain FLUID | TRANSLUCENT | BIOME_TINTED
        assertTrue(table.hasFlag(waterId, BlockStateFlagBit.FLUID), "Pure water must be FLUID");
        assertTrue(
                table.hasFlag(waterId, BlockStateFlagBit.TRANSLUCENT),
                "Pure water must be TRANSLUCENT");
        assertTrue(
                table.hasFlag(waterId, BlockStateFlagBit.BIOME_TINTED),
                "Pure water must be BIOME_TINTED");

        // Pure lava must remain opaque untinted emissive FLUID (never TRANSLUCENT or BIOME_TINTED)
        int lavaId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.LAVA.defaultBlockState());
        assertTrue(table.hasFlag(lavaId, BlockStateFlagBit.FLUID), "Pure lava must be FLUID");
        assertFalse(
                table.hasFlag(lavaId, BlockStateFlagBit.TRANSLUCENT),
                "Pure lava must NOT be TRANSLUCENT");
        assertFalse(
                table.hasFlag(lavaId, BlockStateFlagBit.BIOME_TINTED),
                "Pure lava must NOT be BIOME_TINTED");
        assertTrue(table.lightEmission(lavaId) == 15, "Pure lava must keep emission=15");

        // Submerged aquatic plants (seagrass) inherit water fluid flags while waterlogged leaves
        // NEVER do
        int seagrassId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.SEAGRASS.defaultBlockState());
        assertTrue(
                table.hasFlag(seagrassId, BlockStateFlagBit.FLUID),
                "Seagrass must classify as FLUID");
        assertTrue(
                table.hasFlag(seagrassId, BlockStateFlagBit.TRANSLUCENT),
                "Seagrass must classify as TRANSLUCENT");

        // Waterlogged leaves MUST NOT be marked FLUID or TRANSLUCENT and MUST keep FOLIAGE_CANOPY +
        // BIOME_TINTED
        assertFalse(
                table.hasFlag(wlOakId, BlockStateFlagBit.FLUID),
                "waterlogged=true oak_leaves must NEVER be tagged FLUID");
        assertFalse(
                table.hasFlag(wlOakId, BlockStateFlagBit.TRANSLUCENT),
                "waterlogged=true oak_leaves must NEVER be tagged TRANSLUCENT");
        assertTrue(
                table.hasFlag(wlOakId, BlockStateFlagBit.FOLIAGE_CANOPY),
                "waterlogged=true oak_leaves must retain FOLIAGE_CANOPY");
        assertTrue(
                table.hasFlag(wlOakId, BlockStateFlagBit.BIOME_TINTED),
                "waterlogged=true oak_leaves must retain BIOME_TINTED");

        assertFalse(
                table.hasFlag(wlJungleId, BlockStateFlagBit.FLUID),
                "waterlogged=true jungle_leaves must NEVER be tagged FLUID");
        assertFalse(
                table.hasFlag(wlJungleId, BlockStateFlagBit.TRANSLUCENT),
                "waterlogged=true jungle_leaves must NEVER be tagged TRANSLUCENT");
        assertTrue(
                table.hasFlag(wlJungleId, BlockStateFlagBit.BIOME_TINTED),
                "waterlogged=true jungle_leaves must retain BIOME_TINTED");

        // Dry leaves must remain untainted by waterlogged states
        assertFalse(table.hasFlag(dryOakId, BlockStateFlagBit.FLUID));
        assertTrue(table.hasFlag(dryOakId, BlockStateFlagBit.BIOME_TINTED));

        // Verify BlockMaterialRegistry strictly gates fluidModelSet on LiquidBlock (never
        // waterlogged leaves)
        assertTrue(
                BlockMaterialRegistry.isPureFluidBlock(pureWater),
                "Pure water must route to fluidModelSet");
        assertFalse(
                BlockMaterialRegistry.isPureFluidBlock(waterloggedOak),
                "waterlogged=true oak_leaves must NEVER route to fluidModelSet");
        assertFalse(
                BlockMaterialRegistry.isPureFluidBlock(waterloggedJungle),
                "waterlogged=true jungle_leaves must NEVER route to fluidModelSet");
    }

    @Test
    void t0ResourceReloadClearsTierABeforeDescriptorBakeSoSpriteBindingsSurvive() throws Exception {
        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        HEADLESS_PORT,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            List<ClientLifecycleParticipant> participants = runtime.lifecycleBus().participants();
            int tierAIdx = -1;
            int assetsReloadIdx = -1;
            long prevGen = runtime.resourcePackAssets().reloadGeneration();

            Map<ClientLifecycleParticipant, Object> prepared = new IdentityHashMap<>();
            for (int i = 0; i < participants.size(); i++) {
                Object payload = participants.get(i).prepareResourceReload(null);
                if (payload instanceof TierATextureCoordinator.PreparedReload) {
                    tierAIdx = i;
                }
                if (payload != null) {
                    prepared.put(participants.get(i), payload);
                }
            }
            assertTrue(tierAIdx >= 0, "Expected TierATextureCoordinator reload participant");

            ClientLifecycleParticipant.ReloadContext ctx =
                    new ClientLifecycleParticipant.ReloadContext(1L, 0L, 0L, false, null, prepared);
            String probeSpriteKey = "minecraft:block/oak_leaves";
            for (int i = 0; i < participants.size(); i++) {
                participants.get(i).onResourceReload(ctx);
                long curGen = runtime.resourcePackAssets().reloadGeneration();
                if (curGen > prevGen) {
                    assetsReloadIdx = i;
                    prevGen = curGen;
                    // Simulate live sprite ingestion callback emitted during
                    // BlockStateDescriptorBaker.bakeFromRegistry
                    runtime.tierATextureCoordinator()
                            .bindMaterialToSprite(probeSpriteKey, 42, new int[] {0});
                }
            }

            assertTrue(
                    assetsReloadIdx >= 0, "Expected ResourcePackAssetContext reload participant");
            assertTrue(
                    tierAIdx < assetsReloadIdx,
                    "Tier-A reload clear (#"
                            + tierAIdx
                            + ") MUST run strictly BEFORE "
                            + "ResourcePackAssetContext/DescriptorBaker reload (#"
                            + assetsReloadIdx
                            + ")");

            Field bindingsField =
                    TierATextureCoordinator.class.getDeclaredField("materialBindingsByKey");
            bindingsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, ?> bindings =
                    (Map<String, ?>) bindingsField.get(runtime.tierATextureCoordinator());
            assertNotNull(
                    bindings.get(probeSpriteKey),
                    "Tier-A sprite binding ingested during descriptor bake was wiped by a later reload participant!");
        }
    }
}
