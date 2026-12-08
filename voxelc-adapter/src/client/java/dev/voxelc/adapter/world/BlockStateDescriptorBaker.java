package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Reload-time baker producing the immutable flat SoA {@link BlockStateDescriptorTable} indexed by
 * dense {@link Block#BLOCK_STATE_REGISTRY} IDs (FR-2).
 */
public final class BlockStateDescriptorBaker {

    private BlockStateDescriptorBaker() { }

    /** Bakes descriptors for all currently registered Minecraft {@link BlockState}s (returns empty if unbootstrapped). */
    public static BlockStateDescriptorTable bakeFromRegistry(
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            CompiledLodTable lodTable,
            BlockStateLookupCache lookups) {
        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        if (totalStates <= 0) {
            return BlockStateDescriptorTable.EMPTY;
        }
        BlockStateDescriptorTable.Builder builder = new BlockStateDescriptorTable.Builder(totalStates);
        for (int stateId = 0; stateId < totalStates; stateId++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(stateId);
            if (state == null) {
                continue;
            }
            bakeSingleState(builder, stateId, state, materials, macroMasks, lodTable, lookups);
        }
        return builder.build();
    }

    static void bakeSingleState(
            BlockStateDescriptorTable.Builder builder,
            int stateId,
            BlockState state,
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            CompiledLodTable lodTable,
            BlockStateLookupCache lookups) {
        if (state.isAir()) {
            builder.set(stateId,
                    BlockStateFlagBit.AIR.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                    0, 0, 0.0f, 0, 0, 0, 0.0f, 0.0f);
            return;
        }
        Block block = state.getBlock();
        Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
        int flags = classifyBlockFlags(state, block, blockId);
        int emission = state.getLightEmission() & 0xF;
        int proxyMatId = materials != null ? materials.resolveMaterialId(state, QuadDirection.UP) : 0;
        int overlayMatId = resolveOverlayMatId(state, flags, materials);
        int lodProfile = resolveLodProfile(state, blockId, flags, emission, lodTable, lookups);
        float opaqueRatio = resolveOpaqueRatio(flags, proxyMatId, materials, macroMasks);
        int fallbackArgb = resolveFallbackArgb(block, flags);
        float avgH = resolveAverageHeight(flags);

        builder.set(stateId, flags, emission, lodProfile, opaqueRatio,
                proxyMatId, overlayMatId, fallbackArgb, avgH, 0.7f);
    }

    private static int classifyBlockFlags(BlockState state, Block block, Identifier blockId) {
        int flags = 0;
        if (state.canOcclude() && state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            flags |= BlockStateFlagBit.FULL_OPAQUE_CUBE.mask();
        }
        if (state.hasBlockEntity()) {
            flags |= BlockStateFlagBit.BLOCK_ENTITY.mask();
        }
        if (state.isLightPermeable()) {
            flags |= BlockStateFlagBit.LIGHT_PERMEABLE.mask();
        }
        if (state.isSolid()) {
            flags |= BlockStateFlagBit.FLUID_SOLID_OCCLUDES.mask();
        }
        if (!state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
            flags |= BlockStateFlagBit.BLOCKS_MOTION.mask();
        }
        if (state.emissiveRendering()) {
            flags |= BlockStateFlagBit.EMISSIVE_RENDERING.mask();
        }
        if (!state.getFluidState().isEmpty()) {
            flags |= BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.TRANSLUCENT.mask();
        }
        flags |= classifyFoliageAndOverlayFlags(block);
        flags |= classifyTransparentAndEntityFlags(block, blockId);
        return flags;
    }

    private static int classifyFoliageAndOverlayFlags(Block block) {
        int flags = 0;
        if (block instanceof LeavesBlock) {
            flags |= BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.CUTOUT.mask()
                    | BlockStateFlagBit.BIOME_TINTED.mask();
        }
        if (block instanceof RotatedPillarBlock) {
            flags |= BlockStateFlagBit.VERTICAL_COLUMN.mask();
        }
        if (block instanceof BushBlock) {
            flags |= BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask();
        }
        if (block instanceof CarpetBlock || block instanceof SnowLayerBlock) {
            flags |= BlockStateFlagBit.THIN_OVERLAY.mask();
        }
        if (block == Blocks.GRASS_BLOCK) {
            flags |= BlockStateFlagBit.BIOME_TINTED.mask() | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask();
        }
        return flags;
    }

    private static int classifyTransparentAndEntityFlags(Block block, Identifier blockId) {
        int flags = 0;
        if (block instanceof StainedGlassBlock || block instanceof TransparentBlock
                || block instanceof HalfTransparentBlock) {
            flags |= BlockStateFlagBit.GLASS_SHELL.mask() | BlockStateFlagBit.TRANSLUCENT.mask();
        }
        if (block instanceof NetherPortalBlock || block == Blocks.END_PORTAL || block == Blocks.END_GATEWAY) {
            flags |= BlockStateFlagBit.PORTAL_EMISSIVE.mask() | BlockStateFlagBit.TRANSLUCENT.mask();
        }
        if (block instanceof EntityBlock) {
            flags |= BlockStateFlagBit.STATIC_BE_PROXY.mask() | BlockStateFlagBit.REQUIRES_FRAPI_EMIT.mask();
        }
        if (blockId != null && !"minecraft".equals(blockId.getNamespace())) {
            flags |= BlockStateFlagBit.REQUIRES_FRAPI_EMIT.mask();
        }
        return flags;
    }

    private static int resolveOverlayMatId(BlockState state, int flags, BlockMaterialRegistry materials) {
        if ((flags & BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask()) == 0 || materials == null) {
            return 0;
        }
        int sideMatId = materials.resolveMaterialId(state, QuadDirection.EAST);
        var sideEntry = materials.entry(sideMatId);
        return sideEntry != null && sideEntry.overlayMatId() > 0 ? sideEntry.overlayMatId() : sideMatId;
    }

    private static int resolveLodProfile(
            BlockState state, Identifier blockId, int flags, int emission,
            CompiledLodTable lodTable, BlockStateLookupCache lookups) {
        if (lodTable == null || lookups == null || blockId == null) {
            return 0;
        }
        String layer = (flags & BlockStateFlagBit.TRANSLUCENT.mask()) != 0 ? "TRANSLUCENT"
                : (flags & BlockStateFlagBit.CUTOUT.mask()) != 0 ? "CUTOUT" : "OPAQUE";
        return lodTable.resolveSlot(new CompiledLodTable.MatchInput(
                blockId.toString(), lookups.resolveBlockTags(state),
                ModelPrototype.UNKNOWN, layer, emission > 0, false, 0)) & 0xF;
    }

    private static float resolveOpaqueRatio(
            int flags, int proxyMatId, BlockMaterialRegistry materials, MacroMaskRegistry macroMasks) {
        float opaqueRatio = (flags & BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()) != 0 ? 1.0f : 0.65f;
        if (macroMasks != null && proxyMatId > 0 && materials != null) {
            var matEntry = materials.entry(proxyMatId);
            int macroId = matEntry != null ? ((matEntry.animAndMacroId() >>> 16) & 0xFFFF) : 0;
            if (macroId > 0) {
                opaqueRatio = macroMasks.opaqueRatio(macroId);
            }
        }
        return opaqueRatio;
    }

    private static int resolveFallbackArgb(Block block, int flags) {
        int mapColorRgb = block.defaultMapColor().col & 0xFFFFFF;
        int alpha = (flags & BlockStateFlagBit.SURFACE_FLORA.mask()) != 0 ? 0xCC
                : (flags & BlockStateFlagBit.GLASS_SHELL.mask()) != 0 ? 0x55 : 0xFF;
        return (alpha << 24) | mapColorRgb;
    }

    private static float resolveAverageHeight(int flags) {
        if ((flags & BlockStateFlagBit.SURFACE_FLORA.mask()) != 0) {
            return 0.65f;
        }
        if ((flags & BlockStateFlagBit.THIN_OVERLAY.mask()) != 0) {
            return 0.125f;
        }
        return 1.0f;
    }
}
