package dev.voxelc.adapter.registry;

import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;

/**
 * Immutable flat rendering capability descriptor for a {@code BlockState}, replacing scattered
 * block-type {@code if} chains across extraction and material resolution.
 *
 * @param streamRoute target VoxelC geometry stream
 * @param renderLayer {@link GeneralQuadLayout#LAYER_OPAQUE}, {@code LAYER_CUTOUT}, or {@code
 *     LAYER_TRANSLUCENT}
 * @param tintChannel per-biome tint channel classification
 * @param emissive whether the block emits light ({@code getLightEmission() > 0})
 * @param castsAo whether the block casts ambient occlusion onto neighboring faces
 * @param lightPermeable whether sky/block light passes through the block
 * @param hasRandomOffset whether the block uses per-coordinate random model offsets (flowers/grass)
 * @param cutoutLodTagOverride optional explicit {@code cutoutLodTag} override ({@code -1 = auto},
 *     {@code 0..7})
 */
public record BlockRenderProfile(
        StreamRoute streamRoute,
        int renderLayer,
        TintChannel tintChannel,
        boolean emissive,
        boolean castsAo,
        boolean lightPermeable,
        boolean hasRandomOffset,
        int cutoutLodTagOverride) {

    /**
     * Creates a profile with automatic physical Cutout LOD classification ({@code
     * cutoutLodTagOverride = -1}).
     */
    public BlockRenderProfile(
            StreamRoute streamRoute,
            int renderLayer,
            TintChannel tintChannel,
            boolean emissive,
            boolean castsAo,
            boolean lightPermeable,
            boolean hasRandomOffset) {
        this(
                streamRoute,
                renderLayer,
                tintChannel,
                emissive,
                castsAo,
                lightPermeable,
                hasRandomOffset,
                -1);
    }

    /** Canonical air profile. */
    public static final BlockRenderProfile AIR =
            new BlockRenderProfile(
                    StreamRoute.AIR,
                    GeneralQuadLayout.LAYER_OPAQUE,
                    TintChannel.NONE,
                    false,
                    false,
                    true,
                    false,
                    -1);

    /** Geometry stream routing bucket. */
    public enum StreamRoute {
        AIR,
        STREAM0_SOLID,
        STREAM1_STATIC_MODEL,
        FLUID_WATER,
        FLUID_LAVA,
        BLOCK_ENTITY
    }

    /** Biome tint channel classification. */
    public enum TintChannel {
        NONE,
        GRASS,
        GRASS_SIDE_OVERLAY,
        FOLIAGE,
        WATER
    }

    /** Returns the GPU {@code MaterialEntry.tintType} for {@code dir}. */
    public int tintTypeForDirection(QuadDirection dir) {
        return switch (tintChannel) {
            case NONE, WATER -> MaterialEntryLayout.TINT_NONE;
            case GRASS -> MaterialEntryLayout.TINT_GRASS;
            case FOLIAGE -> MaterialEntryLayout.TINT_FOLIAGE;
            case GRASS_SIDE_OVERLAY -> {
                if (dir == QuadDirection.UP) {
                    yield MaterialEntryLayout.TINT_GRASS;
                }
                if (dir == QuadDirection.DOWN) {
                    yield MaterialEntryLayout.TINT_NONE;
                }
                yield MaterialEntryLayout.TINT_GRASS_SIDE;
            }
        };
    }

    /** Returns whether {@code dir} requires biome palette tinting. */
    public boolean isTintedFace(QuadDirection dir) {
        return tintTypeForDirection(dir) != MaterialEntryLayout.TINT_NONE;
    }

    /** Returns whether this profile uses the foliage colormap rather than the grass colormap. */
    public boolean isFoliageTint() {
        return tintChannel == TintChannel.FOLIAGE;
    }
}
