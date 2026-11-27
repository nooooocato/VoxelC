package dev.voxelc.adapter.world;

import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.adapter.registry.VoxelCRenderWiring;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.meshing.SectionSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

/**
 * Adapts Minecraft 26.3's immutable {@link RenderSectionRegion} snapshot into
 * {@link SubchunkExtractor.SubchunkSource} for background section extraction.
 */
public final class MinecraftSubchunkSource implements SubchunkExtractor.SubchunkSource {

    private final SectionPos sectionPos;
    private final RenderSectionRegion region;
    private final BlockProfileRegistry blockProfiles;
    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
    private final int[] biomePalette = new int[256];
    private int biomePaletteCount = 1;

    /**
     * Creates a section source backed by {@code region} at {@code sectionPos}.
     *
     * @param sectionPos section coordinates
     * @param region     immutable 3x3x3 section region snapshot
     */
    public MinecraftSubchunkSource(SectionPos sectionPos, RenderSectionRegion region) {
        this(sectionPos, region, VoxelCRenderWiring.shared().blockProfiles());
    }

    /**
     * Creates a section source with an explicit {@link BlockProfileRegistry} (Pure DI).
     */
    public MinecraftSubchunkSource(
            SectionPos sectionPos,
            RenderSectionRegion region,
            BlockProfileRegistry blockProfiles
    ) {
        this.sectionPos = Objects.requireNonNull(sectionPos, "sectionPos");
        this.region = Objects.requireNonNull(region, "region");
        this.blockProfiles = Objects.requireNonNull(blockProfiles, "blockProfiles");
        Arrays.fill(this.biomePalette, 0xFFFFFFFF);
    }

    /** @return 256-entry packed ARGB biome palette populated during solid face material resolution. */
    public int[] biomePalette() {
        return biomePalette;
    }

    @Override
    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        BlockRenderProfile.StreamRoute route = profile.streamRoute();
        if (route == BlockRenderProfile.StreamRoute.AIR) {
            return SubchunkExtractor.BlockClassification.AIR;
        }

        boolean fullSolid = route == BlockRenderProfile.StreamRoute.STREAM0_SOLID;
        boolean hasBe = route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY;
        FluidQuadExtractor.FluidKind fluidKind = switch (route) {
            case FLUID_WATER -> FluidQuadExtractor.FluidKind.WATER;
            case FLUID_LAVA -> FluidQuadExtractor.FluidKind.LAVA;
            default -> FluidQuadExtractor.FluidKind.NONE;
        };

        float fluidHeight = 0.0f;
        int fluidColor = 0xFFFFFFFF;
        float flowX = 0.0f;
        float flowZ = 0.0f;
        if (fluidKind != FluidQuadExtractor.FluidKind.NONE) {
            FluidState fluid = region.getFluidState(mutablePos);
            fluidHeight = fluid.getHeight(region, mutablePos);
            Vec3 flow = fluid.getFlow(region, mutablePos);
            flowX = (float) flow.x;
            flowZ = (float) flow.z;
            if (fluidKind == FluidQuadExtractor.FluidKind.WATER) {
                int rgb = region.getBlockTint(mutablePos, BiomeColors.WATER_COLOR_RESOLVER);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                fluidColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
        }

        boolean hasStaticModel = route == BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                || ((route == BlockRenderProfile.StreamRoute.BLOCK_ENTITY
                        || fluidKind != FluidQuadExtractor.FluidKind.NONE)
                    && profile.hasRandomOffset());
        float shadeBrightness = state.getShadeBrightness(region, mutablePos);
        boolean fluidSolidOccludes = state.isSolid();
        int lightEmission = state.getLightEmission() & 0xF;
        return new SubchunkExtractor.BlockClassification(
                fullSolid,
                hasBe,
                fluidKind,
                fluidHeight,
                shadeBrightness,
                profile.lightPermeable(),
                hasStaticModel,
                fluidColor,
                flowX,
                flowZ,
                fluidSolidOccludes,
                lightEmission);
    }

    @Override
    public int samplePackedLight(int x, int y, int z) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        LevelLightEngine lightEngine = region.getLightEngine();
        int sky = lightEngine.getLayerListener(LightLayer.SKY).getLightValue(mutablePos) & 0xF;
        int block = lightEngine.getLayerListener(LightLayer.BLOCK).getLightValue(mutablePos) & 0xF;
        return (sky << 4) | block;
    }

    @Override
    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(int x, int y, int z, QuadDirection dir) {
        mutablePos.set(
                sectionPos.minBlockX() + x,
                sectionPos.minBlockY() + y,
                sectionPos.minBlockZ() + z);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        if (profile.streamRoute() == BlockRenderProfile.StreamRoute.AIR) {
            return new SectionSnapshot.FaceMaterial(0, 0, false);
        }
        int materialId = BlockMaterialRegistry.shared().resolveMaterialId(state, dir);
        boolean tinted = profile.isTintedFace(dir);
        int biomeIdx = 0;
        if (tinted) {
            int rgb = resolveBlockQuadTintRgb(state, 0, profile.isFoliageTint());
            biomeIdx = internBiomeColor(0xFF000000 | (rgb & 0x00FFFFFF));
        }
        return new SectionSnapshot.FaceMaterial(materialId, biomeIdx, tinted);
    }

    private int internBiomeColor(int argb) {
        for (int i = 0; i < biomePaletteCount; i++) {
            if (biomePalette[i] == argb) {
                return i;
            }
        }
        if (biomePaletteCount < biomePalette.length) {
            int idx = biomePaletteCount++;
            biomePalette[idx] = argb;
            return idx;
        }
        return biomePaletteCount - 1;
    }

    private static final Direction[] ALL_DIRECTIONS = Direction.values();

    @Override
    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
        int wx = sectionPos.minBlockX() + x;
        int wy = sectionPos.minBlockY() + y;
        int wz = sectionPos.minBlockZ() + z;
        mutablePos.set(wx, wy, wz);
        BlockState state = region.getBlockState(mutablePos);
        BlockRenderProfile profile = blockProfiles.resolve(state);
        if (profile.streamRoute() == BlockRenderProfile.StreamRoute.AIR || !profile.hasRandomOffset()) {
            return List.of();
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getModelManager() == null) {
            return List.of();
        }
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        if (modelSet == null) {
            return List.of();
        }
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return List.of();
        }
        List<BlockStateModelPart> parts = new ArrayList<>(2);
        model.collectParts(RandomSource.create(state.getSeed(mutablePos)), parts);
        if (parts.isEmpty()) {
            return List.of();
        }

        int layer = profile.renderLayer();
        boolean emissive = profile.emissive();
        boolean foliageTint = profile.isFoliageTint();
        Vec3 blockOffset = profile.hasRandomOffset() ? state.getOffset(mutablePos) : Vec3.ZERO;
        float baseX = x + (float) blockOffset.x;
        float baseY = y + (float) blockOffset.y;
        float baseZ = z + (float) blockOffset.z;
        int selfLight = samplePackedLight(x, y, z) & 0xFF;
        int selfLightWord = packUniformByteWord(selfLight);
        List<SubchunkExtractor.StaticModelQuad> out = new ArrayList<>();

        for (BlockStateModelPart part : parts) {
            boolean useAo = part.useAmbientOcclusion() && state.getLightEmission() == 0;
            collectUnculledStaticQuads(
                    part.getQuads(null), state, x, y, z, baseX, baseY, baseZ,
                    foliageTint, layer, emissive, useAo, selfLightWord, out);
            for (Direction mcDir : ALL_DIRECTIONS) {
                QuadDirection qDir = fromMcDirection(mcDir);
                mutablePos.set(wx + qDir.normalX(), wy + qDir.normalY(), wz + qDir.normalZ());
                if (region.getBlockState(mutablePos).isSolidRender()) {
                    continue;
                }
                List<BakedQuad> faceQuads = part.getQuads(mcDir);
                if (faceQuads.isEmpty()) {
                    continue;
                }
                mutablePos.set(wx, wy, wz);
                collectCardinalStaticQuads(
                        faceQuads, state, x, y, z, baseX, baseY, baseZ, qDir, foliageTint, layer, emissive, useAo, out);
            }
        }
        return out;
    }

    private static int packUniformByteWord(int b) {
        int v = b & 0xFF;
        return v | (v << 8) | (v << 16) | (v << 24);
    }

    private static int directionalShadeByte(QuadDirection dir) {
        return switch (dir) {
            case UP -> 255;          // 1.0
            case DOWN -> 128;        // 0.5
            case NORTH, SOUTH -> 204;// 0.8
            case EAST, WEST -> 153;  // 0.6
        };
    }

    private boolean castsAoAt(int lx, int ly, int lz) {
        mutablePos.set(
                sectionPos.minBlockX() + lx,
                sectionPos.minBlockY() + ly,
                sectionPos.minBlockZ() + lz);
        return region.getBlockState(mutablePos).getShadeBrightness(region, mutablePos) < 0.8f;
    }

    private void collectCardinalStaticQuads(
            List<BakedQuad> quads,
            BlockState state,
            int lx, int ly, int lz,
            float baseX, float baseY, float baseZ,
            QuadDirection qDir,
            boolean foliageTint,
            int layer,
            boolean emissive,
            boolean useAo,
            List<SubchunkExtractor.StaticModelQuad> out
    ) {
        int bx = lx + qDir.normalX();
        int by = ly + qDir.normalY();
        int bz = lz + qDir.normalZ();
        int blockEmission = state.getLightEmission() & 0xF;
        int rawCenterLight = samplePackedLight(bx, by, bz) & 0xFF;
        int centerLight = (rawCenterLight & 0xF0) | Math.max(rawCenterLight & 0xF, blockEmission);
        float dirShade = directionalShadeByte(qDir) / 255.0f;

        for (BakedQuad q : quads) {
            int emission = Math.max(blockEmission, q.materialInfo().lightEmission() & 0xF);
            boolean fullBright = emissive || emission >= 15;
            int shadeWord;
            int lightWord;
            if (useAo && !fullBright) {
                long packed = computeQuadVertexAoAndLight(q, bx, by, bz, qDir, dirShade, centerLight, emission, false);
                shadeWord = (int) packed;
                lightWord = (int) (packed >>> 32);
            } else {
                shadeWord = packUniformByteWord(Math.max(1, Math.min(255, Math.round(dirShade * 255.0f))));
                lightWord = fullBright ? packUniformByteWord(0xFF) : packUniformByteWord(centerLight);
            }
            mutablePos.set(sectionPos.minBlockX() + lx, sectionPos.minBlockY() + ly, sectionPos.minBlockZ() + lz);
            collectStaticQuads(
                    List.of(q), baseX, baseY, baseZ, qDir, foliageTint, layer, fullBright,
                    shadeWord, lightWord, out);
        }
    }

    private static int fixZeroLight(int center, int neighbor) {
        return neighbor == 0 ? center : neighbor;
    }

    private void collectUnculledStaticQuads(
            List<BakedQuad> quads,
            BlockState state,
            int lx, int ly, int lz,
            float baseX, float baseY, float baseZ,
            boolean foliageTint,
            int layer,
            boolean emissive,
            boolean useAo,
            int selfLightWord,
            List<SubchunkExtractor.StaticModelQuad> out
    ) {
        if (quads.isEmpty()) {
            return;
        }
        int blockEmission = state.getLightEmission() & 0xF;
        int selfByte = selfLightWord & 0xFF;
        for (BakedQuad q : quads) {
            int emission = Math.max(blockEmission, q.materialInfo().lightEmission() & 0xF);
            boolean fullBright = emissive || emission >= 15;
            Direction shadeDir = q.materialInfo().shadeDirectionOverride() != null
                    ? q.materialInfo().shadeDirectionOverride()
                    : q.direction();
            float dirShade = fullBright
                    ? 1.0f
                    : (shadeDir != null ? directionalShadeByte(fromMcDirection(shadeDir)) / 255.0f : 1.0f);
            int blendedLightByte = (selfByte & 0xF0) | Math.max(selfByte & 0xF, emission);

            int shadeWord;
            int lightWord;
            if (useAo && !fullBright && q.direction() != null) {
                QuadDirection qDir = fromMcDirection(q.direction());
                float t = faceNormalDepth(q, qDir);
                int outX = lx + qDir.normalX();
                int outY = ly + qDir.normalY();
                int outZ = lz + qDir.normalZ();
                int rawOut = samplePackedLight(outX, outY, outZ) & 0xFF;
                int outCenter = (rawOut & 0xF0) | Math.max(rawOut & 0xF, emission);
                if (t >= 0.999f) {
                    long packed = computeQuadVertexAoAndLight(
                            q, outX, outY, outZ, qDir, dirShade, outCenter, emission, false);
                    shadeWord = (int) packed;
                    lightWord = (int) (packed >>> 32);
                } else {
                    int inCenter = (selfByte & 0xF0) | Math.max(selfByte & 0xF, emission);
                    long packedIn = computeQuadVertexAoAndLight(
                            q, lx, ly, lz, qDir, dirShade, inCenter, emission, false);
                    if (t <= 0.001f) {
                        shadeWord = (int) packedIn;
                        lightWord = (int) (packedIn >>> 32);
                    } else {
                        long packedOut = computeQuadVertexAoAndLight(
                                q, outX, outY, outZ, qDir, dirShade, outCenter, emission, false);
                        shadeWord = lerpPacked4Bytes((int) packedIn, (int) packedOut, t);
                        lightWord = lerpPacked4LightBytes((int) (packedIn >>> 32), (int) (packedOut >>> 32), t);
                    }
                }
                mutablePos.set(
                        sectionPos.minBlockX() + lx,
                        sectionPos.minBlockY() + ly,
                        sectionPos.minBlockZ() + lz);
            } else {
                shadeWord = packUniformByteWord(Math.max(1, Math.min(255, Math.round(dirShade * 255.0f))));
                lightWord = fullBright ? packUniformByteWord(0xFF) : packUniformByteWord(blendedLightByte);
            }
            collectStaticQuads(
                    List.of(q), baseX, baseY, baseZ, null, foliageTint, layer, fullBright,
                    shadeWord, lightWord, out);
        }
    }

    private static float faceNormalDepth(BakedQuad q, QuadDirection dir) {
        Vector3fc p0 = q.position0();
        float raw = switch (dir) {
            case EAST -> p0.x();
            case WEST -> 1.0f - p0.x();
            case UP -> p0.y();
            case DOWN -> 1.0f - p0.y();
            case SOUTH -> p0.z();
            case NORTH -> 1.0f - p0.z();
        };
        return Math.max(0.0f, Math.min(1.0f, raw));
    }

    private static int lerpPacked4Bytes(int a, int b, float t) {
        int out = 0;
        float inv = 1.0f - t;
        for (int c = 0; c < 4; c++) {
            int shift = c * 8;
            int va = (a >>> shift) & 0xFF;
            int vb = (b >>> shift) & 0xFF;
            int v = Math.max(1, Math.min(255, Math.round(va * inv + vb * t)));
            out |= (v & 0xFF) << shift;
        }
        return out;
    }

    private static int lerpPacked4LightBytes(int a, int b, float t) {
        int out = 0;
        float inv = 1.0f - t;
        for (int c = 0; c < 4; c++) {
            int shift = c * 8;
            int la = (a >>> shift) & 0xFF;
            int lb = (b >>> shift) & 0xFF;
            int blk = Math.max(0, Math.min(15, Math.round((la & 0xF) * inv + (lb & 0xF) * t)));
            int sky = Math.max(0, Math.min(15, Math.round(((la >>> 4) & 0xF) * inv + ((lb >>> 4) & 0xF) * t)));
            out |= (((sky << 4) | blk) & 0xFF) << shift;
        }
        return out;
    }

    /**
     * Computes 4-corner smooth AO shade (low 32 bits) and 4-corner smooth light (high 32 bits)
     * matching vanilla {@code BlockModelLighter} for both culled and unculled Stream 1 quads.
     */
    private long computeQuadVertexAoAndLight(
            BakedQuad q,
            int bx, int by, int bz,
            QuadDirection qDir,
            float dirShade,
            int centerLight,
            int emission,
            boolean fullBright) {
        int ux = qDir.tangentUX();
        int uy = qDir.tangentUY();
        int uz = qDir.tangentUZ();
        int vx = qDir.tangentVX();
        int vy = qDir.tangentVY();
        int vz = qDir.tangentVZ();
        int shadeWord = 0;
        int lightWord = 0;
        for (int c = 0; c < 4; c++) {
            Vector3fc p = q.position(c);
            int du = (p.x() * ux + p.y() * uy + p.z() * uz) >= 0.5f ? 1 : -1;
            int dv = (p.x() * vx + p.y() * vy + p.z() * vz) >= 0.5f ? 1 : -1;
            int s1x = bx + du * ux;
            int s1y = by + du * uy;
            int s1z = bz + du * uz;
            int s2x = bx + dv * vx;
            int s2y = by + dv * vy;
            int s2z = bz + dv * vz;
            int dx = bx + du * ux + dv * vx;
            int dy = by + du * uy + dv * vy;
            int dz = bz + du * uz + dv * vz;

            boolean o1 = castsAoAt(s1x, s1y, s1z);
            boolean o2 = castsAoAt(s2x, s2y, s2z);
            boolean oc = (o1 && o2) || castsAoAt(dx, dy, dz);
            int ao = (o1 && o2) ? 0 : (3 - ((o1 ? 1 : 0) + (o2 ? 1 : 0) + (oc ? 1 : 0)));
            float aoMul = fullBright ? 1.0f : (0.40f + 0.20f * ao);
            int shadeByte = Math.max(1, Math.min(255, Math.round(dirShade * aoMul * 255.0f)));
            shadeWord |= (shadeByte & 0xFF) << (c * 8);

            int packedCornerLight;
            if (fullBright) {
                packedCornerLight = 0xFF;
            } else {
                int l1 = o1 ? centerLight : fixZeroLight(centerLight, samplePackedLight(s1x, s1y, s1z) & 0xFF);
                int l2 = o2 ? centerLight : fixZeroLight(centerLight, samplePackedLight(s2x, s2y, s2z) & 0xFF);
                int lc = (o1 && o2) ? centerLight : fixZeroLight(centerLight, samplePackedLight(dx, dy, dz) & 0xFF);
                int avgBlock = Math.max(emission, ((centerLight & 0xF) + (l1 & 0xF) + (l2 & 0xF) + (lc & 0xF) + 2) >> 2);
                int avgSky = (((centerLight >>> 4) & 0xF) + ((l1 >>> 4) & 0xF)
                        + ((l2 >>> 4) & 0xF) + ((lc >>> 4) & 0xF) + 2) >> 2;
                packedCornerLight = ((avgSky & 0xF) << 4) | (avgBlock & 0xF);
            }
            lightWord |= (packedCornerLight & 0xFF) << (c * 8);
        }
        return (Integer.toUnsignedLong(lightWord) << 32) | Integer.toUnsignedLong(shadeWord);
    }

    private void collectStaticQuads(
            List<BakedQuad> quads,
            float baseX, float baseY, float baseZ,
            QuadDirection dirHint,
            boolean foliageTint,
            int layer,
            boolean emissive,
            int bakedShadeWord,
            int bakedLightWord,
            List<SubchunkExtractor.StaticModelQuad> out
    ) {
        if (quads.isEmpty()) {
            return;
        }
        for (BakedQuad q : quads) {
            Vector3fc p0 = q.position0();
            Vector3fc p1 = q.position(1);
            Vector3fc p3 = q.position(3);
            long uv0 = q.packedUV0();
            long uv1 = q.packedUV(1);
            long uv3 = q.packedUV(3);
            float u0 = UVPair.unpackU(uv0);
            float v0 = UVPair.unpackV(uv0);
            float duU = UVPair.unpackU(uv1) - u0;
            float dvU = UVPair.unpackV(uv1) - v0;
            float duV = UVPair.unpackU(uv3) - u0;
            float dvV = UVPair.unpackV(uv3) - v0;

            int packedColor = 0xFFFFFFFF;
            if (q.materialInfo().isTinted()) {
                int rgb = resolveBlockQuadTintRgb(region.getBlockState(mutablePos), q.materialInfo().tintIndex(), foliageTint);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                packedColor = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
            int quadLayer = resolveQuadRenderLayer(q, layer);
            out.add(new SubchunkExtractor.StaticModelQuad(
                    baseX + p0.x(), baseY + p0.y(), baseZ + p0.z(),
                    baseX + p1.x(), baseY + p1.y(), baseZ + p1.z(),
                    baseX + p3.x(), baseY + p3.y(), baseZ + p3.z(),
                    quadLayer, emissive, dirHint, packedColor, 0,
                    u0, v0, duU, dvU, duV, dvV,
                    bakedShadeWord, bakedLightWord));
        }
    }

    private static int resolveQuadRenderLayer(BakedQuad quad, int fallbackLayer) {
        ChunkSectionLayer mcLayer = quad.materialInfo().layer();
        if (mcLayer == null) {
            return fallbackLayer;
        }
        return switch (mcLayer) {
            case SOLID -> GeneralQuadLayout.LAYER_OPAQUE;
            case CUTOUT -> GeneralQuadLayout.LAYER_CUTOUT;
            case TRANSLUCENT -> GeneralQuadLayout.LAYER_TRANSLUCENT;
        };
    }

    private int resolveBlockQuadTintRgb(BlockState state, int tintIndex, boolean foliageTint) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getBlockColors() != null) {
            BlockTintSource src = mc.getBlockColors().getTintSource(state, tintIndex);
            if (src != null) {
                return src.colorInWorld(state, region, mutablePos);
            }
        }
        return region.getBlockTint(
                mutablePos,
                foliageTint ? BiomeColors.FOLIAGE_COLOR_RESOLVER : BiomeColors.GRASS_COLOR_RESOLVER);
    }

    private static QuadDirection fromMcDirection(Direction dir) {
        return switch (dir) {
            case EAST -> QuadDirection.EAST;
            case WEST -> QuadDirection.WEST;
            case UP -> QuadDirection.UP;
            case DOWN -> QuadDirection.DOWN;
            case SOUTH -> QuadDirection.SOUTH;
            case NORTH -> QuadDirection.NORTH;
        };
    }

    @Override
    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
        int wx = sectionPos.minBlockX() + x;
        int wy = sectionPos.minBlockY() + y;
        int wz = sectionPos.minBlockZ() + z;
        mutablePos.set(wx, wy, wz);
        FluidState self = region.getFluidState(mutablePos);
        if (self.isEmpty()) {
            return false;
        }
        mutablePos.set(wx + dir.normalX(), wy + dir.normalY(), wz + dir.normalZ());
        FluidState neighborFluid = region.getFluidState(mutablePos);
        if (!neighborFluid.isEmpty() && neighborFluid.getType().isSame(self.getType())) {
            return false;
        }
        BlockState neighborState = region.getBlockState(mutablePos);
        return !neighborState.isSolidRender();
    }

    @Override
    public float[] resolveFluidSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
        return resolveFluidModelUv(fluidKind, false);
    }

    @Override
    public float[] resolveFluidFlowSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
        return resolveFluidModelUv(fluidKind, true);
    }

    private static float[] resolveFluidModelUv(FluidQuadExtractor.FluidKind fluidKind, boolean flowing) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getModelManager() != null) {
                FluidState fs = fluidKind == FluidQuadExtractor.FluidKind.LAVA
                        ? Fluids.LAVA.defaultFluidState()
                        : Fluids.WATER.defaultFluidState();
                var fluidModelSet = mc.getModelManager().getFluidStateModelSet();
                if (fluidModelSet != null) {
                    var fm = fluidModelSet.get(fs);
                    if (fm != null) {
                        var mat = flowing ? fm.flowingMaterial() : fm.stillMaterial();
                        if (mat == null) {
                            mat = fm.stillMaterial();
                        }
                        if (mat != null && mat.sprite() != null) {
                            var s = mat.sprite();
                            return flowing
                                    ? new float[]{s.getU0(), s.getV0(), s.getU(0.5f), s.getV(0.5f)}
                                    : new float[]{s.getU0(), s.getV0(), s.getU1(), s.getV1()};
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new float[]{0f, 0f, 1f, 1f};
    }
}
