package dev.voxelc.core.rendergraph;

import dev.voxelc.core.layout.FrameUniformsLayout;

/**
 * Sealed dispatch geometry specification for a compute or graphics RenderGraph pass.
 */
public sealed interface DispatchRule permits
        DispatchRule.FullScreen8x8,
        DispatchRule.HalfScreen8x8,
        DispatchRule.Tile32,
        DispatchRule.Indirect,
        DispatchRule.Custom {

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
                        "Workgroup dimensions must be positive, got (" + x + ", " + y + ", " + z + ")"
                );
            }
        }
    }

    /**
     * Full-resolution 8x8 compute dispatch: {@code (ceil(width / 8), ceil(height / 8), 1)}.
     */
    record FullScreen8x8() implements DispatchRule {
        /** Shared singleton instance. */
        public static final FullScreen8x8 INSTANCE = new FullScreen8x8();

        /**
         * Resolves workgroup dimensions for the given viewport size.
         *
         * @param width  viewport width in pixels ({@code > 0})
         * @param height viewport height in pixels ({@code > 0})
         * @return resolved workgroup dimensions
         */
        public WorkgroupDimensions resolve(int width, int height) {
            requirePositiveViewport(width, height);
            return new WorkgroupDimensions(ceilDiv(width, 8), ceilDiv(height, 8), 1);
        }
    }

    /**
     * Half-resolution 8x8 compute dispatch: {@code (ceil(max(1, width / 2) / 8), ceil(max(1, height / 2) / 8), 1)}.
     */
    record HalfScreen8x8() implements DispatchRule {
        /** Shared singleton instance. */
        public static final HalfScreen8x8 INSTANCE = new HalfScreen8x8();

        /**
         * Resolves workgroup dimensions for the given viewport size.
         *
         * @param width  viewport width in pixels ({@code > 0})
         * @param height viewport height in pixels ({@code > 0})
         * @return resolved workgroup dimensions
         */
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

        /**
         * Resolves workgroup dimensions for the given viewport size.
         *
         * @param width  viewport width in pixels ({@code > 0})
         * @param height viewport height in pixels ({@code > 0})
         * @return resolved workgroup dimensions
         */
        public WorkgroupDimensions resolve(int width, int height) {
            requirePositiveViewport(width, height);
            return new WorkgroupDimensions(
                    FrameUniformsLayout.tileCount(width),
                    FrameUniformsLayout.tileCount(height),
                    1
            );
        }
    }

    /**
     * Indirect compute dispatch whose workgroup counts are supplied by an indirect argument buffer on the GPU.
     *
     * @param indirectSlotIndex slot index into {@code IndirectDispatchArgs} ({@code >= 0})
     */
    record Indirect(int indirectSlotIndex) implements DispatchRule {
        public Indirect {
            if (indirectSlotIndex < 0) {
                throw new IllegalArgumentException("indirectSlotIndex must be >= 0, got " + indirectSlotIndex);
            }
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
                        "Custom dispatch counts must be positive, got (" + x + ", " + y + ", " + z + ")"
                );
            }
        }

        /**
         * Returns the fixed workgroup dimensions.
         *
         * @return workgroup dimensions
         */
        public WorkgroupDimensions toDimensions() {
            return new WorkgroupDimensions(x, y, z);
        }
    }

    private static void requirePositiveViewport(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Viewport dimensions must be positive, got " + width + "x" + height
            );
        }
    }

    private static int ceilDiv(int value, int divisor) {
        return (value + divisor - 1) / divisor;
    }
}
