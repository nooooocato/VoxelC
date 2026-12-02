package dev.voxelc.core.lod;

import dev.voxelc.core.layout.LodProfileLayout;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable data-driven Micro-LOD profile describing composable GPU reduction actions,
 * distance/pixel thresholds, and per-profile block/tag exclusions.
 *
 * @param id                4-bit GPU profile slot ({@code 0..15})
 * @param name              canonical profile name (e.g., {@code "crop_grid"})
 * @param enabled           whether this profile is active on GPU
 * @param actionFlags       bitmask of {@code LodProfileLayout.ACTION_*} (excluding {@code ACTION_ENABLED})
 * @param stage1Dist        Stage 1 distance threshold in meters ({@code 0..255})
 * @param stage2Dist        Stage 2 distance threshold in meters ({@code 0..255})
 * @param stage3Dist        Stage 3 distance threshold in meters ({@code 0..255})
 * @param farCullDist       far-distance cull threshold in meters ({@code 0..255})
 * @param solidifyDist      opaque/translucent solidification distance in meters ({@code 0..255})
 * @param subpixelMaxPx     sub-pixel cull/promotion threshold in pixels ({@code 0..255})
 * @param ditherHalfBand    distance dither half-band width in meters ({@code 0..255})
 * @param chainLod1Dist     1D chain stride-2 distance in meters ({@code 0..255})
 * @param chainLod2Dist     1D chain stride-4 distance in meters ({@code 0..255})
 * @param chainFarDist      1D chain far cull distance in meters ({@code 0..255})
 * @param planeCollapseMode {@code LodProfileLayout.PLANE_COLLAPSE_*} mode
 * @param excludeBlocks     block IDs ({@code "ns:id"}) or tags ({@code "#ns:tag"}) excluded from this profile
 */
public record MicroLodProfile(
        int id,
        String name,
        boolean enabled,
        int actionFlags,
        int stage1Dist,
        int stage2Dist,
        int stage3Dist,
        int farCullDist,
        int solidifyDist,
        int subpixelMaxPx,
        int ditherHalfBand,
        int chainLod1Dist,
        int chainLod2Dist,
        int chainFarDist,
        int planeCollapseMode,
        Set<String> excludeBlocks
) {
    /** Validates bounds and defensively copies {@code excludeBlocks}. */
    public MicroLodProfile {
        Objects.requireNonNull(name, "name");
        if (id < 0 || id >= LodProfileLayout.MAX_PROFILES) {
            throw new IllegalArgumentException("Profile id must be in [0, 15], got " + id);
        }
        excludeBlocks = excludeBlocks == null ? Set.of() : Set.copyOf(excludeBlocks);
    }

    /** Sparse JSON overlay patch for merging onto a base {@link MicroLodProfile}. */
    public record Patch(
            Integer id,
            Boolean enabled,
            Integer actionFlags,
            Integer stage1Dist,
            Integer stage2Dist,
            Integer stage3Dist,
            Integer farCullDist,
            Integer solidifyDist,
            Integer subpixelMaxPx,
            Integer ditherHalfBand,
            Integer chainLod1Dist,
            Integer chainLod2Dist,
            Integer chainFarDist,
            Integer planeCollapseMode,
            Set<String> excludeBlocks
    ) {
        public Patch {
            excludeBlocks = excludeBlocks == null ? Set.of() : Set.copyOf(excludeBlocks);
        }
    }

    /** Returns a new profile with non-null fields from {@code patch} applied and {@code excludeBlocks} unioned. */
    public MicroLodProfile applyPatch(Patch patch) {
        if (patch == null) {
            return this;
        }
        Set<String> mergedExcludes = excludeBlocks;
        if (!patch.excludeBlocks().isEmpty()) {
            LinkedHashSet<String> union = new LinkedHashSet<>(excludeBlocks);
            union.addAll(patch.excludeBlocks());
            mergedExcludes = Set.copyOf(union);
        }
        return new MicroLodProfile(
                patch.id() != null ? clampByte(patch.id(), LodProfileLayout.MAX_PROFILES - 1) : id,
                name,
                patch.enabled() != null ? patch.enabled() : enabled,
                patch.actionFlags() != null ? patch.actionFlags() : actionFlags,
                patch.stage1Dist() != null ? clampByte(patch.stage1Dist(), 255) : stage1Dist,
                patch.stage2Dist() != null ? clampByte(patch.stage2Dist(), 255) : stage2Dist,
                patch.stage3Dist() != null ? clampByte(patch.stage3Dist(), 255) : stage3Dist,
                patch.farCullDist() != null ? clampByte(patch.farCullDist(), 255) : farCullDist,
                patch.solidifyDist() != null ? clampByte(patch.solidifyDist(), 255) : solidifyDist,
                patch.subpixelMaxPx() != null ? clampByte(patch.subpixelMaxPx(), 255) : subpixelMaxPx,
                patch.ditherHalfBand() != null ? clampByte(patch.ditherHalfBand(), 255) : ditherHalfBand,
                patch.chainLod1Dist() != null ? clampByte(patch.chainLod1Dist(), 255) : chainLod1Dist,
                patch.chainLod2Dist() != null ? clampByte(patch.chainLod2Dist(), 255) : chainLod2Dist,
                patch.chainFarDist() != null ? clampByte(patch.chainFarDist(), 255) : chainFarDist,
                patch.planeCollapseMode() != null ? patch.planeCollapseMode() : planeCollapseMode,
                mergedExcludes
        );
    }

    /** Compiles this profile into its 32-byte GPU {@link LodProfileLayout.LodProfileGpu} struct. */
    public LodProfileLayout.LodProfileGpu toGpu() {
        int flags = enabled
                ? (actionFlags | LodProfileLayout.ACTION_ENABLED)
                : (actionFlags & ~LodProfileLayout.ACTION_ENABLED);
        if (id == 0 || !enabled) {
            flags = 0;
        }
        return new LodProfileLayout.LodProfileGpu(
                flags,
                LodProfileLayout.packUint8x4(stage1Dist, stage2Dist, stage3Dist, farCullDist),
                LodProfileLayout.packUint8x4(
                        solidifyDist, subpixelMaxPx, ditherHalfBand, LodProfileLayout.DEFAULT_VERTICAL_GAIN),
                LodProfileLayout.packUint8x4(chainLod1Dist, chainLod2Dist, chainFarDist, 0),
                planeCollapseMode,
                0,
                0,
                0
        );
    }

    /** Builds a {@link MicroLodProfile} from a default {@link LodProfileLayout.LodProfileGpu} entry. */
    public static MicroLodProfile fromGpu(int id, String name, LodProfileLayout.LodProfileGpu gpu) {
        boolean enabled = (gpu.actionFlags() & LodProfileLayout.ACTION_ENABLED) != 0;
        return new MicroLodProfile(
                id,
                name,
                enabled,
                gpu.actionFlags() & ~LodProfileLayout.ACTION_ENABLED,
                gpu.stageDistances() & 0xFF,
                (gpu.stageDistances() >>> 8) & 0xFF,
                (gpu.stageDistances() >>> 16) & 0xFF,
                (gpu.stageDistances() >>> 24) & 0xFF,
                gpu.promoteAndCull() & 0xFF,
                (gpu.promoteAndCull() >>> 8) & 0xFF,
                (gpu.promoteAndCull() >>> 16) & 0xFF,
                gpu.chainDistances() & 0xFF,
                (gpu.chainDistances() >>> 8) & 0xFF,
                (gpu.chainDistances() >>> 16) & 0xFF,
                gpu.planeCollapseMode(),
                Set.of()
        );
    }

    private static int clampByte(int value, int max) {
        return Math.clamp(value, 0, max);
    }
}
