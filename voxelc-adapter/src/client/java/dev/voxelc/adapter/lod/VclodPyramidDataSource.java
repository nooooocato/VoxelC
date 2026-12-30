package dev.voxelc.adapter.lod;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.control.ClipDerivedChildBuilder;
import dev.voxelc.lod.control.PyramidDataSource;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.lod.storage.VclodSuperNodePageCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Pure {@code :voxelc-adapter} {@link PyramidDataSource} backed by {@link VclodRegionDiskCache}.
 *
 * <p>Strictly strips runtime {@code PackedNodeKey[56:55]} tier bits before every RAM/disk cache
 * lookup, exposes {@code 1B}'s 2-byte {@code (delta_xz, delta_y)} geometric error directly from
 * {@link VclodV5Codec.PageNodeEntry} headers, and schedules non-blocking async disk loads when
 * persisted pages are not yet RAM-resident.
 */
public final class VclodPyramidDataSource implements PyramidDataSource {

    private final VclodRegionDiskCache diskCache;
    private int lastDeltaShift = -1;
    private int lastDeltaPx;
    private int lastDeltaPz;
    private long lastDeltaGen = Long.MIN_VALUE;
    private Path lastDeltaCacheDir;
    private VclodSuperNodePageCache.CachedSuperNodePage lastDeltaPage;
    private int lastAncMinShift = -1;
    private int lastAncHitShift = -1;
    private long lastAncNodeKey = Long.MIN_VALUE;
    private long lastAncGen = Long.MIN_VALUE;
    private Path lastAncCacheDir;
    private VclodSuperNodePageCache.IndexedSuperNode lastAncIndexed;
    private int lastLod1LoadRx = Integer.MIN_VALUE;
    private int lastLod1LoadRz = Integer.MIN_VALUE;
    private long lastLod1LoadGen = Long.MIN_VALUE;
    private Path lastLod1LoadDir;
    private long lastEstLod1Key = Long.MIN_VALUE;
    private long lastEstLod1Gen = Long.MIN_VALUE;
    private Path lastEstLod1Dir;
    private VclodCodec.RegionEntry lastEstLod1Entry;

    public VclodPyramidDataSource(VclodRegionDiskCache diskCache) {
        this.diskCache = Objects.requireNonNull(diskCache, "diskCache");
    }

    public VclodRegionDiskCache diskCache() {
        return diskCache;
    }

    @Override
    public boolean hasAnyFine1mData() {
        return diskCache.hasAnyFine1mData();
    }

    @Override
    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
        long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        int sx = PackedNodeKey.originSectionX(canonical);
        int sz = PackedNodeKey.originSectionZ(canonical);
        if (shift == 0) {
            int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
            if (!diskCache.isLod1RegionLoadedInRam(rx, rz)) {
                diskCache.requestAsyncLod1RegionLoad(rx, rz);
                return false;
            }
            int sy = PackedNodeKey.originSectionY(canonical);
            if (!diskCache.mayHaveRenderableLod1SectionInRam(sx, sy, sz)) {
                return false;
            }
            if (tier == ResidencyTier.L1_1M) {
                return diskCache.hasRenderableFine1mSectionInRam(sx, sz, canonical);
            }
            if (sy >= -4 && sy < 60) {
                return true;
            }
            VclodCodec.RegionEntry entry = diskCache.findSectionInRam(canonical, (byte) 1);
            return entry != null && hasRenderableQuads(entry);
        }
        int px = sx >> 4;
        int pz = sz >> 4;
        if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, PackedNodeKey.ny(canonical))) {
            return false;
        }
        VclodV5Codec.PageNodeEntry entry = findSuperNodeEntry(canonical, true);
        return entry != null && hasRenderableQuads(entry);
    }

    @Override
    public int deltaXzU8(long canonicalNodeKey) {
        return packedDeltaXzYU16(canonicalNodeKey) & 0xFF;
    }

    @Override
    public int deltaYU8(long canonicalNodeKey) {
        return (packedDeltaXzYU16(canonicalNodeKey) >>> 8) & 0xFF;
    }

    /**
     * Returns packed {@code (deltaXzU8 & 0xFF) | ((deltaYU8 & 0xFF) << 8)} across all vertical
     * {@code ny} slices sharing {@code (shift, nx, nz)} with a single-entry last-page cache so
     * stacked vertical nodes and adjacent siblings avoid redundant map lookups.
     */
    @Override
    public int packedDeltaXzYU16(long canonicalNodeKey) {
        long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        if (shift <= 0) {
            return 0;
        }
        int px = PackedNodeKey.originSectionX(canonical) >> 4;
        int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
        long gen = readableDataVersion();
        Path dir = diskCache.activeCacheDir();
        VclodSuperNodePageCache.CachedSuperNodePage page;
        if (shift == lastDeltaShift
                && px == lastDeltaPx
                && pz == lastDeltaPz
                && gen == lastDeltaGen
                && dir == lastDeltaCacheDir) {
            page = lastDeltaPage;
        } else {
            page = diskCache.getCachedSuperNodePage(shift, px, pz);
            lastDeltaShift = shift;
            lastDeltaPx = px;
            lastDeltaPz = pz;
            lastDeltaGen = gen;
            lastDeltaCacheDir = dir;
            lastDeltaPage = page;
        }
        return page != null
                ? page.maxColumnDeltaPacked(
                        PackedNodeKey.nx(canonical), PackedNodeKey.nz(canonical))
                : 0;
    }

    @Override
    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
        long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        if (shift == 0) {
            VclodCodec.RegionEntry entry = findEstimatedLod1Entry(canonical);
            return entry != null ? (entry.packedVoxelQuads().length >>> 1) : 0;
        }
        VclodV5Codec.PageNodeEntry entry = findSuperNodeEntry(canonical, false);
        return entry != null ? (entry.packedVoxelQuads().length >>> 1) : 0;
    }

    @Override
    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
        long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        if (shift == 0) {
            VclodCodec.RegionEntry entry = findEstimatedLod1Entry(canonical);
            return entry != null ? entry.macroCards16().length : 0;
        }
        VclodV5Codec.PageNodeEntry entry = findSuperNodeEntry(canonical, false);
        return entry != null ? entry.macroCards16().length : 0;
    }

    private VclodCodec.RegionEntry findEstimatedLod1Entry(long canonical) {
        long gen = readableDataVersion();
        Path dir = diskCache.activeCacheDir();
        if (canonical == lastEstLod1Key && gen == lastEstLod1Gen && dir == lastEstLod1Dir) {
            return lastEstLod1Entry;
        }
        VclodCodec.RegionEntry entry = diskCache.findSectionInRam(canonical, (byte) 1);
        lastEstLod1Key = canonical;
        lastEstLod1Gen = gen;
        lastEstLod1Dir = dir;
        lastEstLod1Entry = entry;
        return entry;
    }

    @Override
    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
        long canonical = PackedNodeKey.stripTier(canonicalParentKey);
        VclodV5Codec.PageNodeEntry exact = findSuperNodeEntry(canonical, false);
        return exact != null ? exact : findNearestCachedAncestorEntry(canonical);
    }

    @Override
    public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
        long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        int sx = PackedNodeKey.originSectionX(canonical);
        int sz = PackedNodeKey.originSectionZ(canonical);
        if (shift == 0) {
            int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
            if (!diskCache.isLod1RegionLoadedInRam(rx, rz)) {
                diskCache.requestAsyncLod1RegionLoad(rx, rz);
                return true;
            }
            return false;
        }
        int px = sx >> 4;
        int pz = sz >> 4;
        if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, PackedNodeKey.ny(canonical))) {
            return false;
        }
        if (!diskCache.isSuperNodePageLoaded(shift, px, pz)
                && diskCache.hasPyramidPage(shift, px, pz)) {
            diskCache.requestAsyncSuperNodePageLoad(shift, px, pz);
            return true;
        }
        return false;
    }

    @Override
    public long dataRevision() {
        return diskCache.pyramidDataGeneration();
    }

    @Override
    public long ramLoadGeneration() {
        return diskCache.ramLoadGeneration();
    }

    @Override
    public boolean hasAnyLod1InColumn(int sx, int sz) {
        int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
        if (!diskCache.isLod1RegionLoadedInRam(rx, rz)) {
            diskCache.requestAsyncLod1RegionLoad(rx, rz);
            return false;
        }
        return diskCache.hasLoadedColumnLod1Data(sx, sz);
    }

    @Override
    public boolean hasAnyLod1InColumnYRange(
            int sx, int sz, int minSyInclusive, int maxSyExclusive) {
        int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
        if (!diskCache.isLod1RegionLoadedInRam(rx, rz)) {
            diskCache.requestAsyncLod1RegionLoad(rx, rz);
            return false;
        }
        return diskCache.mayHaveRenderableLod1InColumnRange(sx, sz, minSyInclusive, maxSyExclusive);
    }

    @Override
    public boolean isSuperRootConfirmedEmptyAtSlice(long canonicalRootKey) {
        long canonical = PackedNodeKey.stripTier(canonicalRootKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        if (shift < 2) {
            return false;
        }
        int px = PackedNodeKey.originSectionX(canonical) >> 4;
        int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
        return diskCache.hasPyramidPage(shift, px, pz)
                && !diskCache.mightHaveNonEmptyNy(shift, px, pz, PackedNodeKey.ny(canonical))
                && !diskCache.hasDirtyLod1Page(px, pz);
    }

    @Override
    public boolean hasAnyDataInPage(int pageX, int pageZ) {
        return diskCache.hasAnyDataInPage(pageX, pageZ);
    }

    @Override
    public boolean hasAnyLod1InRegion(int regionX, int regionZ) {
        if (!diskCache.isLod1RegionLoadedInRam(regionX, regionZ)) {
            diskCache.requestAsyncLod1RegionLoad(regionX, regionZ);
            return false;
        }
        return diskCache.hasLod1RegionData(regionX, regionZ);
    }

    @Override
    public long[] knownDataPageCoordsSnapshot() {
        return diskCache.knownHorizonPageCoordsSnapshot();
    }

    @Override
    public boolean isSuperNodePageDirty(long canonicalSuperKey) {
        long canonical = PackedNodeKey.stripTier(canonicalSuperKey);
        if (PackedNodeKey.nodeShift(canonical) <= 0) {
            return false;
        }
        int px = PackedNodeKey.originSectionX(canonical) >> 4;
        int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
        return diskCache.hasDirtyLod1Page(px, pz);
    }

    @Override
    public boolean superNodeCoversFallbackColumn(long canonicalSuperKey, long canonicalCellKey) {
        long superCanon = PackedNodeKey.stripTier(canonicalSuperKey);
        int shift = PackedNodeKey.nodeShift(superCanon);
        if (shift <= 0) {
            return true;
        }
        int px = PackedNodeKey.originSectionX(superCanon) >> 4;
        int pz = PackedNodeKey.originSectionZ(superCanon) >> 4;
        VclodSuperNodePageCache.CachedSuperNodePage page =
                diskCache.getCachedSuperNodePage(shift, px, pz);
        if (page == null) {
            if (diskCache.hasPyramidPage(shift, px, pz)) {
                diskCache.requestAsyncSuperNodePageLoad(shift, px, pz);
            }
            return false;
        }
        VclodSuperNodePageCache.IndexedSuperNode indexed = page.findIndexed(superCanon);
        if (indexed == null) {
            return false;
        }
        if (!diskCache.hasDirtyLod1Page(px, pz)) {
            return true;
        }
        long cellCanon = PackedNodeKey.stripTier(canonicalCellKey);
        int cellSx = PackedNodeKey.originSectionX(cellCanon);
        int cellSz = PackedNodeKey.originSectionZ(cellCanon);
        if (ClipDerivedChildBuilder.hasClippedQuadsInColumn(
                indexed.entry(), indexed.exactCellMask4096(), cellSx, cellSz)) {
            return true;
        }
        // Thin 1m surface lips in an upper L2 slice (e.g. oy=4 podzol at y=64) can quantize below
        // the 4m cell boundary while the lower sibling slice (oy=0) still covers column (cellSx,
        // cellSz); since column-atomic coarsening unhides all sibling ny slices together, check
        // sibling ny slices in the same super-column before falsely blocking coarsening.
        int nx = PackedNodeKey.nx(superCanon);
        int nz = PackedNodeKey.nz(superCanon);
        int curNy = PackedNodeKey.ny(superCanon);
        int minSibNy = Math.floorDiv(-4, 1 << shift);
        int maxSibNy = Math.floorDiv(20, 1 << shift);
        for (int ny = minSibNy; ny <= maxSibNy; ny++) {
            if (ny == curNy) {
                continue;
            }
            VclodSuperNodePageCache.IndexedSuperNode sib =
                    page.findIndexed(PackedNodeKey.pack(shift, nx, nz, ny));
            if (sib != null
                    && ClipDerivedChildBuilder.hasClippedQuadsInColumn(
                            sib.entry(), sib.exactCellMask4096(), cellSx, cellSz)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
        long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        int sx = PackedNodeKey.originSectionX(canonical);
        int sz = PackedNodeKey.originSectionZ(canonical);
        if (shift == 0) {
            int rx = sx >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = sz >> VclodRegionDiskCache.REGION_SHIFT;
            int sy = PackedNodeKey.originSectionY(canonical);
            if (!diskCache.isLod1RegionLoadedInRam(rx, rz)) {
                requestAsyncLod1RegionLoadOnce(rx, rz);
                VclodSuperNodePageCache.IndexedSuperNode ancestor =
                        findNearestCachedAncestorIndexed(canonical);
                if (ancestor != null) {
                    return ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                            ancestor.entry(),
                            ancestor.subCellMask64(),
                            ancestor.exactCellMask4096(),
                            canonical);
                }
                return diskCache.mightHaveNonEmptyNy(
                        PackedNodeKey.MAX_NODE_SHIFT, sx >> 4, sz >> 4, sy >> 4);
            }
            if (diskCache.mayHaveRenderableLod1SectionInRam(sx, sy, sz)) {
                if (sy >= -4 && sy < 60) {
                    return true;
                }
                VclodCodec.RegionEntry entry = diskCache.findSectionInRam(canonical, (byte) 1);
                if (entry != null && hasRenderableQuads(entry)) {
                    return true;
                }
            }
            if (diskCache.hasLoadedColumnData(sx, sz)) {
                // Column (sx, sz) already has native L1 sections baked in RAM; this specific sy
                // slice
                // has 0 native L1 quads (e.g., enclosed underground rock or sky air) and must NOT
                // synthesize a redundant LOD 2 DERIVED child that creates same-column mixed LOD
                // patchwork.
                return false;
            }
            // Region is loaded in RAM, yet column (sx, sz) has zero native L1 data (e.g., unbaked
            // RD-edge
            // corner outside live Euclidean radius): fall back to cached/persisted ancestor
            // super-node so
            // CutSetMaskSolver can synthesize a DERIVED child via ClipDerivedChildBuilder (while
            // skipping
            // empty sky/bedrock sections whose bounds contain zero ancestor quads).
            VclodSuperNodePageCache.IndexedSuperNode ancestor =
                    findNearestCachedAncestorIndexed(canonical);
            if (ancestor != null) {
                return ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                        ancestor.entry(),
                        ancestor.subCellMask64(),
                        ancestor.exactCellMask4096(),
                        canonical);
            }
            int px = sx >> 4;
            int pz = sz >> 4;
            for (int pShift = 2; pShift <= PackedNodeKey.MAX_NODE_SHIFT; pShift++) {
                if (!diskCache.mightHaveNonEmptyNy(pShift, px, pz, sy >> pShift)) {
                    continue;
                }
                if (!diskCache.isSuperNodePageLoaded(pShift, px, pz)
                        && diskCache.hasPyramidPage(pShift, px, pz)) {
                    diskCache.requestAsyncSuperNodePageLoad(pShift, px, pz);
                    return true;
                }
            }
            return false;
        }
        int px = sx >> 4;
        int pz = sz >> 4;
        if (!diskCache.isSuperNodePageLoaded(shift, px, pz)) {
            if (diskCache.hasPyramidPage(shift, px, pz)) {
                if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, PackedNodeKey.ny(canonical))) {
                    return false;
                }
                diskCache.requestAsyncSuperNodePageLoad(shift, px, pz);
                return true;
            }
            VclodSuperNodePageCache.IndexedSuperNode ancestor =
                    findNearestCachedAncestorIndexed(canonical);
            return ancestor != null
                    && ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                            ancestor.entry(),
                            ancestor.subCellMask64(),
                            ancestor.exactCellMask4096(),
                            canonical);
        }
        if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, PackedNodeKey.ny(canonical))) {
            return false;
        }
        VclodV5Codec.PageNodeEntry entry = findSuperNodeEntry(canonical, false);
        return entry != null && hasRenderableQuads(entry);
    }

    /**
     * Looks up a RAM-resident {@code L1} section entry using strictly canonical (tier-stripped)
     * keys.
     */
    public VclodCodec.RegionEntry findLod1EntryInRam(long canonicalOrTieredKey) {
        long canonical = PackedNodeKey.stripTier(canonicalOrTieredKey);
        return diskCache.findSectionInRam(canonical, (byte) 1);
    }

    /**
     * Looks up a RAM-resident {@code L1} entry ready for GPU upload: when {@code allowFine1m ==
     * false}, prefers the background pre-folded {@code 2m} cache so the Render Thread never runs
     * synchronous {@code foldSingleFine1mTo2m} Porter-Duff rollup + meshing.
     */
    public VclodCodec.RegionEntry findLod1EntryForUpload(
            long canonicalOrTieredKey, boolean allowFine1m) {
        long canonical = PackedNodeKey.stripTier(canonicalOrTieredKey);
        if (!allowFine1m) {
            VclodCodec.RegionEntry prefolded = diskCache.findFolded2mSectionInRam(canonical);
            if (prefolded != null) {
                return prefolded;
            }
        }
        return diskCache.findSectionInRam(canonical, (byte) 1);
    }

    /**
     * Looks up a RAM-resident super-node page entry using strictly canonical (tier-stripped) keys.
     */
    public VclodV5Codec.PageNodeEntry findSuperNodeEntry(
            long canonicalOrTieredKey, boolean triggerAsyncLoad) {
        long canonical = PackedNodeKey.stripTier(canonicalOrTieredKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        if (shift <= 0) {
            return null;
        }
        int px = PackedNodeKey.originSectionX(canonical) >> 4;
        int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
        if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, PackedNodeKey.ny(canonical))) {
            return null;
        }
        VclodSuperNodePageCache.CachedSuperNodePage page =
                diskCache.getCachedSuperNodePage(shift, px, pz);
        if (page == null) {
            if (triggerAsyncLoad && diskCache.hasPyramidPage(shift, px, pz)) {
                diskCache.requestAsyncSuperNodePageLoad(shift, px, pz);
            }
            return null;
        }
        return page.findEntry(canonical);
    }

    /**
     * Walks coarser ancestors in RAM to locate a parent {@link VclodV5Codec.PageNodeEntry} for
     * Clip-Derived synthesis.
     */
    public VclodV5Codec.PageNodeEntry findNearestCachedAncestorEntry(long childKey) {
        VclodSuperNodePageCache.IndexedSuperNode idx = findNearestCachedAncestorIndexed(childKey);
        return idx != null ? idx.entry() : null;
    }

    private void requestAsyncLod1RegionLoadOnce(int rx, int rz) {
        long gen = readableDataVersion();
        Path dir = diskCache.activeCacheDir();
        if (rx == lastLod1LoadRx
                && rz == lastLod1LoadRz
                && gen == lastLod1LoadGen
                && dir == lastLod1LoadDir) {
            return;
        }
        lastLod1LoadRx = rx;
        lastLod1LoadRz = rz;
        lastLod1LoadGen = gen;
        lastLod1LoadDir = dir;
        diskCache.requestAsyncLod1RegionLoad(rx, rz);
    }

    private VclodSuperNodePageCache.IndexedSuperNode findNearestCachedAncestorIndexed(
            long childKey) {
        long canonical = PackedNodeKey.stripTier(childKey);
        int childShift = PackedNodeKey.nodeShift(canonical);
        int ox = PackedNodeKey.originSectionX(canonical);
        int oy = PackedNodeKey.originSectionY(canonical);
        int oz = PackedNodeKey.originSectionZ(canonical);
        int startShift = childShift == 0 ? 2 : (childShift + 1);
        long gen = readableDataVersion();
        Path dir = diskCache.activeCacheDir();
        if (lastAncIndexed != null
                && startShift == lastAncMinShift
                && gen == lastAncGen
                && dir == lastAncCacheDir
                && PackedNodeKey.fromSection(lastAncHitShift, ox, oy, oz) == lastAncNodeKey) {
            return lastAncIndexed;
        }
        int px = ox >> 4;
        int pz = oz >> 4;
        for (int pShift = startShift; pShift <= PackedNodeKey.MAX_NODE_SHIFT; pShift++) {
            VclodSuperNodePageCache.CachedSuperNodePage page =
                    diskCache.getCachedSuperNodePage(pShift, px, pz);
            if (page == null) {
                continue;
            }
            long parentCanonical = PackedNodeKey.fromSection(pShift, ox, oy, oz);
            VclodSuperNodePageCache.IndexedSuperNode idx = page.findIndexed(parentCanonical);
            if (idx != null) {
                lastAncMinShift = startShift;
                lastAncHitShift = pShift;
                lastAncNodeKey = parentCanonical;
                lastAncGen = gen;
                lastAncCacheDir = dir;
                lastAncIndexed = idx;
                return idx;
            }
        }
        return null;
    }

    /**
     * Returns the pre-packed super-node entry when the UV epoch is still current, else {@code
     * null}.
     */
    public VclodSuperNodePageCache.PrepackedSuperNode findPrepackedSuperNode(
            long canonicalOrTieredKey) {
        long canonical = PackedNodeKey.stripTier(canonicalOrTieredKey);
        int shift = PackedNodeKey.nodeShift(canonical);
        if (shift <= 0) {
            return null;
        }
        int px = PackedNodeKey.originSectionX(canonical) >> 4;
        int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
        if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, PackedNodeKey.ny(canonical))) {
            return null;
        }
        VclodSuperNodePageCache.CachedSuperNodePage page =
                diskCache.getCachedSuperNodePage(shift, px, pz);
        if (page == null || page.uvEpoch() != diskCache.materialUvEpoch()) {
            return null;
        }
        return page.findPrepacked(canonical);
    }

    private static boolean hasRenderableQuads(VclodCodec.RegionEntry entry) {
        return entry.packedVoxelQuads().length > 0 || entry.macroCards16().length > 0;
    }

    private static boolean hasRenderableQuads(VclodV5Codec.PageNodeEntry entry) {
        return entry.packedVoxelQuads().length > 0 || entry.macroCards16().length > 0;
    }
}
