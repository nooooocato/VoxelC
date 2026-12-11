package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.lod.Stream1SectionScratch;
import dev.voxelc.core.lod.TopologicalQuadClassifier;
import dev.voxelc.core.meshing.SectionExtractScratch;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.meshing.VoxelCoords;

import java.util.ArrayList;
import java.util.Arrays;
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
        /** Canonical empty air block classification (non-solid, light-permeable, zero motion). */
        public static final BlockClassification AIR = new BlockClassification(
                false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, false,
                0xFFFFFFFF, 0f, 0f, false, 0, false, false, -1, false);

        /** Canonical full opaque solid cube classification (non-BE, non-fluid, blocks motion). */
        public static final BlockClassification SOLID = solid(1.0f);

        /** Creates a full opaque solid cube classification with the given vanilla shade brightness. */
        public static BlockClassification solid(float shadeBrightness) {
            return new BlockClassification(
                    true, false, FluidQuadExtractor.FluidKind.NONE, 0f, shadeBrightness,
                    false, false, 0xFFFFFFFF, 0f, 0f, true, 0, true, false, -1, false);
        }

        /** Creates a light-permeable Stream 1 static model classification (cutout/non-full block). */
        public static BlockClassification staticModel(
                float shadeBrightness, boolean blocksMotion, boolean volumetricCutout) {
            return new BlockClassification(
                    false, false, FluidQuadExtractor.FluidKind.NONE, 0f, shadeBrightness,
                    true, true, 0xFFFFFFFF, 0f, 0f, false, 0, blocksMotion, volumetricCutout, -1, false);
        }

        /** Creates a stationary fluid classification with the given fluid kind, height, and color. */
        public static BlockClassification fluid(
                FluidQuadExtractor.FluidKind fluidKind, float fluidHeight, int fluidColor) {
            return new BlockClassification(
                    false, false, fluidKind, fluidHeight, 1.0f,
                    true, false, fluidColor, 0f, 0f, false, 0, false, false, -1, false);
        }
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

    /** Reusable primitive cell sample eliminating per-voxel {@link BlockClassification} allocations. */
    public static final class MutableCellData {
        int tokenFlags;
        byte fluidKindCode;
        float fluidHeight;
        int fluidColor;
        float fluidFlowX;
        float fluidFlowZ;
    }

    /** World sampling port implemented by Minecraft chunk regions or headless test fixtures. */
    public interface SubchunkSource {
        BlockClassification classify(int x, int y, int z);

        /** Returns packed {@code (skyLight << 4) | blockLight} byte, or {@code -1} if missing. */
        int samplePackedLight(int x, int y, int z);

        SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                int x, int y, int z, QuadDirection dir);

        List<StaticModelQuad> extractStaticModelQuads(int x, int y, int z);

        /** Zero-allocation static model quad extraction directly into a reusable {@link QuadLodBaker.InputQuadBuffer}. */
        default void extractStaticModelQuadsInto(int x, int y, int z, QuadLodBaker.InputQuadBuffer out) {
            out.clear();
            List<StaticModelQuad> list = extractStaticModelQuads(x, y, z);
            for (int i = 0; i < list.size(); i++) {
                StaticModelQuad mq = list.get(i);
                out.add(mq.p0x(), mq.p0y(), mq.p0z(), mq.p1x(), mq.p1y(), mq.p1z(), mq.p3x(), mq.p3y(), mq.p3z(),
                        mq.renderLayer(), mq.emissive(), mq.cardinalHint(), mq.packedColor(), mq.cutoutMaskId(),
                        mq.uvOriginU(), mq.uvOriginV(), mq.uvAxisUU(), mq.uvAxisUV(), mq.uvAxisVU(), mq.uvAxisVV(),
                        mq.bakedShadeWord(), mq.bakedLightWord(), 0);
            }
        }

        boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir);

        /**
         * 6-bit mask of resident cardinal neighbor chunks indexed by {@code QuadDirection.dir()}
         * (default {@code 0x3F} = all loaded). Used to defer {@code glass_inner} shell-cull
         * transitions on unloaded chunk borders until adjacent chunks stream in.
         */
        default int residentNeighborMask() {
            return 0x3F;
        }

        /**
         * Cached Band-2 {@code octantFullOpaque8} mask {@code [0..255]} along {@code dir}, or
         * {@code -1} when unavailable. Used on {@code LOD 0} perimeter sections to cull buried faces
         * without erasing exposed unloaded cliffs.
         */
        default int neighborOctantFullOpaque8(QuadDirection dir) {
            return -1;
        }

        /** Publishes the computed {@code 8-bit octantFullOpaque8} certificate from Pass 1 back to residency SSOT. */
        default void onOctantFullOpaque8Computed(byte octantMask8) {
        }

        /**
         * Optional native fluid quad extraction hook (e.g. delegating directly to Minecraft 26.3's
         * {@code FluidRenderer}). Returns {@code true} if handled natively, or {@code false} to
         * fall back to {@link FluidQuadExtractor}.
         */
        /** Native fluid quad + sidecar extraction directly into a lockstep {@link Stream1QuadList.Builder}. */
        default boolean extractNativeFluidQuads(
                int x,
                int y,
                int z,
                Stream1QuadList.Builder out,
                int maxQuads
        ) {
            List<GeneralQuadLayout.GeneralQuad> tmpQuads = new ArrayList<>();
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> tmpSidecars = new ArrayList<>();
            boolean handled = extractNativeFluidQuads(x, y, z, tmpQuads, tmpSidecars, maxQuads);
            for (int i = 0; i < tmpQuads.size() && out.size() < maxQuads; i++) {
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc =
                        i < tmpSidecars.size() ? tmpSidecars.get(i) : StaticGeneralLodSidecarLayout.EMPTY;
                out.add(tmpQuads.get(i), sc);
            }
            return handled;
        }

        /** Legacy list-based fluid quad + sidecar hook kept for synthetic fixture subclasses. */
        default boolean extractNativeFluidQuads(
                int x, int y, int z, List<GeneralQuadLayout.GeneralQuad> out, int maxQuads) {
            return false;
        }

        /** Legacy list-based fluid quad + sidecar hook kept for synthetic fixture subclasses. */
        default boolean extractNativeFluidQuads(
                int x,
                int y,
                int z,
                List<GeneralQuadLayout.GeneralQuad> out,
                List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> outSidecars,
                int maxQuads
        ) {
            boolean handled = extractNativeFluidQuads(x, y, z, out, maxQuads);
            if (outSidecars != null) {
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

        /** Active compiled V3 Micro-LOD runtime table (defaults to immutable classpath {@code default.json}). */
        default CompiledLodTable compiledLodTable() {
            return MicroLodGsonLoader.defaultTable();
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

        /** Packed zero-alloc classification into {@code out}; test doubles inherit default delegation to {@link #classify}. */
        default void classifyPacked(int x, int y, int z, MutableCellData out) {
            BlockClassification c = Objects.requireNonNull(classify(x, y, z));
            FluidQuadExtractor.FluidKind fk = c.fluidKind();
            boolean isFluid = fk != FluidQuadExtractor.FluidKind.NONE;
            boolean isSolidOpaque = c.fullSolidCube() && !c.blockEntity() && !isFluid;
            boolean isAoSolid = isSolidOpaque
                    || (c.fullSolidCube() && c.blockEntity())
                    || c.shadeBrightness() < 0.8f;
            boolean isLightBlocking = isSolidOpaque
                    || (c.fullSolidCube() && c.blockEntity())
                    || !c.lightPermeable();
            int flags = (isSolidOpaque ? SectionExtractScratch.FLAG_SOLID_OPAQUE : 0)
                    | (isAoSolid ? SectionExtractScratch.FLAG_AO_SOLID : 0)
                    | (isLightBlocking ? SectionExtractScratch.FLAG_LIGHT_BLOCKING : 0)
                    | (c.emissiveRendering() ? SectionExtractScratch.FLAG_EMISSIVE_RENDER : 0)
                    | (c.hasStaticModel() ? SectionExtractScratch.FLAG_STATIC_MODEL : 0)
                    | (c.volumetricCutout() ? SectionExtractScratch.FLAG_VOLUMETRIC : 0)
                    | (c.blocksMotion() ? SectionExtractScratch.FLAG_BLOCKS_MOTION : 0)
                    | (c.blockEntity() ? SectionExtractScratch.FLAG_BLOCK_ENTITY : 0)
                    | (c.lightEmission() > 0 ? SectionExtractScratch.FLAG_LIGHT_EMITTING : 0)
                    | (c.fluidSolidOccludes() ? SectionExtractScratch.FLAG_FLUID_SOLID_OCC : 0)
                    | ((fk.ordinal() & 0x3) << SectionExtractScratch.FLUID_KIND_SHIFT);
            out.tokenFlags = flags;
            out.fluidKindCode = (byte) fk.ordinal();
            out.fluidHeight = c.fluidHeight();
            out.fluidColor = c.fluidColor();
            out.fluidFlowX = c.fluidFlowX();
            out.fluidFlowZ = c.fluidFlowZ();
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
            Stream1QuadList stream1,
            int buriedSolidSkippedCount,
            int lightQueriesExecuted,
            CompiledLodTable lodTable
    ) {
        public ExtractedSection {
            stream1 = stream1 != null ? stream1 : Stream1QuadList.EMPTY;
            lodTable = lodTable != null ? lodTable : MicroLodGsonLoader.defaultTable();
        }

        public ExtractedSection(
                SectionSnapshot snapshot,
                long[] occupancyBitmap,
                Stream1QuadList stream1,
                int buriedSolidSkippedCount,
                int lightQueriesExecuted
        ) {
            this(snapshot, occupancyBitmap, stream1, buriedSolidSkippedCount, lightQueriesExecuted,
                    MicroLodGsonLoader.defaultTable());
        }

        public ExtractedSection(
                SectionSnapshot snapshot,
                long[] occupancyBitmap,
                List<GeneralQuadLayout.GeneralQuad> stream1Quads,
                List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stream1LodSidecars,
                int buriedSolidSkippedCount,
                int lightQueriesExecuted
        ) {
            this(snapshot, occupancyBitmap,
                    (stream1LodSidecars == null || stream1LodSidecars.isEmpty())
                            ? Stream1QuadList.ofQuadsWithoutSidecars(stream1Quads != null ? stream1Quads : List.of())
                            : Stream1QuadList.of(stream1Quads != null ? stream1Quads : List.of(), stream1LodSidecars),
                    buriedSolidSkippedCount, lightQueriesExecuted);
        }

        public ExtractedSection(
                SectionSnapshot snapshot,
                long[] occupancyBitmap,
                List<GeneralQuadLayout.GeneralQuad> stream1Quads,
                int buriedSolidSkippedCount,
                int lightQueriesExecuted
        ) {
            this(snapshot, occupancyBitmap,
                    Stream1QuadList.ofQuadsWithoutSidecars(stream1Quads != null ? stream1Quads : List.of()),
                    buriedSolidSkippedCount, lightQueriesExecuted);
        }

        /** Lockstep immutable view of Stream 1 {@link GeneralQuadLayout.GeneralQuad}s. */
        public List<GeneralQuadLayout.GeneralQuad> stream1Quads() {
            return stream1.quads();
        }

        /** Lockstep immutable view of Stream 1 {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar}s. */
        public List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stream1LodSidecars() {
            return stream1.sidecars();
        }
    }

    private static final class Scratch {
        final SectionExtractScratch coreScratch = new SectionExtractScratch();
        final Stream1SectionScratch stream1Scratch = new Stream1SectionScratch();
        final MutableCellData cellData = new MutableCellData();
        final boolean[] solidOpaque = new boolean[VoxelCoords.PADDED_VOLUME];
        final boolean[] aoSolid = new boolean[VoxelCoords.PADDED_VOLUME];
        final boolean[] lightBlocking = new boolean[VoxelCoords.PADDED_VOLUME];
        final long[] occupancyBitmap = new long[VoxelCoords.OCCUPANCY_WORDS];
        final boolean[] generalCandidate = new boolean[VoxelCoords.CORE_VOLUME];
        final boolean[] volumetricCutout = new boolean[VoxelCoords.PADDED_VOLUME];
        final boolean[] glassFullCube = new boolean[VoxelCoords.PADDED_VOLUME];
        final byte[] shellDepth = new byte[VoxelCoords.PADDED_VOLUME];
        final boolean[] vineCore = new boolean[VoxelCoords.CORE_VOLUME];
        final byte[] vineRankFromTop = new byte[VoxelCoords.CORE_VOLUME];
        final byte[] vineBelowCount = new byte[VoxelCoords.CORE_VOLUME];
        final short[] fluidSlot = new short[VoxelCoords.PADDED_VOLUME];
        byte[] fKind = new byte[64];
        float[] fHeight = new float[64];
        int[] fColor = new int[64];
        float[] fFlowX = new float[64];
        float[] fFlowZ = new float[64];
        int fluidPaletteCount = 1;
        boolean hadAnyFluidCell;
        final QuadLodBaker.InputQuadBuffer cellQuadBuf = new QuadLodBaker.InputQuadBuffer(32);
        final Stream1QuadList.Builder stream1Builder = Stream1QuadList.builder(512);
        int[] stream1StateHashes = new int[4096];
        int[] cellIdxScratch = new int[32];

        void reset() {
            coreScratch.reset();
            stream1Scratch.clear();
            Arrays.fill(generalCandidate, false);
            Arrays.fill(vineCore, false);
            if (hadAnyFluidCell) {
                Arrays.fill(fluidSlot, (short) 0);
                hadAnyFluidCell = false;
            }
            fluidPaletteCount = 1;
            stream1Builder.clear();
            cellQuadBuf.clear();
        }

        int internFluidSample(byte kind, float height, int color, float flowX, float flowZ) {
            hadAnyFluidCell = true;
            for (int i = 1; i < fluidPaletteCount; i++) {
                if (fKind[i] == kind && fColor[i] == color
                        && Float.floatToRawIntBits(fHeight[i]) == Float.floatToRawIntBits(height)
                        && Float.floatToRawIntBits(fFlowX[i]) == Float.floatToRawIntBits(flowX)
                        && Float.floatToRawIntBits(fFlowZ[i]) == Float.floatToRawIntBits(flowZ)) {
                    return i;
                }
            }
            int idx = fluidPaletteCount++;
            if (idx >= fKind.length) {
                int next = fKind.length * 2;
                fKind = Arrays.copyOf(fKind, next);
                fHeight = Arrays.copyOf(fHeight, next);
                fColor = Arrays.copyOf(fColor, next);
                fFlowX = Arrays.copyOf(fFlowX, next);
                fFlowZ = Arrays.copyOf(fFlowZ, next);
            }
            fKind[idx] = kind;
            fHeight[idx] = height;
            fColor[idx] = color;
            fFlowX[idx] = flowX;
            fFlowZ[idx] = flowZ;
            return idx;
        }

        FluidQuadExtractor.FluidCell readFluidCell(int paddedIdx, int token) {
            int fs = fluidSlot[paddedIdx] & 0xFFFF;
            boolean fluidSolidOccludes = (token & SectionExtractScratch.FLAG_FLUID_SOLID_OCC) != 0;
            if (fs <= 0) {
                return fluidSolidOccludes
                        ? new FluidQuadExtractor.FluidCell(FluidQuadExtractor.FluidKind.NONE, 0f, true, 0xFFFFFFFF)
                        : FluidQuadExtractor.FluidCell.EMPTY;
            }
            FluidQuadExtractor.FluidKind fk = FLUID_KINDS[fKind[fs] & 0x3];
            return new FluidQuadExtractor.FluidCell(fk, fHeight[fs], fluidSolidOccludes, fColor[fs], fFlowX[fs], fFlowZ[fs]);
        }

        int[] ensureCellIdxScratch(int needed) {
            if (cellIdxScratch.length < needed) {
                cellIdxScratch = new int[Math.max(needed, cellIdxScratch.length * 2)];
            }
            return cellIdxScratch;
        }

        void setStateHash(int index, int value) {
            if (index >= stream1StateHashes.length) {
                stream1StateHashes = Arrays.copyOf(stream1StateHashes, Math.max(stream1StateHashes.length * 2, index + 1));
            }
            stream1StateHashes[index] = value;
        }

        void clearReferences() {
            stream1Builder.clear();
            cellQuadBuf.clear();
        }
    }

    private static final FluidQuadExtractor.FluidKind[] FLUID_KINDS = FluidQuadExtractor.FluidKind.values();
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private SubchunkExtractor() {
    }

    /**
     * Zero-intermediate-array fused extraction and binary GPU packing for hot background streaming.
     * Reuses thread-local {@code solidOpaque/aoSolid/lightBlocking/occupancyBitmap} and mutable
     * Stream 1 lists directly inside {@link BackgroundSectionPacker#packDirect}.
     */
    public static BackgroundSectionPacker.PackedSectionPayload extractAndPack(
            SubchunkSource source, int[] biomePalette) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(biomePalette, "biomePalette");
        Scratch scratch = SCRATCH.get();
        scratch.reset();
        boolean[] solidOpaque = scratch.solidOpaque;
        boolean[] aoSolid = scratch.aoSolid;
        boolean[] lightBlocking = scratch.lightBlocking;
        long[] occupancyBitmap = scratch.occupancyBitmap;
        Arrays.fill(occupancyBitmap, 0L);
        byte[] lightGrid = scratch.coreScratch.lightGrid;
        try {
            int solidVoxelCount = runPass1Classify(
                    source, scratch, solidOpaque, aoSolid, lightBlocking, occupancyBitmap);
            runPass2LightGrid(source, scratch.coreScratch.cellTokens, solidOpaque, lightGrid);
            CompiledLodTable lodTable = Objects.requireNonNullElseGet(
                    source.compiledLodTable(), MicroLodGsonLoader::defaultTable);
            boolean hasAnyFluid = runPass3Stream1(source, scratch, solidOpaque, lodTable);
            Stream1QuadList.Builder stream1Builder = scratch.stream1Builder;
            List<GeneralQuadLayout.GeneralQuad> finalQuads;
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> finalSidecars;
            if (stream1Builder.isEmpty()) {
                finalQuads = List.of();
                finalSidecars = List.of();
            } else {
                List<GeneralQuadLayout.GeneralQuad> mutQuads = stream1Builder.mutableQuads();
                List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> mutSidecars = stream1Builder.mutableSidecars();
                QuadLodBaker.bakeHorizontalChains(mutQuads, mutSidecars, scratch.stream1StateHashes, lodTable);
                if (hasAnyFluid && mutQuads.size() >= 2) {
                    FluidQuadGreedyMerger.mergeInPlace(mutQuads, mutSidecars);
                }
                Stream1AxialGreedyMerger.mergeInPlace(mutQuads, mutSidecars, lodTable);
                QuadLodBaker.sortStream1BySurvivalOrder(mutQuads, mutSidecars, lodTable);
                finalQuads = mutQuads;
                finalSidecars = mutSidecars;
            }
            SectionSnapshot snapshot = new SectionSnapshot(
                    solidOpaque, aoSolid, lightBlocking, lightGrid, biomePalette,
                    solidVoxelCount, source::resolveSolidFaceMaterial);
            return BackgroundSectionPacker.packDirect(snapshot, finalQuads, finalSidecars, lodTable, true);
        } finally {
            scratch.clearReferences();
        }
    }

    private static boolean runPass3Stream1(
            SubchunkSource source, Scratch scratch, boolean[] solidOpaque, CompiledLodTable lodTable) {
        boolean hasAnyFluid = false;
        short[] tokens = scratch.coreScratch.cellTokens;
        boolean[] generalCandidate = scratch.generalCandidate;
        boolean[] volumetricCutout = scratch.volumetricCutout;
        boolean[] glassFullCube = scratch.glassFullCube;
        byte[] shellDepth = scratch.shellDepth;
        byte[] vineRankFromTop = scratch.vineRankFromTop;
        byte[] vineBelowCount = scratch.vineBelowCount;
        Stream1QuadList.Builder stream1Builder = scratch.stream1Builder;
        QuadLodBaker.InputQuadBuffer cellQuadBuf = scratch.cellQuadBuf;
        FluidQuadExtractor.FluidFieldSource fluidSource = (fx, fy, fz) -> {
            if (fx < -1 || fx > 16 || fy < -1 || fy > 16 || fz < -1 || fz > 16) {
                return FluidQuadExtractor.FluidCell.EMPTY;
            }
            int fIdx = VoxelCoords.paddedIndex(fx, fy, fz);
            return scratch.readFluidCell(fIdx, tokens[fIdx] & 0xFFFF);
        };
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int pIdx = VoxelCoords.paddedIndex(x, y, z);
                    if (solidOpaque[pIdx]
                            || !generalCandidate[VoxelCoords.coreIndex(x, y, z)]
                            || stream1Builder.size() >= MAX_STREAM1_QUADS) {
                        continue;
                    }
                    int token = tokens[pIdx] & 0xFFFF;
                    String blockId = source.blockId(x, y, z);
                    Set<String> blockTags = source.blockTags(x, y, z);
                    if ((token & SectionExtractScratch.FLAG_STATIC_MODEL) != 0) {
                        source.extractStaticModelQuadsInto(x, y, z, cellQuadBuf);
                        if (!cellQuadBuf.isEmpty()) {
                            int before = stream1Builder.size();
                            SubchunkStream1Baker.bakeStaticCellFromBuffer(
                                    source, lodTable, scratch.stream1Scratch, token, x, y, z, pIdx,
                                    blockId, blockTags, cellQuadBuf,
                                    scratch.ensureCellIdxScratch(cellQuadBuf.size()),
                                    volumetricCutout, glassFullCube, shellDepth, solidOpaque,
                                    vineRankFromTop, vineBelowCount, stream1Builder);
                            int cellStateHash = source.blockStateHash(x, y, z);
                            for (int qi = before; qi < stream1Builder.size(); qi++) {
                                scratch.setStateHash(qi, cellStateHash);
                            }
                        }
                    }
                    int fkOrd = (token & SectionExtractScratch.FLUID_KIND_MASK) >>> SectionExtractScratch.FLUID_KIND_SHIFT;
                    if (fkOrd != 0
                            && stream1Builder.size() < MAX_STREAM1_QUADS
                            && !isFluidCompletelyBuried(tokens, solidOpaque, x, y, z, fkOrd)) {
                        FluidQuadExtractor.FluidKind fk = FLUID_KINDS[fkOrd];
                        int beforeFluid = stream1Builder.size();
                        if (!source.extractNativeFluidQuads(x, y, z, stream1Builder, MAX_STREAM1_QUADS)) {
                            float[] suv = source.resolveFluidSpriteUv(fk);
                            float[] fuv = source.resolveFluidFlowSpriteUv(fk);
                            FluidQuadExtractor.extractCell(
                                    fluidSource, source::shouldRenderFluidFace, x, y, z,
                                    suv[0], suv[1], suv[2] - suv[0], suv[3] - suv[1],
                                    fuv[0], fuv[1], fuv[2] - fuv[0], fuv[3] - fuv[1],
                                    lodTable, blockId, blockTags, stream1Builder, MAX_STREAM1_QUADS);
                        }
                        if (stream1Builder.size() > beforeFluid) {
                            hasAnyFluid = true;
                            for (int fi = beforeFluid; fi < stream1Builder.size(); fi++) {
                                scratch.setStateHash(fi, 0);
                            }
                        }
                    }
                }
            }
        }
        return hasAnyFluid;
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

        Scratch scratch = SCRATCH.get();
        scratch.reset();
        try {
        int solidVoxelCount = runPass1Classify(
                source, scratch, solidOpaque, aoSolid, lightBlocking, occupancyBitmap);
        int lightQueries = runPass2LightGrid(
                source, scratch.coreScratch.cellTokens, solidOpaque, lightGrid);

        // Pass 3: Count buried 6-solid fast-skips & emit Stream 1 GeneralQuads (up to 65,535).
        int buriedSkipped = countBuriedSolids(solidOpaque);
        CompiledLodTable lodTable = Objects.requireNonNullElseGet(
                source.compiledLodTable(), MicroLodGsonLoader::defaultTable);
        boolean hasAnyFluid = runPass3Stream1(source, scratch, solidOpaque, lodTable);
        Stream1QuadList.Builder stream1Builder = scratch.stream1Builder;

        Stream1QuadList stream1;
        if (stream1Builder.isEmpty()) {
            stream1 = Stream1QuadList.EMPTY;
        } else {
            List<GeneralQuadLayout.GeneralQuad> mutQuads = stream1Builder.mutableQuads();
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> mutSidecars = stream1Builder.mutableSidecars();
            QuadLodBaker.bakeHorizontalChains(mutQuads, mutSidecars, scratch.stream1StateHashes, lodTable);
            if (hasAnyFluid && mutQuads.size() >= 2) {
                FluidQuadGreedyMerger.mergeInPlace(mutQuads, mutSidecars);
            }
            Stream1AxialGreedyMerger.mergeInPlace(mutQuads, mutSidecars, lodTable);
            QuadLodBaker.sortStream1BySurvivalOrder(mutQuads, mutSidecars, lodTable);
            stream1 = stream1Builder.build();
        }

        SectionSnapshot snapshot = new SectionSnapshot(
                solidOpaque,
                aoSolid,
                lightBlocking,
                lightGrid,
                biomePalette,
                solidVoxelCount,
                source::resolveSolidFaceMaterial);

        return new ExtractedSection(
                snapshot, occupancyBitmap, stream1, buriedSkipped, lightQueries, lodTable);
        } finally {
            scratch.clearReferences();
        }
    }

    /**
     * Encodes a single unprotected Stream 1 static model quad via {@link QuadLodBaker}
     * (with {@code doubleSided = false} and outward CCW canonicalization for cardinal normals).
     */
    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(StaticModelQuad mq) {
        return SubchunkStream1Baker.encodeStaticModelQuad(mq);
    }

    private static int runPass1Classify(
            SubchunkSource source,
            Scratch scratch,
            boolean[] solidOpaque,
            boolean[] aoSolid,
            boolean[] lightBlocking,
            long[] occupancyBitmap
    ) {
        short[] cellTokens = scratch.coreScratch.cellTokens;
        MutableCellData cellData = scratch.cellData;
        boolean[] generalCandidate = scratch.generalCandidate;
        boolean[] volumetricCutout = scratch.volumetricCutout;
        boolean[] glassFullCube = scratch.glassFullCube;
        boolean[] vineCore = scratch.vineCore;
        int solidVoxelCount = 0;

        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelCoords.paddedIndex(x, y, z);
                    source.classifyPacked(x, y, z, cellData);
                    int token = cellData.tokenFlags;
                    boolean isFluid = cellData.fluidKindCode != 0;
                    boolean isSolidOpaque = (token & SectionExtractScratch.FLAG_SOLID_OPAQUE) != 0;
                    boolean isAoSolid = (token & SectionExtractScratch.FLAG_AO_SOLID) != 0;
                    boolean isLightBlocking = (token & SectionExtractScratch.FLAG_LIGHT_BLOCKING) != 0;
                    boolean hasStaticModel = (token & SectionExtractScratch.FLAG_STATIC_MODEL) != 0;
                    boolean blocksMotion = (token & SectionExtractScratch.FLAG_BLOCKS_MOTION) != 0;
                    boolean hasBe = (token & SectionExtractScratch.FLAG_BLOCK_ENTITY) != 0;
                    boolean volumetric = (token & SectionExtractScratch.FLAG_VOLUMETRIC) != 0;

                    solidOpaque[idx] = isSolidOpaque;
                    aoSolid[idx] = isAoSolid;
                    lightBlocking[idx] = isLightBlocking;
                    ModelPrototype cellProto = (!isSolidOpaque && !isFluid && hasStaticModel)
                            ? source.modelPrototype(x, y, z)
                            : ModelPrototype.UNKNOWN;
                    boolean cellVolumetric = !isSolidOpaque && !isFluid
                            && (volumetric || cellProto == ModelPrototype.CUBE_VOLUMETRIC);
                    if (cellVolumetric) {
                        token |= SectionExtractScratch.FLAG_VOLUMETRIC;
                    }
                    cellTokens[idx] = (short) token;
                    volumetricCutout[idx] = cellVolumetric;
                    glassFullCube[idx] = !isSolidOpaque && !isFluid && !cellVolumetric && !hasBe
                            && blocksMotion && hasStaticModel
                            && (cellProto == ModelPrototype.CUBE_GLASS || cellProto == ModelPrototype.UNKNOWN);
                    if (isFluid) {
                        scratch.fluidSlot[idx] = (short) scratch.internFluidSample(
                                cellData.fluidKindCode, cellData.fluidHeight, cellData.fluidColor,
                                cellData.fluidFlowX, cellData.fluidFlowZ);
                    }
                    if (isSolidOpaque) {
                        scratch.coreScratch.markSolidInRow(x, y, z);
                        scratch.stream1Scratch.setSolid(x, y, z);
                    }
                    if (cellVolumetric) {
                        scratch.stream1Scratch.setVolumetricCanopy(x, y, z, false);
                    }

                    if (x >= 0 && x < 16 && y >= 0 && y < 16 && z >= 0 && z < 16) {
                        if (isSolidOpaque) {
                            solidVoxelCount++;
                            occupancyBitmap[VoxelCoords.occupancyWord(x, y, z)] |=
                                    VoxelCoords.occupancyBitMask(x, y, z);
                        } else if (hasStaticModel || isFluid) {
                            int coreIdx = VoxelCoords.coreIndex(x, y, z);
                            generalCandidate[coreIdx] = true;
                            boolean verticalChainCandidate = !blocksMotion
                                    || cellProto == ModelPrototype.CROSS
                                    || cellProto == ModelPrototype.FLAT_SHEET;
                            if (!isFluid
                                    && !volumetric
                                    && (token & SectionExtractScratch.FLAG_LIGHT_EMITTING) == 0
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

        applyUnloadedOctantHaloOcclusion(source, scratch.coreScratch, scratch.stream1Scratch, solidOpaque, aoSolid, lightBlocking);
        scratch.coreScratch.computeSwarAndBricks();
        source.onOctantFullOpaque8Computed(scratch.coreScratch.octantFullOpaque8);
        TopologicalQuadClassifier.floodFillExteriorAir(scratch.stream1Scratch);
        TopologicalQuadClassifier.erodeForestThreeShells(scratch.stream1Scratch);
        PhysicalCutoutLodClassifier.computeShellDepthField(volumetricCutout, scratch.shellDepth);
        PhysicalCutoutLodClassifier.computeVineChainMetrics(
                vineCore, scratch.vineRankFromTop, scratch.vineBelowCount);
        return solidVoxelCount;
    }

    private static void applyUnloadedOctantHaloOcclusion(
            SubchunkSource source,
            SectionExtractScratch coreScratch,
            Stream1SectionScratch stream1Scratch,
            boolean[] solidOpaque,
            boolean[] aoSolid,
            boolean[] lightBlocking
    ) {
        int residentMask = source.residentNeighborMask();
        if ((residentMask & 0x3F) == 0x3F) {
            return;
        }
        QuadDirection[] dirs = QuadDirection.values();
        for (int d = 0; d < 6; d++) {
            if ((residentMask & (1 << d)) != 0) {
                continue;
            }
            int octMask = source.neighborOctantFullOpaque8(dirs[d]);
            if (octMask > 0) {
                applyOctantHaloFace(d, octMask, coreScratch, stream1Scratch, solidOpaque, aoSolid, lightBlocking);
            }
        }
    }

    private static void applyOctantHaloFace(
            int d,
            int octMask,
            SectionExtractScratch coreScratch,
            Stream1SectionScratch stream1Scratch,
            boolean[] solidOpaque,
            boolean[] aoSolid,
            boolean[] lightBlocking
    ) {
        for (int a = 0; a < 16; a++) {
            for (int b = 0; b < 16; b++) {
                int hx, hy, hz, ox, oy, oz;
                switch (d) {
                    case 0 -> { hx = 16; hy = a; hz = b; ox = 0; oy = a >>> 3; oz = b >>> 3; }
                    case 1 -> { hx = -1; hy = a; hz = b; ox = 1; oy = a >>> 3; oz = b >>> 3; }
                    case 2 -> { hx = b; hy = 16; hz = a; ox = b >>> 3; oy = 0; oz = a >>> 3; }
                    case 3 -> { hx = b; hy = -1; hz = a; ox = b >>> 3; oy = 1; oz = a >>> 3; }
                    case 4 -> { hx = b; hy = a; hz = 16; ox = b >>> 3; oy = a >>> 3; oz = 0; }
                    default -> { hx = b; hy = a; hz = -1; ox = b >>> 3; oy = a >>> 3; oz = 1; }
                }
                int oct = (oy << 2) | (oz << 1) | ox;
                if (((octMask >>> oct) & 1) == 0) {
                    continue;
                }
                int idx = VoxelCoords.paddedIndex(hx, hy, hz);
                solidOpaque[idx] = true;
                aoSolid[idx] = true;
                lightBlocking[idx] = true;
                coreScratch.markSolidInRow(hx, hy, hz);
                stream1Scratch.setSolid(hx, hy, hz);
            }
        }
    }

    private static int runPass2LightGrid(
            SubchunkSource source,
            short[] cellTokens,
            boolean[] solidOpaque,
            byte[] lightGrid
    ) {
        int lightQueries = 0;
        for (int y = -1; y <= 16; y++) {
            for (int z = -1; z <= 16; z++) {
                for (int x = -1; x <= 16; x++) {
                    int idx = VoxelCoords.paddedIndex(x, y, z);
                    if (solidOpaque[idx]) {
                        if ((cellTokens[idx] & SectionExtractScratch.FLAG_EMISSIVE_RENDER) != 0) {
                            lightGrid[idx] = (byte) 0xFF;
                        } else {
                            lightGrid[idx] = 0;
                        }
                        continue;
                    }
                    int sampled = source.samplePackedLight(x, y, z);
                    lightQueries++;
                    lightGrid[idx] = sampled < 0
                            ? DEFAULT_MISSING_LIGHT
                            : (byte) (sampled & 0xFF);
                }
            }
        }
        return lightQueries;
    }

    private static int countBuriedSolids(boolean[] solidOpaque) {
        int buried = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (solidOpaque[VoxelCoords.paddedIndex(x, y, z)] && isBuriedBySixSolids(solidOpaque, x, y, z)) {
                        buried++;
                    }
                }
            }
        }
        return buried;
    }

    private static boolean isFluidCompletelyBuried(
            short[] cellTokens, boolean[] solidOpaque, int x, int y, int z, int fkOrd) {
        return isFluidFaceHidden(cellTokens, solidOpaque, x + 1, y, z, fkOrd)
                && isFluidFaceHidden(cellTokens, solidOpaque, x - 1, y, z, fkOrd)
                && isFluidFaceHidden(cellTokens, solidOpaque, x, y + 1, z, fkOrd)
                && isFluidFaceHidden(cellTokens, solidOpaque, x, y - 1, z, fkOrd)
                && isFluidFaceHidden(cellTokens, solidOpaque, x, y, z + 1, fkOrd)
                && isFluidFaceHidden(cellTokens, solidOpaque, x, y, z - 1, fkOrd);
    }

    private static boolean isFluidFaceHidden(
            short[] cellTokens, boolean[] solidOpaque, int x, int y, int z, int fkOrd) {
        int nIdx = VoxelCoords.paddedIndex(x, y, z);
        int token = cellTokens[nIdx] & 0xFFFF;
        int nFk = (token & SectionExtractScratch.FLUID_KIND_MASK) >>> SectionExtractScratch.FLUID_KIND_SHIFT;
        return solidOpaque[nIdx] || nFk == fkOrd;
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
