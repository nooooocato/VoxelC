package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.Arrays;
import java.util.Objects;

/**
 * Pure stateless {@code DERIVED} Clip-Derived Child builder ({@code Track L-1a FR-1}): synthesizes
 * an ephemeral memory-only child node clipped directly from a RAM-cached {@link
 * VclodV5Codec.PageNodeEntry} parent when a coarse super-node straddles the live {@code L0} RD edge
 * and non-{@code L0} siblings lack native {@code L1} data.
 *
 * <p>Hard invariants enforced:
 *
 * <ul>
 *   <li><b>Bit-exact {@code topDrop4} preservation</b>: retains the parent's {@code cellShift} and
 *       never rescales quantized {@code topDrop4} nibbles ({@code word1[21:18]}).
 *   <li><b>Exposed boundary {@code floorSkirtDown}</b>: stamps {@link
 *       QuadData#FLAG_FLOOR_SKIRT_DOWN} on horizontal boundary side quads and synthesizes {@code
 *       floorSkirtDown} edge skirts along exposed sibling edges under clipped {@code +Y} surfaces.
 *   <li><b>Strict memory-only lifecycle</b>: always flags {@code derivedChild = true}; never
 *       persisted to {@code .vclod5} disk or folded into parent rollups.
 * </ul>
 */
public final class ClipDerivedChildBuilder {

    private static final int[] EMPTY_INTS = new int[0];

    private ClipDerivedChildBuilder() {}

    /** Immutable memory-only synthesized Clip-Derived Child payload. */
    public record ClipDerivedChild(
            long tieredNodeKey,
            long canonicalSpatialKey,
            long parentCanonicalKey,
            int childNodeShift,
            int retainedCellShift,
            int retainedLodLevel,
            boolean fine1m,
            boolean derivedChild,
            int exposedBoundaryFaceMask6,
            int[] packedVoxelQuads,
            int[] localBiomePalette,
            byte uniformLight,
            short minWorldY,
            short maxWorldY,
            int emittedSkirtQuadCount) {
        public ClipDerivedChild {
            if (!derivedChild) {
                throw new IllegalArgumentException(
                        "ClipDerivedChild must strictly have derivedChild == true");
            }
            packedVoxelQuads = packedVoxelQuads != null ? packedVoxelQuads.clone() : EMPTY_INTS;
            localBiomePalette = localBiomePalette != null ? localBiomePalette.clone() : EMPTY_INTS;
        }

        @Override
        public int[] packedVoxelQuads() {
            return packedVoxelQuads.length == 0 ? EMPTY_INTS : packedVoxelQuads.clone();
        }

        @Override
        public int[] localBiomePalette() {
            return localBiomePalette.length == 0 ? EMPTY_INTS : localBiomePalette.clone();
        }

        /** Returns the number of clipped + skirt Stream-0 voxel quads. */
        public int voxelQuadCount() {
            return packedVoxelQuads.length >>> 1;
        }

        /**
         * Creates a frozen {@code C-0} {@link UploadTicket} strictly marked {@code derivedChild =
         * true}.
         */
        public UploadTicket toUploadTicket(long submissionFrame, boolean replacesExistingSlot) {
            return new UploadTicket(
                    tieredNodeKey,
                    retainedLodLevel,
                    childNodeShift,
                    fine1m,
                    true,
                    replacesExistingSlot,
                    voxelQuadCount(),
                    0,
                    submissionFrame);
        }
    }

    /**
     * Synthesizes a memory-only {@link ClipDerivedChild} for {@code targetChildKey} clipped from
     * RAM-cached {@code parentEntry}, preserving parent {@code cellShift} and {@code topDrop4}
     * bit-for-bit and emitting {@code floorSkirtDown} edge faces along {@code
     * exposedSiblingFaceMask6}.
     *
     * @param parentEntry RAM-cached coarse parent {@link VclodV5Codec.PageNodeEntry}
     * @param targetChildKey target child key (tier bits automatically stripped before geometry
     *     lookup)
     * @param exposedSiblingFaceMask6 6-bit {@link QuadDirection#dir()} bitmask of exposed sibling
     *     boundaries
     * @return synthesized memory-only {@link ClipDerivedChild}
     */
    public static ClipDerivedChild buildFromParent(
            VclodV5Codec.PageNodeEntry parentEntry,
            long targetChildKey,
            int exposedSiblingFaceMask6) {
        Objects.requireNonNull(parentEntry, "parentEntry");
        long parentCanonical = PackedNodeKey.stripTier(parentEntry.nodeKey());
        long childCanonical = PackedNodeKey.stripTier(targetChildKey);
        int parentShift = PackedNodeKey.nodeShift(parentCanonical);
        int childShift = PackedNodeKey.nodeShift(childCanonical);
        if (childShift >= parentShift) {
            throw new IllegalArgumentException(
                    "Child nodeShift ("
                            + childShift
                            + ") must be strictly less than parent nodeShift ("
                            + parentShift
                            + ")");
        }

        int pSecX = PackedNodeKey.originSectionX(parentCanonical);
        int pSecY = PackedNodeKey.originSectionY(parentCanonical);
        int pSecZ = PackedNodeKey.originSectionZ(parentCanonical);
        int pExtentSec = PackedNodeKey.extentSections(parentCanonical);

        int cSecX = PackedNodeKey.originSectionX(childCanonical);
        int cSecY = PackedNodeKey.originSectionY(childCanonical);
        int cSecZ = PackedNodeKey.originSectionZ(childCanonical);
        int cExtentSec = PackedNodeKey.extentSections(childCanonical);

        if (cSecX < pSecX
                || cSecX + cExtentSec > pSecX + pExtentSec
                || cSecY < pSecY
                || cSecY + cExtentSec > pSecY + pExtentSec
                || cSecZ < pSecZ
                || cSecZ + cExtentSec > pSecZ + pExtentSec) {
            throw new IllegalArgumentException("Target child lies outside parent node bounds");
        }

        int parentLod = Math.clamp(parentEntry.lodLevel() & 0x7F, 1, 4);
        boolean parentFine1m = parentEntry.fine1m();
        int retainedCellShift = parentFine1m ? 0 : parentLod;

        int minCellX = ((cSecX - pSecX) << 4) >> retainedCellShift;
        int minCellY = ((cSecY - pSecY) << 4) >> retainedCellShift;
        int minCellZ = ((cSecZ - pSecZ) << 4) >> retainedCellShift;
        int spanCells = Math.max(1, (cExtentSec << 4) >> retainedCellShift);
        int maxCellX = minCellX + spanCells;
        int maxCellY = minCellY + spanCells;
        int maxCellZ = minCellZ + spanCells;

        int[] srcQuads = parentEntry.packedVoxelQuads();
        int srcCount = srcQuads.length >>> 1;
        int[][] bucketQuads = new int[6][];
        int[] bucketCounts = new int[6];
        int initialCap = Math.max(8, srcCount);
        for (int d = 0; d < 6; d++) {
            bucketQuads[d] = new int[initialCap];
        }

        int emittedSkirts = 0;
        for (int i = 0; i < srcCount; i++) {
            int w0 = srcQuads[i * 2];
            int w1 = srcQuads[i * 2 + 1];
            int x = w0 & 0xF;
            int y = (w0 >>> 4) & 0xF;
            int z = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int dir = (w0 >>> 20) & 0x7;
            if (dir > 5) {
                continue;
            }
            int preservedUpper0 = w0 & 0xFF80_0000; // biomeTint [31] + cornerAo/macroLight [30:23]

            switch (dir) {
                case 0, 1 -> { // EAST (+X), WEST (-X): slice = x, U = +Z, V = +Y
                    if (x < minCellX || x >= maxCellX) {
                        continue;
                    }
                    int cz0 = Math.max(z, minCellZ);
                    int cz1 = Math.min(z + w, maxCellZ);
                    int cy0 = Math.max(y, minCellY);
                    int cy1 = Math.min(y + h, maxCellY);
                    if (cz0 >= cz1 || cy0 >= cy1) {
                        continue;
                    }
                    int lx = x - minCellX;
                    int ly = cy0 - minCellY;
                    int lz = cz0 - minCellZ;
                    int cw = cz1 - cz0;
                    int ch = cy1 - cy0;
                    int outW1 = w1;
                    boolean onExposedEdge =
                            ((exposedSiblingFaceMask6 & (1 << dir)) != 0)
                                    && ((dir == 0 && lx == spanCells - 1) || (dir == 1 && lx == 0));
                    if (onExposedEdge && ly == 0) {
                        outW1 |= QuadData.FLAG_FLOOR_SKIRT_DOWN;
                        emittedSkirts++;
                    }
                    int outW0 = packClippedWord0(lx, ly, lz, cw, ch, dir, preservedUpper0);
                    appendBucket(bucketQuads, bucketCounts, dir, outW0, outW1);
                }
                case 2, 3 -> { // UP (+Y), DOWN (-Y): slice = y, U = +X, V = +Z
                    if (y < minCellY || y >= maxCellY) {
                        continue;
                    }
                    int cx0 = Math.max(x, minCellX);
                    int cx1 = Math.min(x + w, maxCellX);
                    int cz0 = Math.max(z, minCellZ);
                    int cz1 = Math.min(z + h, maxCellZ);
                    if (cx0 >= cx1 || cz0 >= cz1) {
                        continue;
                    }
                    int lx = cx0 - minCellX;
                    int ly = y - minCellY;
                    int lz = cz0 - minCellZ;
                    int cw = cx1 - cx0;
                    int ch = cz1 - cz0;
                    int outW0 = packClippedWord0(lx, ly, lz, cw, ch, dir, preservedUpper0);
                    appendBucket(bucketQuads, bucketCounts, dir, outW0, w1);
                    if (dir == 2 && (exposedSiblingFaceMask6 & 0b110011) != 0) {
                        emittedSkirts +=
                                emitExposedUpEdgeSkirts(
                                        bucketQuads,
                                        bucketCounts,
                                        exposedSiblingFaceMask6,
                                        lx,
                                        ly,
                                        lz,
                                        cw,
                                        ch,
                                        spanCells,
                                        preservedUpper0,
                                        w1);
                    }
                }
                case 4, 5 -> { // SOUTH (+Z), NORTH (-Z): slice = z, U = +X, V = +Y
                    if (z < minCellZ || z >= maxCellZ) {
                        continue;
                    }
                    int cx0 = Math.max(x, minCellX);
                    int cx1 = Math.min(x + w, maxCellX);
                    int cy0 = Math.max(y, minCellY);
                    int cy1 = Math.min(y + h, maxCellY);
                    if (cx0 >= cx1 || cy0 >= cy1) {
                        continue;
                    }
                    int lx = cx0 - minCellX;
                    int ly = cy0 - minCellY;
                    int lz = z - minCellZ;
                    int cw = cx1 - cx0;
                    int ch = cy1 - cy0;
                    int outW1 = w1;
                    boolean onExposedEdge =
                            ((exposedSiblingFaceMask6 & (1 << dir)) != 0)
                                    && ((dir == 4 && lz == spanCells - 1) || (dir == 5 && lz == 0));
                    if (onExposedEdge && ly == 0) {
                        outW1 |= QuadData.FLAG_FLOOR_SKIRT_DOWN;
                        emittedSkirts++;
                    }
                    int outW0 = packClippedWord0(lx, ly, lz, cw, ch, dir, preservedUpper0);
                    appendBucket(bucketQuads, bucketCounts, dir, outW0, outW1);
                }
                default -> {
                    // Unreachable (dir guarded <= 5)
                }
            }
        }

        int totalQuads = 0;
        for (int d = 0; d < 6; d++) {
            totalQuads += bucketCounts[d];
        }
        int[] packed = totalQuads == 0 ? EMPTY_INTS : new int[totalQuads * 2];
        int writePos = 0;
        for (int d = 0; d < 6; d++) {
            int ints = bucketCounts[d] * 2;
            if (ints > 0) {
                System.arraycopy(bucketQuads[d], 0, packed, writePos, ints);
                writePos += ints;
            }
        }

        int[] childPalette = compactReferencedBiomePalette(packed, parentEntry.localBiomePalette());

        ResidencyTier childTier = childShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        long tieredChildKey = PackedNodeKey.withTier(childCanonical, childTier);
        short childMinY = (short) Math.max(parentEntry.minWorldY(), cSecY * 16);
        short childMaxY = (short) Math.min(parentEntry.maxWorldY(), (cSecY + cExtentSec) * 16);
        if (childMaxY < childMinY) {
            childMinY = (short) (cSecY * 16);
            childMaxY = (short) ((cSecY + cExtentSec) * 16);
        }

        return new ClipDerivedChild(
                tieredChildKey,
                childCanonical,
                parentCanonical,
                childShift,
                retainedCellShift,
                parentLod,
                parentFine1m,
                true,
                exposedSiblingFaceMask6 & 0x3F,
                packed,
                childPalette,
                parentEntry.uniformLight(),
                childMinY,
                childMaxY,
                emittedSkirts);
    }

    /**
     * Compacts the clipped child's biome palette to only entries actually referenced by
     * tinted/flora-splat quads, remapping quad {@code biomeColorIdx} bits in-place. Mirrors {@code
     * SectionPayloadPacker}: when {@code <= 1} effective entry is referenced (i.e. zero non-white
     * tints or only default-white slot 0 {@code 0xFFFFFFFF}), returns {@link #EMPTY_INTS} so the
     * GPU section emits {@code BIOME_PALETTE_SLOT_NONE} without consuming a {@code BIOME_PALETTE}
     * pool slot.
     */
    private static int[] compactReferencedBiomePalette(int[] packedQuads, int[] parentPalette) {
        int quadCount = packedQuads.length >>> 1;
        if (quadCount == 0 || parentPalette == null || parentPalette.length == 0) {
            clearQuadBiomeIndices(packedQuads);
            return EMPTY_INTS;
        }
        int[] compact = new int[Math.min(256, parentPalette.length + 1)];
        compact[0] = 0xFFFFFFFF;
        int compactCount = 1;
        for (int i = 0; i < quadCount; i++) {
            int w0 = packedQuads[i * 2];
            int w1 = packedQuads[i * 2 + 1];
            boolean usesPalette =
                    (w0 & QuadData.FLAG_BIOME_TINT) != 0 || (w1 & QuadData.FLAG_FLORA_SPLAT) != 0;
            if (!usesPalette) {
                packedQuads[i * 2 + 1] = w1 & 0x00FF_FFFF;
                continue;
            }
            int oldIdx = (w1 >>> 24) & 0xFF;
            int argb = oldIdx < parentPalette.length ? parentPalette[oldIdx] : 0xFFFFFFFF;
            if (argb == 0xFFFFFFFF) {
                packedQuads[i * 2 + 1] = w1 & 0x00FF_FFFF;
                continue;
            }
            int mappedIdx = -1;
            for (int c = 1; c < compactCount; c++) {
                if (compact[c] == argb) {
                    mappedIdx = c;
                    break;
                }
            }
            if (mappedIdx < 0) {
                if (compactCount < 256) {
                    if (compactCount == compact.length) {
                        compact = Arrays.copyOf(compact, Math.min(256, compact.length << 1));
                    }
                    mappedIdx = compactCount;
                    compact[compactCount++] = argb;
                } else {
                    mappedIdx = 0;
                }
            }
            packedQuads[i * 2 + 1] = (w1 & 0x00FF_FFFF) | ((mappedIdx & 0xFF) << 24);
        }
        if (compactCount <= 1) {
            return EMPTY_INTS;
        }
        return compactCount == compact.length ? compact : Arrays.copyOf(compact, compactCount);
    }

    private static void clearQuadBiomeIndices(int[] packedQuads) {
        for (int i = 1; i < packedQuads.length; i += 2) {
            packedQuads[i] &= 0x00FF_FFFF;
        }
    }

    /**
     * Computes a 64-bit coarse {@code 4×4×4} cell-cube occupancy mask over the {@code 16×16×16}
     * local cell grid of {@code entry} (bit {@code (by << 4) | (bz << 2) | bx}).
     *
     * <p>Computed once off-thread during super-node page decode so {@link
     * #hasClippedQuadsInChildBounds} answers {@code L2->L1}, {@code L3->L2}, and {@code L4->L3}
     * queries in exact O(1) without scanning quads on the Render Thread.
     */
    public static long computeSubCellMask64(VclodV5Codec.PageNodeEntry entry) {
        if (entry == null) {
            return 0L;
        }
        int[] srcQuads = entry.packedVoxelQuads();
        int srcCount = srcQuads.length >>> 1;
        if (srcCount == 0) {
            return 0L;
        }
        long mask = 0L;
        for (int i = 0; i < srcCount; i++) {
            int w0 = srcQuads[i * 2];
            int dir = (w0 >>> 20) & 0x7;
            if (dir > 5) {
                continue;
            }
            int x = w0 & 0xF;
            int y = (w0 >>> 4) & 0xF;
            int z = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int bx0;
            int bx1;
            int by0;
            int by1;
            int bz0;
            int bz1;
            switch (dir) {
                case 0, 1 -> {
                    bx0 = x >>> 2;
                    bx1 = bx0;
                    bz0 = z >>> 2;
                    bz1 = Math.min(3, (z + w - 1) >>> 2);
                    by0 = y >>> 2;
                    by1 = Math.min(3, (y + h - 1) >>> 2);
                }
                case 2, 3 -> {
                    by0 = y >>> 2;
                    by1 = by0;
                    bx0 = x >>> 2;
                    bx1 = Math.min(3, (x + w - 1) >>> 2);
                    bz0 = z >>> 2;
                    bz1 = Math.min(3, (z + h - 1) >>> 2);
                }
                default -> {
                    bz0 = z >>> 2;
                    bz1 = bz0;
                    bx0 = x >>> 2;
                    bx1 = Math.min(3, (x + w - 1) >>> 2);
                    by0 = y >>> 2;
                    by1 = Math.min(3, (y + h - 1) >>> 2);
                }
            }
            for (int by = by0; by <= by1; by++) {
                int yShift = by << 4;
                for (int bz = bz0; bz <= bz1; bz++) {
                    int yzShift = yShift | (bz << 2);
                    for (int bx = bx0; bx <= bx1; bx++) {
                        mask |= 1L << (yzShift | bx);
                    }
                }
            }
        }
        return mask;
    }

    /**
     * Precomputes an exact {@code 16×16×16} ({@code 4,096}-bit = {@code long[64]}) occupancy mask
     * covering every cell overlapped by any packed voxel quad in {@code entry}.
     *
     * <p>Computed once off-thread during super-node page decode so {@link
     * #hasClippedQuadsInChildBounds} answers arbitrary {@code spanCells = 1..16} child-box queries
     * (including {@code L4 -> L0} single sections in {@code classifyL0Coverage}) in O(1) without
     * linearly scanning parent quads.
     */
    public static long[] computeExactCellMask4096(VclodV5Codec.PageNodeEntry entry) {
        if (entry == null) {
            return null;
        }
        int[] srcQuads = entry.packedVoxelQuads();
        int srcCount = srcQuads.length >>> 1;
        if (srcCount == 0) {
            return null;
        }
        long[] mask = new long[64];
        for (int i = 0; i < srcCount; i++) {
            int w0 = srcQuads[i * 2];
            int dir = (w0 >>> 20) & 0x7;
            if (dir > 5) {
                continue;
            }
            int x = w0 & 0xF;
            int y = (w0 >>> 4) & 0xF;
            int z = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int x0, x1, y0, y1, z0, z1;
            switch (dir) {
                case 0, 1 -> {
                    x0 = x;
                    x1 = x;
                    z0 = z;
                    z1 = Math.min(15, z + w - 1);
                    y0 = y;
                    y1 = Math.min(15, y + h - 1);
                }
                case 2, 3 -> {
                    y0 = y;
                    y1 = y;
                    x0 = x;
                    x1 = Math.min(15, x + w - 1);
                    z0 = z;
                    z1 = Math.min(15, z + h - 1);
                }
                default -> {
                    z0 = z;
                    z1 = z;
                    x0 = x;
                    x1 = Math.min(15, x + w - 1);
                    y0 = y;
                    y1 = Math.min(15, y + h - 1);
                }
            }
            int xRowBits = ((1 << (x1 - x0 + 1)) - 1) << x0;
            for (int cy = y0; cy <= y1; cy++) {
                int yWordBase = cy << 2;
                for (int cz = z0; cz <= z1; cz++) {
                    mask[yWordBase | (cz >>> 2)] |= ((long) xRowBits) << ((cz & 3) << 4);
                }
            }
        }
        return mask;
    }

    /**
     * Zero-allocation exact predicate matching {@link #buildFromParent} ({@code voxelQuadCount() >
     * 0}): returns {@code true} iff at least one packed voxel quad in {@code parentEntry} clips
     * into {@code targetChildKey}'s bounds.
     */
    public static boolean hasClippedQuadsInChildBounds(
            VclodV5Codec.PageNodeEntry parentEntry, long targetChildKey) {
        return hasClippedQuadsInChildBounds(parentEntry, -1L, false, null, targetChildKey);
    }

    /**
     * O(1)-accelerated exact predicate using a precomputed {@link #computeSubCellMask64} bitmask.
     */
    public static boolean hasClippedQuadsInChildBounds(
            VclodV5Codec.PageNodeEntry parentEntry, long subCellMask64, long targetChildKey) {
        return hasClippedQuadsInChildBounds(parentEntry, subCellMask64, true, null, targetChildKey);
    }

    /**
     * Full O(1) exact predicate using both {@link #computeSubCellMask64} and {@link
     * #computeExactCellMask4096}.
     */
    public static boolean hasClippedQuadsInChildBounds(
            VclodV5Codec.PageNodeEntry parentEntry,
            long subCellMask64,
            long[] exactCellMask4096,
            long targetChildKey) {
        return hasClippedQuadsInChildBounds(
                parentEntry, subCellMask64, true, exactCellMask4096, targetChildKey);
    }

    /**
     * O(1) zero-allocation 2D chunk-column coverage check across the entire vertical span of {@code
     * parentEntry}: returns {@code true} iff {@code parentEntry} carries at least one voxel quad
     * (or macro card fallback) inside chunk column {@code (chunkX, chunkZ)}.
     *
     * <p>Used during partial-flush fallback handoff so freshly-unloaded unrolled columns are never
     * overwritten by a stale partial super-node while underground occluded sections inside an
     * already-rolled column never false-negative.
     */
    public static boolean hasClippedQuadsInColumn(
            VclodV5Codec.PageNodeEntry parentEntry,
            long[] exactCellMask4096,
            int chunkX,
            int chunkZ) {
        if (parentEntry == null) {
            return false;
        }
        long parentCanonical = PackedNodeKey.stripTier(parentEntry.nodeKey());
        int pSecX = PackedNodeKey.originSectionX(parentCanonical);
        int pSecZ = PackedNodeKey.originSectionZ(parentCanonical);
        int pExtentSec = PackedNodeKey.extentSections(parentCanonical);
        if (chunkX < pSecX
                || chunkX >= pSecX + pExtentSec
                || chunkZ < pSecZ
                || chunkZ >= pSecZ + pExtentSec) {
            return false;
        }
        int parentLod = Math.clamp(parentEntry.lodLevel() & 0x7F, 1, 4);
        int retainedCellShift = parentEntry.fine1m() ? 0 : parentLod;
        int minCellX = ((chunkX - pSecX) << 4) >> retainedCellShift;
        int minCellZ = ((chunkZ - pSecZ) << 4) >> retainedCellShift;
        int spanCells = Math.max(1, 16 >> retainedCellShift);
        int maxCellZ = Math.min(16, minCellZ + spanCells);
        if (exactCellMask4096 != null && exactCellMask4096.length == 64) {
            int xRowBits = ((1 << spanCells) - 1) << minCellX;
            for (int cy = 0; cy < 16; cy++) {
                int yWordBase = cy << 2;
                for (int cz = minCellZ; cz < maxCellZ; cz++) {
                    if ((exactCellMask4096[yWordBase | (cz >>> 2)]
                                    & (((long) xRowBits) << ((cz & 3) << 4)))
                            != 0L) {
                        return true;
                    }
                }
            }
            return parentEntry.packedVoxelQuads().length == 0
                    && parentEntry.macroCards16().length > 0;
        }
        int[] srcQuads = parentEntry.packedVoxelQuads();
        int srcCount = srcQuads.length >>> 1;
        int maxCellX = Math.min(16, minCellX + spanCells);
        for (int i = 0; i < srcCount; i++) {
            if (quadOverlapsCellBox(
                    srcQuads[i * 2], minCellX, maxCellX, 0, 16, minCellZ, maxCellZ)) {
                return true;
            }
        }
        return srcCount == 0 && parentEntry.macroCards16().length > 0;
    }

    private static boolean hasClippedQuadsInChildBounds(
            VclodV5Codec.PageNodeEntry parentEntry,
            long subCellMask64,
            boolean hasPrecomputedMask,
            long[] exactCellMask4096,
            long targetChildKey) {
        if (parentEntry == null) {
            return false;
        }
        if (hasPrecomputedMask && subCellMask64 == 0L) {
            return false;
        }
        int[] srcQuads = parentEntry.packedVoxelQuads();
        int srcCount = srcQuads.length >>> 1;
        if (srcCount == 0) {
            return false;
        }
        long parentCanonical = PackedNodeKey.stripTier(parentEntry.nodeKey());
        long childCanonical = PackedNodeKey.stripTier(targetChildKey);
        int parentShift = PackedNodeKey.nodeShift(parentCanonical);
        int childShift = PackedNodeKey.nodeShift(childCanonical);
        if (childShift >= parentShift) {
            return false;
        }
        int pSecX = PackedNodeKey.originSectionX(parentCanonical);
        int pSecY = PackedNodeKey.originSectionY(parentCanonical);
        int pSecZ = PackedNodeKey.originSectionZ(parentCanonical);
        int pExtentSec = PackedNodeKey.extentSections(parentCanonical);
        int cSecX = PackedNodeKey.originSectionX(childCanonical);
        int cSecY = PackedNodeKey.originSectionY(childCanonical);
        int cSecZ = PackedNodeKey.originSectionZ(childCanonical);
        int cExtentSec = PackedNodeKey.extentSections(childCanonical);
        if (cSecX < pSecX
                || cSecX + cExtentSec > pSecX + pExtentSec
                || cSecY < pSecY
                || cSecY + cExtentSec > pSecY + pExtentSec
                || cSecZ < pSecZ
                || cSecZ + cExtentSec > pSecZ + pExtentSec) {
            return false;
        }
        int childMinWorldY = cSecY << 4;
        int childMaxWorldY = ((cSecY + cExtentSec) << 4) - 1;
        if (childMaxWorldY < parentEntry.minWorldY() || childMinWorldY > parentEntry.maxWorldY()) {
            return false;
        }
        int parentLod = Math.clamp(parentEntry.lodLevel() & 0x7F, 1, 4);
        int retainedCellShift = parentEntry.fine1m() ? 0 : parentLod;
        int minCellX = ((cSecX - pSecX) << 4) >> retainedCellShift;
        int minCellY = ((cSecY - pSecY) << 4) >> retainedCellShift;
        int minCellZ = ((cSecZ - pSecZ) << 4) >> retainedCellShift;
        int spanCells = Math.max(1, (cExtentSec << 4) >> retainedCellShift);
        int maxCellX = minCellX + spanCells;
        int maxCellY = minCellY + spanCells;
        int maxCellZ = minCellZ + spanCells;
        if (hasPrecomputedMask) {
            int bx0 = minCellX >>> 2;
            int bx1 = Math.min(3, (maxCellX - 1) >>> 2);
            int by0 = minCellY >>> 2;
            int by1 = Math.min(3, (maxCellY - 1) >>> 2);
            int bz0 = minCellZ >>> 2;
            int bz1 = Math.min(3, (maxCellZ - 1) >>> 2);
            long queryMask = 0L;
            for (int by = by0; by <= by1; by++) {
                int yShift = by << 4;
                for (int bz = bz0; bz <= bz1; bz++) {
                    int yzShift = yShift | (bz << 2);
                    for (int bx = bx0; bx <= bx1; bx++) {
                        queryMask |= 1L << (yzShift | bx);
                    }
                }
            }
            if ((subCellMask64 & queryMask) == 0L) {
                return false;
            }
            if (((minCellX | maxCellX | minCellY | maxCellY | minCellZ | maxCellZ) & 3) == 0) {
                return true;
            }
        }
        if (exactCellMask4096 != null && exactCellMask4096.length == 64) {
            if (spanCells == 1) {
                int cellIdx = (minCellY << 8) | (minCellZ << 4) | minCellX;
                return (exactCellMask4096[cellIdx >>> 6] & (1L << (cellIdx & 63))) != 0L;
            }
            int xRowBits = ((1 << spanCells) - 1) << minCellX;
            for (int cy = minCellY; cy < maxCellY; cy++) {
                int yWordBase = cy << 2;
                for (int cz = minCellZ; cz < maxCellZ; cz++) {
                    if ((exactCellMask4096[yWordBase | (cz >>> 2)]
                                    & (((long) xRowBits) << ((cz & 3) << 4)))
                            != 0L) {
                        return true;
                    }
                }
            }
            return false;
        }
        for (int i = 0; i < srcCount; i++) {
            if (quadOverlapsCellBox(
                    srcQuads[i * 2], minCellX, maxCellX, minCellY, maxCellY, minCellZ, maxCellZ)) {
                return true;
            }
        }
        return false;
    }

    private static boolean quadOverlapsCellBox(
            int w0,
            int minCellX,
            int maxCellX,
            int minCellY,
            int maxCellY,
            int minCellZ,
            int maxCellZ) {
        int dir = (w0 >>> 20) & 0x7;
        if (dir > 5) {
            return false;
        }
        int x = w0 & 0xF;
        int y = (w0 >>> 4) & 0xF;
        int z = (w0 >>> 8) & 0xF;
        int w = ((w0 >>> 12) & 0xF) + 1;
        int h = ((w0 >>> 16) & 0xF) + 1;
        return switch (dir) {
            case 0, 1 ->
                    x >= minCellX
                            && x < maxCellX
                            && Math.max(z, minCellZ) < Math.min(z + w, maxCellZ)
                            && Math.max(y, minCellY) < Math.min(y + h, maxCellY);
            case 2, 3 ->
                    y >= minCellY
                            && y < maxCellY
                            && Math.max(x, minCellX) < Math.min(x + w, maxCellX)
                            && Math.max(z, minCellZ) < Math.min(z + h, maxCellZ);
            case 4, 5 ->
                    z >= minCellZ
                            && z < maxCellZ
                            && Math.max(x, minCellX) < Math.min(x + w, maxCellX)
                            && Math.max(y, minCellY) < Math.min(y + h, maxCellY);
            default -> false;
        };
    }

    private static int emitExposedUpEdgeSkirts(
            int[][] bucketQuads,
            int[] bucketCounts,
            int exposedMask6,
            int lx,
            int ly,
            int lz,
            int cw,
            int ch,
            int spanCells,
            int preservedUpper0,
            int upWord1) {
        // Retain topDrop4, fluidInset, porosityAo2, materialId, biomeColorIdx bit-for-bit; set
        // FLAG_FLOOR_SKIRT_DOWN.
        int skirtW1 = upWord1 | QuadData.FLAG_FLOOR_SKIRT_DOWN;
        int emitted = 0;
        // EAST (+X) exposed sibling boundary at lx + cw == spanCells
        if ((exposedMask6 & (1 << QuadDirection.EAST.dir())) != 0 && lx + cw == spanCells) {
            int w0 =
                    packClippedWord0(
                            spanCells - 1,
                            ly,
                            lz,
                            ch,
                            1,
                            QuadDirection.EAST.dir(),
                            preservedUpper0);
            appendBucket(bucketQuads, bucketCounts, QuadDirection.EAST.dir(), w0, skirtW1);
            emitted++;
        }
        // WEST (-X) exposed sibling boundary at lx == 0
        if ((exposedMask6 & (1 << QuadDirection.WEST.dir())) != 0 && lx == 0) {
            int w0 = packClippedWord0(0, ly, lz, ch, 1, QuadDirection.WEST.dir(), preservedUpper0);
            appendBucket(bucketQuads, bucketCounts, QuadDirection.WEST.dir(), w0, skirtW1);
            emitted++;
        }
        // SOUTH (+Z) exposed sibling boundary at lz + ch == spanCells
        if ((exposedMask6 & (1 << QuadDirection.SOUTH.dir())) != 0 && lz + ch == spanCells) {
            int w0 =
                    packClippedWord0(
                            lx,
                            ly,
                            spanCells - 1,
                            cw,
                            1,
                            QuadDirection.SOUTH.dir(),
                            preservedUpper0);
            appendBucket(bucketQuads, bucketCounts, QuadDirection.SOUTH.dir(), w0, skirtW1);
            emitted++;
        }
        // NORTH (-Z) exposed sibling boundary at lz == 0
        if ((exposedMask6 & (1 << QuadDirection.NORTH.dir())) != 0 && lz == 0) {
            int w0 = packClippedWord0(lx, ly, 0, cw, 1, QuadDirection.NORTH.dir(), preservedUpper0);
            appendBucket(bucketQuads, bucketCounts, QuadDirection.NORTH.dir(), w0, skirtW1);
            emitted++;
        }
        return emitted;
    }

    private static int packClippedWord0(
            int x, int y, int z, int w, int h, int dir, int preservedUpper0) {
        return (x & 0xF)
                | ((y & 0xF) << 4)
                | ((z & 0xF) << 8)
                | (((w - 1) & 0xF) << 12)
                | (((h - 1) & 0xF) << 16)
                | ((dir & 0x7) << 20)
                | preservedUpper0;
    }

    private static void appendBucket(int[][] buckets, int[] counts, int dir, int w0, int w1) {
        int c = counts[dir];
        int needed = (c + 1) * 2;
        if (needed > buckets[dir].length) {
            buckets[dir] = Arrays.copyOf(buckets[dir], Math.max(needed, buckets[dir].length * 2));
        }
        buckets[dir][c * 2] = w0;
        buckets[dir][c * 2 + 1] = w1;
        counts[dir] = c + 1;
    }
}
