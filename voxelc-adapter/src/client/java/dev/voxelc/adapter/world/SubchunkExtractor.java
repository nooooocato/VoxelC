package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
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
                                    && c.lightEmission() == 0) {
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
                            bakeStaticCell(
                                    source, lodTable, bc, x, y, z, pIdx,
                                    blockId, blockTags, modelQuads,
                                    volumetricCutout, glassFullCube, shellDepth, solidOpaque,
                                    vineRankFromTop, vineBelowCount, stream1);
                            int cellStateHash = source.blockStateHash(x, y, z);
                            for (int qi = before; qi < stream1.size(); qi++) {
                                stream1StateHashes = setStateHash(stream1StateHashes, qi, cellStateHash);
                            }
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
                                    lodTable, blockId, blockTags,
                                    stream1, MAX_STREAM1_QUADS);
                        }
                        for (int fi = beforeFluid; fi < stream1.size(); fi++) {
                            stream1StateHashes = setStateHash(stream1StateHashes, fi, 0);
                        }
                    }
                }
            }
        }

        QuadLodBaker.bakeHorizontalChains(stream1, stream1StateHashes, lodTable);
        FluidQuadGreedyMerger.mergeInPlace(stream1);
        QuadLodBaker.sortStream1BySurvivalOrder(stream1, lodTable);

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

    private static void bakeStaticCell(
            SubchunkSource source,
            CompiledLodTable lodTable,
            BlockClassification bc,
            int x,
            int y,
            int z,
            int pIdx,
            String blockId,
            Set<String> blockTags,
            List<StaticModelQuad> modelQuads,
            boolean[] volumetricCutout,
            boolean[] glassFullCube,
            byte[] shellDepth,
            boolean[] solidOpaque,
            byte[] vineRankFromTop,
            byte[] vineBelowCount,
            List<GeneralQuadLayout.GeneralQuad> stream1
    ) {
        if (lodTable.isDisabledBlock(blockId, blockTags)) {
            List<QuadLodBaker.InputQuad> disabledInputs = toBakerInputs(modelQuads);
            emitCapped(stream1, QuadLodBaker.bakeCellQuads(
                    lodTable,
                    new CompiledLodTable.MatchInput(blockId, blockTags, ModelPrototype.UNKNOWN, "CUTOUT", false, false, 0),
                    x, y, z, 0, false, disabledInputs));
            return;
        }

        ModelPrototype proto = source.modelPrototype(x, y, z);
        if (bc.volumetricCutout() || proto == ModelPrototype.CUBE_VOLUMETRIC) {
            for (int depth = 0; depth < PhysicalCutoutLodClassifier.STATIC_CULL_MIN_DEPTH; depth++) {
                List<QuadLodBaker.InputQuad> depthInputs = null;
                for (StaticModelQuad mq : modelQuads) {
                    int faceDepth = PhysicalCutoutLodClassifier.volumetricFaceDepth(
                            mq.cardinalHint(), x, y, z, pIdx, volumetricCutout, shellDepth, solidOpaque);
                    if (faceDepth != depth) {
                        continue;
                    }
                    if (depthInputs == null) {
                        depthInputs = new ArrayList<>();
                    }
                    depthInputs.add(mq.toBakerInput());
                }
                if (depthInputs != null) {
                    emitLayerGroups(
                            lodTable, blockId, blockTags, ModelPrototype.CUBE_VOLUMETRIC,
                            depth, 0, 0, 0, false, x, y, z, depthInputs, stream1);
                }
            }
            return;
        }

        if (bc.blocksMotion()) {
            int glassDepth = PhysicalCutoutLodClassifier.isInteriorGlassCell(x, y, z, glassFullCube, solidOpaque) ? 1 : 0;
            ModelPrototype glassProto = proto == ModelPrototype.UNKNOWN ? ModelPrototype.CUBE_GLASS : proto;
            emitLayerGroups(
                    lodTable, blockId, blockTags, glassProto,
                    glassDepth, 0, 0, 0, false, x, y, z, toBakerInputs(modelQuads), stream1);
            return;
        }

        List<QuadLodBaker.InputQuad> inputs = toBakerInputs(modelQuads);
        if (proto == ModelPrototype.UNKNOWN) {
            proto = QuadLodBaker.inferBakedFallbackPrototype(
                    inputs, x, y, z, false, false, bc.lightEmission() > 0);
        }
        int coreIdx = VoxelCoords.coreIndex(x, y, z);
        int vineRank = vineRankFromTop[coreIdx] & 0xFF;
        int vineBelow = vineBelowCount[coreIdx] & 0xFF;
        boolean isChain1d = (vineRank > 0 || vineBelow > 0) && bc.lightEmission() == 0;
        if ((proto == ModelPrototype.UNKNOWN || proto == ModelPrototype.FLAT_SHEET)
                && !isChain1d
                && PhysicalCutoutLodClassifier.isSolidBackedOverlay(modelQuads.getFirst(), x, y, z, solidOpaque)) {
            proto = ModelPrototype.PARTIAL_OVERLAY;
        }
        int topY = Math.min(15, y + vineRank);
        int strandHash = ((((x & 0xF) << 4) | (z & 0xF)) ^ (topY * 31)) & 0x3F;
        emitLayerGroups(
                lodTable, blockId, blockTags, proto,
                0, vineRank, vineBelow, strandHash, isChain1d, x, y, z, inputs, stream1);
    }

    private static List<QuadLodBaker.InputQuad> toBakerInputs(List<StaticModelQuad> modelQuads) {
        List<QuadLodBaker.InputQuad> inputs = new ArrayList<>(modelQuads.size());
        for (StaticModelQuad mq : modelQuads) {
            inputs.add(mq.toBakerInput());
        }
        return inputs;
    }

    private static void emitLayerGroups(
            CompiledLodTable lodTable,
            String blockId,
            Set<String> blockTags,
            ModelPrototype prototype,
            int shellDepth,
            int verticalRank,
            int verticalRemaining,
            int verticalStrandHash,
            boolean isChain1d,
            int x,
            int y,
            int z,
            List<QuadLodBaker.InputQuad> inputs,
            List<GeneralQuadLayout.GeneralQuad> stream1
    ) {
        if (inputs.isEmpty()) {
            return;
        }
        int firstLayer = inputs.getFirst().renderLayer();
        boolean firstEmissive = inputs.getFirst().emissive();
        boolean homogeneous = true;
        for (int i = 1; i < inputs.size(); i++) {
            QuadLodBaker.InputQuad q = inputs.get(i);
            if (q.renderLayer() != firstLayer || q.emissive() != firstEmissive) {
                homogeneous = false;
                break;
            }
        }
        if (homogeneous) {
            CompiledLodTable.MatchInput match = new CompiledLodTable.MatchInput(
                    blockId, blockTags, prototype, renderLayerName(firstLayer), firstEmissive, isChain1d, shellDepth);
            emitCapped(stream1, QuadLodBaker.bakeCellQuads(
                    lodTable, match, x, y, z,
                    verticalRank, verticalRemaining, verticalStrandHash, isChain1d, inputs));
            return;
        }
        for (int layer = 0; layer <= GeneralQuadLayout.LAYER_TRANSLUCENT; layer++) {
            for (int em = 0; em < 2; em++) {
                boolean emissive = em == 1;
                List<QuadLodBaker.InputQuad> group = null;
                for (QuadLodBaker.InputQuad q : inputs) {
                    if (q.renderLayer() == layer && q.emissive() == emissive) {
                        if (group == null) {
                            group = new ArrayList<>();
                        }
                        group.add(q);
                    }
                }
                if (group != null) {
                    CompiledLodTable.MatchInput match = new CompiledLodTable.MatchInput(
                            blockId, blockTags, prototype, renderLayerName(layer), emissive, isChain1d, shellDepth);
                    emitCapped(stream1, QuadLodBaker.bakeCellQuads(
                            lodTable, match, x, y, z,
                            verticalRank, verticalRemaining, verticalStrandHash, isChain1d, group));
                }
            }
        }
    }

    private static void emitCapped(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<GeneralQuadLayout.GeneralQuad> baked
    ) {
        for (GeneralQuadLayout.GeneralQuad gq : baked) {
            if (stream1.size() >= MAX_STREAM1_QUADS) {
                break;
            }
            stream1.add(gq);
        }
    }

    private static String renderLayerName(int renderLayer) {
        return switch (renderLayer) {
            case GeneralQuadLayout.LAYER_OPAQUE -> "OPAQUE";
            case GeneralQuadLayout.LAYER_TRANSLUCENT -> "TRANSLUCENT";
            default -> "CUTOUT";
        };
    }

    /**
     * Encodes a single unprotected Stream 1 static model quad via {@link QuadLodBaker}
     * (with {@code doubleSided = false} and outward CCW canonicalization for cardinal normals).
     */
    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(StaticModelQuad mq) {
        return QuadLodBaker.bakeCellQuads(
                dev.voxelc.core.lod.LodRuleCompiler.compile(
                        dev.voxelc.core.lod.LodGlobalTuning.DEFAULTS, Set.of(), java.util.Map.of(), List.of()),
                new CompiledLodTable.MatchInput("", Set.of(), ModelPrototype.UNKNOWN,
                        renderLayerName(mq.renderLayer()), mq.emissive(), false, 0),
                0, 0, 0, 0, false, List.of(mq.toBakerInput())).getFirst();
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
