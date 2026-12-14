package dev.voxelc.core.lod;

import dev.voxelc.core.meshing.SectionExtractScratch;
import dev.voxelc.core.streaming.VoxelSectionSnapshot;
import dev.voxelc.core.streaming.VoxelSectionView;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import dev.voxelc.core.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.Objects;

/**
 * Pure zero-allocation SWAR ({@code 18³} bitplane) thin-shell architectural detector and bounded
 * {@code fine1m} policy constants for Track {@code U3.1} {@code FR-3.2}.
 *
 * <p>Identifies thin-shell structures ({@code 1–2 m} thick walls, roofs, bridges, arches, fences)
 * where {@code structureVoxelCount >= 16 && exposedStructureFaceCount >= 24}, while rejecting
 * {@link BlockStateFlagBit#NATURAL_LEAVES}, fluids, bare {@code emit >= 8} lava/glowstone sheets,
 * and thick buried rock strata.
 */
public final class ThinShellStructureDetector {

    /** Minimum qualifying thin-shell structure voxels inside {@code [0..15]^3}. */
    public static final int MIN_STRUCTURE_VOXELS = 16;
    /** Minimum exposed solid/air faces summed over qualifying thin-shell structure voxels. */
    public static final int MIN_EXPOSED_STRUCTURE_FACES = 24;
    /** Maximum Chebyshev chunk radius for SP/Baker {@code fine1m} baking ({@code 768 m}). */
    public static final int BAKE_FINE_1M_RADIUS_CHUNKS = 48;
    /** Stateless cumulative write-time disk gate for {@code fine1m} sections ({@code 256 MiB}). */
    public static final long MAX_FINE_1M_DISK_BYTES = 256L * 1024L * 1024L;
    /** Hard VRAM slot ceiling for simultaneously resident {@code fine1m} GPU sections. */
    public static final int MAX_RESIDENT_FINE_1M_SLOTS = 2_048;
    /** Inner {@code fine1m} buffer margin beyond live {@code R_live} ({@code 96 m}, kept {@code < R_1}). */
    public static final double FINE_1M_BUFFER_ABOVE_LIVE_METERS = 96.0;
    /** Maximum Spyglass {@code 7.25 deg} focal admission distance for {@code fine1m} ({@code 640 m}). */
    public static final double FINE_1M_SPYGLASS_MAX_METERS = 640.0;
    /** Cosine half-angle threshold for {@code 7.25 deg} Spyglass cone ({@code cos(3.625°) ≈ 0.9980}, tile cone {@code 7.25°}). */
    public static final double FINE_1M_SPYGLASS_COS_THRESHOLD = 0.9920;
    /** Stream-0 {@code VOXEL_QUADS} occupancy ratio pausing new {@code fine1m} admission ({@code 65%}). */
    public static final double VOXEL_QUAD_PAUSE_RATIO = 0.65;
    /** Stream-0 {@code VOXEL_QUADS} occupancy ratio resuming {@code fine1m} admission ({@code 58%}). */
    public static final double VOXEL_QUAD_RESUME_RATIO = 0.58;

    private static final int HALO_DIM = SectionExtractScratch.HALO_DIM;
    private static final int HALO_SLICE = SectionExtractScratch.HALO_SLICE;
    private static final int CORE_ROW_MASK = SectionExtractScratch.CORE_ROW_MASK;
    private static final int EMISSIVE_CUTOFF = MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD;

    private static final long EXCLUDED_CANDIDATE_BITS =
            BlockStateFlagBit.AIR.mask()
                    | BlockStateFlagBit.NATURAL_LEAVES.mask()
                    | BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                    | BlockStateFlagBit.FLUID.mask()
                    | BlockStateFlagBit.SURFACE_FLORA.mask()
                    | BlockStateFlagBit.SUBMERGED_FLORA.mask();

    private static final long ELIGIBLE_CANDIDATE_BITS =
            BlockStateFlagBit.STRUCTURE.mask()
                    | BlockStateFlagBit.THIN_SHELL_CANDIDATE.mask()
                    | BlockStateFlagBit.VERTICAL_LOG.mask();

    private static final long SOLID_FLANKING_BITS =
            BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                    | BlockStateFlagBit.STRUCTURE.mask()
                    | BlockStateFlagBit.THIN_SHELL_CANDIDATE.mask()
                    | BlockStateFlagBit.VERTICAL_LOG.mask();

    /** Cached empty outcome avoiding heap allocation on non-structural sections. */
    public static final DetectionResult EMPTY_RESULT = new DetectionResult(0, 0, false);

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private ThinShellStructureDetector() {
    }

    /** Zero-alloc summary returned by SWAR thin-shell detection on a section. */
    public record DetectionResult(
            int structureVoxelCount,
            int exposedStructureFaceCount,
            boolean qualifiesFine1m
    ) {
    }

    private static final class Scratch {
        final int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        final int[] solidRows = new int[HALO_SLICE];
        final int[] candRows = new int[HALO_SLICE];
    }

    /** Runs the SWAR thin-shell wall/roof detector across {@code snapshot} and its cardinal halos. */
    public static DetectionResult detect(VoxelSectionView snapshot, BlockStateDescriptorTable descriptors) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(descriptors, "descriptors");
        Scratch scratch = SCRATCH.get();
        snapshot.copyCoreAndCardinalBlockStateIds(scratch.haloStates);
        return detectHalo(scratch.haloStates, descriptors, scratch);
    }

    /** Runs the SWAR thin-shell wall/roof detector directly over a {@code 18³} padded state array. */
    public static DetectionResult detectHalo(int[] haloStates, BlockStateDescriptorTable descriptors) {
        Objects.requireNonNull(haloStates, "haloStates");
        Objects.requireNonNull(descriptors, "descriptors");
        return detectHalo(haloStates, descriptors, SCRATCH.get());
    }

    private static DetectionResult detectHalo(
            int[] haloStates, BlockStateDescriptorTable descriptors, Scratch scratch) {
        int[] solidRows = scratch.solidRows;
        int[] candRows = scratch.candRows;
        int candTotal = 0;

        for (int y = -1, cellIdx = 0, rowIdx = 0; y <= 16; y++) {
            boolean coreY = y >= 0 && y < 16;
            for (int z = -1; z <= 16; z++, rowIdx++) {
                boolean coreYZ = coreY && z >= 0 && z < 16;
                int solidMask = 0;
                int candMask = 0;
                int sNeg1 = haloStates[cellIdx++];
                if (sNeg1 > 0 && (descriptors.flags(sNeg1) & SOLID_FLANKING_BITS) != 0L) {
                    solidMask = 1;
                }
                if (coreYZ) {
                    for (int x = 0; x < 16; x++) {
                        int sid = haloStates[cellIdx++];
                        if (sid <= 0) {
                            continue;
                        }
                        long f = descriptors.flags(sid);
                        if ((f & SOLID_FLANKING_BITS) != 0L) {
                            int bit = 1 << (x + 1);
                            solidMask |= bit;
                            if ((f & EXCLUDED_CANDIDATE_BITS) == 0L && (f & ELIGIBLE_CANDIDATE_BITS) != 0L
                                    && ((f & BlockStateFlagBit.STRUCTURE.mask()) != 0L
                                            || descriptors.lightEmission(sid) < EMISSIVE_CUTOFF)) {
                                candMask |= bit;
                            }
                        }
                    }
                    candTotal |= candMask;
                } else {
                    for (int x = 0; x < 16; x++) {
                        int sid = haloStates[cellIdx++];
                        if (sid > 0 && (descriptors.flags(sid) & SOLID_FLANKING_BITS) != 0L) {
                            solidMask |= 1 << (x + 1);
                        }
                    }
                }
                int sPos16 = haloStates[cellIdx++];
                if (sPos16 > 0 && (descriptors.flags(sPos16) & SOLID_FLANKING_BITS) != 0L) {
                    solidMask |= (1 << 17);
                }
                solidRows[rowIdx] = solidMask;
                candRows[rowIdx] = candMask;
            }
        }
        if (candTotal == 0) {
            return EMPTY_RESULT;
        }

        int structVoxels = 0;
        int exposedFaces = 0;
        for (int y = 0; y < 16; y++) {
            int yRowBase = (y + 1) * HALO_DIM;
            for (int z = 0; z < 16; z++) {
                int row = yRowBase + (z + 1);
                int cand = candRows[row] & CORE_ROW_MASK;
                if (cand == 0) {
                    continue;
                }
                int center = solidRows[row];
                // Conservative outside-halo padding prevents border stone cliffs from faking 2 m thin walls.
                int airPX = ~(center >>> 1);
                int airNX = ~(center << 1);
                int airLeft2 = ~((center << 2) | 0x3);
                int airRight2 = ~((center >>> 2) | 0xFFFF0000);
                int thinX = (airPX & airNX) | (airPX & airLeft2) | (airRight2 & airNX);

                int up1 = solidRows[row + HALO_DIM];
                int down1 = solidRows[row - HALO_DIM];
                int airPY = ~up1;
                int airNY = ~down1;
                int airUp2 = (y < 15) ? ~solidRows[row + 2 * HALO_DIM] : 0;
                int airDown2 = (y > 0) ? ~solidRows[row - 2 * HALO_DIM] : 0;
                int thinY = (airPY & airNY) | (airPY & airDown2) | (airUp2 & airNY);

                int south1 = solidRows[row + 1];
                int north1 = solidRows[row - 1];
                int airPZ = ~south1;
                int airNZ = ~north1;
                int airSouth2 = (z < 15) ? ~solidRows[row + 2] : 0;
                int airNorth2 = (z > 0) ? ~solidRows[row - 2] : 0;
                int thinZ = (airPZ & airNZ) | (airPZ & airNorth2) | (airSouth2 & airNZ);

                int thinQualifying = cand & (thinX | thinY | thinZ);
                if (thinQualifying != 0) {
                    structVoxels += Integer.bitCount(thinQualifying);
                    exposedFaces += Integer.bitCount(thinQualifying & airPX)
                            + Integer.bitCount(thinQualifying & airNX)
                            + Integer.bitCount(thinQualifying & airPY)
                            + Integer.bitCount(thinQualifying & airNY)
                            + Integer.bitCount(thinQualifying & airPZ)
                            + Integer.bitCount(thinQualifying & airNZ);
                }
            }
        }
        boolean qualifies = structVoxels >= MIN_STRUCTURE_VOXELS
                && exposedFaces >= MIN_EXPOSED_STRUCTURE_FACES;
        return new DetectionResult(structVoxels, exposedFaces, qualifies);
    }
}
