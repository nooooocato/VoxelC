package dev.voxelc.adapter.world;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.ChainBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.WaterloggedTransparentBlock;
import net.minecraft.world.level.block.WeatheringCopperGrateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BambooLeaves;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Reload-time baker producing the immutable flat SoA {@link BlockStateDescriptorTable} indexed by
 * dense {@link Block#BLOCK_STATE_REGISTRY} IDs (FR-2).
 */
public final class BlockStateDescriptorBaker {

    private static final int HEADLESS_BIOME_TINT_LUMA_RGB = 0x909090;
    private static final Field ORIGINAL_IMAGE_FIELD = findOriginalImageField();

    private BlockStateDescriptorBaker() { }

    private static Field findOriginalImageField() {
        try {
            Field f = SpriteContents.class.getDeclaredField("originalImage");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException _) {
            return null;
        }
    }

    private record ProxyMatKey(Block block, Direction.Axis axis, boolean snowy, boolean waterlogged) {
    }

    private record ResolvedProxyMats(int topMatId, int sideMatId, int overlayMatId, boolean topTinted, int spriteRgb) {
    }

    /** Bakes descriptors for all currently registered Minecraft {@link BlockState}s (returns empty if unbootstrapped). */
    public static BlockStateDescriptorTable bakeFromRegistry(
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            CompiledLodTable lodTable,
            BlockStateLookupCache lookups) {
        return bakeFromRegistry(materials, macroMasks, lodTable, lookups, null, null, null);
    }

    /**
     * Bakes descriptors for all registered {@link BlockState}s, including reload-time
     * {@link BlockStateFlagBit#CUSTOM_3D_MODEL} and {@link BlockStateFlagBit#VOLUMETRIC_HIGH_FILL_CUTOUT}
     * when a live {@link BlockStateModelSet} and caches are present.
     */
    public static BlockStateDescriptorTable bakeFromRegistry(
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            CompiledLodTable lodTable,
            BlockStateLookupCache lookups,
            BlockProfileRegistry profiles,
            Custom3DModelCache custom3DModels,
            CutoutSpriteMaskCache cutoutSpriteMasks) {
        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        if (totalStates <= 0) {
            return BlockStateDescriptorTable.EMPTY;
        }
        // Avoid caching fallback full-atlas UVs in BlockMaterialRegistry before Minecraft finishes loading models.
        BlockMaterialRegistry activeMaterials = isClientModelSetReady() ? materials : null;
        BlockStateModelSet liveModelSet = (activeMaterials != null && profiles != null
                && custom3DModels != null && cutoutSpriteMasks != null) ? resolveLiveModelSet() : null;
        RandomSource scratchRandom = liveModelSet != null ? RandomSource.create(42L) : null;
        List<BlockStateModelPart> scratchParts = liveModelSet != null ? new ArrayList<>(4) : null;
        // Deduplicate proxy material resolution per (Block, pillarAxis, snowy) so 30k+ BlockStates
        // register only ~2k MaterialTable entries instead of overflowing MAX_ENTRIES (65,536)!
        Map<ProxyMatKey, ResolvedProxyMats> proxyMatCache = activeMaterials != null ? new HashMap<>(2048) : null;
        Map<SpriteContents, Integer> spriteMeanCache = activeMaterials != null ? new HashMap<>(512) : null;
        BlockStateDescriptorTable.Builder builder = new BlockStateDescriptorTable.Builder(totalStates);
        for (int stateId = 0; stateId < totalStates; stateId++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(stateId);
            if (state == null) {
                continue;
            }
            bakeSingleState(builder, stateId, state, activeMaterials, macroMasks, lodTable, lookups,
                    proxyMatCache, spriteMeanCache, liveModelSet, profiles, custom3DModels,
                    cutoutSpriteMasks, scratchRandom, scratchParts);
        }
        return builder.build();
    }

    private static BlockStateModelSet resolveLiveModelSet() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return (mc != null && mc.getModelManager() != null) ? mc.getModelManager().getBlockStateModelSet() : null;
        } catch (Throwable _) {
            return null;
        }
    }

    static boolean isClientModelSetReady() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                return true; // Headless unit test without live Minecraft singleton.
            }
            return mc.getModelManager() != null && mc.getModelManager().getBlockStateModelSet() != null;
        } catch (Throwable _) {
            return true;
        }
    }

    static void bakeSingleState(
            BlockStateDescriptorTable.Builder builder,
            int stateId,
            BlockState state,
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            CompiledLodTable lodTable,
            BlockStateLookupCache lookups) {
        bakeSingleState(builder, stateId, state, materials, macroMasks, lodTable, lookups,
                null, null, null, null, null, null, null, null);
    }

    private static void bakeSingleState(
            BlockStateDescriptorTable.Builder builder,
            int stateId,
            BlockState state,
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            CompiledLodTable lodTable,
            BlockStateLookupCache lookups,
            Map<ProxyMatKey, ResolvedProxyMats> proxyMatCache,
            Map<SpriteContents, Integer> spriteMeanCache,
            BlockStateModelSet liveModelSet,
            BlockProfileRegistry profiles,
            Custom3DModelCache custom3DModels,
            CutoutSpriteMaskCache cutoutSpriteMasks,
            RandomSource scratchRandom,
            List<BlockStateModelPart> scratchParts) {
        if (state.isAir()) {
            int airFlags = BlockStateFlagBit.AIR.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask()
                    | (liveModelSet != null ? BlockStateFlagBit.MODEL_FLAGS_BAKED.mask() : 0);
            builder.set(stateId, airFlags, 0, 0, 0.0f, 0, 0, 0, 0, 0.0f, 0.0f);
            return;
        }
        Block block = state.getBlock();
        Identifier blockId = BuiltInRegistries.BLOCK.getKey(block);
        int flags = classifyBlockFlags(state, block, blockId, null);
        if (liveModelSet != null) {
            flags |= BlockStateFlagBit.MODEL_FLAGS_BAKED.mask();
            BlockRenderProfile profile = profiles.resolve(state);
            if (profile.streamRoute() == BlockRenderProfile.StreamRoute.STREAM0_SOLID
                    && custom3DModels.isCustom3DModel(state, liveModelSet, scratchRandom, scratchParts)) {
                flags |= BlockStateFlagBit.CUSTOM_3D_MODEL.mask();
            }
            if (cutoutSpriteMasks.bakeVolumetricHighFillCutout(
                    state, profile, liveModelSet, scratchRandom, scratchParts)) {
                flags |= BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.mask();
            }
        }
        int emission = state.getLightEmission() & 0xF;
        int topMatId = 0;
        int sideMatId = 0;
        int overlayMatId = 0;
        int bakedSpriteArgb = 0;
        if (materials != null && (flags & BlockStateFlagBit.SURFACE_FLORA.mask()) == 0) {
            ResolvedProxyMats mats = resolveCachedProxyMats(
                    state, block, flags, materials, proxyMatCache, spriteMeanCache);
            topMatId = mats.topMatId();
            sideMatId = mats.sideMatId();
            overlayMatId = mats.overlayMatId();
            bakedSpriteArgb = mats.spriteRgb();
            if ((flags & BlockStateFlagBit.FOLIAGE_CANOPY.mask()) != 0 && !mats.topTinted()) {
                flags &= ~BlockStateFlagBit.BIOME_TINTED.mask();
            }
        } else if (materials != null && (flags & BlockStateFlagBit.SURFACE_FLORA.mask()) != 0) {
            ProxyMatKey key = proxyKeyFor(state, block);
            ResolvedProxyMats cached = proxyMatCache != null ? proxyMatCache.get(key) : null;
            if (cached == null) {
                BlockState queryState = BlockStateFlagBit.FLUID.isSet(flags) && !(block instanceof LiquidBlock)
                        ? state.getFluidState().createLegacyBlock()
                        : normalizeNonFluidQueryState(state, block);
                boolean tinted = materials.isTintedFace(queryState, QuadDirection.UP);
                int spriteArgb = sampleStateTopSpriteArgb(queryState, queryState.getBlock(), flags, spriteMeanCache);
                cached = new ResolvedProxyMats(0, 0, 0, tinted, spriteArgb);
                if (proxyMatCache != null) {
                    proxyMatCache.put(key, cached);
                }
            }
            bakedSpriteArgb = cached.spriteRgb();
            if (cached.topTinted()) {
                flags |= BlockStateFlagBit.BIOME_TINTED.mask();
            }
        }
        int lodProfile = resolveLodProfile(state, blockId, flags, emission, lodTable, lookups);
        float opaqueRatio = resolveOpaqueRatio(state, flags, topMatId, materials, macroMasks);
        int fallbackArgb = resolveFallbackArgb(block, flags, bakedSpriteArgb);
        float avgH = resolveAverageHeight(flags);

        builder.set(stateId, flags, emission, lodProfile, opaqueRatio,
                topMatId, sideMatId, overlayMatId, fallbackArgb, avgH, 0.7f);
    }

    private static ProxyMatKey proxyKeyFor(BlockState state, Block block) {
        Direction.Axis axis = (block instanceof RotatedPillarBlock && state.hasProperty(RotatedPillarBlock.AXIS))
                ? state.getValue(RotatedPillarBlock.AXIS)
                : null;
        boolean snowy = state.hasProperty(BlockStateProperties.SNOWY)
                && Boolean.TRUE.equals(state.getValue(BlockStateProperties.SNOWY));
        boolean waterlogged = state.hasProperty(BlockStateProperties.WATERLOGGED)
                && Boolean.TRUE.equals(state.getValue(BlockStateProperties.WATERLOGGED));
        return new ProxyMatKey(block, axis, snowy, waterlogged);
    }

    private static BlockState normalizeNonFluidQueryState(BlockState state, Block block) {
        if (!(block instanceof LiquidBlock)
                && state.hasProperty(BlockStateProperties.WATERLOGGED)
                && Boolean.TRUE.equals(state.getValue(BlockStateProperties.WATERLOGGED))) {
            return state.setValue(BlockStateProperties.WATERLOGGED, Boolean.FALSE);
        }
        return state;
    }

    private static ResolvedProxyMats resolveCachedProxyMats(
            BlockState state, Block block, int flags,
            BlockMaterialRegistry materials, Map<ProxyMatKey, ResolvedProxyMats> cache,
            Map<SpriteContents, Integer> spriteMeanCache) {
        ProxyMatKey key = proxyKeyFor(state, block);
        if (cache != null) {
            ResolvedProxyMats hit = cache.get(key);
            if (hit != null) {
                return hit;
            }
        }
        BlockState queryState = BlockStateFlagBit.FLUID.isSet(flags) && !(block instanceof LiquidBlock)
                ? state.getFluidState().createLegacyBlock()
                : normalizeNonFluidQueryState(state, block);
        int topMatId = materials.resolveMaterialId(queryState, QuadDirection.UP);
        int sideMatId = resolveSideProxyMatId(queryState, block, materials, topMatId);
        int overlayMatId = resolveOverlayMatId(queryState, flags, materials);
        boolean topTinted = materials.isTintedFace(queryState, QuadDirection.UP);
        int spriteArgb = sampleStateTopSpriteArgb(queryState, queryState.getBlock(), flags, spriteMeanCache);
        ResolvedProxyMats resolved = new ResolvedProxyMats(topMatId, sideMatId, overlayMatId, topTinted, spriteArgb);
        if (cache != null) {
            cache.put(key, resolved);
        }
        return resolved;
    }

    private static int resolveSideProxyMatId(
            BlockState state, Block block, BlockMaterialRegistry materials, int fallbackTopMatId) {
        if (materials == null) {
            return fallbackTopMatId;
        }
        QuadDirection sideDir = QuadDirection.EAST;
        if (block instanceof RotatedPillarBlock && state.hasProperty(RotatedPillarBlock.AXIS)) {
            Direction.Axis axis = state.getValue(RotatedPillarBlock.AXIS);
            if (axis == Direction.Axis.X) {
                sideDir = QuadDirection.NORTH;
            }
        }
        int sideMatId = materials.resolveMaterialId(state, sideDir);
        return sideMatId > 0 ? sideMatId : fallbackTopMatId;
    }

    private static int classifyBlockFlags(
            BlockState state, Block block, Identifier blockId, BlockMaterialRegistry materials) {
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
        boolean isAlwaysSubmergedAquatic = !(block instanceof LiquidBlock)
                && !(block instanceof LeavesBlock)
                && !state.getFluidState().isEmpty()
                && !state.canOcclude()
                && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
        if ((block instanceof LiquidBlock || isAlwaysSubmergedAquatic) && !state.getFluidState().isEmpty()) {
            flags |= classifyFluidFlags(state.getFluidState());
        }
        flags |= classifyFoliageAndOverlayFlags(state, block, blockId, flags, materials);
        flags |= classifyTransparentAndEntityFlags(block, blockId);
        // General mod- & MC-26.3-safe rule: any non-occluding walk-through decoration (flowers, short/tall grass,
        // leaf_litter, wildflowers, crops, ferns, saplings, torches, rails) is SURFACE_FLORA, NEVER a solid cube!
        int specialMask = BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                | BlockStateFlagBit.BLOCKS_MOTION.mask()
                | BlockStateFlagBit.FLUID.mask()
                | BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                | BlockStateFlagBit.GLASS_SHELL.mask()
                | BlockStateFlagBit.PORTAL_EMISSIVE.mask()
                | BlockStateFlagBit.THIN_OVERLAY.mask()
                | BlockStateFlagBit.BLOCK_ENTITY.mask();
        if ((flags & specialMask) == 0 && !state.canOcclude()) {
            flags |= BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask();
            if (materials != null && materials.isTintedFace(state, QuadDirection.UP)) {
                flags |= BlockStateFlagBit.BIOME_TINTED.mask();
            }
        }
        return flags;
    }

    private static int classifyFoliageAndOverlayFlags(
            BlockState state, Block block, Identifier blockId, int currentFlags, BlockMaterialRegistry materials) {
        int flags = 0;
        if (isFoliageCanopyBlock(block)) {
            flags |= BlockStateFlagBit.FOLIAGE_CANOPY.mask() | BlockStateFlagBit.CUTOUT.mask();
            if (materials == null || materials.isTintedFace(state, QuadDirection.UP)) {
                flags |= BlockStateFlagBit.BIOME_TINTED.mask();
            }
        }
        if (isStructuralLatticeBlock(block, blockId)) {
            flags |= BlockStateFlagBit.STRUCTURAL_LATTICE.mask();
        }
        if (block instanceof RotatedPillarBlock) {
            flags |= BlockStateFlagBit.VERTICAL_COLUMN.mask();
        }
        if (block instanceof BambooStalkBlock) {
            flags |= BlockStateFlagBit.VERTICAL_COLUMN.mask() | BlockStateFlagBit.CUTOUT.mask();
            if (state.hasProperty(BambooStalkBlock.LEAVES)
                    && state.getValue(BambooStalkBlock.LEAVES) != BambooLeaves.NONE) {
                flags |= BlockStateFlagBit.FOLIAGE_CANOPY.mask();
            }
        }
        if (block instanceof BambooSaplingBlock) {
            flags |= BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask();
        }
        if (block instanceof BushBlock && (currentFlags & BlockStateFlagBit.FLUID.mask()) == 0) {
            flags |= BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask();
            if (materials != null && materials.isTintedFace(state, QuadDirection.UP)) {
                flags |= BlockStateFlagBit.BIOME_TINTED.mask();
            }
        }
        if (block instanceof CarpetBlock || block instanceof SnowLayerBlock) {
            flags |= BlockStateFlagBit.THIN_OVERLAY.mask();
        }
        if (block == Blocks.GRASS_BLOCK) {
            flags |= BlockStateFlagBit.BIOME_TINTED.mask() | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask();
        }
        return flags;
    }

    static boolean isGlassBlock(Block block) {
        return block instanceof StainedGlassBlock || block instanceof TransparentBlock;
    }

    static boolean isFoliageCanopyBlock(Block block) {
        return block instanceof LeavesBlock || block instanceof VineBlock;
    }

    static boolean isStructuralLatticeBlock(Block block, Identifier blockId) {
        return block instanceof IronBarsBlock
                || block instanceof ChainBlock
                || block instanceof ScaffoldingBlock
                || block instanceof WeatheringCopperGrateBlock
                || block instanceof FenceBlock
                || block instanceof FenceGateBlock
                || block instanceof WallBlock
                || (block instanceof WaterloggedTransparentBlock && blockId != null && blockId.getPath().contains("grate"));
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
            BlockState state, int flags, int proxyMatId,
            BlockMaterialRegistry materials, MacroMaskRegistry macroMasks) {
        if ((flags & BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()) != 0) {
            return 1.0f;
        }
        if (macroMasks != null && proxyMatId > 0 && materials != null) {
            var matEntry = materials.entry(proxyMatId);
            int macroId = matEntry != null ? ((matEntry.animAndMacroId() >>> 16) & 0xFFFF) : 0;
            if (macroId > 0) {
                return macroMasks.opaqueRatio(macroId);
            }
        }
        if ((flags & BlockStateFlagBit.FOLIAGE_CANOPY.mask()) != 0) {
            return 0.70f;
        }
        if ((flags & BlockStateFlagBit.BLOCKS_MOTION.mask()) != 0) {
            VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (!shape.isEmpty()) {
                AABB b = shape.bounds();
                double vol = (b.maxX - b.minX) * (b.maxY - b.minY) * (b.maxZ - b.minZ);
                return vol >= 0.45 ? 0.65f : 0.20f;
            }
        }
        return 0.15f;
    }

    private static int classifyFluidFlags(FluidState fluidState) {
        int flags = BlockStateFlagBit.FLUID.mask();
        FluidModel fm = resolveLiveFluidModel(fluidState);
        if (fm != null) {
            if (fm.layer() == ChunkSectionLayer.TRANSLUCENT) {
                flags |= BlockStateFlagBit.TRANSLUCENT.mask();
            }
            if (fm.tintSource() != null) {
                BlockState legacy = fluidState.createLegacyBlock();
                if ((fm.tintSource().color(legacy) & 0xFFFFFF) == 0xFFFFFF || safeIsWaterTagged(fluidState)) {
                    flags |= BlockStateFlagBit.BIOME_TINTED.mask();
                }
            }
            return flags;
        }
        // Headless / pre-reload fallback (before FluidStateModelSet or datapack tags bind):
        if (safeIsWaterTagged(fluidState) || fluidState.getType().isSame(Fluids.WATER)) {
            flags |= BlockStateFlagBit.TRANSLUCENT.mask() | BlockStateFlagBit.BIOME_TINTED.mask();
        }
        return flags;
    }

    static boolean safeIsWaterTagged(FluidState fluidState) {
        try {
            return fluidState != null && fluidState.is(FluidTags.WATER);
        } catch (IllegalStateException _) {
            return false;
        }
    }

    private static FluidModel resolveLiveFluidModel(FluidState fluidState) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getModelManager() == null) {
                return null;
            }
            var fms = mc.getModelManager().getFluidStateModelSet();
            return fms != null ? fms.get(fluidState) : null;
        } catch (Throwable _) {
            return null;
        }
    }

    private static int resolveFallbackArgb(Block block, int flags, int bakedSpriteArgb) {
        if (bakedSpriteArgb != 0
                && BlockStateFlagBit.FLUID.isSet(flags)
                && BlockStateFlagBit.TRANSLUCENT.isSet(flags)) {
            return bakedSpriteArgb;
        }
        int alpha = (flags & BlockStateFlagBit.SURFACE_FLORA.mask()) != 0 ? 0xCC
                : (flags & BlockStateFlagBit.GLASS_SHELL.mask()) != 0 ? 0x55 : 0xFF;
        if (bakedSpriteArgb != 0) {
            return (alpha << 24) | (bakedSpriteArgb & 0xFFFFFF);
        }
        if ((flags & BlockStateFlagBit.BIOME_TINTED.mask()) != 0) {
            return (alpha << 24) | HEADLESS_BIOME_TINT_LUMA_RGB;
        }
        int mapColorRgb = block.defaultMapColor().col & 0xFFFFFF;
        return (alpha << 24) | mapColorRgb;
    }

    private static int sampleStateTopSpriteArgb(
            BlockState state, Block block, int flags, Map<SpriteContents, Integer> spriteMeanCache) {
        boolean wantsSpriteSample = (flags & (BlockStateFlagBit.BIOME_TINTED.mask()
                | BlockStateFlagBit.SURFACE_FLORA.mask()
                | BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                | BlockStateFlagBit.FLUID.mask())) != 0;
        if (!wantsSpriteSample || ORIGINAL_IMAGE_FIELD == null) {
            return 0;
        }
        TextureAtlasSprite sprite = resolvePrimaryTopSprite(state, block);
        if (sprite == null || sprite.contents() == null) {
            return 0;
        }
        SpriteContents contents = sprite.contents();
        if (spriteMeanCache != null) {
            Integer hit = spriteMeanCache.get(contents);
            if (hit != null) {
                return hit;
            }
        }
        boolean biomeTinted = (flags & BlockStateFlagBit.BIOME_TINTED.mask()) != 0;
        int minAlpha = (flags & (BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.GLASS_SHELL.mask())) != 0 ? 16 : 128;
        int argb = computeSpriteMeanArgb(contents, biomeTinted, minAlpha);
        if (spriteMeanCache != null) {
            spriteMeanCache.put(contents, argb);
        }
        return argb;
    }

    private static TextureAtlasSprite resolvePrimaryTopSprite(BlockState state, Block block) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getModelManager() == null) {
                return null;
            }
            if (block instanceof LiquidBlock && !state.getFluidState().isEmpty()) {
                var fms = mc.getModelManager().getFluidStateModelSet();
                var fm = fms != null ? fms.get(state.getFluidState()) : null;
                return (fm != null && fm.stillMaterial() != null) ? fm.stillMaterial().sprite() : null;
            }
            BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
            if (modelSet == null) {
                return null;
            }
            BlockStateModel model = modelSet.get(state);
            if (model == null) {
                return null;
            }
            List<BlockStateModelPart> parts = new ArrayList<>(4);
            model.collectParts(RandomSource.create(0L), parts);
            for (BlockStateModelPart part : parts) {
                List<BakedQuad> upQuads = part.getQuads(Direction.UP);
                if (!upQuads.isEmpty() && upQuads.getFirst().materialInfo().sprite() != null) {
                    return upQuads.getFirst().materialInfo().sprite();
                }
                List<BakedQuad> genQuads = part.getQuads(null);
                if (!genQuads.isEmpty() && genQuads.getFirst().materialInfo().sprite() != null) {
                    return genQuads.getFirst().materialInfo().sprite();
                }
            }
            return model.particleMaterial() != null ? model.particleMaterial().sprite() : null;
        } catch (Throwable _) {
            return null;
        }
    }

    static int computeSpriteMeanArgb(SpriteContents contents, boolean grayscaleMeanLuma, int minAlpha) {
        try {
            if (!(ORIGINAL_IMAGE_FIELD.get(contents) instanceof NativeImage img)) {
                return 0;
            }
            int w = Math.min(contents.width(), img.getWidth());
            int h = Math.min(contents.height(), img.getHeight());
            if (w <= 0 || h <= 0) {
                return 0;
            }
            long rSum = 0L, gSum = 0L, bSum = 0L, wSum = 0L, aTotal = 0L;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int argb = img.getPixel(x, y);
                    int a = (argb >>> 24) & 0xFF;
                    aTotal += a;
                    if (a < minAlpha) {
                        continue;
                    }
                    rSum += (long) ((argb >>> 16) & 0xFF) * a;
                    gSum += (long) ((argb >>> 8) & 0xFF) * a;
                    bSum += (long) (argb & 0xFF) * a;
                    wSum += a;
                }
            }
            if (wSum <= 0L) {
                return 0;
            }
            int meanAlpha = Math.clamp((int) Math.round((double) aTotal / ((long) w * h)), 1, 255);
            int r = Math.clamp((int) Math.round((double) rSum / wSum), 0, 255);
            int g = Math.clamp((int) Math.round((double) gSum / wSum), 0, 255);
            int b = Math.clamp((int) Math.round((double) bSum / wSum), 0, 255);
            if (grayscaleMeanLuma) {
                int luma = Math.clamp((int) Math.round(0.2126 * r + 0.7152 * g + 0.0722 * b), 32, 240);
                return (meanAlpha << 24) | (luma << 16) | (luma << 8) | luma;
            }
            return (meanAlpha << 24) | (r << 16) | (g << 8) | b;
        } catch (Throwable _) {
            return 0;
        }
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
