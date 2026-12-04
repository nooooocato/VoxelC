package dev.voxelc.core.vulkan.compute;

import java.util.Objects;

/**
 * High-level Vulkan compute dispatch template backed by {@link ComputePipelineRegistry} and a
 * reusable {@link ComputePassRecorder}. Collapses Phase 1 and Phase 2 binning + Larrabee
 * rasterization into a single parameterized {@link #recordBinAndRasterSubgraph} method (Spec Section 6.2).
 */
public final class ComputeDispatchTemplate {

    /** Byte stride of each {@code uvec4} slot in {@code IndirectDispatchArgs} (Spec Section 2.8). */
    public static final long INDIRECT_SLOT_STRIDE_BYTES = 16L;
    /** Indirect slot 0 (+0): Bin 0 {@code raster_larrabee}. */
    public static final long INDIRECT_OFFSET_RASTER_LARRABEE = 0L;
    /** Indirect slot 1 (+16): Bin 1 {@code raster_translucent}. */
    public static final long INDIRECT_OFFSET_RASTER_TRANSLUCENT = 16L;
    /** Indirect slot 2 (+32): {@code tile_scatter}. */
    public static final long INDIRECT_OFFSET_TILE_SCATTER = 32L;
    /** Indirect slot 3 (+48): Phase 2 {@code quad_setup}. */
    public static final long INDIRECT_OFFSET_PHASE2_QUAD_SETUP = 48L;

    /**
     * GPU resource handles required to execute the 4-pass binning &amp; Larrabee rasterization subgraph
     * ({@code quad_setup} -&gt; {@code tile_prefix_sum} -&gt; {@code tile_scatter} -&gt; {@code raster_larrabee}).
     *
     * @param uFrame              {@code FrameUniforms} buffer
     * @param sectionMetas        {@code SectionMeta[]} buffer
     * @param quads               Stream 0 {@code QuadData[]} buffer
     * @param sectionOrder        distance-sorted resident section slot indices
     * @param rasterQuads         emitted 144B {@code RasterQuad[]} buffer
     * @param quadTileRects       per-quad tile bounding rects
     * @param setupCountBuf       4-word setup count / Phase 1 watermark / Phase 2 Bin-1 flag buffer
     * @param tileCounts          dual-bin per-tile quad counts
     * @param tileOffsets         dual-bin per-tile prefix offsets
     * @param tileCursors         dual-bin per-tile scatter cursors
     * @param tileQuadIndices     dual-bin scattered quad indices
     * @param activeTileWorkList  emitted {@code TileWorkItem[]} work list
     * @param indirectArgs        {@code IndirectDispatchArgs} buffer
     * @param occludedList        Phase 1 Hi-Z occluded section list
     * @param occludedQuads       Phase 1 Hi-Z occluded quad primId list
     * @param diagCounters        80B {@code GpuDiagnosticCounters} buffer
     * @param staticGeneralQuads  Stream 1 {@code GeneralQuad[]} buffer
     * @param dynamicGeneralQuads Stream 2 {@code GeneralQuad[]} buffer
     * @param visBuffer           unified 64-bit {@code visBuffer}
     * @param tileTotalCounts     per-tile total counts (including micro-quad markers)
     * @param materials           {@code MaterialEntry[]} buffer
     * @param cutoutAlphaMasks    {@code CutoutAlphaMask[]} buffer
     * @param hiZImageView        previous-frame Hi-Z {@code VkImageView}
     * @param hiZSampler          Hi-Z {@code VkSampler}
     * @param blockAtlasView      block atlas {@code VkImageView}
     * @param blockAtlasSampler   block atlas {@code VkSampler}
     * @param bindlessSet1        optional Vulkan 1.2 bindless descriptor set ({@code 0L} if disabled)
     */
    public record BinAndRasterBindings(
            long uFrame,
            long sectionMetas,
            long quads,
            long sectionOrder,
            long rasterQuads,
            long quadTileRects,
            long setupCountBuf,
            long tileCounts,
            long tileOffsets,
            long tileCursors,
            long tileQuadIndices,
            long activeTileWorkList,
            long indirectArgs,
            long occludedList,
            long occludedQuads,
            long diagCounters,
            long staticGeneralQuads,
            long staticGeneralLodSidecars,
            long dynamicGeneralQuads,
            long visBuffer,
            long tileTotalCounts,
            long materials,
            long cutoutAlphaMasks,
            long hiZImageView,
            long hiZSampler,
            long blockAtlasView,
            long blockAtlasSampler,
            long bindlessSet1
    ) {
        public BinAndRasterBindings(
                long uFrame,
                long sectionMetas,
                long quads,
                long sectionOrder,
                long rasterQuads,
                long quadTileRects,
                long setupCountBuf,
                long tileCounts,
                long tileOffsets,
                long tileCursors,
                long tileQuadIndices,
                long activeTileWorkList,
                long indirectArgs,
                long occludedList,
                long occludedQuads,
                long diagCounters,
                long staticGeneralQuads,
                long dynamicGeneralQuads,
                long visBuffer,
                long tileTotalCounts,
                long materials,
                long cutoutAlphaMasks,
                long hiZImageView,
                long hiZSampler,
                long blockAtlasView,
                long blockAtlasSampler,
                long bindlessSet1
        ) {
            this(uFrame, sectionMetas, quads, sectionOrder, rasterQuads, quadTileRects, setupCountBuf,
                    tileCounts, tileOffsets, tileCursors, tileQuadIndices, activeTileWorkList,
                    indirectArgs, occludedList, occludedQuads, diagCounters,
                    staticGeneralQuads, 0L, dynamicGeneralQuads, visBuffer, tileTotalCounts,
                    materials, cutoutAlphaMasks, hiZImageView, hiZSampler,
                    blockAtlasView, blockAtlasSampler, bindlessSet1);
        }
    }

    /**
     * Timestamp query indices for the 4 passes in a bin-and-raster subgraph. Pass negative values to omit.
     *
     * @param setupStart  {@code quad_setup} start query
     * @param setupEnd    {@code quad_setup} end query
     * @param prefixStart {@code tile_prefix_sum} start query
     * @param prefixEnd   {@code tile_prefix_sum} end query
     * @param scatterStart {@code tile_scatter} start query
     * @param scatterEnd  {@code tile_scatter} end query
     * @param rasterStart {@code raster_larrabee} start query
     * @param rasterEnd   {@code raster_larrabee} end query
     */
    public record SubgraphTimestamps(
            int setupStart, int setupEnd,
            int prefixStart, int prefixEnd,
            int scatterStart, int scatterEnd,
            int rasterStart, int rasterEnd
    ) {
        /** Sentinel disabling all subgraph timestamps. */
        public static final SubgraphTimestamps NONE = new SubgraphTimestamps(-1, -1, -1, -1, -1, -1, -1, -1);
    }

    private final ComputePipelineRegistry registry;
    private final ComputePassRecorder recorder;

    /**
     * Creates a compute dispatch template backed by {@code registry} and {@code sink}.
     *
     * @param registry pipeline registry
     * @param sink     command sink
     */
    public ComputeDispatchTemplate(
            ComputePipelineRegistry registry,
            ComputePassRecorder.ComputeCommandSink sink
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.recorder = new ComputePassRecorder(Objects.requireNonNull(sink, "sink"));
    }

    /**
     * Begins recording an arbitrary {@link ComputePassId} using the active pipeline from the registry.
     *
     * @param passId target compute pass
     * @return reusable fluent {@link ComputePassRecorder}
     */
    public ComputePassRecorder pass(ComputePassId passId) {
        return recorder.begin(registry.require(passId));
    }

    /**
     * Records the complete 4-pass binning + Larrabee rasterization subgraph for either Phase 1
     * ({@code indirectQuadSetup == false}, direct dispatch of {@code activeSectionSlotCount} workgroups)
     * or Phase 2 ({@code indirectQuadSetup == true}, indirect dispatch at {@link #INDIRECT_OFFSET_PHASE2_QUAD_SETUP}).
     *
     * @param bindings               GPU buffer/image/sampler bindings
     * @param indirectQuadSetup      {@code false} for Phase 1 direct section dispatch, {@code true} for Phase 2 indirect
     * @param activeSectionSlotCount direct {@code quad_setup} workgroup count (used when {@code !indirectQuadSetup})
     * @param timestamps             timestamp query indices bracketing each pass
     */
    public void recordBinAndRasterSubgraph(
            BinAndRasterBindings bindings,
            boolean indirectQuadSetup,
            int activeSectionSlotCount,
            SubgraphTimestamps timestamps
    ) {
        recordBinAndRasterSubgraph(bindings, indirectQuadSetup, activeSectionSlotCount, 0, timestamps);
    }

    /**
     * Records the complete binning + Dual-PSO Larrabee rasterization subgraph for either Phase 1
     * ({@code indirectQuadSetup == false}, direct dispatch of {@code activeSectionSlotCount} workgroups)
     * or Phase 2 ({@code indirectQuadSetup == true}, indirect dispatch at {@link #INDIRECT_OFFSET_PHASE2_QUAD_SETUP}).
     *
     * @param bindings               GPU buffer/image/sampler bindings
     * @param indirectQuadSetup      {@code false} for Phase 1 direct section dispatch, {@code true} for Phase 2 indirect
     * @param activeSectionSlotCount direct {@code quad_setup} workgroup count (used when {@code !indirectQuadSetup})
     * @param hiZMipCount            Hi-Z mip level count used to locate {@code RASTER_LARRABEE_CUTOUT} indirect args
     * @param timestamps             timestamp query indices bracketing each pass
     */
    public void recordBinAndRasterSubgraph(
            BinAndRasterBindings bindings,
            boolean indirectQuadSetup,
            int activeSectionSlotCount,
            int hiZMipCount,
            SubgraphTimestamps timestamps
    ) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        Objects.requireNonNull(bindings, "bindings");
        Objects.requireNonNull(timestamps, "timestamps");

        // 1a. quad_setup (Stream 0 Voxel: 13 SSBO + 1 Sampler, zero bindless Set 1)
        ComputePassRecorder setup = pass(ComputePassId.QUAD_SETUP)
                .ssbo(bindings.uFrame())
                .ssbo(bindings.sectionMetas())
                .ssbo(bindings.quads())
                .ssbo(bindings.sectionOrder())
                .ssbo(bindings.rasterQuads())
                .ssbo(bindings.quadTileRects())
                .ssbo(bindings.setupCountBuf())
                .ssbo(bindings.tileCounts())
                .ssbo(bindings.occludedList())
                .ssbo(bindings.diagCounters())
                .ssbo(bindings.visBuffer())
                .ssbo(bindings.tileTotalCounts())
                .ssbo(bindings.occludedQuads())
                .sampler(bindings.hiZImageView(), bindings.hiZSampler())
                .timestamps(timestamps.setupStart(), -1)
                .barrierAfter(false);
        if (indirectQuadSetup) {
            setup.dispatchIndirect(bindings.indirectArgs(), INDIRECT_OFFSET_PHASE2_QUAD_SETUP);
        } else {
            setup.dispatch(Math.max(1, activeSectionSlotCount), 1, 1);
        }

        // 1b. quad_setup_general (Stream 1 General/Cutout: 16 SSBO + 2 Samplers + bindless Set 1, barrier-free after 1a)
        ComputePassRecorder setupGeneral = pass(ComputePassId.QUAD_SETUP_GENERAL)
                .ssbo(bindings.uFrame())
                .ssbo(bindings.sectionMetas())
                .ssbo(bindings.sectionOrder())
                .ssbo(bindings.rasterQuads())
                .ssbo(bindings.quadTileRects())
                .ssbo(bindings.setupCountBuf())
                .ssbo(bindings.tileCounts())
                .ssbo(bindings.occludedList())
                .ssbo(bindings.diagCounters())
                .ssbo(bindings.staticGeneralQuads())
                .ssbo(bindings.visBuffer())
                .ssbo(bindings.tileTotalCounts())
                .ssbo(bindings.materials())
                .ssbo(bindings.cutoutAlphaMasks())
                .ssbo(bindings.occludedQuads())
                .ssbo(bindings.staticGeneralLodSidecars())
                .sampler(bindings.hiZImageView(), bindings.hiZSampler())
                .sampler(bindings.blockAtlasView(), bindings.blockAtlasSampler())
                .bindlessSet1(bindings.bindlessSet1())
                .timestamps(-1, timestamps.setupEnd())
                .barrierAfter(true);
        if (indirectQuadSetup) {
            setupGeneral.dispatchIndirect(bindings.indirectArgs(), INDIRECT_OFFSET_PHASE2_QUAD_SETUP);
        } else {
            setupGeneral.dispatch(Math.max(1, activeSectionSlotCount), 1, 1);
        }

        // 2. tile_prefix_sum (11 SSBO, 2 workgroups: Bin 0 + Bin 1, or indirect slot [5 + hiZMipCount] in Phase 2)
        ComputePassRecorder prefixSum = pass(ComputePassId.TILE_PREFIX_SUM)
                .ssbo(bindings.uFrame())
                .ssbo(bindings.tileCounts())
                .ssbo(bindings.tileOffsets())
                .ssbo(bindings.tileCursors())
                .ssbo(bindings.activeTileWorkList())
                .ssbo(bindings.indirectArgs())
                .ssbo(bindings.diagCounters())
                .ssbo(bindings.setupCountBuf())
                .ssbo(bindings.occludedList())
                .ssbo(bindings.tileTotalCounts())
                .ssbo(bindings.occludedQuads())
                .timestamps(timestamps.prefixStart(), timestamps.prefixEnd())
                .barrierAfter(true);
        if (indirectQuadSetup) {
            prefixSum.dispatchIndirect(bindings.indirectArgs(), (5L + hiZMipCount) * INDIRECT_SLOT_STRIDE_BYTES);
        } else {
            prefixSum.dispatch(2, 1, 1);
        }

        // 3. tile_scatter (5 SSBO, indirect slot [2])
        pass(ComputePassId.TILE_SCATTER)
                .ssbo(bindings.uFrame())
                .ssbo(bindings.quadTileRects())
                .ssbo(bindings.setupCountBuf())
                .ssbo(bindings.tileCursors())
                .ssbo(bindings.tileQuadIndices())
                .timestamps(timestamps.scatterStart(), timestamps.scatterEnd())
                .barrierAfter(true)
                .dispatchIndirect(bindings.indirectArgs(), INDIRECT_OFFSET_TILE_SCATTER);

        // 4a. raster_larrabee (8 SSBO, Opaque-only, indirect slot [0])
        pass(ComputePassId.RASTER_LARRABEE)
                .ssbo(bindings.uFrame())
                .ssbo(bindings.rasterQuads())
                .ssbo(bindings.tileOffsets())
                .ssbo(bindings.tileCounts())
                .ssbo(bindings.tileQuadIndices())
                .ssbo(bindings.activeTileWorkList())
                .ssbo(bindings.visBuffer())
                .ssbo(bindings.diagCounters())
                .timestamps(timestamps.rasterStart(), -1)
                .barrierAfter(false)
                .dispatchIndirect(bindings.indirectArgs(), INDIRECT_OFFSET_RASTER_LARRABEE);

        // 4b. raster_larrabee_cutout (13 SSBO + 1 Sampler + bindless Set 1, indirect slot [4 + hiZMipCount])
        long cutoutIndirectOffset = (4L + hiZMipCount) * INDIRECT_SLOT_STRIDE_BYTES;
        pass(ComputePassId.RASTER_LARRABEE_CUTOUT)
                .ssbo(bindings.uFrame())
                .ssbo(bindings.rasterQuads())
                .ssbo(bindings.tileOffsets())
                .ssbo(bindings.tileCounts())
                .ssbo(bindings.tileQuadIndices())
                .ssbo(bindings.activeTileWorkList())
                .ssbo(bindings.visBuffer())
                .ssbo(bindings.diagCounters())
                .ssbo(bindings.sectionMetas())
                .ssbo(bindings.staticGeneralQuads())
                .ssbo(bindings.dynamicGeneralQuads())
                .ssbo(bindings.materials())
                .ssbo(bindings.cutoutAlphaMasks())
                .sampler(bindings.blockAtlasView(), bindings.blockAtlasSampler())
                .bindlessSet1(bindings.bindlessSet1())
                .timestamps(-1, timestamps.rasterEnd())
                .barrierAfter(true)
                .dispatchIndirect(bindings.indirectArgs(), cutoutIndirectOffset);
    }
}
