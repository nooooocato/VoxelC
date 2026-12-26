package dev.voxelc.schema.world;

import dev.voxelc.schema.layout.QuadDirection;
import java.util.Arrays;

/**
 * Immutable flat primitive SoA descriptor table indexed by dense {@code int blockStateId} (FR-2 /
 * U3.1 FR-1).
 *
 * <p>Compiled once on resource reload to carry 64-bit {@code flags64}, 6-cardinal {@code faceMat6}
 * and {@code faceTintMask6}, wait-free {@code 4x4x4} sub-voxel occupancy {@code modelMask4x4x4},
 * full 4-bit {@code lightEmission} ({@code 0..15}), optical flora/overlay/BE/glass/portal proxies,
 * and the O(1) {@link BlockStateFlagBit#REQUIRES_FRAPI_EMIT} gate with zero per-voxel object
 * chasing.
 */
public final class BlockStateDescriptorTable {

    /** Empty immutable table returned before the first resource-pack bake. */
    public static final BlockStateDescriptorTable EMPTY = new Builder(0).build();

    private static final int BAKED_CONN_MASK_PRESENT = 0x40;

    private final int size;
    private final long[] flags64;
    private final byte[] lightEmission;
    private final byte[] lodProfileId;
    private final byte[] opaqueRatioU8;
    private final short[] faceMat6;
    private final byte[] faceTintMask6;
    private final int[] overlayMaterialId;
    private final int[] proxyArgb;
    private final byte[] floraHeightAndRough;
    private final long[] modelMask4x4x4;
    private final byte[] connectionMask6;

    private BlockStateDescriptorTable(
            int size,
            long[] flags64,
            byte[] lightEmission,
            byte[] lodProfileId,
            byte[] opaqueRatioU8,
            short[] faceMat6,
            byte[] faceTintMask6,
            int[] overlayMaterialId,
            int[] proxyArgb,
            byte[] floraHeightAndRough,
            long[] modelMask4x4x4,
            byte[] connectionMask6) {
        this.size = size;
        this.flags64 = flags64;
        this.lightEmission = lightEmission;
        this.lodProfileId = lodProfileId;
        this.opaqueRatioU8 = opaqueRatioU8;
        this.faceMat6 = faceMat6;
        this.faceTintMask6 = faceTintMask6;
        this.overlayMaterialId = overlayMaterialId;
        this.proxyArgb = proxyArgb;
        this.floraHeightAndRough = floraHeightAndRough;
        this.modelMask4x4x4 = modelMask4x4x4;
        this.connectionMask6 = connectionMask6;
    }

    /**
     * @return number of dense {@code blockStateId} entries in this table.
     */
    public int size() {
        return size;
    }

    /**
     * @return 64-bit packed {@link BlockStateFlagBit} bitmask for {@code stateId}, or {@code 0L} if
     *     out of range.
     */
    public long flags(int stateId) {
        return (stateId >= 0 && stateId < size) ? flags64[stateId] : 0L;
    }

    /**
     * @return 64-bit packed {@link BlockStateFlagBit} bitmask for {@code stateId}, or {@code 0L} if
     *     out of range.
     */
    public long flags64(int stateId) {
        return flags(stateId);
    }

    /**
     * @return {@code true} when {@code bit} is set on {@code stateId}.
     */
    public boolean hasFlag(int stateId, BlockStateFlagBit bit) {
        return (flags(stateId) & bit.mask()) != 0L;
    }

    /**
     * @return {@link DecoArchetype} packed inside {@code flags64[63:36]} for {@code stateId}.
     */
    public DecoArchetype decoArchetype(int stateId) {
        return DecoArchetype.fromFlags(flags(stateId));
    }

    /**
     * @return canonical 6-bit cardinal connection mask ({@code N=1, S=2, E=4, W=8}) baked for
     *     {@code stateId}.
     */
    public int connectionMask(int stateId) {
        return (stateId >= 0 && stateId < size) ? (connectionMask6[stateId] & 0x3F) : 0;
    }

    /**
     * @return {@code true} when {@code stateId} carries an explicit property-baked connection mask.
     */
    public boolean hasBakedConnectionMask(int stateId) {
        return stateId >= 0
                && stateId < size
                && (connectionMask6[stateId] & BAKED_CONN_MASK_PRESENT) != 0;
    }

    /** O(1) reload-baked gate for P3.5 FRAPI / Continuity CTM custom model emission. */
    public boolean requiresFrapiEmit(int stateId) {
        return (flags(stateId) & BlockStateFlagBit.REQUIRES_FRAPI_EMIT.mask()) != 0L;
    }

    /**
     * @return full 4-bit block light emission in {@code [0, 15]}.
     */
    public int lightEmission(int stateId) {
        return (stateId >= 0 && stateId < size) ? (lightEmission[stateId] & 0xF) : 0;
    }

    /**
     * @return 4-bit Micro-LOD profile ID in {@code [0, 15]}.
     */
    public int lodProfileId(int stateId) {
        return (stateId >= 0 && stateId < size) ? (lodProfileId[stateId] & 0xF) : 0;
    }

    /**
     * @return sprite opaque pixel ratio in {@code [0.0, 1.0]} fused from {@code MacroMaskRegistry}.
     */
    public float opaqueRatio(int stateId) {
        return (stateId >= 0 && stateId < size)
                ? ((opaqueRatioU8[stateId] & 0xFF) * (1.0f / 255.0f))
                : 0.0f;
    }

    /**
     * @return unsigned 16-bit Stream-0 {@code MaterialTable} ID for {@code (stateId, dir in
     *     [0..5])}.
     */
    public int faceMat(int stateId, int dir) {
        if (stateId < 0 || stateId >= size || dir < 0 || dir >= 6) {
            return 0;
        }
        return faceMat6[stateId * 6 + dir] & 0xFFFF;
    }

    /**
     * @return unsigned 16-bit Stream-0 {@code MaterialTable} ID for {@code (stateId, dir)}.
     */
    public int faceMat(int stateId, QuadDirection dir) {
        return dir != null ? faceMat(stateId, dir.dir()) : 0;
    }

    /**
     * @return 6-bit cardinal biome-tint mask ({@code bit d = QuadDirection.dir()}) for {@code
     *     stateId}.
     */
    public int faceTintMask6(int stateId) {
        return (stateId >= 0 && stateId < size) ? (faceTintMask6[stateId] & 0x3F) : 0;
    }

    /**
     * @return {@code true} when cardinal face {@code dir in [0..5]} is biome-tinted.
     */
    public boolean isFaceTinted(int stateId, int dir) {
        return dir >= 0 && dir < 6 && (faceTintMask6(stateId) & (1 << dir)) != 0;
    }

    /**
     * @return {@code true} when cardinal face {@code dir} is biome-tinted.
     */
    public boolean isFaceTinted(int stateId, QuadDirection dir) {
        return dir != null && isFaceTinted(stateId, dir.dir());
    }

    /**
     * @return wait-free 64-bit {@code 4x4x4} sub-voxel occupancy mask ({@code bit = (qy << 4) | (qz
     *     << 2) | qx}).
     */
    public long modelMask4x4x4(int stateId) {
        return (stateId >= 0 && stateId < size) ? modelMask4x4x4[stateId] : 0L;
    }

    /**
     * @return X-axis projected silhouette ratio in {@code [0.0, 1.0]} derived from {@code
     *     modelMask4x4x4}.
     */
    public float modelAlphaX(int stateId) {
        return alphaX(modelMask4x4x4(stateId));
    }

    /**
     * @return Y-axis projected footprint ratio in {@code [0.0, 1.0]} derived from {@code
     *     modelMask4x4x4}.
     */
    public float modelAlphaY(int stateId) {
        return alphaY(modelMask4x4x4(stateId));
    }

    /**
     * @return Z-axis projected silhouette ratio in {@code [0.0, 1.0]} derived from {@code
     *     modelMask4x4x4}.
     */
    public float modelAlphaZ(int stateId) {
        return alphaZ(modelMask4x4x4(stateId));
    }

    /** Computes X-axis silhouette fraction from a 64-bit {@code 4x4x4} occupancy mask. */
    public static float alphaX(long mask) {
        long collapsed =
                (mask | (mask >>> 1) | (mask >>> 2) | (mask >>> 3)) & 0x1111_1111_1111_1111L;
        return Long.bitCount(collapsed) * (1.0f / 16.0f);
    }

    /** Computes Y-axis footprint fraction from a 64-bit {@code 4x4x4} occupancy mask. */
    public static float alphaY(long mask) {
        long collapsed = (mask | (mask >>> 16) | (mask >>> 32) | (mask >>> 48)) & 0xFFFFL;
        return Long.bitCount(collapsed) * (1.0f / 16.0f);
    }

    /** Computes Z-axis silhouette fraction from a 64-bit {@code 4x4x4} occupancy mask. */
    public static float alphaZ(long mask) {
        long collapsed =
                (mask | (mask >>> 4) | (mask >>> 8) | (mask >>> 12)) & 0x000F_000F_000F_000FL;
        return Long.bitCount(collapsed) * (1.0f / 16.0f);
    }

    /**
     * @return Stream 0 {@code MaterialTable} ID used for {@code LOD 1..5} macro-voxel top/default
     *     proxies.
     */
    public int lodProxyMaterialId(int stateId) {
        return faceMat(stateId, QuadDirection.UP);
    }

    /**
     * @return Stream 0 {@code MaterialTable} ID used for {@code LOD 1..5} horizontal side faces
     *     (e.g. log bark, grass side).
     */
    public int sideProxyMaterialId(int stateId) {
        return faceMat(stateId, QuadDirection.EAST);
    }

    /**
     * @return dual-layer overlay material ID (e.g. grass-side biome overlay).
     */
    public int overlayMaterialId(int stateId) {
        return (stateId >= 0 && stateId < size) ? overlayMaterialId[stateId] : 0;
    }

    /**
     * @return packed {@code ARGB8} proxy color ({@code A} = top coverage / opacity, {@code RGB} =
     *     optical albedo).
     */
    public int proxyArgb(int stateId) {
        return (stateId >= 0 && stateId < size) ? proxyArgb[stateId] : 0;
    }

    /**
     * @return top-surface optical coverage in {@code [0.0, 1.0]} decoded from {@code
     *     proxyArgb[31:24]}.
     */
    public float floraTopCoverage(int stateId) {
        return ((proxyArgb(stateId) >>> 24) & 0xFF) * (1.0f / 255.0f);
    }

    /**
     * @return quantized average flora/overlay height in blocks ({@code [0.0, 1.0]}).
     */
    public float floraAvgHeightBlocks(int stateId) {
        if (stateId < 0 || stateId >= size) {
            return 0.0f;
        }
        return (floraHeightAndRough[stateId] & 0xF) * (1.0f / 15.0f);
    }

    /**
     * @return quantized surface optical roughness in {@code [0.0, 1.0]}.
     */
    public float floraRoughness(int stateId) {
        if (stateId < 0 || stateId >= size) {
            return 0.0f;
        }
        return ((floraHeightAndRough[stateId] >>> 4) & 0xF) * (1.0f / 15.0f);
    }

    /**
     * Mutable reload-time builder producing an immutable flat SoA {@link
     * BlockStateDescriptorTable}.
     */
    public static final class Builder {
        private int size;
        private long[] flags64;
        private byte[] lightEmission;
        private byte[] lodProfileId;
        private byte[] opaqueRatioU8;
        private short[] faceMat6;
        private byte[] faceTintMask6;
        private int[] overlayMaterialId;
        private int[] proxyArgb;
        private byte[] floraHeightAndRough;
        private long[] modelMask4x4x4;
        private byte[] connectionMask6;

        public Builder(int initialCapacity) {
            int cap = Math.max(0, initialCapacity);
            this.flags64 = new long[cap];
            this.lightEmission = new byte[cap];
            this.lodProfileId = new byte[cap];
            this.opaqueRatioU8 = new byte[cap];
            this.faceMat6 = new short[cap * 6];
            this.faceTintMask6 = new byte[cap];
            this.overlayMaterialId = new int[cap];
            this.proxyArgb = new int[cap];
            this.floraHeightAndRough = new byte[cap];
            this.modelMask4x4x4 = new long[cap];
            this.connectionMask6 = new byte[cap];
        }

        public Builder set(
                int stateId,
                long flagBits,
                int emission4,
                int profileId4,
                float opaqueRatio,
                int proxyMatId,
                int overlayMatId,
                int argb,
                float avgHeightBlocks,
                float roughness) {
            return set(
                    stateId,
                    flagBits,
                    emission4,
                    profileId4,
                    opaqueRatio,
                    proxyMatId,
                    proxyMatId,
                    overlayMatId,
                    argb,
                    avgHeightBlocks,
                    roughness);
        }

        public Builder set(
                int stateId,
                long flagBits,
                int emission4,
                int profileId4,
                float opaqueRatio,
                int proxyMatId,
                int sideProxyMatId,
                int overlayMatId,
                int argb,
                float avgHeightBlocks,
                float roughness) {
            int top = proxyMatId & 0xFFFF;
            int side = sideProxyMatId & 0xFFFF;
            int[] mats6 = new int[] {side, side, top, top, side, side};
            int tint6 =
                    BlockStateFlagBit.BIOME_TINTED.isSet(flagBits)
                            ? (BlockStateFlagBit.GRASS_SIDE_OVERLAY.isSet(flagBits)
                                    ? (1 << QuadDirection.UP.dir())
                                    : 0x3F)
                            : 0;
            long mask = BlockStateFlagBit.AIR.isSet(flagBits) ? 0L : -1L;
            return set(
                    stateId,
                    flagBits,
                    emission4,
                    profileId4,
                    opaqueRatio,
                    mats6,
                    tint6,
                    overlayMatId,
                    argb,
                    avgHeightBlocks,
                    roughness,
                    mask);
        }

        public Builder set(
                int stateId,
                long flagBits,
                int emission4,
                int profileId4,
                float opaqueRatio,
                int[] faceMats6,
                int tintMask6,
                int overlayMatId,
                int argb,
                float avgHeightBlocks,
                float roughness,
                long modelMask) {
            if (stateId < 0) {
                throw new IllegalArgumentException("stateId must be >= 0, got " + stateId);
            }
            ensureCapacity(stateId + 1);
            if (stateId >= size) {
                size = stateId + 1;
            }
            flags64[stateId] = flagBits;
            lightEmission[stateId] = (byte) Math.clamp(emission4, 0, 15);
            lodProfileId[stateId] = (byte) Math.clamp(profileId4, 0, 15);
            opaqueRatioU8[stateId] = (byte) Math.clamp(Math.round(opaqueRatio * 255.0f), 0, 255);
            int base = stateId * 6;
            for (int d = 0; d < 6; d++) {
                int m = (faceMats6 != null && d < faceMats6.length) ? (faceMats6[d] & 0xFFFF) : 0;
                faceMat6[base + d] = (short) m;
            }
            faceTintMask6[stateId] = (byte) (tintMask6 & 0x3F);
            overlayMaterialId[stateId] = overlayMatId & 0xFFFF;
            proxyArgb[stateId] = argb;
            int h4 = Math.clamp(Math.round(avgHeightBlocks * 15.0f), 0, 15);
            int r4 = Math.clamp(Math.round(roughness * 15.0f), 0, 15);
            floraHeightAndRough[stateId] = (byte) (h4 | (r4 << 4));
            modelMask4x4x4[stateId] = modelMask;
            return this;
        }

        /**
         * Records an explicit property-baked 6-bit horizontal connection mask for {@code stateId}.
         */
        public Builder setConnectionMask(int stateId, int connMask6) {
            if (stateId < 0) {
                throw new IllegalArgumentException("stateId must be >= 0, got " + stateId);
            }
            ensureCapacity(stateId + 1);
            if (stateId >= size) {
                size = stateId + 1;
            }
            connectionMask6[stateId] = (byte) ((connMask6 & 0x3F) | BAKED_CONN_MASK_PRESENT);
            return this;
        }

        private void ensureCapacity(int required) {
            if (required <= flags64.length) {
                return;
            }
            int next = Math.max(required, Math.max(16, flags64.length * 2));
            flags64 = Arrays.copyOf(flags64, next);
            lightEmission = Arrays.copyOf(lightEmission, next);
            lodProfileId = Arrays.copyOf(lodProfileId, next);
            opaqueRatioU8 = Arrays.copyOf(opaqueRatioU8, next);
            faceMat6 = Arrays.copyOf(faceMat6, next * 6);
            faceTintMask6 = Arrays.copyOf(faceTintMask6, next);
            overlayMaterialId = Arrays.copyOf(overlayMaterialId, next);
            proxyArgb = Arrays.copyOf(proxyArgb, next);
            floraHeightAndRough = Arrays.copyOf(floraHeightAndRough, next);
            modelMask4x4x4 = Arrays.copyOf(modelMask4x4x4, next);
            connectionMask6 = Arrays.copyOf(connectionMask6, next);
        }

        public BlockStateDescriptorTable build() {
            return new BlockStateDescriptorTable(
                    size,
                    Arrays.copyOf(flags64, size),
                    Arrays.copyOf(lightEmission, size),
                    Arrays.copyOf(lodProfileId, size),
                    Arrays.copyOf(opaqueRatioU8, size),
                    Arrays.copyOf(faceMat6, size * 6),
                    Arrays.copyOf(faceTintMask6, size),
                    Arrays.copyOf(overlayMaterialId, size),
                    Arrays.copyOf(proxyArgb, size),
                    Arrays.copyOf(floraHeightAndRough, size),
                    Arrays.copyOf(modelMask4x4x4, size),
                    Arrays.copyOf(connectionMask6, size));
        }
    }
}
