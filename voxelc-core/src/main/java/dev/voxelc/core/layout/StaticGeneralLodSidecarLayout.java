package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * {@code StaticGeneralLodSidecar} binary layout (8 bytes, 4-byte aligned, {@code std430}) storing
 * Stream 1 Micro-LOD V3 metadata parallel to {@code STATIC_GENERAL_QUAD} without overloading
 * {@code GeneralQuad.packedMeta} or {@code GeneralQuad.packedLight}.
 */
public final class StaticGeneralLodSidecarLayout {

    /** Size in bytes of one {@code StaticGeneralLodSidecar} struct. */
    public static final int BYTE_SIZE = 8;
    /** Alignment in bytes of {@code StaticGeneralLodSidecar}. */
    public static final int ALIGNMENT = 4;

    /** Offset of {@code uint lodMeta} (4B). */
    public static final int OFFSET_LOD_META = 0;
    /** Offset of {@code uint chainMeta} (4B). */
    public static final int OFFSET_CHAIN_META = 4;

    /** {@code lodMeta} bit shift for 4-bit {@code lodProfileId} ({@code [3:0]}). */
    public static final int LOD_PROFILE_SHIFT = 0;
    /** {@code lodMeta} mask for 4-bit {@code lodProfileId}. */
    public static final int LOD_PROFILE_MASK = 0xF;
    /** {@code lodMeta} bit shift for 2-bit {@code planeRank} ({@code [5:4]}). */
    public static final int PLANE_RANK_SHIFT = 4;
    /** {@code lodMeta} mask for 2-bit {@code planeRank}. */
    public static final int PLANE_RANK_MASK = 0x3;
    /** {@code lodMeta} bit shift for 3-bit {@code facingGroup} ({@code [8:6]}). */
    public static final int FACING_GROUP_SHIFT = 6;
    /** {@code lodMeta} mask for 3-bit {@code facingGroup}. */
    public static final int FACING_GROUP_MASK = 0x7;
    /** {@code lodMeta} bit shift for 8-bit {@code coherentHash} ({@code [16:9]}). */
    public static final int COHERENT_HASH_SHIFT = 9;
    /** {@code lodMeta} mask for 8-bit {@code coherentHash}. */
    public static final int COHERENT_HASH_MASK = 0xFF;
    /** {@code lodMeta} bit 17: stretchable full-cell 1D chain. */
    public static final int LOD_META_CAN_STRETCH = 1 << 17;
    /** {@code lodMeta} bit 18: solidify fog pre-blend / hole RGB fallback. */
    public static final int LOD_META_SOLIDIFY_PREBLEND = 1 << 18;
    /** {@code lodMeta} bit 19: outer volumetric boundary shell face. */
    public static final int LOD_META_IS_OUTER_SHELL = 1 << 19;
    /** {@code lodMeta} bit shift for 4-bit {@code greedySpanU} ({@code [23:20]}, stores {@code spanU - 1}). */
    public static final int GREEDY_SPAN_U_SHIFT = 20;
    /** {@code lodMeta} bit shift for 4-bit {@code greedySpanV} ({@code [27:24]}, stores {@code spanV - 1}). */
    public static final int GREEDY_SPAN_V_SHIFT = 24;
    /** {@code lodMeta} 4-bit mask for encoded greedy span ({@code 0..15} -> {@code 1..16}). */
    public static final int GREEDY_SPAN_MASK = 0xF;
    /** Maximum greedy quad span along U or V ({@code 16}). */
    public static final int GREEDY_SPAN_MAX = 16;

    /** Empty sidecar entry ({@code lodMeta = 0, chainMeta = 0}). */
    public static final StaticGeneralLodSidecar EMPTY = new StaticGeneralLodSidecar(0, 0);

    private StaticGeneralLodSidecarLayout() {
    }

    /**
     * Immutable CPU mirror of the 8-byte {@code StaticGeneralLodSidecar} GPU struct.
     *
     * @param lodMeta   packed Micro-LOD V3 profile, plane rank, facing group, hash, and behavior flags
     * @param chainMeta packed 1D continuous chain topology ({@code rank/remaining/axis/strandHash})
     */
    public record StaticGeneralLodSidecar(int lodMeta, int chainMeta) {
    }

    /**
     * Packs {@code lodMeta}.
     *
     * @param lodProfileId     4-bit Micro-LOD profile ID ({@code 0..15})
     * @param planeRank        2-bit collapse priority rank ({@code 0..3})
     * @param facingGroup      3-bit orientation group ({@code 0..7})
     * @param coherentHash     8-bit block/strand-coherent deterministic hash ({@code 0..255})
     * @param canStretch       {@code true} when quad belongs to a stretchable 1D chain
     * @param solidifyPreblend {@code true} when solidify fog pre-blend / hole fallback applies
     * @param isOuterShell     {@code true} for outer volumetric boundary shell faces
     * @return packed 32-bit {@code lodMeta}
     */
    public static int packLodMeta(
            int lodProfileId,
            int planeRank,
            int facingGroup,
            int coherentHash,
            boolean canStretch,
            boolean solidifyPreblend,
            boolean isOuterShell
    ) {
        LayoutBuffers.requireRange("lodProfileId", lodProfileId, 0, GeneralQuadLayout.LOD_PROFILE_MAX);
        LayoutBuffers.requireRange("planeRank", planeRank, 0, GeneralQuadLayout.LOD_PLANE_RANK_MAX);
        LayoutBuffers.requireRange("facingGroup", facingGroup, 0, GeneralQuadLayout.LOD_FACING_GROUP_MAX);
        LayoutBuffers.requireRange("coherentHash", coherentHash, 0, GeneralQuadLayout.LOD_COHERENT_HASH_MAX);
        return (lodProfileId & LOD_PROFILE_MASK)
                | ((planeRank & PLANE_RANK_MASK) << PLANE_RANK_SHIFT)
                | ((facingGroup & FACING_GROUP_MASK) << FACING_GROUP_SHIFT)
                | ((coherentHash & COHERENT_HASH_MASK) << COHERENT_HASH_SHIFT)
                | (canStretch ? LOD_META_CAN_STRETCH : 0)
                | (solidifyPreblend ? LOD_META_SOLIDIFY_PREBLEND : 0)
                | (isOuterShell ? LOD_META_IS_OUTER_SHELL : 0);
    }

    /**
     * Packs {@code chainMeta}: {@code [3:0]=rankFromStart, [7:4]=remainingCount, [9:8]=chainAxis, [15:10]=strandHash6}.
     *
     * @param rankFromStart  4-bit rank from chain start ({@code 0..15})
     * @param remainingCount 4-bit remaining quads after this quad ({@code 0..15})
     * @param chainAxis      2-bit chain axis ({@code 0=Y, 1=X, 2=Z})
     * @param strandHash6    6-bit per-strand hash ({@code 0..63})
     * @return packed 32-bit {@code chainMeta}
     */
    public static int packChainMeta(
            int rankFromStart,
            int remainingCount,
            int chainAxis,
            int strandHash6
    ) {
        LayoutBuffers.requireRange("rankFromStart", rankFromStart, 0, 15);
        LayoutBuffers.requireRange("remainingCount", remainingCount, 0, 15);
        LayoutBuffers.requireRange("chainAxis", chainAxis, 0, 3);
        LayoutBuffers.requireRange("strandHash6", strandHash6, 0, 63);
        return (rankFromStart & 0xF)
                | ((remainingCount & 0xF) << 4)
                | ((chainAxis & 0x3) << 8)
                | ((strandHash6 & 0x3F) << 10);
    }

    /** @param lodMeta packed word @return 4-bit {@code lodProfileId} ({@code 0..15}). */
    public static int lodProfileId(int lodMeta) {
        return (lodMeta >>> LOD_PROFILE_SHIFT) & LOD_PROFILE_MASK;
    }

    /** @param lodMeta packed word @return 2-bit {@code planeRank} ({@code 0..3}). */
    public static int planeRank(int lodMeta) {
        return (lodMeta >>> PLANE_RANK_SHIFT) & PLANE_RANK_MASK;
    }

    /** @param lodMeta packed word @return 3-bit {@code facingGroup} ({@code 0..7}). */
    public static int facingGroup(int lodMeta) {
        return (lodMeta >>> FACING_GROUP_SHIFT) & FACING_GROUP_MASK;
    }

    /** @param lodMeta packed word @return 8-bit {@code coherentHash} ({@code 0..255}). */
    public static int coherentHash(int lodMeta) {
        return (lodMeta >>> COHERENT_HASH_SHIFT) & COHERENT_HASH_MASK;
    }

    /** @param lodMeta packed word @return {@code true} if 1D chain stretching is permitted. */
    public static boolean canStretch(int lodMeta) {
        return (lodMeta & LOD_META_CAN_STRETCH) != 0;
    }

    /** @param lodMeta packed word @return {@code true} if solidify pre-blend is active. */
    public static boolean solidifyPreblend(int lodMeta) {
        return (lodMeta & LOD_META_SOLIDIFY_PREBLEND) != 0;
    }

    /** @param lodMeta packed word @return {@code true} if marked as outer shell face. */
    public static boolean isOuterShell(int lodMeta) {
        return (lodMeta & LOD_META_IS_OUTER_SHELL) != 0;
    }

    /** @param lodMeta packed word @return greedy tile span along U ({@code 1..16}). */
    public static int greedySpanU(int lodMeta) {
        return ((lodMeta >>> GREEDY_SPAN_U_SHIFT) & GREEDY_SPAN_MASK) + 1;
    }

    /** @param lodMeta packed word @return greedy tile span along V ({@code 1..16}). */
    public static int greedySpanV(int lodMeta) {
        return ((lodMeta >>> GREEDY_SPAN_V_SHIFT) & GREEDY_SPAN_MASK) + 1;
    }

    /**
     * Returns {@code lodMeta} with 4-bit greedy spans {@code spanU} and {@code spanV} ({@code 1..16})
     * encoded in bits {@code [27:20]}.
     */
    public static int withGreedySpan(int lodMeta, int spanU, int spanV) {
        LayoutBuffers.requireRange("spanU", spanU, 1, GREEDY_SPAN_MAX);
        LayoutBuffers.requireRange("spanV", spanV, 1, GREEDY_SPAN_MAX);
        int cleared = lodMeta & ~((GREEDY_SPAN_MASK << GREEDY_SPAN_U_SHIFT) | (GREEDY_SPAN_MASK << GREEDY_SPAN_V_SHIFT));
        return cleared | ((spanU - 1) << GREEDY_SPAN_U_SHIFT) | ((spanV - 1) << GREEDY_SPAN_V_SHIFT);
    }

    /** @param chainMeta packed word @return 4-bit rank from chain start ({@code 0..15}). */
    public static int chainRank(int chainMeta) {
        return chainMeta & 0xF;
    }

    /** @param chainMeta packed word @return 4-bit remaining quads after this quad ({@code 0..15}). */
    public static int chainRemaining(int chainMeta) {
        return (chainMeta >>> 4) & 0xF;
    }

    /** @param chainMeta packed word @return 2-bit chain axis ({@code 0=Y, 1=X, 2=Z}). */
    public static int chainAxis(int chainMeta) {
        return (chainMeta >>> 8) & 0x3;
    }

    /** @param chainMeta packed word @return 6-bit per-strand hash ({@code 0..63}). */
    public static int chainStrandHash(int chainMeta) {
        return (chainMeta >>> 10) & 0x3F;
    }

    /**
     * Writes a {@link StaticGeneralLodSidecar} in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param sidecar    sidecar entry to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(StaticGeneralLodSidecar sidecar, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(sidecar, "sidecar");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_LOD_META, sidecar.lodMeta());
        buf.putInt(byteOffset + OFFSET_CHAIN_META, sidecar.chainMeta());
    }

    /**
     * Reads a {@link StaticGeneralLodSidecar} from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link StaticGeneralLodSidecar}
     */
    public static StaticGeneralLodSidecar readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new StaticGeneralLodSidecar(
                buf.getInt(byteOffset + OFFSET_LOD_META),
                buf.getInt(byteOffset + OFFSET_CHAIN_META)
        );
    }
}
