package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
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
     * @param emissiveRendering whether vanilla {@code BlockState.emissiveRendering()} returns {@code true}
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
            int cutoutLodOverride,
            boolean emissiveRendering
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
                    fluidSolidOccludes, lightEmission, blocksMotion, volumetricCutout, -1, false);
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
                boolean volumetricCutout,
                int cutoutLodOverride
        ) {
            this(fullSolidCube, blockEntity, fluidKind, fluidHeight, shadeBrightness,
                    lightPermeable, hasStaticModel, fluidColor, fluidFlowX, fluidFlowZ,
                    fluidSolidOccludes, lightEmission, blocksMotion, volumetricCutout,
                    cutoutLodOverride, false);
        }

        public static final BlockClassification AIR = new BlockClassification(
                false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, false,
                0xFFFFFFFF, 0f, 0f, false, 0, false, false, -1, false);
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
        /** Converts this static model quad into a pure Core {@link QuadLodBaker.InputQuad}. */
        public QuadLodBaker.InputQuad toBakerInput() {
            int cutoffMode = renderLayer == GeneralQuadLayout.LAYER_CUTOUT
                    ? (emissive ? GeneralQuadLayout.ALPHA_CUTOFF_0_1 : GeneralQuadLayout.ALPHA_CUTOFF_0_5)
                    : GeneralQuadLayout.ALPHA_CUTOFF_NONE;
            return new QuadLodBaker.InputQuad(
                    p0x, p0y, p0z, p1x, p1y, p1z, p3x, p3y, p3z,
                    renderLayer, cutoffMode, emissive, cardinalHint,
                    packedColor, cutoutMaskId,
                    uvOriginU, uvOriginV, uvAxisUU, uvAxisUV, uvAxisVU, uvAxisVV,
                    bakedShadeWord, bakedLightWord);
        }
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

        /**
         * Native fluid quad + {@code StaticGeneralLodSidecar} extraction hook.
         */
        default boolean extractNativeFluidQuads(
                int x,
                int y,
                int z,
                List<GeneralQuadLayout.GeneralQuad> out,
                List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> outSidecars,
                int maxQuads
        ) {
            int before = out.size();
            boolean handled = extractNativeFluidQuads(x, y, z, out, maxQuads);
            if (handled && outSidecars != null) {
                while (outSidecars.size() < out.size()) {
                    outSidecars.add(StaticGeneralLodSidecarLayout.EMPTY);
                }
            }
            if (!handled && out.size() > before && outSidecars != null) {
                while (outSidecars.size() < out.size()) {
                    outSidecars.add(StaticGeneralLodSidecarLayout.EMPTY);
                }
            }
            return handled;
        }

        /** Returns {@code [u0, v0, u1, v1]} block-atlas UV bounds for still {@code fluidKind}. */
        default float[] resolveFluidSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
            return new float[]{0f, 0f, 1f, 1f};
        }

        /** Returns {@code [u0, v0, u1, v1]} block-atlas UV bounds for flowing {@code fluidKind}. */
        default float[] resolveFluidFlowSpriteUv(FluidQuadExtractor.FluidKind fluidKind) {
            return resolveFluidSpriteUv(fluidKind);
        }

        /** Active compiled V3 Micro-LOD runtime table (defaults to classpath {@code default.json}). */
        default CompiledLodTable compiledLodTable() {
            return MicroLodGsonLoader.shared().activeTable();
        }

        /** Structural {@link ModelPrototype} scanned from {@code models/block/*.json} ({@code UNKNOWN} if synthetic). */
        default ModelPrototype modelPrototype(int x, int y, int z) {
            return ModelPrototype.UNKNOWN;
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
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stream1LodSidecars,
            int buriedSolidSkippedCount,
            int lightQueriesExecuted
    ) {
        public ExtractedSection(
                SectionSnapshot snapshot,
                long[] occupancyBitmap,
                List<GeneralQuadLayout.GeneralQuad> stream1Quads,
                int buriedSolidSkippedCount,
                int lightQueriesExecuted
        ) {
            this(snapshot, occupancyBitmap, stream1Quads, List.of(),
                    buriedSolidSkippedCount, lightQueriesExecuted);
        }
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
                    boolean cellVolumetric = c.volumetricCutout() && !isSolidOpaque && !isFluid;
                    volumetricCutout[idx] = cellVolumetric;
                    ModelPrototype cellProto = (!isSolidOpaque && !isFluid && !cellVolumetric && c.hasStaticModel())
                            ? source.modelPrototype(x, y, z)
                            : ModelPrototype.UNKNOWN;
                    glassFullCube[idx] = !isSolidOpaque && !isFluid && !cellVolumetric
                            && c.blocksMotion() && c.hasStaticModel()
                            && (cellProto == ModelPrototype.CUBE_GLASS || cellProto == ModelPrototype.UNKNOWN);

                    if (x >= 0 && x < 16 && y >= 0 && y < 16 && z >= 0 && z < 16) {
                        if (isSolidOpaque) {
                            solidVoxelCount++;
                            occupancyBitmap[VoxelCoords.occupancyWord(x, y, z)] |=
                                    VoxelCoords.occupancyBitMask(x, y, z);
                        } else if (c.hasStaticModel() || isFluid) {
                            int coreIdx = VoxelCoords.coreIndex(x, y, z);
                            generalCandidate[coreIdx] = true;
                            boolean verticalChainCandidate = !c.blocksMotion()
                                    || cellProto == ModelPrototype.CROSS
                                    || cellProto == ModelPrototype.FLAT_SHEET;
                            if (!isFluid
                                    && !c.volumetricCutout()
                                    && c.lightEmission() == 0
                                    && cellProto != ModelPrototype.CUBE_GLASS
                                    && cellProto != ModelPrototype.PARTIAL_OVERLAY
                                    && verticalChainCandidate) {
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
                        // Match MC 26.3 LightCoordsUtil.getLightCoords: emissiveRendering() blocks
                        // (e.g. magma_block) supply FULL_BRIGHT (0xFF) to adjacent smooth-light stencils,
                        // whereas non-emissive solid blocks remain 0x00 so fixZeroLightNeighbor protects seams.
                        if (cached[idx].emissiveRendering()) {
                            lightGrid[idx] = (byte) 0xFF;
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
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stream1Sidecars = new ArrayList<>();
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

        CompiledLodTable lodTable = Objects.requireNonNullElseGet(
                source.compiledLodTable(), () -> MicroLodGsonLoader.shared().activeTable());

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
                    String blockId = source.blockId(x, y, z);
                    Set<String> blockTags = source.blockTags(x, y, z);
                    if (bc.hasStaticModel()) {
                        List<StaticModelQuad> modelQuads = source.extractStaticModelQuads(x, y, z);
                        if (!modelQuads.isEmpty()) {
                            int before = stream1.size();
                            SubchunkStream1Baker.bakeStaticCell(
                                    source, lodTable, bc, x, y, z, pIdx,
                                    blockId, blockTags, modelQuads,
                                    volumetricCutout, glassFullCube, shellDepth, solidOpaque,
                                    vineRankFromTop, vineBelowCount, stream1, stream1Sidecars);
                            int cellStateHash = source.blockStateHash(x, y, z);
                            for (int qi = before; qi < stream1.size(); qi++) {
                                stream1StateHashes = setStateHash(stream1StateHashes, qi, cellStateHash);
                            }
                        }
                    }
                    if (bc.fluidKind() != FluidQuadExtractor.FluidKind.NONE
                            && stream1.size() < MAX_STREAM1_QUADS) {
                        int beforeFluid = stream1.size();
                        if (!source.extractNativeFluidQuads(
                                x, y, z, stream1, stream1Sidecars, MAX_STREAM1_QUADS)) {
                            float[] suv = source.resolveFluidSpriteUv(bc.fluidKind());
                            float[] fuv = source.resolveFluidFlowSpriteUv(bc.fluidKind());
                            FluidQuadExtractor.extractCell(
                                    fluidSource,
                                    source::shouldRenderFluidFace,
                                    x, y, z,
                                    suv[0], suv[1], suv[2] - suv[0], suv[3] - suv[1],
                                    fuv[0], fuv[1], fuv[2] - fuv[0], fuv[3] - fuv[1],
                                    lodTable, blockId, blockTags,
                                    stream1, stream1Sidecars, MAX_STREAM1_QUADS);
                        }
                        for (int fi = beforeFluid; fi < stream1.size(); fi++) {
                            stream1StateHashes = setStateHash(stream1StateHashes, fi, 0);
                        }
                    }
                }
            }
        }

        QuadLodBaker.bakeHorizontalChains(stream1, stream1Sidecars, stream1StateHashes, lodTable);
        FluidQuadGreedyMerger.mergeInPlace(stream1, stream1Sidecars);
        QuadLodBaker.sortStream1BySurvivalOrder(stream1, stream1Sidecars, lodTable);

        SectionSnapshot snapshot = new SectionSnapshot(
                solidOpaque,
                aoSolid,
                lightBlocking,
                lightGrid,
                biomePalette,
                solidVoxelCount,
                source::resolveSolidFaceMaterial);

        return new ExtractedSection(
                snapshot, occupancyBitmap, stream1, stream1Sidecars, buriedSkipped, lightQueries);
        } finally {
            java.util.Arrays.fill(cached, null);
        }
    }

    /**
     * Encodes a single unprotected Stream 1 static model quad via {@link QuadLodBaker}
     * (with {@code doubleSided = false} and outward CCW canonicalization for cardinal normals).
     */
    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(StaticModelQuad mq) {
        return SubchunkStream1Baker.encodeStaticModelQuad(mq);
    }

    private static int[] setStateHash(int[] arr, int index, int value) {
        if (index >= arr.length) {
            arr = java.util.Arrays.copyOf(arr, Math.max(arr.length * 2, index + 1));
        }
        arr[index] = value;
        return arr;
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
