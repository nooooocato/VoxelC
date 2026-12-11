package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;

/**
 * Pure-Java O(n) zero-allocation topological Stream 1 classifier backed by {@code 18^3}
 * {@code long[92]} SWAR bit-parallel flood-fill and 3-shell canopy erosion (Track U2b FR-2).
 */
public final class TopologicalQuadClassifier {

    /** Maximum relief depth (2/16 m = 0.125 m) stripped when solid-backed and non-emissive. */
    public static final float SHALLOW_RELIEF_MAX_BLOCKS = 2.0f / 16.0f;
    /** Minimum light emission level exempt from filament/sub-pixel culling with >= 1.0 px clamp. */
    public static final int EMISSIVE_PROTECT_MIN_LIGHT = 4;
    /** Maximum projected diameter (px) below which thin non-emissive filaments cull. */
    public static final float THIN_FILAMENT_CULL_PX = 0.35f;
    /** Distance beyond which static BlockEntity geometry simplifies to proxy boxes. */
    public static final float STATIC_BE_PROXY_MIN_DIST_BLOCKS = 64.0f;

    private static final float EMISSIVE_ENERGY_MIN_PX = 1.0f;
    private static final long[] VALID_MASK = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] RIM_MASK = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MIN_X = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MAX_X = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MIN_Z = new long[Stream1SectionScratch.SWAR_WORDS];
    private static final long[] EXCLUDE_MAX_Z = new long[Stream1SectionScratch.SWAR_WORDS];

    static {
        for (int i = 0; i < Stream1SectionScratch.SWAR_WORDS; i++) {
            EXCLUDE_MIN_X[i] = -1L;
            EXCLUDE_MAX_X[i] = -1L;
            EXCLUDE_MIN_Z[i] = -1L;
            EXCLUDE_MAX_Z[i] = -1L;
        }
        int dim = Stream1SectionScratch.PADDED_DIM;
        for (int py = 0; py < dim; py++) {
            for (int pz = 0; pz < dim; pz++) {
                for (int px = 0; px < dim; px++) {
                    int idx = (py * dim + pz) * dim + px;
                    int w = idx >>> 6;
                    long bit = 1L << (idx & 63);
                    VALID_MASK[w] |= bit;
                    if (px == 0 || px == dim - 1 || py == 0 || py == dim - 1 || pz == 0 || pz == dim - 1) {
                        RIM_MASK[w] |= bit;
                    }
                    if (px == 0) {
                        EXCLUDE_MIN_X[w] &= ~bit;
                    }
                    if (px == dim - 1) {
                        EXCLUDE_MAX_X[w] &= ~bit;
                    }
                    if (pz == 0) {
                        EXCLUDE_MIN_Z[w] &= ~bit;
                    }
                    if (pz == dim - 1) {
                        EXCLUDE_MAX_Z[w] &= ~bit;
                    }
                }
            }
        }
    }

    private TopologicalQuadClassifier() {
    }

    /** Runs {@code 18^3} 6-connected SWAR exterior-air flood-fill on {@code scratch.solidBits}. */
    public static void floodFillExteriorAir(Stream1SectionScratch scratch) {
        long[] solid = scratch.solidBits;
        long[] ext = scratch.exteriorAirBits;
        long[] blocked = scratch.swarBlocked;
        long[] frontier = scratch.swarFrontier;
        long[] next = scratch.swarNext;

        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            long s = solid[w] | ~VALID_MASK[w];
            long seed = RIM_MASK[w] & ~s;
            ext[w] = seed;
            frontier[w] = seed;
            blocked[w] = s | seed;
        }
        while (dilateStep(frontier, blocked, next)) {
            for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
                long f = next[w];
                ext[w] |= f;
                blocked[w] |= f;
                frontier[w] = f;
            }
        }
    }

    /** Returns {@code true} if cell {@code (x, y, z)} in {@code [-1..16]} is exterior-air reachable. */
    public static boolean isExteriorReachable(Stream1SectionScratch scratch, int x, int y, int z) {
        return Stream1SectionScratch.isBitSet(scratch.exteriorAirBits, Stream1SectionScratch.paddedIndex(x, y, z));
    }

    /** Returns {@code true} if non-solid cell {@code (x, y, z)} is sealed away from exterior air. */
    public static boolean isSealedCavityCell(Stream1SectionScratch scratch, int x, int y, int z) {
        int idx = Stream1SectionScratch.paddedIndex(x, y, z);
        if (idx < 0) {
            return false;
        }
        return !Stream1SectionScratch.isBitSet(scratch.solidBits, idx)
                && !Stream1SectionScratch.isBitSet(scratch.exteriorAirBits, idx);
    }

    /**
     * Runs {@code 18^3} SWAR 3-Shell canopy erosion ({@code Shell 0, 1, 2}; {@code Shell >= 3} excluded).
     */
    public static void erodeForestThreeShells(Stream1SectionScratch scratch) {
        long[] solid = scratch.solidBits;
        long[] canopy = scratch.canopyBits;
        long[] nonCanopyAir = scratch.swarFrontier;
        long[] invertMask = scratch.swarBlocked;
        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            nonCanopyAir[w] = VALID_MASK[w] & ~(solid[w] | canopy[w]);
            invertMask[w] = ~canopy[w] | ~VALID_MASK[w];
        }
        dilateStep(nonCanopyAir, invertMask, scratch.shell0Bits);

        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            invertMask[w] = ~canopy[w] | scratch.shell0Bits[w] | ~VALID_MASK[w];
        }
        dilateStep(scratch.shell0Bits, invertMask, scratch.shell1Bits);

        for (int w = 0; w < Stream1SectionScratch.SWAR_WORDS; w++) {
            invertMask[w] = ~canopy[w] | scratch.shell0Bits[w] | scratch.shell1Bits[w] | ~VALID_MASK[w];
        }
        dilateStep(scratch.shell1Bits, invertMask, scratch.shell2Bits);
    }

    /** Returns SWAR canopy shell depth ({@code 0, 1, 2}, or {@code 3} for culled deep core). */
    public static int canopyShellDepth(Stream1SectionScratch scratch, int x, int y, int z) {
        int idx = Stream1SectionScratch.paddedIndex(x, y, z);
        if (idx < 0) {
            return 0;
        }
        if (Stream1SectionScratch.isBitSet(scratch.shell0Bits, idx)) {
            return 0;
        }
        if (Stream1SectionScratch.isBitSet(scratch.shell1Bits, idx)) {
            return 1;
        }
        if (Stream1SectionScratch.isBitSet(scratch.shell2Bits, idx)) {
            return 2;
        }
        return Stream1SectionScratch.isBitSet(scratch.canopyBits, idx) ? 3 : 0;
    }

    /** Returns {@code true} when a non-emissive overlay sits &lt;= 2/16 m outside an adjacent solid block. */
    public static boolean isShallowReliefBacked(
            Stream1SectionScratch scratch,
            float p0x, float p0y, float p0z,
            float p1x, float p1y, float p1z,
            float p3x, float p3y, float p3z,
            int dirHint,
            boolean emissive
    ) {
        if (emissive || dirHint < 0 || dirHint >= 6) {
            return false;
        }
        QuadDirection dir = QuadDirection.fromDir(dirHint);
        float cx = p0x + 0.5f * ((p1x - p0x) + (p3x - p0x));
        float cy = p0y + 0.5f * ((p1y - p0y) + (p3y - p0y));
        float cz = p0z + 0.5f * ((p1z - p0z) + (p3z - p0z));
        int cellX = Math.clamp((int) Math.floor(cx + dir.normalX() * 0.001f), 0, 15);
        int cellY = Math.clamp((int) Math.floor(cy + dir.normalY() * 0.001f), 0, 15);
        int cellZ = Math.clamp((int) Math.floor(cz + dir.normalZ() * 0.001f), 0, 15);
        int backX = cellX - dir.normalX();
        int backY = cellY - dir.normalY();
        int backZ = cellZ - dir.normalZ();
        if (!Stream1SectionScratch.isBitSet(
                scratch.solidBits, Stream1SectionScratch.paddedIndex(backX, backY, backZ))) {
            return false;
        }
        int axis = dir.dir() >>> 1;
        float coord = switch (axis) {
            case 0 -> cx - cellX;
            case 1 -> cy - cellY;
            default -> cz - cellZ;
        };
        int dirSign = dir.normalX() + dir.normalY() + dir.normalZ();
        float offsetFromSolid = dirSign > 0 ? coord : (1.0f - coord);
        return offsetFromSolid >= -1e-4f && offsetFromSolid <= SHALLOW_RELIEF_MAX_BLOCKS + 1e-4f;
    }

    /** Returns {@code true} if a thin filament quad below 0.35 px should be culled cleanly. */
    public static boolean shouldCullThinFilament(
            float areaM2, int lightEmission, int maxLightCoord, boolean structuralLattice) {
        if (structuralLattice || lightEmission >= EMISSIVE_PROTECT_MIN_LIGHT || maxLightCoord >= EMISSIVE_PROTECT_MIN_LIGHT) {
            return false;
        }
        return areaM2 < (THIN_FILAMENT_CULL_PX * 0.05f);
    }

    /** Area-ratio intensity multiplier conserving energy when clamping lights to >= 1.0 px. */
    public static float emissiveEnergyConservationScale(float projectedPxArea) {
        if (!Float.isFinite(projectedPxArea) || projectedPxArea <= 0.0f) {
            return 0.0f;
        }
        return projectedPxArea < EMISSIVE_ENERGY_MIN_PX ? (projectedPxArea / EMISSIVE_ENERGY_MIN_PX) : 1.0f;
    }

    /** Culls inner faces of {@link ModelPrototype#CUBE_GLASS} while preserving outer specular shells. */
    public static boolean shouldCullGlassInnerFace(ModelPrototype proto, int faceDepth) {
        return proto == ModelPrototype.CUBE_GLASS && faceDepth >= 1;
    }

    /** Returns {@code true} when a static BlockEntity should simplify to a proxy box beyond 64 m. */
    public static boolean shouldUseStaticBlockEntityProxy(boolean isStaticBlockEntity, float distanceBlocks) {
        return isStaticBlockEntity && distanceBlocks > STATIC_BE_PROXY_MIN_DIST_BLOCKS;
    }

    /**
     * Classifies, statically culls, applies Forest 3-Shell promotion, and O(n) bucket-sorts quads
     * in-place, writing {@code p0..p3} bounds into {@code scratch} with zero heap allocations.
     */
    public static boolean classifyAndBucketQuads(
            Stream1SectionScratch scratch, Stream1SectionScratch.MutableQuadSoa quads) {
        int n = quads.size();
        if (n <= 0) {
            scratch.boundsValid = false;
            scratch.boundsLow = 0;
            scratch.boundsHigh = 0;
            return false;
        }
        scratch.ensureQuadScratch(n);
        int[] buckets = scratch.quadBuckets;
        int write = 0;

        for (int i = 0; i < n; i++) {
            byte cat = quads.categoryClass(i);
            if (cat == Stream1SectionScratch.CLASS_GLASS_INNER) {
                continue;
            }
            float eux = quads.edgeUX(i), euy = quads.edgeUY(i), euz = quads.edgeUZ(i);
            float evx = quads.edgeVX(i), evy = quads.edgeVY(i), evz = quads.edgeVZ(i);
            float cx = quads.originX(i) + 0.5f * (eux + evx);
            float cy = quads.originY(i) + 0.5f * (euy + evy);
            float cz = quads.originZ(i) + 0.5f * (euz + evz);
            int cellX = Math.clamp((int) Math.floor(cx), 0, 15);
            int cellY = Math.clamp((int) Math.floor(cy), 0, 15);
            int cellZ = Math.clamp((int) Math.floor(cz), 0, 15);

            int emission = quads.lightEmission(i);
            if (emission < EMISSIVE_PROTECT_MIN_LIGHT && isSealedCavityCell(scratch, cellX, cellY, cellZ)) {
                continue;
            }

            int meta = quads.packedMeta(i);
            if (cat == Stream1SectionScratch.CLASS_CANOPY && !quads.isExemptVolumetric(i)) {
                int shell = canopyShellDepth(scratch, cellX, cellY, cellZ);
                if (shell >= 3) {
                    continue;
                }
                if (shell == 1 && GeneralQuadLayout.renderLayer(meta) == GeneralQuadLayout.LAYER_CUTOUT) {
                    meta = GeneralQuadLayout.withRenderLayer(meta, GeneralQuadLayout.LAYER_OPAQUE);
                    meta = GeneralQuadLayout.withShellPorosityAo(meta, true);
                    quads.setPackedMeta(i, meta);
                }
            }

            float areaSq = areaSquared(eux, euy, euz, evx, evy, evz);
            if (cat == Stream1SectionScratch.CLASS_FILAMENT
                    && shouldCullThinFilament((float) Math.sqrt(areaSq), emission, 0, false)) {
                continue;
            }

            if (write != i) {
                quads.swap(write, i);
            }
            buckets[write] = classifySurvivalBucket(meta, cat, emission, areaSq);
            write++;
        }
        quads.setSize(write);
        if (write == 0) {
            scratch.boundsValid = false;
            scratch.boundsLow = 0;
            scratch.boundsHigh = 0;
            return false;
        }

        int[] counts = scratch.bucketCounts;
        counts[0] = 0; counts[1] = 0; counts[2] = 0; counts[3] = 0;
        for (int i = 0; i < write; i++) {
            counts[buckets[i]]++;
        }
        int p0 = counts[0];
        int p1 = p0 + counts[1];
        int p2 = p1 + counts[2];
        int p3 = p2 + counts[3];

        // In-place O(n) Dutch-flag/cycle counting sort by 4 buckets (zero heap allocations).
        int[] offsets = scratch.bucketOffsets;
        int[] cursors = counts;
        offsets[0] = 0; offsets[1] = p0; offsets[2] = p1; offsets[3] = p2;
        cursors[0] = 0; cursors[1] = p0; cursors[2] = p1; cursors[3] = p2;
        int[] ends = scratch.bucketEnds;
        ends[0] = p0; ends[1] = p1; ends[2] = p2; ends[3] = p3;
        for (int b = 0; b < 3; b++) {
            while (cursors[b] < ends[b]) {
                int idx = cursors[b];
                int targetB = buckets[idx];
                if (targetB == b) {
                    cursors[b]++;
                } else {
                    int dst = cursors[targetB]++;
                    quads.swap(idx, dst);
                    int tmpB = buckets[idx];
                    buckets[idx] = buckets[dst];
                    buckets[dst] = tmpB;
                }
            }
        }
        scratch.boundsValid = true;
        scratch.boundsLow = (p0 & 0xFFFF) | ((p1 & 0xFFFF) << 16);
        scratch.boundsHigh = (p2 & 0xFFFF) | ((p3 & 0xFFFF) << 16);
        return true;
    }

    private static int classifySurvivalBucket(int meta, byte cat, int lightEmission, float areaSq) {
        if (lightEmission >= EMISSIVE_PROTECT_MIN_LIGHT
                || GeneralQuadLayout.hasShellPorosityAo(meta)
                || cat == Stream1SectionScratch.CLASS_STRUCTURAL_LATTICE
                || cat == Stream1SectionScratch.CLASS_FLUID_TRANSLUCENT) {
            return 0;
        }
        if (areaSq >= 0.45f * 0.45f) {
            return 1;
        }
        if (areaSq >= 0.18f * 0.18f) {
            return 2;
        }
        return 3;
    }

    private static float areaSquared(float eux, float euy, float euz, float evx, float evy, float evz) {
        float cx = euy * evz - euz * evy;
        float cy = euz * evx - eux * evz;
        float cz = eux * evy - euy * evx;
        return cx * cx + cy * cy + cz * cz;
    }

    private static boolean dilateStep(long[] frontier, long[] blocked, long[] nextOut) {
        boolean anyChanged = false;
        int n = Stream1SectionScratch.SWAR_WORDS;
        for (int w = 0; w < n; w++) {
            long curr = frontier[w];
            long prev = w > 0 ? frontier[w - 1] : 0L;
            long nextW = w + 1 < n ? frontier[w + 1] : 0L;
            long xPlus = ((curr << 1) | (prev >>> 63)) & EXCLUDE_MIN_X[w];
            long xMinus = ((curr >>> 1) | (nextW << 63)) & EXCLUDE_MAX_X[w];
            long zPlus = ((curr << 18) | (prev >>> 46)) & EXCLUDE_MIN_Z[w];
            long zMinus = ((curr >>> 18) | (nextW << 46)) & EXCLUDE_MAX_Z[w];
            long yPlus = (w >= 5 ? (frontier[w - 5] << 4) : 0L) | (w >= 6 ? (frontier[w - 6] >>> 60) : 0L);
            long yMinus = (w + 5 < n ? (frontier[w + 5] >>> 4) : 0L) | (w + 6 < n ? (frontier[w + 6] << 60) : 0L);
            long grown = (xPlus | xMinus | zPlus | zMinus | yPlus | yMinus) & VALID_MASK[w] & ~blocked[w];
            nextOut[w] = grown;
            if (grown != 0L) {
                anyChanged = true;
            }
        }
        return anyChanged;
    }
}
