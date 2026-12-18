package dev.voxelc.debug.core.offline;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure offline defect detectors for subterranean {@code sky=15} poisoning, unilateral buried
 * unload-rim wall asymmetry ({@code W/N} vs {@code E/S}), and {@code L2} {@code 16 m}
 * border-bright / interior-dark checkerboard grids inside {@code .vclod5} pages.
 */
final class VclodSubterraneanAuditHelper {

    private static final int MIN_OPAQUE_CAPS_ABOVE = 2;
    private static final int MIN_ASYMMETRY_WALL_QUADS = 200;
    private static final int MIN_ASYMMETRY_RATIO = 3;
    private static final int MIN_CHECKERBOARD_CELLS = 8;

    private VclodSubterraneanAuditHelper() {
    }

    interface DefectSink {
        void onSubterraneanFullSky(int cx, int sy, int cz, String detail);
        void onUnloadedRimWallAsymmetry(int pageX, int pageZ, String detail);
        void onL2CheckerboardSkyGrid(int ox, int oy, int oz, String detail);
    }

    static final class PageDirWallCounts {
        final int pageX;
        final int pageZ;
        int east;
        int west;
        int south;
        int north;

        PageDirWallCounts(int pageX, int pageZ) {
            this.pageX = pageX;
            this.pageZ = pageZ;
        }
    }

    /** Records per-L1-section quad stats needed to evaluate subterranean sky/wall defects once column caps are known. */
    record BuriedCandidate(int pageX, int pageZ, int cx, int sy, int cz,
                           boolean hasNonBottomSky15, int eastQuads, int westQuads, int southQuads, int northQuads) {
    }

    /** Inspects one decoded L1 node and returns a {@link BuriedCandidate} when it has Stream-0 quads. */
    static BuriedCandidate inspectL1Node(int pageX, int pageZ, VclodV5Codec.PageNodeEntry node) {
        int[] vq = node.packedVoxelQuads();
        if (vq.length < 2) {
            return null;
        }
        long nk = node.nodeKey();
        int cx = PackedNodeKey.originSectionX(nk);
        int sy = PackedNodeKey.originSectionY(nk);
        int cz = PackedNodeKey.originSectionZ(nk);
        int gridDim = node.fine1m() ? 16 : 8;
        int outerMax = gridDim - 1;
        boolean nonBottomSky15 = false;
        int east = 0;
        int west = 0;
        int south = 0;
        int north = 0;
        for (int i = 0; i + 1 < vq.length; i += 2) {
            int w0 = vq[i];
            int dir = (w0 >>> 20) & 0x7;
            if (dir != QuadDirection.DOWN.dir() && QuadData.unpackMacroSky4(w0) == 15) {
                nonBottomSky15 = true;
            }
            int cx0 = w0 & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            switch (dir) {
                case 0 -> {
                    if (cx0 == outerMax) {
                        east++;
                    }
                }
                case 1 -> {
                    if (cx0 == 0) {
                        west++;
                    }
                }
                case 4 -> {
                    if (cz0 == outerMax) {
                        south++;
                    }
                }
                case 5 -> {
                    if (cz0 == 0) {
                        north++;
                    }
                }
                default -> { }
            }
        }
        return new BuriedCandidate(pageX, pageZ, cx, sy, cz, nonBottomSky15, east, west, south, north);
    }

    /** Inspects one decoded L2 super-node ({@code shift == 2}) for 16 m border-bright / interior-dark checkerboard UP sky. */
    static void inspectL2Checkerboard(VclodV5Codec.PageNodeEntry node, DefectSink sink) {
        long nk = node.nodeKey();
        if ((node.lodLevel() & 0x7F) != 2 || PackedNodeKey.nodeShift(nk) != 2) {
            return;
        }
        int[] vq = node.packedVoxelQuads();
        if (vq.length < 16) {
            return;
        }
        // Track per-cy 16x16 UP quad max sky: -1 = absent, 0..15 = sky4
        int[] upSky = null;
        for (int i = 0; i + 1 < vq.length; i += 2) {
            int w0 = vq[i];
            int dir = (w0 >>> 20) & 0x7;
            if (dir != QuadDirection.UP.dir()) {
                continue;
            }
            int cx0 = w0 & 0xF;
            int cy0 = (w0 >>> 4) & 0xF;
            int cz0 = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int sky = QuadData.unpackMacroSky4(w0);
            if (upSky == null) {
                upSky = new int[16 * 256];
                java.util.Arrays.fill(upSky, -1);
            }
            int sliceBase = cy0 << 8;
            int maxZ = Math.min(16, cz0 + h);
            int maxX = Math.min(16, cx0 + w);
            for (int cz = cz0; cz < maxZ; cz++) {
                int rowBase = sliceBase | (cz << 4);
                for (int cx = cx0; cx < maxX; cx++) {
                    int idx = rowBase | cx;
                    if (sky > upSky[idx]) {
                        upSky[idx] = sky;
                    }
                }
            }
        }
        if (upSky == null) {
            return;
        }
        for (int cy = 0; cy < 16; cy++) {
            int sliceBase = cy << 8;
            int borderTotal = 0;
            int borderBright = 0;
            int interiorTotal = 0;
            int interiorDark = 0;
            for (int cz = 0; cz < 16; cz++) {
                boolean zBorder = (cz & 3) == 0;
                int rowBase = sliceBase | (cz << 4);
                for (int cx = 0; cx < 16; cx++) {
                    int s = upSky[rowBase | cx];
                    if (s < 0) {
                        continue;
                    }
                    if (zBorder || (cx & 3) == 0) {
                        borderTotal++;
                        if (s >= 12) {
                            borderBright++;
                        }
                    } else {
                        interiorTotal++;
                        if (s == 0) {
                            interiorDark++;
                        }
                    }
                }
            }
            if (borderBright >= MIN_CHECKERBOARD_CELLS
                    && interiorDark >= MIN_CHECKERBOARD_CELLS
                    && borderBright * 100 >= borderTotal * 65
                    && interiorDark * 100 >= interiorTotal * 65) {
                int ox = PackedNodeKey.originSectionX(nk);
                int oy = PackedNodeKey.originSectionY(nk);
                int oz = PackedNodeKey.originSectionZ(nk);
                sink.onL2CheckerboardSkyGrid(ox, oy, oz, String.format(Locale.ROOT,
                        "cy=%d borderBright=%d/%d interiorDark=%d/%d",
                        cy, borderBright, borderTotal, interiorDark, interiorTotal));
                return;
            }
        }
    }

    /** Evaluates {@code SUBTERRANEAN_FULL_SKY} and {@code UNLOADED_RIM_WALL_ASYMMETRY} across buried sections. */
    static void evaluateBuriedCandidates(
            List<BuriedCandidate> candidates,
            Map<Long, Integer> fullOpaqueCapCountAboveByColSy,
            Map<Long, Integer> minSyByCol,
            DefectSink sink) {
        if (candidates.isEmpty()) {
            return;
        }
        Map<Long, PageDirWallCounts> buriedWallsByPage = new HashMap<>(64);
        for (BuriedCandidate c : candidates) {
            long colKey = (((long) c.cx()) << 32) | (c.cz() & 0xFFFF_FFFFL);
            long colSyKey = packColSyKey(c.cx(), c.sy(), c.cz());
            int capsAbove = fullOpaqueCapCountAboveByColSy.getOrDefault(colSyKey, 0);
            if (capsAbove < MIN_OPAQUE_CAPS_ABOVE) {
                continue;
            }
            int minSy = minSyByCol.getOrDefault(colKey, Integer.MIN_VALUE);
            if (c.hasNonBottomSky15() && c.sy() == minSy) {
                sink.onSubterraneanFullSky(c.cx(), c.sy(), c.cz(),
                        "Non-bottom sky=15 quad at minSy=" + c.sy() + " under " + capsAbove + " airtight 0xFF strata");
            }
            long pageKey = (((long) c.pageX()) << 32) | (c.pageZ() & 0xFFFF_FFFFL);
            PageDirWallCounts wc = buriedWallsByPage.computeIfAbsent(
                    pageKey, _ -> new PageDirWallCounts(c.pageX(), c.pageZ()));
            wc.east += c.eastQuads();
            wc.west += c.westQuads();
            wc.south += c.southQuads();
            wc.north += c.northQuads();
        }
        for (PageDirWallCounts wc : buriedWallsByPage.values()) {
            boolean ewAsym = (wc.west > MIN_ASYMMETRY_WALL_QUADS && wc.west > MIN_ASYMMETRY_RATIO * Math.max(1, wc.east))
                    || (wc.east > MIN_ASYMMETRY_WALL_QUADS && wc.east > MIN_ASYMMETRY_RATIO * Math.max(1, wc.west));
            boolean nsAsym = (wc.north > MIN_ASYMMETRY_WALL_QUADS && wc.north > MIN_ASYMMETRY_RATIO * Math.max(1, wc.south))
                    || (wc.south > MIN_ASYMMETRY_WALL_QUADS && wc.south > MIN_ASYMMETRY_RATIO * Math.max(1, wc.north));
            if (ewAsym || nsAsym) {
                sink.onUnloadedRimWallAsymmetry(wc.pageX, wc.pageZ, String.format(Locale.ROOT,
                        "Buried L1 page (%d,%d) horizontal walls E=%d W=%d S=%d N=%d",
                        wc.pageX, wc.pageZ, wc.east, wc.west, wc.south, wc.north));
            }
        }
    }

    static long packColSyKey(int cx, int sy, int cz) {
        return PackedNodeKey.packLod0(cx, sy, cz);
    }
}
