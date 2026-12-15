package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;

/**
 * Frozen {@code C-0} immutable upload ticket describing one horizon node scheduled for admission
 * or in-place COW replacement across {@link HorizonArenaPort}.
 *
 * @param tieredNodeKey          64-bit {@link PackedNodeKey} carrying runtime {@link ResidencyTier} in bits {@code [56:55]}
 * @param lodLevel               target LOD level in {@code [0..7]}
 * @param nodeShift              octree super-node shift in {@code [0..4]}
 * @param fine1m                 whether the node carries native 1 m ({@code 16^3}) cells
 * @param derivedChild           whether this node is a memory-only Clip-Derived Child (never persisted to disk)
 * @param replacesExistingSlot   {@code true} for COW halo re-bake / in-place replacement (excluded from {@code netNewInflight})
 * @param estimatedVoxelQuads    estimated Stream-0 voxel quad count ({@code >= 0})
 * @param estimatedGeneralQuads  estimated Stream-1 general quad count ({@code >= 0})
 * @param submissionFrame        frame index at which this ticket was emitted
 */
public record UploadTicket(
        long tieredNodeKey,
        int lodLevel,
        int nodeShift,
        boolean fine1m,
        boolean derivedChild,
        boolean replacesExistingSlot,
        int estimatedVoxelQuads,
        int estimatedGeneralQuads,
        long submissionFrame
) {
    public UploadTicket {
        if (lodLevel < 0 || lodLevel > 7) {
            throw new IllegalArgumentException("lodLevel out of [0..7]: " + lodLevel);
        }
        if (nodeShift < 0 || nodeShift > PackedNodeKey.MAX_NODE_SHIFT) {
            throw new IllegalArgumentException("nodeShift out of [0..4]: " + nodeShift);
        }
        if (estimatedVoxelQuads < 0 || estimatedGeneralQuads < 0) {
            throw new IllegalArgumentException("Estimated quad counts must be non-negative");
        }
    }

    /** Returns the canonical 55-bit spatial key with runtime tier bits {@code [56:55]} stripped. */
    public long canonicalDiskKey() {
        return PackedNodeKey.stripTier(tieredNodeKey);
    }

    /** Returns the runtime {@link ResidencyTier} encoded in {@code tieredNodeKey[56:55]}. */
    public ResidencyTier residencyTier() {
        return PackedNodeKey.residencyTier(tieredNodeKey);
    }
}
