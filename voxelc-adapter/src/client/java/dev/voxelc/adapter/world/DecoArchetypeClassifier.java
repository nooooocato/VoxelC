package dev.voxelc.adapter.world;

import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.AbstractBannerBlock;
import net.minecraft.world.level.block.AbstractSkullBlock;
import net.minecraft.world.level.block.AttachedStemBlock;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CandleBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.TripWireHookBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Pure stateless {@code DecoArchetype} and horizontal {@code connMask} classifier extracted
 * alongside {@link BlockStateDescriptorBaker} (Track {@code L-2} {@code FR-2}, {@code >= 1,000L}
 * rule).
 */
public final class DecoArchetypeClassifier {

    private DecoArchetypeClassifier() {}

    /**
     * Classifies a Minecraft {@link BlockState} into its canonical {@link DecoArchetype} and packs
     * it into {@code flags64[63:36]} (preserving all {@link BlockStateFlagBit} bits {@code
     * [35:0]}).
     */
    public static long classifyAndPack(
            BlockState state, Block block, Identifier blockId, long currentFlags, int emission) {
        if (state == null || block == null || BlockStateFlagBit.AIR.isSet(currentFlags)) {
            return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.NONE);
        }
        if (block instanceof BaseRailBlock || block == Blocks.REDSTONE_WIRE) {
            long updated = currentFlags & ~BlockStateFlagBit.SURFACE_FLORA.mask();
            updated |= BlockStateFlagBit.CUTOUT.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask();
            updated = DecoArchetype.packIntoFlags(updated, DecoArchetype.LINEAR_INFRASTRUCTURE);
            return DecoArchetype.packLinearRedstone(updated, block == Blocks.REDSTONE_WIRE);
        }
        if (isSurfaceCoverBlock(block, blockId)) {
            return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.SURFACE_COVER);
        }
        if (BlockStateFlagBit.WOODEN_FENCE.isSet(currentFlags)
                || BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(currentFlags)
                || (BlockStateFlagBit.PERFORATED_SOLID.isSet(currentFlags)
                        && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(currentFlags))) {
            return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.CONNECTED_PROP);
        }
        if (BlockStateFlagBit.BEACON_EMITTER.isSet(currentFlags)
                || BlockStateFlagBit.SUBMERGED_FLORA.isSet(currentFlags)) {
            return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.MICRO_ABSORB);
        }
        if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(currentFlags)
                || BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(currentFlags)) {
            return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.TALL_RIBBON);
        }
        if (isMicroAbsorbDecoration(block, blockId, currentFlags, emission)) {
            return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.MICRO_ABSORB);
        }
        if (BlockStateFlagBit.SURFACE_FLORA.isSet(currentFlags)
                && !BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(currentFlags)) {
            return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.TALL_RIBBON);
        }
        return DecoArchetype.packIntoFlags(currentFlags, DecoArchetype.NONE);
    }

    /**
     * Extracts the canonical horizontal 6-bit {@code connMask} across fences, walls, panes, bars,
     * redstone, and rails.
     */
    public static int extractHorizontalConnMask(BlockState bs) {
        if (bs == null) {
            return 0;
        }
        int mask = 0;
        for (Property<?> p : bs.getProperties()) {
            mask |=
                    DecoArchetype.extractHorizontalConnMask(
                            p.getName(), String.valueOf(bs.getValue(p)));
        }
        return mask;
    }

    /**
     * Returns {@code true} when {@code flags64} denotes a property-connected prop or linear
     * infrastructure state.
     */
    public static boolean usesConnectionMask(long flags64) {
        DecoArchetype arch = DecoArchetype.fromFlags(flags64);
        return arch == DecoArchetype.CONNECTED_PROP
                || arch == DecoArchetype.LINEAR_INFRASTRUCTURE
                || BlockStateFlagBit.WOODEN_FENCE.isSet(flags64)
                || BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(flags64)
                || (BlockStateFlagBit.PERFORATED_SOLID.isSet(flags64)
                        && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags64));
    }

    private static boolean isSurfaceCoverBlock(Block block, Identifier blockId) {
        if (block instanceof CropBlock
                || block instanceof CarpetBlock
                || block instanceof SnowLayerBlock
                || block instanceof NetherWartBlock
                || block instanceof StemBlock
                || block instanceof AttachedStemBlock) {
            return true;
        }
        if (blockId == null) {
            return false;
        }
        String p = blockId.getPath();
        return p.contains("carpet")
                || p.equals("moss_block")
                || p.equals("pale_moss_block")
                || p.equals("pitcher_crop")
                || p.equals("torchflower_crop")
                || p.equals("sweet_berry_bush");
    }

    private static boolean isMicroAbsorbDecoration(
            Block block, Identifier blockId, long currentFlags, int emission) {
        if (BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(currentFlags)
                || BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(currentFlags)
                || BlockStateFlagBit.FLUID.isSet(currentFlags)
                || BlockStateFlagBit.GLASS_SHELL.isSet(currentFlags)
                || BlockStateFlagBit.PORTAL_EMISSIVE.isSet(currentFlags)
                || BlockStateFlagBit.FOLIAGE_CANOPY.isSet(currentFlags)) {
            return false;
        }
        if (block instanceof ButtonBlock
                || block instanceof BasePressurePlateBlock
                || block instanceof LeverBlock
                || block instanceof LadderBlock
                || block instanceof FlowerPotBlock
                || block instanceof TripWireBlock
                || block instanceof TripWireHookBlock
                || block == Blocks.LILY_PAD
                || block instanceof MultifaceBlock
                || block instanceof SignBlock
                || block instanceof AbstractBannerBlock
                || block instanceof AbstractSkullBlock
                || block == Blocks.DEAD_BUSH
                || (block instanceof CandleBlock && emission < 4)) {
            return true;
        }
        if (blockId == null) {
            return false;
        }
        String p = blockId.getPath();
        return p.equals("leaf_litter")
                || p.equals("pink_petals")
                || p.equals("wildflowers")
                || p.equals("glow_lichen")
                || p.equals("frogspawn");
    }
}
