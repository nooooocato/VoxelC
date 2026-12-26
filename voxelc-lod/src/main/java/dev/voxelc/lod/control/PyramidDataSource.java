package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.ResidencyTier;

/**
 * Pure-JDK read-only pyramid data oracle queried by {@link CutSetMaskSolver} and {@link
 * NestedMonotoneResidencyController}.
 *
 * <p>Every {@code canonicalNodeKey} passed to this interface is strictly stripped of runtime {@code
 * PackedNodeKey[56:55]} tier bits ({@code PackedNodeKey.stripTier(key)}).
 */
public interface PyramidDataSource {

    /**
     * Returns {@code true} iff native geometry data exists for {@code (canonicalNodeKey, tier)}.
     */
    boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier);

    /**
     * Returns quantized horizontal error {@code delta_xz} ({@code 0..255}) for {@code
     * canonicalNodeKey}.
     */
    int deltaXzU8(long canonicalNodeKey);

    /**
     * Returns quantized vertical error {@code delta_y} ({@code 0..255}) for {@code
     * canonicalNodeKey}.
     */
    int deltaYU8(long canonicalNodeKey);

    /**
     * Returns packed {@code (deltaXzU8 & 0xFF) | ((deltaYU8 & 0xFF) << 8)} in a single lookup so
     * implementations avoid redundant page probes on the Render Thread.
     */
    default int packedDeltaXzYU16(long canonicalNodeKey) {
        return (deltaXzU8(canonicalNodeKey) & 0xFF) | ((deltaYU8(canonicalNodeKey) & 0xFF) << 8);
    }

    /** Returns estimated Stream-0 voxel quad count for admission headroom checks. */
    int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier);

    /** Returns estimated Stream-1 general quad count for admission headroom checks. */
    int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier);

    /**
     * Returns RAM-cached {@link VclodV5Codec.PageNodeEntry} for a coarse parent node when
     * synthesizing a memory-only {@link ClipDerivedChildBuilder.ClipDerivedChild}, or {@code null}
     * if unavailable in RAM.
     */
    VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey);

    /**
     * Returns {@code true} iff the spatial volume of {@code canonicalNodeKey} contains non-empty
     * terrain (false for pure-sky or buried-solid collapsed nodes).
     */
    default boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
        return true;
    }

    /**
     * Returns {@code true} iff persisted data for {@code (canonicalNodeKey, tier)} exists on disk
     * and is still loading asynchronously into RAM (scheduling the load if needed), so non-urgent
     * refinement should wait rather than synthesizing a coarse derived proxy.
     */
    default boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
        return false;
    }

    /**
     * Monotonic revision counter incremented whenever new RAM or disk pyramid data arrives (e.g.,
     * freshly baked {@code L1} on chunk unload or completed async page load).
     */
    default long dataRevision() {
        return 0L;
    }

    /**
     * Monotonic counter incremented when read-only background disk loads finish populating RAM
     * (wakes root-admission and refinement sweeps without triggering dirty-data COW super
     * refreshes).
     */
    default long ramLoadGeneration() {
        return dataRevision();
    }

    /**
     * Unified read-side monotonic version combining write-side {@link #dataRevision()} and
     * read-only {@link #ramLoadGeneration()}. Every read-side cache, fallback scanner, delta cache,
     * and refine/reconcile wakeup keys on this token, while write-only Phase-4 COW super-node
     * refreshes remain keyed solely on {@link #dataRevision()}.
     */
    default long readableDataVersion() {
        return dataRevision() + ramLoadGeneration();
    }

    /**
     * Fast O(1) column-level hint for fallback {@code L1} scanning: returns {@code false} when
     * column {@code (sx, sz)} definitely has no RAM-resident {@code L1} data (scheduling an async
     * disk load if persisted).
     */
    default boolean hasAnyLod1InColumn(int sx, int sz) {
        return true;
    }

    /**
     * Fast O(1) scope-level hint indicating whether any {@code L1_1M} ({@code fine1m}) entries
     * exist in RAM or on disk so Phase-B fine1m refine sweeps skip in O(1) on pure-2m worlds.
     */
    default boolean hasAnyFine1mData() {
        return true;
    }

    /**
     * Wait-free O(1) vertical-slice {@code [minSyInclusive, maxSyExclusive)} column {@code LOD 1}
     * hint. Eliminates empty-sky / below-bedrock false positives during fallback scanning.
     */
    default boolean hasAnyLod1InColumnYRange(
            int sx, int sz, int minSyInclusive, int maxSyExclusive) {
        return hasAnyLod1InColumn(sx, sz);
    }

    /**
     * Returns {@code true} when a persisted super-node page at {@code canonicalRootKey} has already
     * proven this {@code ny} slice empty with no dirty un-rolled RAM edits, so fallback {@code L1}
     * scanning can skip it in O(1).
     */
    default boolean isSuperRootConfirmedEmptyAtSlice(long canonicalRootKey) {
        return false;
    }

    /**
     * Fast O(1) {@code 256 m} page presence check: returns {@code false} when page {@code (pageX,
     * pageZ)} has zero persisted or RAM data across all LODs.
     */
    default boolean hasAnyDataInPage(int pageX, int pageZ) {
        return true;
    }

    /** Fast O(1) {@code 8×8}-chunk quadrant presence check for fallback {@code L1} scanning. */
    default boolean hasAnyLod1InRegion(int regionX, int regionZ) {
        return true;
    }

    /**
     * Optional wait-free snapshot of packed {@code (pageX, pageZ)} coordinates with known RAM or
     * disk data ({@code null} falls back to dense grid iteration).
     */
    default long[] knownDataPageCoordsSnapshot() {
        return null;
    }

    /**
     * Returns {@code true} when the {@code 256 m} page owning {@code canonicalSuperKey} currently
     * has un-flushed dirty {@code LOD 1} columns in RAM (so super-nodes in that page may be
     * partial).
     */
    default boolean isSuperNodePageDirty(long canonicalSuperKey) {
        return false;
    }

    /**
     * Returns {@code true} iff the cached super-node at {@code canonicalSuperKey} already covers
     * the chunk column of {@code canonicalCellKey} (prevents stale partial super-nodes from
     * retiring or overwriting freshly-unloaded fallback {@code L1_2M} columns not yet folded into
     * that super-node).
     */
    default boolean superNodeCoversFallbackColumn(long canonicalSuperKey, long canonicalCellKey) {
        return true;
    }
}
