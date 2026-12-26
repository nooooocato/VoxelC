package dev.voxelc.lod.rollup;

import dev.voxelc.lod.CanonicalColumnSectionCarrier;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure stateless column-atomic archival helper ensuring every chunk column {@code (chunkX, chunkZ)}
 * commits its full vertical span {@code [minSecY..maxSecY]} atomically with explicit empty-section
 * tombstones for absent/air sections (eliminating {@code verticalStrataBreak}).
 *
 * <p>Strictly strips runtime {@link PackedNodeKey} tier bits {@code [56:55]} before archival.
 */
public final class ColumnAtomicArchiver {

    private static final int[] EMPTY_INTS = new int[0];
    private static final byte[] EMPTY_BYTES = new byte[0];

    private ColumnAtomicArchiver() {}

    /**
     * Creates an explicit empty-section tombstone {@link VclodV5Codec.PageNodeEntry} for {@code
     * (cx, sy, cz)}.
     */
    public static VclodV5Codec.PageNodeEntry tombstonePageNode(
            int chunkX, int sectionY, int chunkZ) {
        long canonicalKey = PackedNodeKey.packLod0(chunkX, sectionY, chunkZ);
        return new VclodV5Codec.PageNodeEntry(
                canonicalKey,
                (byte) 1,
                (byte) 0,
                (byte) 0,
                (short) 0,
                (short) (sectionY << 4),
                (short) ((sectionY << 4) + 15),
                EMPTY_INTS,
                EMPTY_INTS,
                EMPTY_INTS,
                EMPTY_BYTES,
                false,
                0,
                0,
                true);
    }

    /**
     * Normalizes a column's extracted {@code LOD 1} {@link VclodCodec.RegionEntry} list across
     * {@code [minSecY..maxSecY]} into an atomic list ordered by {@code sectionY} ascending,
     * stripping tier bits {@code [56:55]} and emitting explicit empty-section tombstones for every
     * missing or empty section inside the span.
     */
    public static List<VclodCodec.RegionEntry> buildAtomicColumnRegionEntries(
            int chunkX,
            int chunkZ,
            int minSecY,
            int maxSecY,
            List<VclodCodec.RegionEntry> occupiedEntries) {
        if (minSecY > maxSecY) {
            throw new IllegalArgumentException(
                    "minSecY (" + minSecY + ") > maxSecY (" + maxSecY + ")");
        }
        Map<Integer, VclodCodec.RegionEntry> bySy = new LinkedHashMap<>();
        if (occupiedEntries != null) {
            for (VclodCodec.RegionEntry entry : occupiedEntries) {
                if (entry == null) {
                    continue;
                }
                long canonicalKey = PackedNodeKey.stripTier(entry.sectionKey());
                int ex = PackedNodeKey.nx(canonicalKey);
                int ez = PackedNodeKey.nz(canonicalKey);
                if (ex != chunkX || ez != chunkZ) {
                    throw new IllegalArgumentException(
                            "Column entry coordinate mismatch: expected ("
                                    + chunkX
                                    + ","
                                    + chunkZ
                                    + "), got ("
                                    + ex
                                    + ","
                                    + ez
                                    + ")");
                }
                int sy = PackedNodeKey.ny(canonicalKey);
                if (sy < minSecY || sy > maxSecY) {
                    continue;
                }
                if (entry.isTombstone()) {
                    bySy.remove(sy);
                    continue;
                }
                VclodCodec.RegionEntry normalized =
                        canonicalKey == entry.sectionKey()
                                ? entry
                                : new VclodCodec.RegionEntry(
                                        canonicalKey,
                                        entry.lodLevel(),
                                        entry.visibilityMask(),
                                        entry.uniformLight(),
                                        entry.packedVoxelQuads(),
                                        entry.biomePalette(),
                                        entry.macroCards16(),
                                        entry.octantFullOpaque8(),
                                        entry.volumetricSidecar(),
                                        entry.fine1m());
                bySy.put(sy, normalized);
            }
        }
        int span = maxSecY - minSecY + 1;
        List<VclodCodec.RegionEntry> out = new ArrayList<>(span);
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            VclodCodec.RegionEntry existing = bySy.get(sy);
            if (existing != null) {
                out.add(existing);
            } else {
                out.add(
                        CanonicalColumnSectionCarrier.tombstoneRegionEntry(
                                PackedNodeKey.packLod0(chunkX, sy, chunkZ)));
            }
        }
        return List.copyOf(out);
    }

    /**
     * Normalizes a column's extracted {@code LOD 1} {@link VclodV5Codec.PageNodeEntry} list across
     * {@code [minSecY..maxSecY]} with explicit empty-section tombstones and stripped tier bits.
     */
    public static List<VclodV5Codec.PageNodeEntry> buildAtomicColumnPageNodes(
            int chunkX,
            int chunkZ,
            int minSecY,
            int maxSecY,
            List<VclodV5Codec.PageNodeEntry> occupiedNodes) {
        if (minSecY > maxSecY) {
            throw new IllegalArgumentException(
                    "minSecY (" + minSecY + ") > maxSecY (" + maxSecY + ")");
        }
        Map<Integer, VclodV5Codec.PageNodeEntry> bySy = new LinkedHashMap<>();
        if (occupiedNodes != null) {
            for (VclodV5Codec.PageNodeEntry node : occupiedNodes) {
                if (node == null) {
                    continue;
                }
                long canonicalKey = PackedNodeKey.stripTier(node.nodeKey());
                int ex = PackedNodeKey.nx(canonicalKey);
                int ez = PackedNodeKey.nz(canonicalKey);
                if (ex != chunkX || ez != chunkZ) {
                    throw new IllegalArgumentException(
                            "Column node coordinate mismatch: expected ("
                                    + chunkX
                                    + ","
                                    + chunkZ
                                    + "), got ("
                                    + ex
                                    + ","
                                    + ez
                                    + ")");
                }
                int sy = PackedNodeKey.ny(canonicalKey);
                if (sy < minSecY
                        || sy > maxSecY
                        || CanonicalColumnSectionCarrier.isTombstone(node)) {
                    bySy.remove(sy);
                    continue;
                }
                VclodV5Codec.PageNodeEntry normalized =
                        canonicalKey == node.nodeKey()
                                ? node
                                : new VclodV5Codec.PageNodeEntry(
                                        canonicalKey,
                                        node.lodLevel(),
                                        node.nodeFullOpaque8(),
                                        node.uniformLight(),
                                        node.visibilityMask(),
                                        node.minWorldY(),
                                        node.maxWorldY(),
                                        node.packedVoxelQuads(),
                                        node.macroCards16(),
                                        node.localBiomePalette(),
                                        node.volumetricSidecar(),
                                        node.fine1m(),
                                        node.deltaXzU8(),
                                        node.deltaYU8(),
                                        node.hasDeltaFields());
                bySy.put(sy, normalized);
            }
        }
        int span = maxSecY - minSecY + 1;
        List<VclodV5Codec.PageNodeEntry> out = new ArrayList<>(span);
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            VclodV5Codec.PageNodeEntry existing = bySy.get(sy);
            out.add(existing != null ? existing : tombstonePageNode(chunkX, sy, chunkZ));
        }
        return List.copyOf(out);
    }

    /**
     * Counts vertical strata breaks across a column's atomic span: non-tombstone sunlit/unsealed
     * gaps between occupied {@code LOD 1} sections in the same column without intervening
     * tombstones or contiguous coverage.
     */
    public static int countVerticalStrataBreaks(List<VclodCodec.RegionEntry> columnEntries) {
        Objects.requireNonNull(columnEntries, "columnEntries");
        if (columnEntries.size() < 2) {
            return 0;
        }
        List<VclodCodec.RegionEntry> sorted = new ArrayList<>(columnEntries);
        sorted.sort(Comparator.comparingInt(e -> PackedNodeKey.ny(e.sectionKey())));
        int breaks = 0;
        for (int i = 1; i < sorted.size(); i++) {
            VclodCodec.RegionEntry prev = sorted.get(i - 1);
            VclodCodec.RegionEntry cur = sorted.get(i);
            int gap = PackedNodeKey.ny(cur.sectionKey()) - PackedNodeKey.ny(prev.sectionKey());
            if (gap > 1) {
                breaks++;
            }
        }
        return breaks;
    }
}
