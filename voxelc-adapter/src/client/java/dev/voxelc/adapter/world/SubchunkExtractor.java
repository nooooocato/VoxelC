package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.MicroLodConfig;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.meshing.VoxelCoords;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 3-pass {@code 18^3} padded-skirt subchunk extractor producing pure DTOs for {@code voxelc-core}
 * (Spec Sections 4.2 & 5.3).
 *
 * <ul>
 *   <li>Pass 1 (Classify): strictly decouples {@code solidOpaque}, {@code aoSolid},
 *       {@code lightBlocking}, and {@code generalCandidate} (so solid BlockEntities cast AO
 *       without causing border holes).</li>
 *   <li>Pass 2 (Light Grid): queries light ONLY for {@code !solidOpaque} cells (defaulting missing
 *       neighbors to {@code block=0, sky=15}), skipping buried solid interiors completely.</li>
 *   <li>Pass 3 (Materials & Stream 1): fast-skips buried 6-solid voxels while preserving their
 *       {@code OccupancyBitmap} bits; emits up to {@code 65,535} Stream 1 {@code GeneralQuad}s
 *       with {@code doubleSided = false} on static models and outward CCW canonicalization.</li>
 * </ul>
 */
public final class SubchunkExtractor {

    /** Hard 16-bit {@code PrimId.localIndex} ceiling for Stream 1 quads per section (Spec 4.2). */
    public static final int MAX_STREAM1_QUADS = 65_535;

    /** Default packed light for missing neighbors: {@code block=0, sky=15} (Spec 4.2). */
    public static final byte DEFAULT_MISSING_LIGHT = (byte) 0xF0;

    /**
     * Pure block classification sample at padded coordinate {@code (x, y, z) in [-1..16]^3}.
     *
     * @param fullSolidCube   full opaque solid cube (excluding BlockEntities & fluids)
     * @param blockEntity     whether the block has a BlockEntity
     * @param fluidKind       fluid kind ({@link FluidQuadExtractor.FluidKind#NONE} if none)
     * @param fluidHeight     fluid height in {@code [0, 1]}
     * @param shadeBrightness vanilla shade brightness ({@code < 0.8f} casts AO)
     * @param lightPermeable  whether light passes through the block
     * @param hasStaticModel    whether the block emits Stream 1 static model quads
     * @param fluidColor        packed RGBA8 fluid color
     * @param fluidFlowX        horizontal fluid flow X component
     * @param fluidFlowZ        horizontal fluid flow Z component
     * @param fluidSolidOccludes whether the block occludes adjacent fluid faces
     * @param lightEmission     block light emission level ({@code 0..15})
     * @param blocksMotion      whether the block has a non-empty collision shape
     * @param volumetricCutout  whether the block is a full-cube high-fill volumetric cutout
     * @param cutoutLodOverride explicit {@code cutoutLodTag} override ({@code -1 = auto}, {@code 0..7})
     */
    public record BlockClassification(
            boolean fullSolidCube,
            boolean blockEntity,
            FluidQuadExtractor.FluidKind fluidKind,
            float fluidHeight,
            float shadeBrightness,
            boolean lightPermeable,
            boolean hasStaticModel,
            int fluidColor,
            float fluidFlowX,
            float fluidFlowZ,
            boolean fluidSolidOccludes,
            int lightEmission,
            boolean blocksMotion,
            boolean volumetricCutout,
            int cutoutLodOverride
    ) {
        public BlockClassification(
                boolean fullSolidCube,
                boolean blockEntity,
                FluidQuadExtractor.FluidKind fluidKind,
                float fluidHeight,
                float shadeBrightness,
                boolean lightPermeable,
                boolean hasStaticModel,
                int fluidColor
        ) {
            this(fullSolidCube, blockEntity, fluidKind, fluidHeight, shadeBrightness,
                    lightPermeable, hasStaticModel, fluidColor, 0f, 0f, fullSolidCube, 0,
                    fullSolidCube, false, -1);
        }

        public BlockClassification(
                boolean fullSolidCube,
                boolean blockEntity,
                FluidQuadExtractor.FluidKind fluidKind,
                float fluidHeight,
                float shadeBrightness,
                boolean lightPermeable,
                boolean hasStaticModel,
                int fluidColor,
                float fluidFlowX,
                float fluidFlowZ
        ) {
            this(fullSolidCube, blockEntity, fluidKind, fluidHeight, shadeBrightness,
                    lightPermeable, hasStaticModel, fluidColor, fluidFlowX, fluidFlowZ,
                    fullSolidCube, 0, fullSolidCube, false, -1);
        }

        public BlockClassification(
                boolean fullSolidCube,
                boolean blockEntity,
                FluidQuadExtractor.FluidKind fluidKind,
                float fluidHeight,
                float shadeBrightness,
                boolean lightPermeable,
                boolean hasStaticModel,
                int fluidColor,
                float fluidFlowX,
                float fluidFlowZ,
                boolean fluidSolidOccludes,
                int lightEmission
        ) {
            this(fullSolidCube, blockEntity, fluidKind, fluidHeight, shadeBrightness,
                    lightPermeable, hasStaticModel, fluidColor, fluidFlowX, fluidFlowZ,
                    fluidSolidOccludes, lightEmission, fullSolidCube, false, -1);
        }

        public BlockClassification(
                boolean fullSolidCube,
                boolean blockEntity,
                FluidQuadExtractor.FluidKind fluidKind,
                float fluidHeight,
                float shadeBrightness,
                boolean lightPermeable,
                boolean hasStaticModel,
                int fluidColor,
                float fluidFlowX,
                float fluidFlowZ,
                boolean fluidSolidOccludes,
                int lightEmission,
                boolean blocksMotion,
                boolean volumetricCutout
        ) {
            this(fullSolidCube, blockEntity, fluidKind, fluidHeight, shadeBrightness,
                    lightPermeable, hasStaticModel, fluidColor, fluidFlowX, fluidFlowZ,
                    fluidSolidOccludes, lightEmission, blocksMotion, volumetricCutout, -1);
        }

        public static final BlockClassification AIR = new BlockClassification(
                false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, false,
                0xFFFFFFFF, 0f, 0f, false, 0, false, false, -1);
    }

    /**
     * Pure static model quad candidate emitted by a non-full block model.
     *
     * @param p0x             origin X (section-local)
     * @param p0y             origin Y
     * @param p0z             origin Z
     * @param p1x             corner 1 X
     * @param p1y             corner 1 Y
     * @param p1z             corner 1 Z
     * @param p3x             corner 3 X
     * @param p3y             corner 3 Y
     * @param p3z             corner 3 Z
     * @param renderLayer     {@code 0=OPAQUE, 1=CUTOUT, 2=TRANSLUCENT}
     * @param emissive        whether the quad is emissive (selects 0.1 vs 0.5 cutout cutoff)
     * @param cardinalHint    cardinal face direction, or {@code null} for non-axial
     * @param packedColor     little-endian RGBA8 tint
     * @param cutoutMaskId    16-bit {@code CutoutAlphaMask} ID ({@code 0 = none})
     * @param uvOriginU       UV origin U
     * @param uvOriginV       UV origin V
     * @param uvAxisUU        UV U delta along edgeU
     * @param uvAxisUV        UV V delta along edgeU
     * @param uvAxisVU        UV U delta along edgeV
     * @param uvAxisVV        UV V delta along edgeV
     * @param bakedShadeWord  4x uint8 baked vertex shade multipliers (for {@code BlockModelLighter})
     * @param bakedLightWord  4x uint8 baked vertex light nibbles
     */
    public record StaticModelQuad(
            float p0x, float p0y, float p0z,
            float p1x, float p1y, float p1z,
            float p3x, float p3y, float p3z,
            int renderLayer,
            boolean emissive,
            QuadDirection cardinalHint,
            int packedColor,
            int cutoutMaskId,
            float uvOriginU, float uvOriginV,
            float uvAxisUU, float uvAxisUV,
            float uvAxisVU, float uvAxisVV,
            int bakedShadeWord,
            int bakedLightWord
    ) {
    }

    /** World sampling port implemented by Minecraft chunk regions or headless test fixtures. */
    public interface SubchunkSource {
        BlockClassification classify(int x, int y, int z);

        /** Returns packed {@code (skyLight << 4) | blockLight} byte, or {@code -1} if missing. */
        int samplePackedLight(int x, int y, int z);

        SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                int x, int y, int z, QuadDirection dir);

        List<StaticModelQuad> extractStaticModelQuads(int x, int y, int z);

        boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir);

        /**
         * Optional native fluid quad extraction hook (e.g. delegating directly to Minecraft 26.3's
         * {@code FluidRenderer}). Returns {@code true} if handled natively, or {@code false} to
         * fall back to {@link FluidQuadExtractor}.
         */
        default boolean extractNativeFluidQuads(
                int x, int y, int z, List<GeneralQuadLayout.GeneralQuad> out, int maxQuads) {
            return false;
        }

        /** Returns {@code [u0, v0, u1, v1]} block-atlas UV bounds for still {@code fluidKind}. */
        default float[] resolveFluidSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
            return new float[]{0f, 0f, 1f, 1f};
        }

        /** Returns {@code [u0, v0, u1, v1]} block-atlas UV bounds for flowing {@code fluidKind}. */
        default float[] resolveFluidFlowSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
            return resolveFluidSpriteUv(fluidKind);
        }

        /** Optional active Micro-LOD configuration for blacklists & overrides (default = built-in). */
        default MicroLodConfig microLodConfig() {
            return MicroLodConfig.defaults();
        }

        /** Optional registry block ID (e.g. {@code "minecraft:wheat"}) for blacklist/override matching. */
        default String blockId(int x, int y, int z) {
            return "";
        }

        /** Optional block tag IDs (e.g. {@code "#minecraft:crops"}) for blacklist/override matching. */
        default Set<String> blockTags(int x, int y, int z) {
            return Set.of();
        }

        /** Optional BlockState identity hash so 1D horizontal chains only merge identical states. */
        default int blockStateHash(int x, int y, int z) {
            return 0;
        }
    }

    /**
     * Extraction result containing the Stream 0 {@link SectionSnapshot}, reserved
     * {@code OccupancyBitmap}, Stream 1 {@code GeneralQuad} list, and diagnostic counters.
     */
    public record ExtractedSection(
            SectionSnapshot snapshot,
            long[] occupancyBitmap,
            List<GeneralQuadLayout.GeneralQuad> stream1Quads,
            int buriedSolidSkippedCount,
            int lightQueriesExecuted
    ) {
    }

    private static final class ExtractScratch {
        final BlockClassification[] cached = new BlockClassification[VoxelCoords.PADDED_VOLUME];
        final boolean[] generalCandidate = new boolean[VoxelCoords.CORE_VOLUME];
        final boolean[] volumetricCutout = new boolean[VoxelCoords.PADDED_VOLUME];
        final boolean[] glassFullCube = new boolean[VoxelCoords.PADDED_VOLUME];
        final byte[] shellDepth = new byte[VoxelCoords.PADDED_VOLUME];
        final boolean[] vineCore = new boolean[VoxelCoords.CORE_VOLUME];
        final byte[] vineRankFromTop = new byte[VoxelCoords.CORE_VOLUME];
        final byte[] vineBelowCount = new byte[VoxelCoords.CORE_VOLUME];
    }

    private static final ThreadLocal<ExtractScratch> SCRATCH = ThreadLocal.withInitial(ExtractScratch::new);

    private SubchunkExtractor() {
    }

    /**
     * Runs the 3-pass {@code 18^3} extraction pipeline on {@code source}.
     *
     * @param source       world section sampling source
     * @param biomePalette 256-entry packed ARGB biome palette (padded with {@code 0xFFFFFFFF})
     * @return extracted section DTOs
     */
    public static ExtractedSection extract(SubchunkSource source, int[] biomePalette) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(biomePalette, "biomePalette");

        boolean[] solidOpaque = new boolean[VoxelCoords.PADDED_VOLUME];
        boolean[] aoSolid = new boolean[VoxelCoords.PADDED_VOLUME];
        boolean[] lightBlocking = new boolean[VoxelCoords.PADDED_VOLUME];
        // Solid opaque cells stay 0x00 so shader fixZeroLightNeighbor treats them as occluded
        // instead of leaking sky=15 (0xF0) into caves and concave corners.
        byte[] lightGrid = new byte[VoxelCoords.PADDED_VOLUME];
        long[] occupancyBitmap = new long[VoxelCoords.OCCUPANCY_WORDS];

        ExtractScratch scratch = SCRATCH.get();
        BlockClassification[] cached = scratch.cached;
        boolean[] generalCandidate = scratch.generalCandidate;
        boolean[] volumetricCutout = scratch.volumetricCutout;
        boolean[] glassFullCube = scratch.glassFullCube;
        byte[] shellDepth = scratch.shellDepth;
        boolean[] vineCore = scratch.vineCore;
        byte[] vineRankFromTop = scratch.vineRankFromTop;
        byte[] vineBelowCount = scratch.vineBelowCount;
        java.util.Arrays.fill(generalCandidate, false);
        java.util.Arrays.fill(vineCore, false);
        int solidVoxelCount = 0;
        try {

        // Pass 1: Classify 18^3 padded skirt with strictly decoupled solid/AO/light flags.
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelCoords.paddedIndex(x, y, z);
                    BlockClassification c = Objects.requireNonNull(source.classify(x, y, z));
                    cached[idx] = c;

                    boolean isFluid = c.fluidKind() != FluidQuadExtractor.FluidKind.NONE;
                    boolean isSolidOpaque = c.fullSolidCube() && !c.blockEntity() && !isFluid;
                    // Solid luminous cubes still cast AO onto neighbors (while disabling AO on themselves).
                    boolean isAoSolid = isSolidOpaque
                            || (c.fullSolidCube() && c.blockEntity())
                            || c.shadeBrightness() < 0.8f;
                    // Translucent AO-casters (ice, slime_block) have shadeBrightness < 0.8 but lightPermeable = true,
                    // so they cast AO without blocking diagonal corner light visibility.
                    boolean isLightBlocking = isSolidOpaque
                            || (c.fullSolidCube() && c.blockEntity())
                            || !c.lightPermeable();

                    solidOpaque[idx] = isSolidOpaque;
                    aoSolid[idx] = isAoSolid;
                    lightBlocking[idx] = isLightBlocking;
                    volumetricCutout[idx] = c.volumetricCutout() && !isSolidOpaque && !isFluid;
                    glassFullCube[idx] = !isSolidOpaque && !isFluid
                            && !c.volumetricCutout() && c.blocksMotion() && c.hasStaticModel();

                    if (x >= 0 && x < 16 && y >= 0 && y < 16 && z >= 0 && z < 16) {
                        if (isSolidOpaque) {
                            solidVoxelCount++;
                            occupancyBitmap[VoxelCoords.occupancyWord(x, y, z)] |=
                                    VoxelCoords.occupancyBitMask(x, y, z);
                        } else if (c.hasStaticModel() || isFluid) {
                            int coreIdx = VoxelCoords.coreIndex(x, y, z);
                            generalCandidate[coreIdx] = true;
                            if (!isFluid
                                    && !c.volumetricCutout()
                                    && !c.blocksMotion()
                                    && c.lightEmission() == 0
                                    && (c.cutoutLodOverride() == GeneralQuadLayout.CUTOUT_LOD_VINE
                                            || c.cutoutLodOverride() < 0)) {
                                vineCore[coreIdx] = true;
                            }
                        }
                    }
                }
            }
        }

        PhysicalCutoutLodClassifier.computeShellDepthField(volumetricCutout, shellDepth);
        PhysicalCutoutLodClassifier.computeVineChainMetrics(vineCore, vineRankFromTop, vineBelowCount);

        // Pass 2: Sample LightGrid ONLY for !solidOpaque cells (buried solid interiors skipped).
        int lightQueries = 0;
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelCoords.paddedIndex(x, y, z);
                    if (solidOpaque[idx]) {
                        int emit = cached[idx].lightEmission() & 0xF;
                        if (emit > 0) {
                            lightGrid[idx] = (byte) emit;
                        }
                        continue;
                    }
                    int sampled = source.samplePackedLight(x, y, z);
                    lightQueries++;
                    lightGrid[idx] = sampled < 0 ? DEFAULT_MISSING_LIGHT : (byte) (sampled & 0xFF);
                }
            }
        }

        // Pass 3: Count buried 6-solid fast-skips & emit Stream 1 GeneralQuads (up to 65,535).
        int buriedSkipped = 0;
        List<GeneralQuadLayout.GeneralQuad> stream1 = new ArrayList<>();
        int[] stream1StateHashes = new int[256];
        FluidQuadExtractor.FluidFieldSource fluidSource = (fx, fy, fz) -> {
            if (fx < -1 || fx > 16 || fy < -1 || fy > 16 || fz < -1 || fz > 16) {
                return FluidQuadExtractor.FluidCell.EMPTY;
            }
            BlockClassification bc = cached[VoxelCoords.paddedIndex(fx, fy, fz)];
            return new FluidQuadExtractor.FluidCell(
                    bc.fluidKind(), bc.fluidHeight(), bc.fluidSolidOccludes(), bc.fluidColor(),
                    bc.fluidFlowX(), bc.fluidFlowZ());
        };

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int pIdx = VoxelCoords.paddedIndex(x, y, z);
                    if (solidOpaque[pIdx]) {
                        if (isBuriedBySixSolids(solidOpaque, x, y, z)) {
                            buriedSkipped++;
                        }
                        continue;
                    }
                    if (!generalCandidate[VoxelCoords.coreIndex(x, y, z)]
                            || stream1.size() >= MAX_STREAM1_QUADS) {
                        continue;
                    }

                    BlockClassification bc = cached[pIdx];
                    if (bc.hasStaticModel()) {
                        List<StaticModelQuad> modelQuads = source.extractStaticModelQuads(x, y, z);
                        boolean isCropGrid = !bc.blocksMotion() && !bc.volumetricCutout()
                                && PhysicalCutoutLodClassifier.isCropGridCell(modelQuads, x, y, z);
                        boolean isEmissiveMultiPlane = !bc.blocksMotion() && !bc.volumetricCutout()
                                && PhysicalCutoutLodClassifier.isEmissiveMultiPlaneCell(modelQuads);
                        boolean isCrossPlant = !bc.blocksMotion() && !bc.volumetricCutout()
                                && PhysicalCutoutLodClassifier.isCrossPlantCell(modelQuads);
                        boolean isInteriorGlass = bc.blocksMotion() && !bc.volumetricCutout()
                                && PhysicalCutoutLodClassifier.isInteriorGlassCell(
                                        x, y, z, glassFullCube, solidOpaque);
                        MicroLodConfig lodConfig = source.microLodConfig();
                        String blockId = source.blockId(x, y, z);
                        Set<String> blockTags = source.blockTags(x, y, z);
                        int cellStateHash = source.blockStateHash(x, y, z);
                        int coreIdx = VoxelCoords.coreIndex(x, y, z);
                        int vineRank = vineRankFromTop[coreIdx] & 0xFF;
                        int vineBelow = vineBelowCount[coreIdx] & 0xFF;
                        for (StaticModelQuad mq : modelQuads) {
                            if (stream1.size() >= MAX_STREAM1_QUADS) {
                                break;
                            }
                            int cutoutLodTag;
                            if (isEmissiveMultiPlane && mq.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT && mq.emissive()) {
                                cutoutLodTag = GeneralQuadLayout.LOD_PROFILE_EMISSIVE_MULTIPLANE;
                            } else if (isCrossPlant && mq.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT
                                    && !mq.emissive() && (vineRank > 0 || vineBelow > 0)) {
                                cutoutLodTag = GeneralQuadLayout.LOD_PROFILE_CROSS_CHAIN_1D;
                            } else if (isCropGrid && mq.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT && !mq.emissive()) {
                                cutoutLodTag = GeneralQuadLayout.LOD_PROFILE_CROP_GRID;
                            } else if (mq.renderLayer() == GeneralQuadLayout.LAYER_TRANSLUCENT
                                    && bc.blocksMotion() && !mq.emissive()) {
                                cutoutLodTag = isInteriorGlass
                                        ? GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_INNER
                                        : GeneralQuadLayout.LOD_PROFILE_STAINED_GLASS_OUTER;
                            } else if (mq.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT
                                    && isInteriorGlass && !mq.emissive()) {
                                cutoutLodTag = GeneralQuadLayout.LOD_PROFILE_CLEAR_GLASS_INNER;
                            } else {
                                cutoutLodTag = PhysicalCutoutLodClassifier.classifyStaticQuad(
                                        mq, bc, x, y, z, volumetricCutout, shellDepth, solidOpaque,
                                        vineRank, vineBelow);
                            }
                            if (cutoutLodTag < 0) {
                                continue;
                            }
                            if (lodConfig != null && (!blockId.isEmpty() || !blockTags.isEmpty())) {
                                cutoutLodTag = lodConfig.resolveProfileId(blockId, blockTags, cutoutLodTag);
                            }
                            if (cutoutLodTag == GeneralQuadLayout.CUTOUT_LOD_VINE
                                    || cutoutLodTag == GeneralQuadLayout.LOD_PROFILE_CROSS_CHAIN_1D) {
                                int topY = Math.min(15, y + vineRank);
                                int colId = ((((x & 0xF) << 4) | (z & 0xF)) ^ (topY * 31)) & 0xFF;
                                stream1.add(encodeStaticModelQuad(
                                        mq,
                                        cutoutLodTag,
                                        vineRank,
                                        vineBelow,
                                        colId));
                            } else {
                                stream1.add(encodeStaticModelQuad(mq, cutoutLodTag));
                            }
                            stream1StateHashes = setStateHash(stream1StateHashes, stream1.size() - 1, cellStateHash);
                        }
                    }
                    if (bc.fluidKind() != FluidQuadExtractor.FluidKind.NONE
                            && stream1.size() < MAX_STREAM1_QUADS) {
                        int beforeFluid = stream1.size();
                        if (!source.extractNativeFluidQuads(x, y, z, stream1, MAX_STREAM1_QUADS)) {
                            float[] suv = source.resolveFluidSpriteUv(bc.fluidKind());
                            float[] fuv = source.resolveFluidFlowSpriteUv(bc.fluidKind());
                            FluidQuadExtractor.extractCell(
                                    fluidSource,
                                    source::shouldRenderFluidFace,
                                    x, y, z,
                                    suv[0], suv[1], suv[2] - suv[0], suv[3] - suv[1],
                                    fuv[0], fuv[1], fuv[2] - fuv[0], fuv[3] - fuv[1],
                                    stream1, MAX_STREAM1_QUADS);
                        }
                        for (int fi = beforeFluid; fi < stream1.size(); fi++) {
                            stream1StateHashes = setStateHash(stream1StateHashes, fi, 0);
                        }
                    }
                }
            }
        }

        Chain1dRunDetector.detectAndTagHorizontalChains(stream1, stream1StateHashes);
        FluidQuadGreedyMerger.mergeInPlace(stream1);
        PhysicalCutoutLodClassifier.sortStream1BySurvivalOrder(stream1);

        SectionSnapshot snapshot = new SectionSnapshot(
                solidOpaque,
                aoSolid,
                lightBlocking,
                lightGrid,
                biomePalette,
                solidVoxelCount,
                source::resolveSolidFaceMaterial);

        return new ExtractedSection(snapshot, occupancyBitmap, stream1, buriedSkipped, lightQueries);
        } finally {
            java.util.Arrays.fill(cached, null);
        }
    }

    /**
     * Encodes a Stream 1 static model quad with {@code doubleSided = false} (prevents
     * {@code cross.json} Z-fighting) and outward CCW canonicalization for cardinal normals.
     */
    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(StaticModelQuad mq) {
        return encodeStaticModelQuad(mq, GeneralQuadLayout.CUTOUT_LOD_PROTECTED);
    }

    /**
     * Encodes a Stream 1 static model quad with an explicit {@code cutoutLodTag} ({@code 0..7}).
     */
    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(StaticModelQuad mq, int cutoutLodTag) {
        return encodeStaticModelQuad(mq, cutoutLodTag, 0, 0, 0);
    }

    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(
            StaticModelQuad mq,
            int cutoutLodTag,
            int vineRankFromTop,
            int vineBelowCount,
            int vineColId
    ) {
        float ox = mq.p0x();
        float oy = mq.p0y();
        float oz = mq.p0z();
        float euX = mq.p1x() - ox;
        float euY = mq.p1y() - oy;
        float euZ = mq.p1z() - oz;
        float evX = mq.p3x() - ox;
        float evY = mq.p3y() - oy;
        float evZ = mq.p3z() - oz;
        float uvOx = mq.uvOriginU();
        float uvOy = mq.uvOriginV();
        float uvUx = mq.uvAxisUU();
        float uvUy = mq.uvAxisUV();
        float uvVx = mq.uvAxisVU();
        float uvVy = mq.uvAxisVV();

        int dirHint = mq.cardinalHint() != null
                ? mq.cardinalHint().dir()
                : GeneralQuadLayout.NORMAL_DIR_HINT_OCT16;
        if (cutoutLodTag == GeneralQuadLayout.CUTOUT_LOD_VINE
                && dirHint == GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            QuadDirection verticalDir = PhysicalCutoutLodClassifier.resolveVerticalCardinalDir(
                    euX, euY, euZ, evX, evY, evZ, null);
            if (verticalDir != null) {
                dirHint = verticalDir.dir();
            }
        }

        int bakedShadeWord = mq.bakedShadeWord();
        int bakedLightWord = mq.bakedLightWord();

        // Canonicalize CW winding to outward CCW for cardinal normals (Spec 4.2 & 5.3).
        if (mq.cardinalHint() != null) {
            float nx = euY * evZ - euZ * evY;
            float ny = euZ * evX - euX * evZ;
            float nz = euX * evY - euY * evX;
            float dot = nx * mq.cardinalHint().normalX()
                    + ny * mq.cardinalHint().normalY()
                    + nz * mq.cardinalHint().normalZ();
            if (dot < 0f) {
                // Swap edgeU and edgeV (and their UV axes + corners 1 & 3) to flip winding to outward CCW.
                float tx = euX;
                float ty = euY;
                float tz = euZ;
                euX = evX;
                euY = evY;
                euZ = evZ;
                evX = tx;
                evY = ty;
                evZ = tz;

                float tu = uvUx;
                float tv = uvUy;
                uvUx = uvVx;
                uvUy = uvVy;
                uvVx = tu;
                uvVy = tv;

                bakedShadeWord = swapCorners1And3(bakedShadeWord);
                bakedLightWord = swapCorners1And3(bakedLightWord);
            }
        }

        int cutoffMode = mq.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT
                ? (mq.emissive() ? GeneralQuadLayout.ALPHA_CUTOFF_0_1 : GeneralQuadLayout.ALPHA_CUTOFF_0_5)
                : GeneralQuadLayout.ALPHA_CUTOFF_NONE;

        int meta = GeneralQuadLayout.packMeta(
                mq.renderLayer(),
                cutoffMode,
                false, // Spec 5.3: doubleSided = false on all static BakedQuads
                false,
                false,
                mq.emissive(),
                dirHint,
                false,
                cutoutLodTag,
                0);

        int packedLight;
        boolean allowChainPack = (cutoutLodTag == GeneralQuadLayout.CUTOUT_LOD_VINE
                        && dirHint < GeneralQuadLayout.NORMAL_DIR_HINT_OCT16)
                || cutoutLodTag == GeneralQuadLayout.LOD_PROFILE_CROSS_CHAIN_1D;
        if (allowChainPack && (Math.abs(euY) > 0.5f || Math.abs(evY) > 0.5f)) {
            packedLight = GeneralQuadLayout.packVineChainLight(
                    mq.cutoutMaskId(), vineRankFromTop, vineBelowCount, vineColId);
        } else {
            packedLight = GeneralQuadLayout.packCutoutMaskAndOct16(mq.cutoutMaskId(), 128, 128);
        }
        return new GeneralQuadLayout.GeneralQuad(
                ox, oy, oz, meta,
                euX, euY, euZ, mq.packedColor(),
                evX, evY, evZ, packedLight,
                uvOx, uvOy, uvUx, uvUy, uvVx, uvVy,
                bakedShadeWord,
                bakedLightWord);
    }

    private static int[] setStateHash(int[] arr, int index, int value) {
        if (index >= arr.length) {
            arr = java.util.Arrays.copyOf(arr, Math.max(arr.length * 2, index + 1));
        }
        arr[index] = value;
        return arr;
    }

    static int swapCorners1And3(int packed4Bytes) {
        int c0 = packed4Bytes & 0xFF;
        int c1 = (packed4Bytes >>> 8) & 0xFF;
        int c2 = (packed4Bytes >>> 16) & 0xFF;
        int c3 = (packed4Bytes >>> 24) & 0xFF;
        return c0 | (c3 << 8) | (c2 << 16) | (c1 << 24);
    }

    private static boolean isBuriedBySixSolids(boolean[] solidOpaque, int x, int y, int z) {
        return solidOpaque[VoxelCoords.paddedIndex(x + 1, y, z)]
                && solidOpaque[VoxelCoords.paddedIndex(x - 1, y, z)]
                && solidOpaque[VoxelCoords.paddedIndex(x, y + 1, z)]
                && solidOpaque[VoxelCoords.paddedIndex(x, y - 1, z)]
                && solidOpaque[VoxelCoords.paddedIndex(x, y, z + 1)]
                && solidOpaque[VoxelCoords.paddedIndex(x, y, z - 1)];
    }
}
