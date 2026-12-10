package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Primitive Structure-of-Arrays ({@code int[20 * n]} quad words + {@code int[2 * n]} LOD sidecar words)
 * Stream-1 builder matching {@code std430} {@link GeneralQuadLayout} word offsets ({@code FR-2}).
 *
 * <p>Eliminates per-quad boxed {@link GeneralQuadLayout.GeneralQuad} and
 * {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar} heap allocations during meshing,
 * greedy merging, and binary GPU staging.
 */
public final class Stream1SoaBuilder {

    /** Number of 32-bit words per {@code GeneralQuad} ({@code 80 B / 4 B = 20}). */
    public static final int WORDS_PER_QUAD = 20;
    /** Number of 32-bit words per {@code StaticGeneralLodSidecar} ({@code 8 B / 4 B = 2}). */
    public static final int WORDS_PER_SIDECAR = 2;

    // Word offsets within each 20-int quad stride:
    public static final int W_OX = 0;
    public static final int W_OY = 1;
    public static final int W_OZ = 2;
    public static final int W_PACKED_META = 3;
    public static final int W_EUX = 4;
    public static final int W_EUY = 5;
    public static final int W_EUZ = 6;
    public static final int W_PACKED_COLOR = 7;
    public static final int W_EVX = 8;
    public static final int W_EVY = 9;
    public static final int W_EVZ = 10;
    public static final int W_PACKED_LIGHT = 11;
    public static final int W_UV_ORIGIN_U = 12;
    public static final int W_UV_ORIGIN_V = 13;
    public static final int W_UV_AXIS_UU = 14;
    public static final int W_UV_AXIS_UV = 15;
    public static final int W_UV_AXIS_VU = 16;
    public static final int W_UV_AXIS_VV = 17;
    public static final int W_BAKED_SHADE = 18;
    public static final int W_AUX_FLAGS = 19;

    // Word offsets within each 2-int sidecar stride:
    public static final int S_LOD_META = 0;
    public static final int S_CHAIN_META = 1;

    private int[] quadWords;
    private int[] sidecarWords;
    private int capacity;
    private int size;

    public Stream1SoaBuilder(int initialCapacity) {
        int cap = Math.max(16, initialCapacity);
        this.capacity = cap;
        this.quadWords = new int[cap * WORDS_PER_QUAD];
        this.sidecarWords = new int[cap * WORDS_PER_SIDECAR];
    }

    public int size() {
        return size;
    }

    public int capacity() {
        return capacity;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public int[] quadWords() {
        return quadWords;
    }

    public int[] sidecarWords() {
        return sidecarWords;
    }

    public void clear() {
        size = 0;
    }

    /** Appends one Stream-1 quad + sidecar directly into primitive {@code int[20*n]} / {@code int[2*n]} storage. */
    public void addQuad(
            float ox, float oy, float oz, int packedMeta,
            float eux, float euy, float euz, int packedColor,
            float evx, float evy, float evz, int packedLight,
            float uo, float vo, float uau, float uav, float vau, float vav,
            int bakedShadeOrAux, int auxFlags,
            int lodMeta, int chainMeta) {
        ensureCapacity(size + 1);
        int qBase = size * WORDS_PER_QUAD;
        int[] qw = this.quadWords;
        qw[qBase + W_OX] = Float.floatToRawIntBits(ox);
        qw[qBase + W_OY] = Float.floatToRawIntBits(oy);
        qw[qBase + W_OZ] = Float.floatToRawIntBits(oz);
        qw[qBase + W_PACKED_META] = packedMeta;
        qw[qBase + W_EUX] = Float.floatToRawIntBits(eux);
        qw[qBase + W_EUY] = Float.floatToRawIntBits(euy);
        qw[qBase + W_EUZ] = Float.floatToRawIntBits(euz);
        qw[qBase + W_PACKED_COLOR] = packedColor;
        qw[qBase + W_EVX] = Float.floatToRawIntBits(evx);
        qw[qBase + W_EVY] = Float.floatToRawIntBits(evy);
        qw[qBase + W_EVZ] = Float.floatToRawIntBits(evz);
        qw[qBase + W_PACKED_LIGHT] = packedLight;
        qw[qBase + W_UV_ORIGIN_U] = Float.floatToRawIntBits(uo);
        qw[qBase + W_UV_ORIGIN_V] = Float.floatToRawIntBits(vo);
        qw[qBase + W_UV_AXIS_UU] = Float.floatToRawIntBits(uau);
        qw[qBase + W_UV_AXIS_UV] = Float.floatToRawIntBits(uav);
        qw[qBase + W_UV_AXIS_VU] = Float.floatToRawIntBits(vau);
        qw[qBase + W_UV_AXIS_VV] = Float.floatToRawIntBits(vav);
        qw[qBase + W_BAKED_SHADE] = bakedShadeOrAux;
        qw[qBase + W_AUX_FLAGS] = auxFlags;

        int sBase = size * WORDS_PER_SIDECAR;
        int[] sw = this.sidecarWords;
        sw[sBase + S_LOD_META] = lodMeta;
        sw[sBase + S_CHAIN_META] = chainMeta;
        size++;
    }

    /** Copies entry {@code srcIdx} from {@code src} into this builder without boxing. */
    public void copyEntryFrom(Stream1SoaBuilder src, int srcIdx) {
        ensureCapacity(size + 1);
        System.arraycopy(src.quadWords, srcIdx * WORDS_PER_QUAD, quadWords, size * WORDS_PER_QUAD, WORDS_PER_QUAD);
        System.arraycopy(src.sidecarWords, srcIdx * WORDS_PER_SIDECAR, sidecarWords, size * WORDS_PER_SIDECAR, WORDS_PER_SIDECAR);
        size++;
    }

    /** Replaces this builder's contents with a copy of {@code src}. */
    public void replaceFrom(Stream1SoaBuilder src) {
        int n = src.size;
        ensureCapacity(n);
        if (n > 0) {
            System.arraycopy(src.quadWords, 0, quadWords, 0, n * WORDS_PER_QUAD);
            System.arraycopy(src.sidecarWords, 0, sidecarWords, 0, n * WORDS_PER_SIDECAR);
        }
        size = n;
    }

    /** Loads existing immutable/mutable record lists into SoA primitive arrays. */
    public void loadFrom(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars) {
        clear();
        if (quads == null || quads.isEmpty()) {
            return;
        }
        int n = quads.size();
        boolean hasSidecars = sidecars != null && sidecars.size() == n;
        ensureCapacity(n);
        for (int i = 0; i < n; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc =
                    hasSidecars ? sidecars.get(i) : StaticGeneralLodSidecarLayout.EMPTY;
            addQuad(q.originX(), q.originY(), q.originZ(), q.packedMeta(),
                    q.edgeUX(), q.edgeUY(), q.edgeUZ(), q.packedColor(),
                    q.edgeVX(), q.edgeVY(), q.edgeVZ(), q.packedLight(),
                    q.uvOriginU(), q.uvOriginV(), q.uvAxisUU(), q.uvAxisUV(), q.uvAxisVU(), q.uvAxisVV(),
                    q.bakedShadeOrAux(), q.auxFlags(),
                    sc.lodMeta(), sc.chainMeta());
        }
    }

    /** Writes SoA entries back into boxed lists (only for legacy list-based callers/tests). */
    public void writeToLists(
            List<GeneralQuadLayout.GeneralQuad> outQuads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> outSidecars) {
        Objects.requireNonNull(outQuads, "outQuads");
        outQuads.clear();
        if (outSidecars != null) {
            outSidecars.clear();
        }
        int[] qw = this.quadWords;
        int[] sw = this.sidecarWords;
        for (int i = 0; i < size; i++) {
            int qb = i * WORDS_PER_QUAD;
            int sb = i * WORDS_PER_SIDECAR;
            outQuads.add(new GeneralQuadLayout.GeneralQuad(
                    Float.intBitsToFloat(qw[qb + W_OX]),
                    Float.intBitsToFloat(qw[qb + W_OY]),
                    Float.intBitsToFloat(qw[qb + W_OZ]),
                    qw[qb + W_PACKED_META],
                    Float.intBitsToFloat(qw[qb + W_EUX]),
                    Float.intBitsToFloat(qw[qb + W_EUY]),
                    Float.intBitsToFloat(qw[qb + W_EUZ]),
                    qw[qb + W_PACKED_COLOR],
                    Float.intBitsToFloat(qw[qb + W_EVX]),
                    Float.intBitsToFloat(qw[qb + W_EVY]),
                    Float.intBitsToFloat(qw[qb + W_EVZ]),
                    qw[qb + W_PACKED_LIGHT],
                    Float.intBitsToFloat(qw[qb + W_UV_ORIGIN_U]),
                    Float.intBitsToFloat(qw[qb + W_UV_ORIGIN_V]),
                    Float.intBitsToFloat(qw[qb + W_UV_AXIS_UU]),
                    Float.intBitsToFloat(qw[qb + W_UV_AXIS_UV]),
                    Float.intBitsToFloat(qw[qb + W_UV_AXIS_VU]),
                    Float.intBitsToFloat(qw[qb + W_UV_AXIS_VV]),
                    qw[qb + W_BAKED_SHADE],
                    qw[qb + W_AUX_FLAGS]));
            if (outSidecars != null) {
                int lm = sw[sb + S_LOD_META];
                int cm = sw[sb + S_CHAIN_META];
                outSidecars.add((lm == 0 && cm == 0)
                        ? StaticGeneralLodSidecarLayout.EMPTY
                        : new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(lm, cm));
            }
        }
    }

    /** Packs all quads and sidecars into little-endian {@link ByteBuffer}s matching GPU {@code std430}. */
    public void packToByteBuffers(ByteBuffer quadDst, ByteBuffer sidecarDst) {
        if (size <= 0) {
            return;
        }
        quadDst.asIntBuffer().put(quadWords, 0, size * WORDS_PER_QUAD);
        quadDst.limit(size * GeneralQuadLayout.BYTE_SIZE);
        sidecarDst.asIntBuffer().put(sidecarWords, 0, size * WORDS_PER_SIDECAR);
        sidecarDst.limit(size * StaticGeneralLodSidecarLayout.BYTE_SIZE);
    }

    private void ensureCapacity(int needed) {
        if (needed <= capacity) {
            return;
        }
        int nextCap = Math.max(needed, capacity * 2);
        quadWords = Arrays.copyOf(quadWords, nextCap * WORDS_PER_QUAD);
        sidecarWords = Arrays.copyOf(sidecarWords, nextCap * WORDS_PER_SIDECAR);
        capacity = nextCap;
    }
}
