package dev.voxelc.core.lod;

import java.util.Arrays;

/**
 * L1-resident zero-allocation scratch workspace for Stream 1 {@code 18^3} SWAR topological
 * classification, Forest 3-Shell erosion, and linear counting-sort bucketing.
 *
 * <p>Core {@code 18^3} SWAR occupancy, canopy, and exterior-air bitsets use {@code 3 x long[92]}
 * ({@code 2,208 B}), keeping hot working set comfortably inside L1 data cache.
 */
public final class Stream1SectionScratch {

    /** Side length of the 1-voxel-padded section neighborhood grid ({@code [-1..16]}). */
    public static final int PADDED_DIM = 18;
    /** Total cells in {@code 18^3} padded grid ({@code 5,832}). */
    public static final int PADDED_VOLUME = PADDED_DIM * PADDED_DIM * PADDED_DIM;
    /** Number of 64-bit words required to pack {@value #PADDED_VOLUME} bits ({@code 92}). */
    public static final int SWAR_WORDS = (PADDED_VOLUME + 63) >>> 6;

    /** Category tag: standard geometry. */
    public static final byte CLASS_DEFAULT = 0;
    /** Category tag: volumetric foliage canopy block eligible for 3-Shell SWAR Early-Z. */
    public static final byte CLASS_CANOPY = 1;
    /** Category tag: interior CUBE_GLASS face culled at M1 while retaining outer shell. */
    public static final byte CLASS_GLASS_INNER = 2;
    /** Category tag: translucent water / fluid surface (M1..M3 survival). */
    public static final byte CLASS_FLUID_TRANSLUCENT = 3;
    /** Category tag: thin sub-block decorative filament subject to &lt;0.35 px cull unless exempt. */
    public static final byte CLASS_FILAMENT = 4;
    /** Category tag: STRUCTURAL_LATTICE (bars, panes, chains, grates), exempt from &lt;0.35 px cull. */
    public static final byte CLASS_STRUCTURAL_LATTICE = 5;
    /** Category tag: static BlockEntity model eligible for &gt;64 m proxy replacement. */
    public static final byte CLASS_STATIC_BE_PROXY = 6;

    final long[] solidBits = new long[SWAR_WORDS];
    final long[] canopyBits = new long[SWAR_WORDS];
    final long[] exteriorAirBits = new long[SWAR_WORDS];

    final long[] swarBlocked = new long[SWAR_WORDS];
    final long[] swarFrontier = new long[SWAR_WORDS];
    final long[] swarNext = new long[SWAR_WORDS];
    final long[] shell0Bits = new long[SWAR_WORDS];
    final long[] shell1Bits = new long[SWAR_WORDS];
    final long[] shell2Bits = new long[SWAR_WORDS];

    int[] quadBuckets = new int[512];
    final int[] bucketCounts = new int[4];
    final int[] bucketOffsets = new int[4];
    final int[] bucketEnds = new int[4];
    boolean boundsValid;
    int boundsLow;
    int boundsHigh;

    /** Creates a reusable {@link Stream1SectionScratch} workspace. */
    public Stream1SectionScratch() {
    }

    /** Returns the core {@code 3 x long[92]} SWAR bitset footprint in bytes ({@code 2,208 B}). */
    public int coreSwarBitsetBytes() {
        return solidBits.length * Long.BYTES * 3;
    }

    /** @return {@code true} when {@code Stream1} quads were bucketed into {@code [p0..p3]}. */
    public boolean boundsValid() { return boundsValid; }
    /** @return packed {@code uint16[2]} {@code (p0, p1)} for {@code SectionMeta.reserved.x}. */
    public int boundsLow() { return boundsLow; }
    /** @return packed {@code uint16[2]} {@code (p2, p3)} for {@code SectionMeta.reserved.y}. */
    public int boundsHigh() { return boundsHigh; }

    /** Resets all bitsets and bucket counters in preparation for a new section. */
    public void clear() {
        Arrays.fill(solidBits, 0L);
        Arrays.fill(canopyBits, 0L);
        Arrays.fill(exteriorAirBits, 0L);
        Arrays.fill(shell0Bits, 0L);
        Arrays.fill(shell1Bits, 0L);
        Arrays.fill(shell2Bits, 0L);
        Arrays.fill(bucketCounts, 0);
        Arrays.fill(bucketOffsets, 0);
        boundsValid = false;
        boundsLow = 0;
        boundsHigh = 0;
    }

    /** Marks cell {@code (x, y, z)} in {@code [-1..16]} as solid/occluding. */
    public void setSolid(int x, int y, int z) {
        int idx = paddedIndex(x, y, z);
        if (idx >= 0) {
            solidBits[idx >>> 6] |= 1L << (idx & 63);
        }
    }

    /** Clears solid flag at {@code (x, y, z)} in {@code [-1..16]}. */
    public void clearSolid(int x, int y, int z) {
        int idx = paddedIndex(x, y, z);
        if (idx >= 0) {
            solidBits[idx >>> 6] &= ~(1L << (idx & 63));
        }
    }

    /** Marks cell {@code (x, y, z)} in {@code [-1..16]} as volumetric canopy unless exempt. */
    public void setVolumetricCanopy(int x, int y, int z, boolean exemptVolumetric) {
        if (exemptVolumetric) {
            return;
        }
        int idx = paddedIndex(x, y, z);
        if (idx >= 0) {
            canopyBits[idx >>> 6] |= 1L << (idx & 63);
        }
    }

    void ensureQuadScratch(int count) {
        if (quadBuckets.length < count) {
            int nextCap = Math.max(count, quadBuckets.length * 2);
            quadBuckets = new int[nextCap];
        }
    }

    static int paddedIndex(int x, int y, int z) {
        int px = x + 1;
        int py = y + 1;
        int pz = z + 1;
        if (px < 0 || px >= PADDED_DIM || py < 0 || py >= PADDED_DIM || pz < 0 || pz >= PADDED_DIM) {
            return -1;
        }
        return (py * PADDED_DIM + pz) * PADDED_DIM + px;
    }

    static boolean isBitSet(long[] words, int idx) {
        return idx >= 0 && (words[idx >>> 6] & (1L << (idx & 63))) != 0L;
    }

    /**
     * Zero-allocation primitive SoA buffer for Stream 1 section quads and A2 topological flags.
     */
    public static final class MutableQuadSoa {
        private float[] originX, originY, originZ;
        private int[] packedMeta;
        private float[] edgeUX, edgeUY, edgeUZ;
        private int[] packedColor;
        private float[] edgeVX, edgeVY, edgeVZ;
        private int[] packedLight;
        private float[] uvOriginU, uvOriginV, uvAxisUU, uvAxisUV, uvAxisVU, uvAxisVV;
        private int[] bakedShadeOrAux, auxFlags;
        private int[] lightEmission;
        private boolean[] exemptVolumetric;
        private byte[] categoryClass;
        private int size;

        public MutableQuadSoa(int initialCapacity) {
            int cap = Math.max(16, initialCapacity);
            originX = new float[cap];
            originY = new float[cap];
            originZ = new float[cap];
            packedMeta = new int[cap];
            edgeUX = new float[cap];
            edgeUY = new float[cap];
            edgeUZ = new float[cap];
            packedColor = new int[cap];
            edgeVX = new float[cap];
            edgeVY = new float[cap];
            edgeVZ = new float[cap];
            packedLight = new int[cap];
            uvOriginU = new float[cap];
            uvOriginV = new float[cap];
            uvAxisUU = new float[cap];
            uvAxisUV = new float[cap];
            uvAxisVU = new float[cap];
            uvAxisVV = new float[cap];
            bakedShadeOrAux = new int[cap];
            auxFlags = new int[cap];
            lightEmission = new int[cap];
            exemptVolumetric = new boolean[cap];
            categoryClass = new byte[cap];
        }

        public int size() { return size; }
        public void clear() { size = 0; }
        public void setSize(int newSize) { this.size = Math.clamp(newSize, 0, originX.length); }

        public float originX(int i) { return originX[i]; }
        public float originY(int i) { return originY[i]; }
        public float originZ(int i) { return originZ[i]; }
        public int packedMeta(int i) { return packedMeta[i]; }
        public float edgeUX(int i) { return edgeUX[i]; }
        public float edgeUY(int i) { return edgeUY[i]; }
        public float edgeUZ(int i) { return edgeUZ[i]; }
        public int packedColor(int i) { return packedColor[i]; }
        public float edgeVX(int i) { return edgeVX[i]; }
        public float edgeVY(int i) { return edgeVY[i]; }
        public float edgeVZ(int i) { return edgeVZ[i]; }
        public int packedLight(int i) { return packedLight[i]; }
        public float uvOriginU(int i) { return uvOriginU[i]; }
        public float uvOriginV(int i) { return uvOriginV[i]; }
        public float uvAxisUU(int i) { return uvAxisUU[i]; }
        public float uvAxisUV(int i) { return uvAxisUV[i]; }
        public float uvAxisVU(int i) { return uvAxisVU[i]; }
        public float uvAxisVV(int i) { return uvAxisVV[i]; }
        public int bakedShadeOrAux(int i) { return bakedShadeOrAux[i]; }
        public int auxFlags(int i) { return auxFlags[i]; }
        public int lightEmission(int i) { return lightEmission[i]; }
        public boolean isExemptVolumetric(int i) { return exemptVolumetric[i]; }
        public byte categoryClass(int i) { return categoryClass[i]; }

        public void setPackedMeta(int i, int meta) { packedMeta[i] = meta; }
        public void setPackedColor(int i, int color) { packedColor[i] = color; }

        public void add(
                float ox, float oy, float oz, int meta,
                float eux, float euy, float euz, int color,
                float evx, float evy, float evz, int light,
                float u0, float v0, float uux, float uuy, float uvx, float uvy,
                int shadeAux, int aux,
                int emission, boolean exemptVol, byte catClass
        ) {
            if (size >= originX.length) {
                grow(originX.length * 2);
            }
            int i = size++;
            originX[i] = ox; originY[i] = oy; originZ[i] = oz;
            packedMeta[i] = meta;
            edgeUX[i] = eux; edgeUY[i] = euy; edgeUZ[i] = euz;
            packedColor[i] = color;
            edgeVX[i] = evx; edgeVY[i] = evy; edgeVZ[i] = evz;
            packedLight[i] = light;
            uvOriginU[i] = u0; uvOriginV[i] = v0;
            uvAxisUU[i] = uux; uvAxisUV[i] = uuy;
            uvAxisVU[i] = uvx; uvAxisVV[i] = uvy;
            bakedShadeOrAux[i] = shadeAux;
            auxFlags[i] = aux;
            lightEmission[i] = emission;
            exemptVolumetric[i] = exemptVol;
            categoryClass[i] = catClass;
        }

        void swap(int a, int b) {
            if (a == b) {
                return;
            }
            float fTmp;
            int iTmp;
            boolean bTmp;
            byte yTmp;
            fTmp = originX[a]; originX[a] = originX[b]; originX[b] = fTmp;
            fTmp = originY[a]; originY[a] = originY[b]; originY[b] = fTmp;
            fTmp = originZ[a]; originZ[a] = originZ[b]; originZ[b] = fTmp;
            iTmp = packedMeta[a]; packedMeta[a] = packedMeta[b]; packedMeta[b] = iTmp;
            fTmp = edgeUX[a]; edgeUX[a] = edgeUX[b]; edgeUX[b] = fTmp;
            fTmp = edgeUY[a]; edgeUY[a] = edgeUY[b]; edgeUY[b] = fTmp;
            fTmp = edgeUZ[a]; edgeUZ[a] = edgeUZ[b]; edgeUZ[b] = fTmp;
            iTmp = packedColor[a]; packedColor[a] = packedColor[b]; packedColor[b] = iTmp;
            fTmp = edgeVX[a]; edgeVX[a] = edgeVX[b]; edgeVX[b] = fTmp;
            fTmp = edgeVY[a]; edgeVY[a] = edgeVY[b]; edgeVY[b] = fTmp;
            fTmp = edgeVZ[a]; edgeVZ[a] = edgeVZ[b]; edgeVZ[b] = fTmp;
            iTmp = packedLight[a]; packedLight[a] = packedLight[b]; packedLight[b] = iTmp;
            fTmp = uvOriginU[a]; uvOriginU[a] = uvOriginU[b]; uvOriginU[b] = fTmp;
            fTmp = uvOriginV[a]; uvOriginV[a] = uvOriginV[b]; uvOriginV[b] = fTmp;
            fTmp = uvAxisUU[a]; uvAxisUU[a] = uvAxisUU[b]; uvAxisUU[b] = fTmp;
            fTmp = uvAxisUV[a]; uvAxisUV[a] = uvAxisUV[b]; uvAxisUV[b] = fTmp;
            fTmp = uvAxisVU[a]; uvAxisVU[a] = uvAxisVU[b]; uvAxisVU[b] = fTmp;
            fTmp = uvAxisVV[a]; uvAxisVV[a] = uvAxisVV[b]; uvAxisVV[b] = fTmp;
            iTmp = bakedShadeOrAux[a]; bakedShadeOrAux[a] = bakedShadeOrAux[b]; bakedShadeOrAux[b] = iTmp;
            iTmp = auxFlags[a]; auxFlags[a] = auxFlags[b]; auxFlags[b] = iTmp;
            iTmp = lightEmission[a]; lightEmission[a] = lightEmission[b]; lightEmission[b] = iTmp;
            bTmp = exemptVolumetric[a]; exemptVolumetric[a] = exemptVolumetric[b]; exemptVolumetric[b] = bTmp;
            yTmp = categoryClass[a]; categoryClass[a] = categoryClass[b]; categoryClass[b] = yTmp;
        }

        private void grow(int newCap) {
            originX = Arrays.copyOf(originX, newCap);
            originY = Arrays.copyOf(originY, newCap);
            originZ = Arrays.copyOf(originZ, newCap);
            packedMeta = Arrays.copyOf(packedMeta, newCap);
            edgeUX = Arrays.copyOf(edgeUX, newCap);
            edgeUY = Arrays.copyOf(edgeUY, newCap);
            edgeUZ = Arrays.copyOf(edgeUZ, newCap);
            packedColor = Arrays.copyOf(packedColor, newCap);
            edgeVX = Arrays.copyOf(edgeVX, newCap);
            edgeVY = Arrays.copyOf(edgeVY, newCap);
            edgeVZ = Arrays.copyOf(edgeVZ, newCap);
            packedLight = Arrays.copyOf(packedLight, newCap);
            uvOriginU = Arrays.copyOf(uvOriginU, newCap);
            uvOriginV = Arrays.copyOf(uvOriginV, newCap);
            uvAxisUU = Arrays.copyOf(uvAxisUU, newCap);
            uvAxisUV = Arrays.copyOf(uvAxisUV, newCap);
            uvAxisVU = Arrays.copyOf(uvAxisVU, newCap);
            uvAxisVV = Arrays.copyOf(uvAxisVV, newCap);
            bakedShadeOrAux = Arrays.copyOf(bakedShadeOrAux, newCap);
            auxFlags = Arrays.copyOf(auxFlags, newCap);
            lightEmission = Arrays.copyOf(lightEmission, newCap);
            exemptVolumetric = Arrays.copyOf(exemptVolumetric, newCap);
            categoryClass = Arrays.copyOf(categoryClass, newCap);
        }
    }
}
