package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;

/** Pure stateless residency-tree descendant and fallback-root queries extracted from {@link CutSetMaskSolver}. */
final class CutSetTreeQueries {

    private CutSetTreeQueries() {
    }

    static boolean hasNonRetiredFallbackRootInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        if (!cache.hasFallbackL1Roots()) {
            return false;
        }
        int x0 = PackedNodeKey.originSectionX(boundsCanonicalKey);
        int y0 = PackedNodeKey.originSectionY(boundsCanonicalKey);
        int z0 = PackedNodeKey.originSectionZ(boundsCanonicalKey);
        int ext = PackedNodeKey.extentSections(boundsCanonicalKey);
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rootKey = cache.rootAt(i);
            if (CutSetMaskSolver.containsKey(retireSet, rootKey)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry root = cache.entry(rootKey);
            if (root == null || root.nodeShift != 0 || root.tier != ResidencyTier.L1_2M) {
                continue;
            }
            int rx = PackedNodeKey.originSectionX(root.canonicalKey);
            int ry = PackedNodeKey.originSectionY(root.canonicalKey);
            int rz = PackedNodeKey.originSectionZ(root.canonicalKey);
            if (rx >= x0 && rx < x0 + ext && ry >= y0 && ry < y0 + ext && rz >= z0 && rz < z0 + ext) {
                return true;
            }
        }
        return false;
    }

    static void collectNonRetiredFallbackRootsInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet, PrimitiveLongList out) {
        if (!cache.hasFallbackL1Roots()) {
            return;
        }
        int x0 = PackedNodeKey.originSectionX(boundsCanonicalKey);
        int y0 = PackedNodeKey.originSectionY(boundsCanonicalKey);
        int z0 = PackedNodeKey.originSectionZ(boundsCanonicalKey);
        int ext = PackedNodeKey.extentSections(boundsCanonicalKey);
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rootKey = cache.rootAt(i);
            if (CutSetMaskSolver.containsKey(retireSet, rootKey)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry root = cache.entry(rootKey);
            if (root == null || root.nodeShift != 0 || root.tier != ResidencyTier.L1_2M) {
                continue;
            }
            int rx = PackedNodeKey.originSectionX(root.canonicalKey);
            int ry = PackedNodeKey.originSectionY(root.canonicalKey);
            int rz = PackedNodeKey.originSectionZ(root.canonicalKey);
            if (rx >= x0 && rx < x0 + ext && ry >= y0 && ry < y0 + ext && rz >= z0 && rz < z0 + ext) {
                collectNonRetiredDescendants(rootKey, cache, retireSet, out);
                out.add(rootKey);
            }
        }
    }

    static void collectNonRetiredDescendants(
            long parentKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet, PrimitiveLongList out) {
        PyramidResidencyCache.NodeEntry parent = cache.entry(parentKey);
        if (parent == null || parent.childCount == 0) {
            return;
        }
        for (int i = 0; i < parent.childCount; i++) {
            long ck = parent.childTieredKeys[i];
            if (!retireSet.contains(ck)) {
                collectNonRetiredDescendants(ck, cache, retireSet, out);
                out.add(ck);
            }
        }
    }
}
