package dev.voxelc.core.rendergraph;

import dev.voxelc.core.layout.FrameUniformsLayout;
import java.util.Objects;

/** Sealed dispatch geometry specification for a compute or transfer RenderGraph pass. */
public sealed interface DispatchRule
        permits DispatchRule.FullScreen8x8,
                DispatchRule.HalfScreen8x8,
                DispatchRule.Tile32,
                DispatchRule.Indirect,
                DispatchRule.ViewportIndirect,
                DispatchRule.Custom,
                DispatchRule.HiZStageA16x16,
                DispatchRule.VisBufferClear,
                DispatchRule.HandRoiClear,
                DispatchRule.HandRoi8x8,
                DispatchRule.SectionSlots,
                DispatchRule.DynamicQuads64,
                DispatchRule.Transfer {

    /**
     * Concrete 3D workgroup count for direct dispatches.
     *
     * @param x X workgroup count
     * @param y Y workgroup count
     * @param z Z workgroup count
     */
    record WorkgroupDimensions(int x, int y, int z) {
        public WorkgroupDimensions {
            if (x <= 0 || y <= 0 || z <= 0) {
                throw new IllegalArgumentException(
                        "Workgroup dimensions must be positive, got ("
                                + x
                                + ", "
                                + y
                                + ", "
                                + z
                                + ")");
            }
        }
    }

    /** Full-resolution 8x8 compute dispatch: {@code (ceil(width / 8), ceil(height / 8), 1)}. */
    record FullScreen8x8() implements DispatchRule {
        /** Shared singleton instance. */
        public static final FullScreen8x8 INSTANCE = new FullScreen8x8();

        /** Resolves workgroup dimensions for the given viewport size. */
        public WorkgroupDimensions resolve(int width, int height) {
            requirePositiveViewport(width, height);
            return new WorkgroupDimensions(ceilDiv(width, 8), ceilDiv(height, 8), 1);
        }
    }

    /** Half-resolution 8x8 compute dispatch. */
    record HalfScreen8x8() implements DispatchRule {
        /** Shared singleton instance. */
        public static final HalfScreen8x8 INSTANCE = new HalfScreen8x8();

        /** Resolves workgroup dimensions for the given viewport size. */
        public WorkgroupDimensions resolve(int width, int height) {
            requirePositiveViewport(width, height);
            int halfW = Math.max(1, width / 2);
            int halfH = Math.max(1, height / 2);
            return new WorkgroupDimensions(ceilDiv(halfW, 8), ceilDiv(halfH, 8), 1);
        }
    }

    /**
     * Screen-space 32x32 tile compute dispatch: {@code (ceil(width / 32), ceil(height / 32), 1)}.
     */
    record Tile32() implements DispatchRule {
        /** Shared singleton instance. */
        public static final Tile32 INSTANCE = new Tile32();

        /** Resolves workgroup dimensions for the given viewport size. */
        public WorkgroupDimensions resolve(int width, int height) {
            requirePositiveViewport(width, height);
            return new WorkgroupDimensions(
                    FrameUniformsLayout.tileCount(width), FrameUniformsLayout.tileCount(height), 1);
        }
    }

    /**
     * Indirect compute dispatch at a fixed 16B-aligned slot index in {@code indirectArgs}.
     *
     * @param indirectSlotIndex slot index into {@code indirectArgs} ({@code >= 0})
     */
    record Indirect(int indirectSlotIndex) implements DispatchRule {
        public Indirect {
            if (indirectSlotIndex < 0) {
                throw new IllegalArgumentException(
                        "indirectSlotIndex must be >= 0, got " + indirectSlotIndex);
            }
        }

        /**
         * @return byte offset {@code indirectSlotIndex * 16L} into {@code indirectArgs}.
         */
        public long byteOffset() {
            return indirectSlotIndex * 16L;
        }
    }

    /**
     * Indirect compute dispatch whose {@code indirectArgs} slot offset depends on {@code
     * hiZMipCount}.
     *
     * @param kind viewport-dependent indirect slot kind
     */
    record ViewportIndirect(Kind kind) implements DispatchRule {
        public enum Kind {
            /** Cutout raster indirect slot at {@code (4L + hiZMipCount) * 16L}. */
            RASTER_LARRABEE_CUTOUT,
            /** Phase-2 tile prefix-sum indirect slot at {@code (5L + hiZMipCount) * 16L}. */
            PHASE2_TILE_PREFIX_SUM,
            /** Indirect 8x8 voxel blit slot at {@code (6L + hiZMipCount) * 16L}. */
            BLIT_VOXEL,
            /** Indirect 8x8 general blit slot at {@code (7L + hiZMipCount) * 16L}. */
            BLIT_GENERAL,
            /** Indirect micro-cutout scatter slot at {@code (8L + hiZMipCount) * 16L}. */
            RASTER_MICRO_CUTOUT
        }

        public ViewportIndirect {
            Objects.requireNonNull(kind, "kind");
        }

        /** Resolves the byte offset in {@code indirectArgs} for {@code hiZMipCount}. */
        public long byteOffset(int hiZMipCount) {
            return switch (kind) {
                case RASTER_LARRABEE_CUTOUT -> indirectRasterLarrabeeCutoutOffset(hiZMipCount);
                case PHASE2_TILE_PREFIX_SUM -> indirectPhase2PrefixSumOffset(hiZMipCount);
                case BLIT_VOXEL -> indirectBlitVoxelOffset(hiZMipCount);
                case BLIT_GENERAL -> indirectBlitGeneralOffset(hiZMipCount);
                case RASTER_MICRO_CUTOUT -> indirectRasterMicroCutoutOffset(hiZMipCount);
            };
        }
    }

    /**
     * Explicit fixed 3D workgroup dispatch.
     *
     * @param x X workgroup count ({@code > 0})
     * @param y Y workgroup count ({@code > 0})
     * @param z Z workgroup count ({@code > 0})
     */
    record Custom(int x, int y, int z) implements DispatchRule {
        public Custom {
            if (x <= 0 || y <= 0 || z <= 0) {
                throw new IllegalArgumentException(
                        "Custom dispatch counts must be positive, got ("
                                + x
                                + ", "
                                + y
                                + ", "
                                + z
                                + ")");
            }
        }

        /**
         * @return fixed workgroup dimensions.
         */
        public WorkgroupDimensions toDimensions() {
            return new WorkgroupDimensions(x, y, z);
        }
    }

    /**
     * Two-stage merged SPD Hi-Z Stage A direct 16x16 dispatch ({@code ceil(w/16) x ceil(h/16) x
     * 1}).
     */
    record HiZStageA16x16() implements DispatchRule {
        public static final HiZStageA16x16 INSTANCE = new HiZStageA16x16();

        /** Resolves Stage A 16x16 workgroup dimensions for the given viewport size. */
        public WorkgroupDimensions resolve(int width, int height) {
            requirePositiveViewport(width, height);
            return new WorkgroupDimensions(ceilDiv(width, 16), ceilDiv(height, 16), 1);
        }
    }

    /**
     * Visibility-buffer clear dispatch covering {@code totalTiles * 1024} (SSBO) or {@code w * h}
     * (image).
     */
    record VisBufferClear(boolean usesStorageImage) implements DispatchRule {
        /** Resolves workgroup dimensions for clearing the visibility buffer. */
        public WorkgroupDimensions resolve(int width, int height) {
            requirePositiveViewport(width, height);
            return new WorkgroupDimensions(
                    clearDispatchGroups(width, height, usesStorageImage), 1, 1);
        }
    }

    /** ROI-scoped First-Person Hand visibility-buffer clear dispatch ({@code localX = 64}). */
    record HandRoiClear() implements DispatchRule {
        public static final HandRoiClear INSTANCE = new HandRoiClear();

        public int resolveX(HandTileRoi roi, int totalTiles) {
            return roi.clearWorkgroups(totalTiles);
        }
    }

    /**
     * ROI-scoped First-Person Hand 8x8 compute dispatch ({@code tileWidth * 4 x tileHeight * 4 x
     * 1}).
     */
    record HandRoi8x8() implements DispatchRule {
        public static final HandRoi8x8 INSTANCE = new HandRoi8x8();
    }

    /**
     * Direct dispatch with X workgroup count equal to active section slots ({@code max(1,
     * activeSectionSlots)}).
     */
    record SectionSlots() implements DispatchRule {
        public static final SectionSlots INSTANCE = new SectionSlots();

        public int resolveX(int activeSectionSlots) {
            return Math.max(1, activeSectionSlots);
        }

        public WorkgroupDimensions resolve(int activeSectionSlots) {
            return new WorkgroupDimensions(resolveX(activeSectionSlots), 1, 1);
        }
    }

    /**
     * Direct 64-wide dispatch over dynamic quads ({@code max(1, ceilDiv(dynamicQuadCount, 64))}).
     */
    record DynamicQuads64() implements DispatchRule {
        public static final DynamicQuads64 INSTANCE = new DynamicQuads64();

        public int resolveX(int dynamicQuadCount) {
            return Math.max(1, ceilDiv(dynamicQuadCount, 64));
        }

        public WorkgroupDimensions resolve(int dynamicQuadCount) {
            return new WorkgroupDimensions(resolveX(dynamicQuadCount), 1, 1);
        }
    }

    /** GPU transfer / fill / update / hardware fast-clear pass (no compute shader dispatch). */
    record Transfer() implements DispatchRule {
        public static final Transfer INSTANCE = new Transfer();
    }

    /** Computes the workgroup count for {@code clearMain} ({@code localX = 64}). */
    static int clearDispatchGroups(int width, int height, boolean usesStorageImage) {
        long count =
                usesStorageImage
                        ? (long) width * height
                        : (long) FrameUniformsLayout.tileCount(width)
                                * FrameUniformsLayout.tileCount(height)
                                * 1024L;
        return Math.max(1, (int) ((count + 63L) / 64L));
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for {@code RASTER_LARRABEE_CUTOUT}.
     */
    static long indirectRasterLarrabeeCutoutOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (4L + hiZMipCount) * 16L;
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for Phase-2 indirect {@code
     * TILE_PREFIX_SUM}.
     */
    static long indirectPhase2PrefixSumOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (5L + hiZMipCount) * 16L;
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for indirect 8x8 {@code
     * BLIT_VOXEL}.
     */
    static long indirectBlitVoxelOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (6L + hiZMipCount) * 16L;
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for indirect 8x8 {@code
     * BLIT_GENERAL}.
     */
    static long indirectBlitGeneralOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (7L + hiZMipCount) * 16L;
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for indirect {@code
     * RASTER_MICRO_CUTOUT}.
     */
    static long indirectRasterMicroCutoutOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (8L + hiZMipCount) * 16L;
    }

    private static void requirePositiveViewport(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Viewport dimensions must be positive, got " + width + "x" + height);
        }
    }

    private static int ceilDiv(int value, int divisor) {
        return (value + divisor - 1) / divisor;
    }
}
