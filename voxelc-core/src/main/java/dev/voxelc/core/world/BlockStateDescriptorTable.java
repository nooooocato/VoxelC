package dev.voxelc.core.world;

import java.util.Arrays;

/**
 * Immutable flat primitive SoA descriptor table indexed by dense {@code int blockStateId} (FR-2).
 *
 * <p>Compiled once on resource reload to fuse {@code BlockMaterialRegistry}, {@code MacroMaskRegistry}
 * {@code opaqueRatio}, full 4-bit {@code lightEmission} ({@code 0..15}), optical flora/overlay/BE/glass/portal
 * proxies, {@code lodProxyMaterialId}, and the O(1) {@link BlockStateFlagBit#REQUIRES_FRAPI_EMIT} gate
 * with zero per-voxel object chasing or {@code instanceof} checks.
 */
public final class BlockStateDescriptorTable {

    /** Empty immutable table returned before the first resource-pack bake. */
    public static final BlockStateDescriptorTable EMPTY = new Builder(0).build();

    private final int size;
    private final int[] flags;
    private final byte[] lightEmission;
    private final byte[] lodProfileId;
    private final byte[] opaqueRatioU8;
    private final int[] lodProxyMaterialId;
    private final int[] sideProxyMaterialId;
    private final int[] overlayMaterialId;
    private final int[] proxyArgb;
    private final byte[] floraHeightAndRough;

    private BlockStateDescriptorTable(
            int size,
            int[] flags,
            byte[] lightEmission,
            byte[] lodProfileId,
            byte[] opaqueRatioU8,
            int[] lodProxyMaterialId,
            int[] sideProxyMaterialId,
            int[] overlayMaterialId,
            int[] proxyArgb,
            byte[] floraHeightAndRough) {
        this.size = size;
        this.flags = flags;
        this.lightEmission = lightEmission;
        this.lodProfileId = lodProfileId;
        this.opaqueRatioU8 = opaqueRatioU8;
        this.lodProxyMaterialId = lodProxyMaterialId;
        this.sideProxyMaterialId = sideProxyMaterialId;
        this.overlayMaterialId = overlayMaterialId;
        this.proxyArgb = proxyArgb;
        this.floraHeightAndRough = floraHeightAndRough;
    }

    /** @return number of dense {@code blockStateId} entries in this table. */
    public int size() {
        return size;
    }

    /** @return packed {@link BlockStateFlagBit} bitmask for {@code stateId}, or {@code 0} if out of range. */
    public int flags(int stateId) {
        return (stateId >= 0 && stateId < size) ? flags[stateId] : 0;
    }

    /** @return {@code true} when {@code bit} is set on {@code stateId}. */
    public boolean hasFlag(int stateId, BlockStateFlagBit bit) {
        return (flags(stateId) & bit.mask()) != 0;
    }

    /** O(1) reload-baked gate for P3.5 FRAPI / Continuity CTM custom model emission. */
    public boolean requiresFrapiEmit(int stateId) {
        return (flags(stateId) & BlockStateFlagBit.REQUIRES_FRAPI_EMIT.mask()) != 0;
    }

    /** @return full 4-bit block light emission in {@code [0, 15]}. */
    public int lightEmission(int stateId) {
        return (stateId >= 0 && stateId < size) ? (lightEmission[stateId] & 0xF) : 0;
    }

    /** @return 4-bit Micro-LOD profile ID in {@code [0, 15]}. */
    public int lodProfileId(int stateId) {
        return (stateId >= 0 && stateId < size) ? (lodProfileId[stateId] & 0xF) : 0;
    }

    /** @return sprite opaque pixel ratio in {@code [0.0, 1.0]} fused from {@code MacroMaskRegistry}. */
    public float opaqueRatio(int stateId) {
        return (stateId >= 0 && stateId < size) ? ((opaqueRatioU8[stateId] & 0xFF) * (1.0f / 255.0f)) : 0.0f;
    }

    /** @return Stream 0 {@code MaterialTable} ID used for {@code LOD 1..5} macro-voxel top/default proxies. */
    public int lodProxyMaterialId(int stateId) {
        return (stateId >= 0 && stateId < size) ? lodProxyMaterialId[stateId] : 0;
    }

    /** @return Stream 0 {@code MaterialTable} ID used for {@code LOD 1..5} horizontal side faces (e.g. log bark, grass side). */
    public int sideProxyMaterialId(int stateId) {
        return (stateId >= 0 && stateId < size) ? sideProxyMaterialId[stateId] : 0;
    }

    /** @return dual-layer overlay material ID (e.g. grass-side biome overlay). */
    public int overlayMaterialId(int stateId) {
        return (stateId >= 0 && stateId < size) ? overlayMaterialId[stateId] : 0;
    }

    /** @return packed {@code ARGB8} proxy color ({@code A} = top coverage / opacity, {@code RGB} = optical albedo). */
    public int proxyArgb(int stateId) {
        return (stateId >= 0 && stateId < size) ? proxyArgb[stateId] : 0;
    }

    /** @return top-surface optical coverage in {@code [0.0, 1.0]} decoded from {@code proxyArgb[31:24]}. */
    public float floraTopCoverage(int stateId) {
        return ((proxyArgb(stateId) >>> 24) & 0xFF) * (1.0f / 255.0f);
    }

    /** @return quantized average flora/overlay height in blocks ({@code [0.0, 1.0]}). */
    public float floraAvgHeightBlocks(int stateId) {
        if (stateId < 0 || stateId >= size) {
            return 0.0f;
        }
        return (floraHeightAndRough[stateId] & 0xF) * (1.0f / 15.0f);
    }

    /** @return quantized surface optical roughness in {@code [0.0, 1.0]}. */
    public float floraRoughness(int stateId) {
        if (stateId < 0 || stateId >= size) {
            return 0.0f;
        }
        return ((floraHeightAndRough[stateId] >>> 4) & 0xF) * (1.0f / 15.0f);
    }

    /** Mutable reload-time builder producing an immutable flat SoA {@link BlockStateDescriptorTable}. */
    public static final class Builder {
        private int size;
        private int[] flags;
        private byte[] lightEmission;
        private byte[] lodProfileId;
        private byte[] opaqueRatioU8;
        private int[] lodProxyMaterialId;
        private int[] sideProxyMaterialId;
        private int[] overlayMaterialId;
        private int[] proxyArgb;
        private byte[] floraHeightAndRough;

        public Builder(int initialCapacity) {
            int cap = Math.max(0, initialCapacity);
            this.flags = new int[cap];
            this.lightEmission = new byte[cap];
            this.lodProfileId = new byte[cap];
            this.opaqueRatioU8 = new byte[cap];
            this.lodProxyMaterialId = new int[cap];
            this.sideProxyMaterialId = new int[cap];
            this.overlayMaterialId = new int[cap];
            this.proxyArgb = new int[cap];
            this.floraHeightAndRough = new byte[cap];
        }

        public Builder set(
                int stateId,
                int flagBits,
                int emission4,
                int profileId4,
                float opaqueRatio,
                int proxyMatId,
                int overlayMatId,
                int argb,
                float avgHeightBlocks,
                float roughness) {
            return set(stateId, flagBits, emission4, profileId4, opaqueRatio,
                    proxyMatId, proxyMatId, overlayMatId, argb, avgHeightBlocks, roughness);
        }

        public Builder set(
                int stateId,
                int flagBits,
                int emission4,
                int profileId4,
                float opaqueRatio,
                int proxyMatId,
                int sideProxyMatId,
                int overlayMatId,
                int argb,
                float avgHeightBlocks,
                float roughness) {
            if (stateId < 0) {
                throw new IllegalArgumentException("stateId must be >= 0, got " + stateId);
            }
            ensureCapacity(stateId + 1);
            if (stateId >= size) {
                size = stateId + 1;
            }
            flags[stateId] = flagBits;
            lightEmission[stateId] = (byte) Math.clamp(emission4, 0, 15);
            lodProfileId[stateId] = (byte) Math.clamp(profileId4, 0, 15);
            opaqueRatioU8[stateId] = (byte) Math.clamp(Math.round(opaqueRatio * 255.0f), 0, 255);
            lodProxyMaterialId[stateId] = proxyMatId & 0xFFFF;
            this.sideProxyMaterialId[stateId] = sideProxyMatId & 0xFFFF;
            overlayMaterialId[stateId] = overlayMatId & 0xFFFF;
            proxyArgb[stateId] = argb;
            int h4 = Math.clamp(Math.round(avgHeightBlocks * 15.0f), 0, 15);
            int r4 = Math.clamp(Math.round(roughness * 15.0f), 0, 15);
            floraHeightAndRough[stateId] = (byte) (h4 | (r4 << 4));
            return this;
        }

        private void ensureCapacity(int required) {
            if (required <= flags.length) {
                return;
            }
            int next = Math.max(required, Math.max(16, flags.length * 2));
            flags = Arrays.copyOf(flags, next);
            lightEmission = Arrays.copyOf(lightEmission, next);
            lodProfileId = Arrays.copyOf(lodProfileId, next);
            opaqueRatioU8 = Arrays.copyOf(opaqueRatioU8, next);
            lodProxyMaterialId = Arrays.copyOf(lodProxyMaterialId, next);
            sideProxyMaterialId = Arrays.copyOf(sideProxyMaterialId, next);
            overlayMaterialId = Arrays.copyOf(overlayMaterialId, next);
            proxyArgb = Arrays.copyOf(proxyArgb, next);
            floraHeightAndRough = Arrays.copyOf(floraHeightAndRough, next);
        }

        public BlockStateDescriptorTable build() {
            return new BlockStateDescriptorTable(
                    size,
                    Arrays.copyOf(flags, size),
                    Arrays.copyOf(lightEmission, size),
                    Arrays.copyOf(lodProfileId, size),
                    Arrays.copyOf(opaqueRatioU8, size),
                    Arrays.copyOf(lodProxyMaterialId, size),
                    Arrays.copyOf(sideProxyMaterialId, size),
                    Arrays.copyOf(overlayMaterialId, size),
                    Arrays.copyOf(proxyArgb, size),
                    Arrays.copyOf(floraHeightAndRough, size));
        }
    }
}
