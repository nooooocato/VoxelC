package dev.voxelc.core.visibility;

/**
 * Immutable orthogonal render-debug filter governing per-cascade {@code LOD 0..4} visibility,
 * {@code LOD 1} {@code fine1m} vs {@code 2m} sub-mode selection, and CPU-side {@code Stream 0} /
 * {@code Stream 1} pass gating.
 *
 * <p>When {@link #isAll()} is {@code true} ({@link #ALL}), both {@link SectionVisibilityTraverser}
 * and {@code FramePassActivation} take a zero-overhead fast path with {@code 0 B} heap allocation.
 *
 * @param lodMask5 5-bit bitmask enabling {@code LOD 0..4} (bit {@code i} -> {@code LOD i})
 * @param allowLod1Fine1m whether {@code LOD 1} sections flagged {@code fine1m} ({@code 1m}) render
 * @param allowLod1Coarse2m whether {@code LOD 1} coarse ({@code 2m}) sections render
 * @param allowStream0Voxel whether Stream 0 greedy voxel passes ({@code QUAD_SETUP}, {@code
 *     BLIT_VOXEL}) execute
 * @param allowStream1General whether Stream 1 static general passes ({@code QUAD_SETUP_GENERAL},
 *     {@code RASTER_MICRO_CUTOUT}, static {@code BLIT_GENERAL}) execute
 */
public record RenderDebugFilter(
        int lodMask5,
        boolean allowLod1Fine1m,
        boolean allowLod1Coarse2m,
        boolean allowStream0Voxel,
        boolean allowStream1General) {

    /** Bitmask enabling all five cascades ({@code LOD 0..4}). */
    public static final int ALL_LOD_MASK = 0x1F;

    /** Bitmask enabling strictly {@code LOD 0} ({@code F10} diffCompare). */
    public static final int ONLY_LOD0_MASK = 0x01;

    /** Default unconstrained filter (zero-overhead fast path). */
    public static final RenderDebugFilter ALL =
            new RenderDebugFilter(ALL_LOD_MASK, true, true, true, true);

    /** Filter isolating {@code LOD 0} only (used by {@code F10} {@code diffCompare} mode). */
    public static final RenderDebugFilter ONLY_LOD0 =
            new RenderDebugFilter(ONLY_LOD0_MASK, true, true, true, true);

    public RenderDebugFilter {
        lodMask5 = lodMask5 & ALL_LOD_MASK;
    }

    /** Returns {@code true} if no cascade, sub-mode, or stream is filtered out. */
    public boolean isAll() {
        return this == ALL
                || (lodMask5 == ALL_LOD_MASK
                        && allowLod1Fine1m
                        && allowLod1Coarse2m
                        && allowStream0Voxel
                        && allowStream1General);
    }

    /** Returns {@code true} if {@code lod ∈ [0..4]} is enabled in {@link #lodMask5}. */
    public boolean allowsLod(int lod) {
        return lod >= 0 && lod <= 4 && (lodMask5 & (1 << lod)) != 0;
    }

    /**
     * Evaluates whether a resident section with {@code lod} and {@code fine1m} should be emitted
     * during visibility traversal.
     */
    public boolean allowsSection(int lod, boolean fine1m) {
        if (isAll()) {
            return true;
        }
        if (!allowsLod(lod)) {
            return false;
        }
        if (lod == 1) {
            return fine1m ? allowLod1Fine1m : allowLod1Coarse2m;
        }
        return true;
    }

    /** Maps {@code F10} {@code diffCompare} onto {@link #ONLY_LOD0} or {@link #ALL}. */
    public static RenderDebugFilter forDiffCompare(boolean diffCompare) {
        return diffCompare ? ONLY_LOD0 : ALL;
    }

    /** Returns a filter enabling only {@code lod ∈ [0..4]}. */
    public static RenderDebugFilter onlyLod(int lod) {
        int clamped = Math.clamp(lod, 0, 4);
        return new RenderDebugFilter(1 << clamped, true, true, true, true);
    }

    /** Returns a filter enabling only {@code lodA} and {@code lodB} ({@code ∈ [0..4]}). */
    public static RenderDebugFilter pairwiseLod(int lodA, int lodB) {
        int a = Math.clamp(lodA, 0, 4);
        int b = Math.clamp(lodB, 0, 4);
        return new RenderDebugFilter((1 << a) | (1 << b), true, true, true, true);
    }

    /** Returns a filter with explicit 5-bit {@code lodMask5} and all sub-modes/streams enabled. */
    public static RenderDebugFilter ofMask(int lodMask5) {
        return (lodMask5 & ALL_LOD_MASK) == ALL_LOD_MASK
                ? ALL
                : new RenderDebugFilter(lodMask5, true, true, true, true);
    }

    /** Returns a copy with updated 5-bit {@code lodMask5}. */
    public RenderDebugFilter withLodMask5(int nextLodMask5) {
        return new RenderDebugFilter(
                nextLodMask5,
                allowLod1Fine1m,
                allowLod1Coarse2m,
                allowStream0Voxel,
                allowStream1General);
    }

    /** Returns a copy with updated {@code LOD 1} {@code fine1m}/{@code 2m} sub-filters. */
    public RenderDebugFilter withLod1SubFilters(boolean nextFine1m, boolean nextCoarse2m) {
        return new RenderDebugFilter(
                lodMask5, nextFine1m, nextCoarse2m, allowStream0Voxel, allowStream1General);
    }

    /** Returns a copy with updated {@code Stream 0} / {@code Stream 1} toggles. */
    public RenderDebugFilter withStreamFilters(boolean nextStream0, boolean nextStream1) {
        return new RenderDebugFilter(
                lodMask5, allowLod1Fine1m, allowLod1Coarse2m, nextStream0, nextStream1);
    }
}
