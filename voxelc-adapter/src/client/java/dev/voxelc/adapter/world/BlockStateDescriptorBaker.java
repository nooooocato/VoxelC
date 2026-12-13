package dev.voxelc.adapter.world;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.Stream1LodConfig;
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
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.ChainBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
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
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.SpawnerBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.TallGrassBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.WaterloggedTransparentBlock;
import net.minecraft.world.level.block.WeatheringCopperGrateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BambooLeaves;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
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

    private BlockStateDescriptorBaker() { }

    private record ProxyMatKey(
            Block block, Direction.Axis axis, boolean snowy, boolean waterlogged, boolean upperHalf) {
    }

    private record ResolvedProxyMats(int topMatId, int sideMatId, int overlayMatId, boolean topTinted, int spriteRgb) {
    }

    /** Bakes descriptors for all currently registered Minecraft {@link BlockState}s (returns empty if unbootstrapped). */
    public static BlockStateDescriptorTable bakeFromRegistry(
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            Stream1LodConfig lodConfig,
            BlockStateLookupCache lookups) {
        return bakeFromRegistry(materials, macroMasks, lodConfig, lookups, null, null);
    }

    /**
     * Bakes descriptors for all registered {@link BlockState}s, including reload-time
     * {@link BlockStateFlagBit#CUSTOM_3D_MODEL}, {@link BlockStateFlagBit#VOLUMETRIC_HIGH_FILL_CUTOUT},
     * true alpha-weighted {@code bakedSpriteArgb}, and sprite-keyed {@code K3a} Tier-A cutout registration.
     */
    public static BlockStateDescriptorTable bakeFromRegistry(
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            Stream1LodConfig lodConfig,
            BlockStateLookupCache lookups,
            BlockProfileRegistry profiles,
            Custom3DModelCache custom3DModels) {
        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        if (totalStates <= 0) {
            return BlockStateDescriptorTable.EMPTY;
        }
        // Avoid caching fallback full-atlas UVs in BlockMaterialRegistry before Minecraft finishes loading models.
        BlockMaterialRegistry activeMaterials = isClientModelSetReady() ? materials : null;
        BlockStateModelSet liveModelSet = (activeMaterials != null && profiles != null
                && custom3DModels != null) ? resolveLiveModelSet() : null;
        RandomSource scratchRandom = liveModelSet != null ? RandomSource.create(42L) : null;
        List<BlockStateModelPart> scratchParts = liveModelSet != null ? new ArrayList<>(4) : null;
        Map<String, Integer> spriteArgbCache = liveModelSet != null ? new HashMap<>(1024) : null;
        // Deduplicate proxy material resolution per (Block, pillarAxis, snowy) so 30k+ BlockStates
        // register only ~2k MaterialTable entries instead of overflowing MAX_ENTRIES (65,536)!
        Map<ProxyMatKey, ResolvedProxyMats> proxyMatCache = activeMaterials != null ? new HashMap<>(2048) : null;
        BlockStateDescriptorTable.Builder builder = new BlockStateDescriptorTable.Builder(totalStates);
        for (int stateId = 0; stateId < totalStates; stateId++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(stateId);
            if (state == null) {
                continue;
            }
            bakeSingleState(builder, stateId, state, activeMaterials, macroMasks, lodConfig, lookups,
                    proxyMatCache, spriteArgbCache, liveModelSet, profiles, custom3DModels, scratchRandom, scratchParts);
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
            Stream1LodConfig lodConfig,
            BlockStateLookupCache lookups) {
        bakeSingleState(builder, stateId, state, materials, macroMasks, lodConfig, lookups,
                null, null, null, null, null, null, null);
    }

    private static void bakeSingleState(
            BlockStateDescriptorTable.Builder builder,
            int stateId,
            BlockState state,
            BlockMaterialRegistry materials,
            MacroMaskRegistry macroMasks,
            Stream1LodConfig lodConfig,
            BlockStateLookupCache lookups,
            Map<ProxyMatKey, ResolvedProxyMats> proxyMatCache,
            Map<String, Integer> spriteArgbCache,
            BlockStateModelSet liveModelSet,
            BlockProfileRegistry profiles,
            Custom3DModelCache custom3DModels,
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
        int emission = state.getLightEmission() & 0xF;
        int topMatId = 0;
        int sideMatId = 0;
        int overlayMatId = 0;
        int bakedSpriteArgb = 0;
        if (materials != null && (flags & BlockStateFlagBit.SURFACE_FLORA.mask()) == 0) {
            ResolvedProxyMats mats = resolveCachedProxyMats(
                    state, block, flags, materials, proxyMatCache);
            topMatId = mats.topMatId();
            sideMatId = mats.sideMatId();
            overlayMatId = mats.overlayMatId();
            bakedSpriteArgb = mats.spriteRgb();
            if ((flags & BlockStateFlagBit.WOODEN_FENCE.mask()) != 0) {
                int fenceMatId = materials.resolveFenceLod1MaterialId(state, blockId != null ? blockId.toString() : null);
                if (fenceMatId > 0) {
                    sideMatId = fenceMatId;
                }
            }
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
                cached = new ResolvedProxyMats(0, 0, 0, tinted, 0);
                if (proxyMatCache != null) {
                    proxyMatCache.put(key, cached);
                }
            }
            if (cached.topTinted()) {
                flags |= BlockStateFlagBit.BIOME_TINTED.mask();
            }
        }
        float opaqueRatio = (flags & BlockStateFlagBit.WOODEN_FENCE.mask()) != 0
                ? FenceLod1SpriteBaker.FENCE_PANEL_OPAQUE_RATIO
                : resolveOpaqueRatio(state, flags, topMatId, materials, macroMasks);
        if (liveModelSet != null) {
            flags |= BlockStateFlagBit.MODEL_FLAGS_BAKED.mask();
            BlockRenderProfile profile = profiles.resolve(state);
            if (profile.streamRoute() == BlockRenderProfile.StreamRoute.STREAM0_SOLID
                    && custom3DModels.isCustom3DModel(state, liveModelSet, scratchRandom, scratchParts)) {
                flags |= BlockStateFlagBit.CUSTOM_3D_MODEL.mask();
            }
            if (isVolumetricHighFillCutout(state, profile, flags, opaqueRatio)) {
                flags |= BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT.mask()
                        | BlockStateFlagBit.PERFORATED_SOLID.mask();
            }
            int modelSpriteArgb = registerCutoutSpritesAndSampleArgb(
                    state, profile, flags, emission, materials, liveModelSet,
                    scratchRandom, scratchParts, spriteArgbCache);
            if (modelSpriteArgb != 0) {
                bakedSpriteArgb = modelSpriteArgb;
            }
        }
        int fallbackArgb = resolveFallbackArgb(block, flags, bakedSpriteArgb);
        float avgH = resolveAverageHeight(flags);

        builder.set(stateId, flags, emission, 0, opaqueRatio,
                topMatId, sideMatId, overlayMatId, fallbackArgb, avgH, 0.7f);
    }

    /**
     * Computes true alpha-weighted average {@code ARGB8} color across non-transparent texels
     * ({@code alpha > 0}) of an {@code RGBA8} sprite buffer, eliminating coarse {@code MapColor}
     * / grey splats on flowers, grass, kelp, stained glass, and custom resource packs.
     */
    public static int computeAlphaWeightedSpriteArgb(byte[] rgba) {
        if (rgba == null || rgba.length < 4) {
            return 0;
        }
        long rSum = 0L;
        long gSum = 0L;
        long bSum = 0L;
        long aSum = 0L;
        long totalAlpha = 0L;
        int pixelCount = rgba.length / 4;
        for (int p = 0; p < pixelCount; p++) {
            int off = p * 4;
            int r = rgba[off] & 0xFF;
            int g = rgba[off + 1] & 0xFF;
            int b = rgba[off + 2] & 0xFF;
            int a = rgba[off + 3] & 0xFF;
            totalAlpha += a;
            if (a > 0) {
                rSum += (long) r * a;
                gSum += (long) g * a;
                bSum += (long) b * a;
                aSum += a;
            }
        }
        if (aSum <= 0L) {
            return 0;
        }
        int avgA = (int) Math.clamp(Math.round((double) totalAlpha / (double) pixelCount), 1L, 255L);
        int avgR = (int) Math.clamp(Math.round((double) rSum / (double) aSum), 0L, 255L);
        int avgG = (int) Math.clamp(Math.round((double) gSum / (double) aSum), 0L, 255L);
        int avgB = (int) Math.clamp(Math.round((double) bSum / (double) aSum), 0L, 255L);
        return (avgA << 24) | (avgR << 16) | (avgG << 8) | avgB;
    }

    private static int registerCutoutSpritesAndSampleArgb(
            BlockState state,
            BlockRenderProfile profile,
            int flags,
            int emission,
            BlockMaterialRegistry materials,
            BlockStateModelSet liveModelSet,
            RandomSource random,
            List<BlockStateModelPart> scratchParts,
            Map<String, Integer> spriteArgbCache) {
        boolean isStaticCutout = (flags & BlockStateFlagBit.CUTOUT.mask()) != 0
                || (profile != null && profile.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT);
        boolean needsSpriteArgb = isStaticCutout
                || (flags & (BlockStateFlagBit.SURFACE_FLORA.mask()
                        | BlockStateFlagBit.SUBMERGED_FLORA.mask()
                        | BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask())) != 0;
        if (!needsSpriteArgb) {
            return 0;
        }
        BlockStateModel model = liveModelSet.get(state);
        if (model == null) {
            return 0;
        }
        scratchParts.clear();
        random.setSeed(42L);
        model.collectParts(random, scratchParts);
        int sampledArgb = 0;
        int matClass = (flags & BlockStateFlagBit.FOLIAGE_CANOPY.mask()) != 0
                ? MaterialEntryLayout.MAT_CLASS_FOLIAGE
                : ((flags & BlockStateFlagBit.GLASS_SHELL.mask()) != 0
                        ? MaterialEntryLayout.MAT_CLASS_GLASS
                        : MaterialEntryLayout.MAT_CLASS_DEFAULT);
        int cutoffMode = GeneralQuadLayout.ALPHA_CUTOFF_0_5;

        for (int p = 0; p < scratchParts.size(); p++) {
            BlockStateModelPart part = scratchParts.get(p);
            sampledArgb = inspectPartQuadsForSprite(
                    part.getQuads(null), isStaticCutout, matClass, emission, cutoffMode,
                    materials, spriteArgbCache, sampledArgb);
            for (Direction dir : Direction.values()) {
                sampledArgb = inspectPartQuadsForSprite(
                        part.getQuads(dir), isStaticCutout, matClass, emission, cutoffMode,
                        materials, spriteArgbCache, sampledArgb);
            }
        }
        return sampledArgb;
    }

    private static int inspectPartQuadsForSprite(
            List<BakedQuad> quads,
            boolean isStaticCutout,
            int matClass,
            int emission,
            int cutoffMode,
            BlockMaterialRegistry materials,
            Map<String, Integer> spriteArgbCache,
            int currentArgb) {
        if (quads == null || quads.isEmpty()) {
            return currentArgb;
        }
        int argb = currentArgb;
        for (int i = 0; i < quads.size(); i++) {
            BakedQuad q = quads.get(i);
            TextureAtlasSprite sprite = q != null && q.materialInfo() != null ? q.materialInfo().sprite() : null;
            if (sprite == null || sprite.contents() == null) {
                continue;
            }
            if (isStaticCutout && materials != null && !sprite.contents().isAnimated()) {
                materials.resolveCutoutSpriteMaterialId(sprite, matClass, emission, cutoffMode);
            }
            if (argb == 0) {
                argb = resolveCachedSpriteArgb(sprite.contents(), spriteArgbCache);
            }
        }
        return argb;
    }

    private static final Field SPRITE_ORIGINAL_IMAGE_FIELD = findSpriteOriginalImageField();

    private static Field findSpriteOriginalImageField() {
        try {
            Field f = SpriteContents.class.getDeclaredField("originalImage");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException _) {
            return null;
        }
    }

    private static int resolveCachedSpriteArgb(SpriteContents contents, Map<String, Integer> cache) {
        String key = contents.name().toString();
        if (cache != null) {
            Integer hit = cache.get(key);
            if (hit != null) {
                return hit;
            }
        }
        int argb = computeAlphaWeightedSpriteArgbFromContents(contents);
        if (cache != null) {
            cache.put(key, argb);
        }
        return argb;
    }

    private static int computeAlphaWeightedSpriteArgbFromContents(SpriteContents contents) {
        if (SPRITE_ORIGINAL_IMAGE_FIELD == null || contents == null) {
            return 0;
        }
        try {
            if (!(SPRITE_ORIGINAL_IMAGE_FIELD.get(contents) instanceof NativeImage img)) {
                return 0;
            }
            int w = Math.min(contents.width(), img.getWidth());
            int h = Math.min(contents.height(), img.getHeight());
            if (w <= 0 || h <= 0) {
                return 0;
            }
            long rSum = 0L, gSum = 0L, bSum = 0L, aSum = 0L, totalAlpha = 0L;
            int pixelCount = w * h;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int px = img.getPixel(x, y);
                    int a = (px >>> 24) & 0xFF;
                    totalAlpha += a;
                    if (a > 0) {
                        rSum += (long) ((px >>> 16) & 0xFF) * a;
                        gSum += (long) ((px >>> 8) & 0xFF) * a;
                        bSum += (long) (px & 0xFF) * a;
                        aSum += a;
                    }
                }
            }
            if (aSum <= 0L) {
                return 0;
            }
            int avgA = (int) Math.clamp(Math.round((double) totalAlpha / (double) pixelCount), 1L, 255L);
            int avgR = (int) Math.clamp(Math.round((double) rSum / (double) aSum), 0L, 255L);
            int avgG = (int) Math.clamp(Math.round((double) gSum / (double) aSum), 0L, 255L);
            int avgB = (int) Math.clamp(Math.round((double) bSum / (double) aSum), 0L, 255L);
            return (avgA << 24) | (avgR << 16) | (avgG << 8) | avgB;
        } catch (ReflectiveOperationException | RuntimeException _) {
            return 0;
        }
    }

    private static boolean isVolumetricHighFillCutout(
            BlockState state, BlockRenderProfile profile, int flags, float opaqueRatio) {
        if (state == null || profile == null
                || profile.streamRoute() != BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                || profile.renderLayer() != dev.voxelc.core.layout.GeneralQuadLayout.LAYER_CUTOUT
                || profile.emissive()
                || profile.cutoutLodTagOverride() >= 0) {
            return false;
        }
        if ((flags & BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()) == 0
                && !state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return false;
        }
        return (state.getBlock() instanceof LeavesBlock)
                || PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(opaqueRatio);
    }

    private static ProxyMatKey proxyKeyFor(BlockState state, Block block) {
        Direction.Axis axis = (block instanceof RotatedPillarBlock && state.hasProperty(RotatedPillarBlock.AXIS))
                ? state.getValue(RotatedPillarBlock.AXIS)
                : null;
        boolean snowy = state.hasProperty(BlockStateProperties.SNOWY)
                && Boolean.TRUE.equals(state.getValue(BlockStateProperties.SNOWY));
        boolean waterlogged = state.hasProperty(BlockStateProperties.WATERLOGGED)
                && Boolean.TRUE.equals(state.getValue(BlockStateProperties.WATERLOGGED));
        boolean upperHalf = state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER;
        return new ProxyMatKey(block, axis, snowy, waterlogged, upperHalf);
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
            BlockMaterialRegistry materials, Map<ProxyMatKey, ResolvedProxyMats> cache) {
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
        ResolvedProxyMats resolved = new ResolvedProxyMats(topMatId, sideMatId, overlayMatId, topTinted, 0);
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
        if (isAlwaysSubmergedAquatic || isSubmergedFloraBlock(blockId)) {
            flags |= BlockStateFlagBit.SUBMERGED_FLORA.mask();
        }
        if (isMacroVerticalRibbonBlock(state, block, blockId)) {
            flags |= BlockStateFlagBit.MACRO_VERTICAL_RIBBON.mask();
        }
        if (isPerforatedSolidBlock(block, blockId)) {
            flags |= BlockStateFlagBit.PERFORATED_SOLID.mask();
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
            if (block instanceof LeavesBlock
                    && (!state.hasProperty(LeavesBlock.PERSISTENT)
                            || !Boolean.TRUE.equals(state.getValue(LeavesBlock.PERSISTENT)))) {
                flags |= BlockStateFlagBit.NATURAL_LEAVES.mask();
            }
            if (materials == null || materials.isTintedFace(state, QuadDirection.UP)) {
                flags |= BlockStateFlagBit.BIOME_TINTED.mask();
            }
        }
        if (isStructuralLatticeBlock(block, blockId)) {
            flags |= BlockStateFlagBit.STRUCTURAL_LATTICE.mask();
        }
        if (block instanceof FenceBlock && block != Blocks.NETHER_BRICK_FENCE) {
            flags |= BlockStateFlagBit.WOODEN_FENCE.mask();
        }
        if (isVerticalLogState(state, block, blockId)) {
            flags |= BlockStateFlagBit.VERTICAL_LOG.mask();
        }
        if (isArchitecturalStructureBlock(block, blockId)) {
            flags |= BlockStateFlagBit.STRUCTURE.mask();
        }
        if (block instanceof BambooStalkBlock || block instanceof CactusBlock || block instanceof SugarCaneBlock) {
            flags |= BlockStateFlagBit.VERTICAL_COLUMN.mask() | BlockStateFlagBit.CUTOUT.mask();
            if (block instanceof BambooStalkBlock
                    && state.hasProperty(BambooStalkBlock.LEAVES)
                    && state.getValue(BambooStalkBlock.LEAVES) != BambooLeaves.NONE) {
                flags |= BlockStateFlagBit.FOLIAGE_CANOPY.mask();
            }
        }
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) {
            flags |= BlockStateFlagBit.DOUBLE_PLANT_UPPER.mask();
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

    /** Strict FM-1a predicate: only full-cube glass/ice/slime/honey blocks qualify as {@code CUBE_GLASS}. */
    static boolean isStrictFullCubeGlass(BlockState state) {
        if (state == null) {
            return false;
        }
        Block block = state.getBlock();
        boolean glassFamily = block instanceof StainedGlassBlock
                || block instanceof TransparentBlock
                || block instanceof HalfTransparentBlock;
        if (!glassFamily) {
            return false;
        }
        return state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }

    static boolean isSubmergedFloraBlock(Identifier blockId) {
        if (blockId == null) {
            return false;
        }
        String p = blockId.getPath();
        return p.contains("kelp")
                || p.contains("seagrass")
                || (p.contains("coral") && !p.contains("coral_block"))
                || p.equals("sea_pickle");
    }

    static boolean isMacroVerticalRibbonBlock(BlockState state, Block block, Identifier blockId) {
        if (block instanceof DoublePlantBlock
                || block instanceof TallGrassBlock
                || block instanceof VineBlock
                || block instanceof BambooStalkBlock
                || block instanceof SugarCaneBlock
                || state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
            return true;
        }
        if (blockId == null) {
            return false;
        }
        String p = blockId.getPath();
        return p.contains("vines") || p.contains("hanging_roots") || p.contains("pitcher_plant");
    }

    static boolean isPerforatedSolidBlock(Block block, Identifier blockId) {
        return block instanceof LeavesBlock
                || block instanceof WeatheringCopperGrateBlock
                || block instanceof ScaffoldingBlock
                || block instanceof SpawnerBlock
                || block instanceof IronBarsBlock
                || block instanceof ChainBlock
                || (block instanceof WaterloggedTransparentBlock && blockId != null && blockId.getPath().contains("grate"));
    }

    static boolean isVerticalLogState(BlockState state, Block block, Identifier blockId) {
        if (!(block instanceof RotatedPillarBlock) || !state.hasProperty(RotatedPillarBlock.AXIS)
                || state.getValue(RotatedPillarBlock.AXIS) != Direction.Axis.Y) {
            return false;
        }
        try {
            if (state.is(BlockTags.LOGS)) {
                return true;
            }
        } catch (IllegalStateException _) {
            // Headless registry bootstrap before datapack tags bind: fall back to canonical path suffix.
        }
        if (blockId == null) {
            return false;
        }
        String p = blockId.getPath();
        return p.endsWith("_log") || p.endsWith("_wood") || p.endsWith("_stem")
                || p.endsWith("_hyphae") || p.equals("bamboo_block") || p.equals("stripped_bamboo_block");
    }

    static boolean isArchitecturalStructureBlock(Block block, Identifier blockId) {
        if (block instanceof StairBlock || block instanceof SlabBlock || block instanceof WallBlock
                || block instanceof FenceBlock || block instanceof FenceGateBlock
                || block instanceof StainedGlassBlock || block instanceof TransparentBlock) {
            return true;
        }
        if (blockId == null) {
            return false;
        }
        String p = blockId.getPath();
        return p.contains("brick") || p.contains("planks") || p.contains("terracotta")
                || p.contains("concrete") || p.contains("wool") || p.contains("quartz")
                || p.contains("purpur") || p.contains("copper") || p.contains("prismarine")
                || p.contains("cobblestone") || p.contains("polished_") || p.contains("chiseled_")
                || p.contains("cut_") || p.contains("smooth_");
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

    static int resolveFallbackArgb(Block block, int flags, int bakedSpriteArgb) {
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
