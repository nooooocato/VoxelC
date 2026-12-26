package dev.voxelc.schema.meshing;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Stream 0 2D greedy mesher for full solid opaque voxel faces (Spec Sections 4.2, 5.2.6, and 5.3).
 *
 * <p>Key guarantees:
 *
 * <ul>
 *   <li>Strictly gated on {@code snapshot.solidVoxelCount() > 0} (Stream-1-only sections skip scan
 *       completely).
 *   <li>Buried 6-solid interior voxels skip material/AO queries while preserving {@code
 *       OccupancyBitmap} bits.
 *   <li>Merges coplanar exposed faces up to {@code 16x16} using a 64-bit key that excludes
 *       per-voxel light.
 * </ul>
 */
public final class GreedyMesher {

    private static final int SIZE = VoxelCoords.SECTION_SIZE;
    private static final long KEY_ACTIVE = 1L << 63;
    private static final long KEY_BIOME_TINT = 1L << 34;
    private static final long KEY_CENTER_OCCLUDED = 1L << 17;

    private static final int[][] CORNER_OFFSETS = {
        {-1, -1},
        {1, -1},
        {1, 1},
        {-1, 1}
    };

    private static final class MeshScratch implements PlanarGreedyMergeKernel.LongRectConsumer {
        final boolean[] exposed = new boolean[VoxelCoords.CORE_VOLUME];
        final long[] sliceKeys = new long[SIZE * SIZE];
        int[] packedWords = new int[4096 * 2];
        int packedQuadCount;
        QuadDirection activeDir;
        int activeSlice;

        void ensureWordCapacity(int neededInts) {
            if (packedWords.length < neededInts) {
                packedWords = new int[Math.max(neededInts, packedWords.length * 2)];
            }
        }

        @Override
        public void accept(int u, int v, int width, int height, long key) {
            QuadDirection dir = activeDir;
            int slice = activeSlice;
            int x =
                    coordAlongAxis(dir.normalX(), slice)
                            + u * dir.tangentUX()
                            + v * dir.tangentVX();
            int y =
                    coordAlongAxis(dir.normalY(), slice)
                            + u * dir.tangentUY()
                            + v * dir.tangentVY();
            int z =
                    coordAlongAxis(dir.normalZ(), slice)
                            + u * dir.tangentUZ()
                            + v * dir.tangentVZ();
            int packedAo = (int) ((key >>> 26) & 0xFF);
            int w0 =
                    QuadData.packWord0Raw(
                            x,
                            y,
                            z,
                            width,
                            height,
                            dir.dir(),
                            packedAo,
                            (key & KEY_BIOME_TINT) != 0L);
            int w1 =
                    QuadData.packWord1Raw(
                            (int) (key & 0xFFFFL),
                            (key & KEY_CENTER_OCCLUDED) != 0L,
                            false,
                            0,
                            (int) ((key >>> 18) & 0xFF));
            int writeIdx = packedQuadCount * 2;
            ensureWordCapacity(writeIdx + 2);
            packedWords[writeIdx] = w0;
            packedWords[writeIdx + 1] = w1;
            packedQuadCount++;
        }
    }

    private static final byte[] EMPTY_BYTES = new byte[0];

    /**
     * Zero-object-overhead Stream 0 greedy-mesh result writing packed 8-byte {@code QuadData} words
     * straight into a single little-endian {@code byte[]}.
     */
    public record PackedBytesResult(byte[] voxelQuadBytes, int quadCount, int[] dirEnds) {}

    private static final ThreadLocal<MeshScratch> SCRATCH =
            ThreadLocal.withInitial(MeshScratch::new);

    private GreedyMesher() {}

    /**
     * Output of Stream 0 greedy meshing for one section.
     *
     * @param quads merged 8B {@link QuadData} faces grouped contiguously by {@code QuadDirection}
     *     ({@code 0..5})
     * @param occupancyBitmap 64x {@code uint64} reserved occupancy bitmap
     * @param buriedSolidSkipped count of buried solid voxels fast-skipped
     * @param materialQueries count of exposed face material queries executed
     * @param dirEnds 6-element cumulative end indices per {@code QuadDirection} ({@code 0..5})
     */
    public record MeshResult(
            List<QuadData> quads,
            long[] occupancyBitmap,
            int buriedSolidSkipped,
            int materialQueries,
            int[] dirEnds) {
        /** Backward-compatible constructor deriving {@code dirEnds} from sorted {@code quads}. */
        public MeshResult(
                List<QuadData> quads,
                long[] occupancyBitmap,
                int buriedSolidSkipped,
                int materialQueries) {
            this(
                    quads,
                    occupancyBitmap,
                    buriedSolidSkipped,
                    materialQueries,
                    computeDirEnds(quads));
        }

        private static int[] computeDirEnds(List<QuadData> quads) {
            int[] ends = new int[6];
            if (quads == null || quads.isEmpty()) {
                return ends;
            }
            for (QuadData q : quads) {
                ends[q.direction().dir()]++;
            }
            for (int d = 1; d < 6; d++) {
                ends[d] += ends[d - 1];
            }
            return ends;
        }
    }

    /**
     * Greedily meshes all exposed Stream 0 faces in {@code snapshot}.
     *
     * @param snapshot pure section snapshot DTO
     * @return {@link MeshResult}
     */
    public static MeshResult mesh(SectionSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        long[] occupancy = new long[VoxelCoords.OCCUPANCY_WORDS];
        if (snapshot.solidVoxelCount() <= 0) {
            return new MeshResult(List.of(), occupancy, 0, 0, new int[6]);
        }

        boolean[] solid = snapshot.solidOpaque();
        boolean[] aoSolid = snapshot.aoSolid();
        boolean[] lightBlocking = snapshot.lightBlocking();
        MeshScratch scratch = SCRATCH.get();
        boolean[] exposed = scratch.exposed;
        Arrays.fill(exposed, false);
        int buriedSkipped = 0;

        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    if (!solid[VoxelCoords.paddedIndex(x, y, z)]) {
                        continue;
                    }
                    int coreIdx = VoxelCoords.coreIndex(x, y, z);
                    occupancy[coreIdx >>> 6] |= 1L << (coreIdx & 63);
                    if (isBuried(solid, x, y, z)) {
                        buriedSkipped++;
                    } else {
                        exposed[coreIdx] = true;
                    }
                }
            }
        }

        List<QuadData> quads = new ArrayList<>();
        long[] sliceKeys = scratch.sliceKeys;
        int materialQueries = 0;
        int[] dirEnds = new int[6];

        for (QuadDirection dir : QuadDirection.values()) {
            for (int slice = 0; slice < SIZE; slice++) {
                int queries =
                        fillSliceKeys(
                                snapshot,
                                solid,
                                aoSolid,
                                lightBlocking,
                                exposed,
                                dir,
                                slice,
                                sliceKeys);
                if (queries > 0) {
                    materialQueries += queries;
                    greedyMergeSlice(sliceKeys, dir, slice, quads);
                }
            }
            dirEnds[dir.dir()] = quads.size();
        }

        return new MeshResult(
                Collections.unmodifiableList(quads),
                occupancy,
                buriedSkipped,
                materialQueries,
                dirEnds);
    }

    /**
     * Greedily meshes all exposed Stream 0 faces in {@code snapshot} directly into packed
     * little-endian {@code byte[]} without allocating per-quad {@link QuadData} records.
     */
    public static PackedBytesResult meshToPackedBytes(SectionSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        int[] dirEnds = new int[6];
        if (snapshot.solidVoxelCount() <= 0) {
            return new PackedBytesResult(EMPTY_BYTES, 0, dirEnds);
        }

        boolean[] solid = snapshot.solidOpaque();
        boolean[] aoSolid = snapshot.aoSolid();
        boolean[] lightBlocking = snapshot.lightBlocking();
        MeshScratch scratch = SCRATCH.get();
        boolean[] exposed = scratch.exposed;
        Arrays.fill(exposed, false);

        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    if (solid[VoxelCoords.paddedIndex(x, y, z)] && !isBuried(solid, x, y, z)) {
                        exposed[VoxelCoords.coreIndex(x, y, z)] = true;
                    }
                }
            }
        }

        long[] sliceKeys = scratch.sliceKeys;
        scratch.packedQuadCount = 0;
        for (QuadDirection dir : QuadDirection.values()) {
            for (int slice = 0; slice < SIZE; slice++) {
                if (fillSliceKeys(
                                snapshot,
                                solid,
                                aoSolid,
                                lightBlocking,
                                exposed,
                                dir,
                                slice,
                                sliceKeys)
                        > 0) {
                    scratch.activeDir = dir;
                    scratch.activeSlice = slice;
                    PlanarGreedyMergeKernel.mergeLongGrid(sliceKeys, SIZE, 0L, scratch);
                }
            }
            dirEnds[dir.dir()] = scratch.packedQuadCount;
        }
        int quadCount = scratch.packedQuadCount;

        if (quadCount == 0) {
            return new PackedBytesResult(EMPTY_BYTES, 0, dirEnds);
        }
        int byteLen = quadCount * QuadData.BYTE_SIZE;
        byte[] bytes = new byte[byteLen];
        int[] words = scratch.packedWords;
        for (int i = 0; i < quadCount; i++) {
            int w0 = words[i * 2];
            int w1 = words[i * 2 + 1];
            int off = i * 8;
            bytes[off] = (byte) w0;
            bytes[off + 1] = (byte) (w0 >>> 8);
            bytes[off + 2] = (byte) (w0 >>> 16);
            bytes[off + 3] = (byte) (w0 >>> 24);
            bytes[off + 4] = (byte) w1;
            bytes[off + 5] = (byte) (w1 >>> 8);
            bytes[off + 6] = (byte) (w1 >>> 16);
            bytes[off + 7] = (byte) (w1 >>> 24);
        }
        return new PackedBytesResult(bytes, quadCount, dirEnds);
    }

    private static int fillSliceKeys(
            SectionSnapshot snapshot,
            boolean[] solid,
            boolean[] aoSolid,
            boolean[] lightBlocking,
            boolean[] exposed,
            QuadDirection dir,
            int slice,
            long[] sliceKeys) {
        int nx = dir.normalX(), ny = dir.normalY(), nz = dir.normalZ();
        int tux = dir.tangentUX(), tuy = dir.tangentUY(), tuz = dir.tangentUZ();
        int tvx = dir.tangentVX(), tvy = dir.tangentVY(), tvz = dir.tangentVZ();
        int queries = 0;
        for (int v = 0; v < SIZE; v++) {
            for (int u = 0; u < SIZE; u++) {
                int x = coordAlongAxis(nx, slice) + u * tux + v * tvx;
                int y = coordAlongAxis(ny, slice) + u * tuy + v * tvy;
                int z = coordAlongAxis(nz, slice) + u * tuz + v * tvz;
                int cell = v * SIZE + u;
                if (!exposed[VoxelCoords.coreIndex(x, y, z)]
                        || solid[VoxelCoords.paddedIndex(x + nx, y + ny, z + nz)]) {
                    sliceKeys[cell] = 0L;
                    continue;
                }
                SectionSnapshot.FaceMaterial mat =
                        snapshot.materialResolver().resolve(x, y, z, dir);
                queries++;
                int ao0 = cornerAo(aoSolid, lightBlocking, x + nx, y + ny, z + nz, dir, 0);
                int ao1 = cornerAo(aoSolid, lightBlocking, x + nx, y + ny, z + nz, dir, 1);
                int ao2 = cornerAo(aoSolid, lightBlocking, x + nx, y + ny, z + nz, dir, 2);
                int ao3 = cornerAo(aoSolid, lightBlocking, x + nx, y + ny, z + nz, dir, 3);
                int packedAo = ao0 | (ao1 << 2) | (ao2 << 4) | (ao3 << 6);
                boolean centerOcc = aoSolid[VoxelCoords.paddedIndex(x + nx, y + ny, z + nz)];
                sliceKeys[cell] = buildMergeKey(mat, packedAo, centerOcc);
            }
        }
        return queries;
    }

    private static boolean isBuried(boolean[] solid, int x, int y, int z) {
        return solid[VoxelCoords.paddedIndex(x + 1, y, z)]
                && solid[VoxelCoords.paddedIndex(x - 1, y, z)]
                && solid[VoxelCoords.paddedIndex(x, y + 1, z)]
                && solid[VoxelCoords.paddedIndex(x, y - 1, z)]
                && solid[VoxelCoords.paddedIndex(x, y, z + 1)]
                && solid[VoxelCoords.paddedIndex(x, y, z - 1)];
    }

    private static int coordAlongAxis(int normalComponent, int slice) {
        return normalComponent != 0 ? slice : 0;
    }

    private static int cornerAo(
            boolean[] aoSolid,
            boolean[] lightBlocking,
            int bx,
            int by,
            int bz,
            QuadDirection dir,
            int corner) {
        int du = CORNER_OFFSETS[corner][0];
        int dv = CORNER_OFFSETS[corner][1];
        int idx1 =
                VoxelCoords.paddedIndex(
                        bx + du * dir.tangentUX(),
                        by + du * dir.tangentUY(),
                        bz + du * dir.tangentUZ());
        int idx2 =
                VoxelCoords.paddedIndex(
                        bx + dv * dir.tangentVX(),
                        by + dv * dir.tangentVY(),
                        bz + dv * dir.tangentVZ());
        boolean s1 = aoSolid[idx1];
        boolean s2 = aoSolid[idx2];
        // Only occlude the diagonal when BOTH sides actually block light (!isLightPermeable),
        // matching vanilla/Indigo for translucent AO-casters such as ice and slime blocks.
        if (s1 && s2 && lightBlocking[idx1] && lightBlocking[idx2]) {
            return 0;
        }
        boolean c =
                aoSolid[
                        VoxelCoords.paddedIndex(
                                bx + du * dir.tangentUX() + dv * dir.tangentVX(),
                                by + du * dir.tangentUY() + dv * dir.tangentVY(),
                                bz + du * dir.tangentUZ() + dv * dir.tangentVZ())];
        return 3 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (c ? 1 : 0));
    }

    private static long buildMergeKey(
            SectionSnapshot.FaceMaterial mat, int packedAo, boolean centerOccluded) {
        return KEY_ACTIVE
                | (mat.biomeTint() ? KEY_BIOME_TINT : 0L)
                | ((long) (packedAo & 0xFF) << 26)
                | ((long) (mat.biomeColorIdx() & 0xFF) << 18)
                | (centerOccluded ? KEY_CENTER_OCCLUDED : 0L)
                | (mat.materialId() & 0xFFFFL);
    }

    private static void greedyMergeSlice(
            long[] sliceKeys, QuadDirection dir, int slice, List<QuadData> out) {
        PlanarGreedyMergeKernel.mergeLongGrid(
                sliceKeys,
                SIZE,
                0L,
                (u, v, width, height, key) -> {
                    int x =
                            coordAlongAxis(dir.normalX(), slice)
                                    + u * dir.tangentUX()
                                    + v * dir.tangentVX();
                    int y =
                            coordAlongAxis(dir.normalY(), slice)
                                    + u * dir.tangentUY()
                                    + v * dir.tangentVY();
                    int z =
                            coordAlongAxis(dir.normalZ(), slice)
                                    + u * dir.tangentUZ()
                                    + v * dir.tangentVZ();
                    int packedAo = (int) ((key >>> 26) & 0xFF);
                    out.add(
                            new QuadData(
                                    x,
                                    y,
                                    z,
                                    width,
                                    height,
                                    dir,
                                    packedAo & 0x3,
                                    (packedAo >>> 2) & 0x3,
                                    (packedAo >>> 4) & 0x3,
                                    (packedAo >>> 6) & 0x3,
                                    (key & KEY_BIOME_TINT) != 0L,
                                    (int) (key & 0xFFFFL),
                                    (key & KEY_CENTER_OCCLUDED) != 0L,
                                    (int) ((key >>> 18) & 0xFF)));
                });
    }
}
