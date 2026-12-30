package dev.voxelc.debug.core.xray;

import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java transition-band ({@code cheb in [RD-2, RD+2]}) and inside-RD column residency auditor
 * backing {@link FrameVramAuditAnalyzer}, honestly separating vanilla server-ungenerated columns
 * from true VoxelC VRAM missing columns.
 */
final class TransitionBandAuditor {

    private TransitionBandAuditor() {}

    static FrameVramAuditAnalyzer.TransitionBandSummary audit(
            List<FrameVramAuditAnalyzer.ColumnAuditInfo> columns,
            double camX,
            double camY,
            double camZ,
            double anchorX,
            double anchorZ,
            int anchorCx,
            int anchorCz,
            int vanillaRdChunks,
            double r0XzBlocks,
            float[] frustumPlanes,
            boolean strict360Eviction,
            boolean detectUnbakedMoats,
            Map<Long, Integer> sectionToSlot,
            Map<Long, Integer> colMinLod,
            byte[] slotLod,
            boolean[] slotUniformLight,
            int[] slotUniformLightByte,
            boolean[] submittedSlot,
            boolean[] occludedSlot,
            int[] renderedPixels) {
        int minBand = Math.max(1, vanillaRdChunks - 2);
        int maxBand = vanillaRdChunks + 2;
        int insideRdMaxCheb = Math.max(1, vanillaRdChunks - 1);
        double insideRdMaxEuclidean =
                Math.max(
                        16.0,
                        Math.min(
                                vanillaRdChunks * 16.0 - 8.0,
                                r0XzBlocks - LodParameterSolver.HYSTERESIS_BLOCKS));
        // At high RD (>= 24) on 8 GB GPUs under the 1.8 GiB Arena cap, VmaRegionArena may evict
        // out-of-frustum sections behind/under the camera unless strict360Eviction disables the
        // waiver.
        boolean frustumScopedEviction =
                !strict360Eviction && vanillaRdChunks >= 24 && frustumPlanes != null;
        int estGroundSy = Math.floorDiv((int) Math.floor(Math.min(62.0, camY - 16.0)), 16);
        int expectedBandCols = 0;
        int vramLod0Cols = 0;
        int vramMacroCols = 0;
        int missingCols = 0;
        int inFrustumMissingCols = 0;
        int unbakedMoatCols = 0;
        int vanillaUnloadedCols = 0;
        int zeroLightSurface = 0;
        int unlitLiveCols = 0;
        int insideRdVramMacroCols = 0;
        int inFrustumInsideRdVramMacroCols = 0;
        List<FrameVramAuditAnalyzer.ColumnDefect> defects = new ArrayList<>();

        for (FrameVramAuditAnalyzer.ColumnAuditInfo col : columns) {
            int cheb =
                    Math.max(Math.abs(col.chunkX() - anchorCx), Math.abs(col.chunkZ() - anchorCz));
            double colCenterHDist =
                    Math.hypot(
                            (col.chunkX() * 16.0 + 8.0) - anchorX,
                            (col.chunkZ() * 16.0 + 8.0) - anchorZ);
            boolean strictlyInsideCylindricalRd =
                    cheb <= insideRdMaxCheb && colCenterHDist <= insideRdMaxEuclidean;
            if (col.liveLoaded() && !col.lightReady()) {
                unlitLiveCols++;
            }
            boolean inBand = cheb >= minBand && cheb <= maxBand;
            boolean hasSurface =
                    col.topNonAirSy() != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y;
            boolean vanillaUnloadedCandidate =
                    !col.liveLoaded()
                            && !col.hasVclodData()
                            && !col.inActiveTrail()
                            && !col.serverChunkGenerated()
                            && cheb <= maxBand;
            boolean unbakedMoatCandidate =
                    !col.liveLoaded()
                            && !col.hasVclodData()
                            && (col.inActiveTrail()
                                    || (col.serverChunkGenerated()
                                            && detectUnbakedMoats
                                            && inBand));
            if (!hasSurface
                    && !col.hasVclodData()
                    && !unbakedMoatCandidate
                    && !vanillaUnloadedCandidate) {
                continue;
            }
            long colKey = PackedNodeKey.columnKey(0, col.chunkX(), col.chunkZ());
            Integer topSlot =
                    hasSurface
                            ? sectionToSlot.get(
                                    PackedNodeKey.packLod0(
                                            col.chunkX(), col.topNonAirSy(), col.chunkZ()))
                            : null;
            Integer bestSlot = topSlot;
            if (bestSlot == null && hasSurface) {
                bestSlot =
                        sectionToSlot.get(
                                PackedNodeKey.packLod0(
                                        col.chunkX(), col.topNonAirSy() - 1, col.chunkZ()));
            }
            Integer anyColLod = colMinLod.get(colKey);
            int vramLod =
                    bestSlot != null
                            ? (slotLod[bestSlot] & 0xFF)
                            : (anyColLod != null ? anyColLod : -1);

            if (vanillaUnloadedCandidate && vramLod < 0) {
                vanillaUnloadedCols++;
                continue;
            }

            int testSy = hasSurface ? col.topNonAirSy() : estGroundSy;
            boolean colInFrustum =
                    frustumPlanes == null
                            || SectionFrustumCuller.intersectsSection(
                                    frustumPlanes,
                                    col.chunkX(),
                                    testSy,
                                    col.chunkZ(),
                                    camX,
                                    camY,
                                    camZ);
            boolean surfaceInFrustum = !frustumScopedEviction || !hasSurface || colInFrustum;
            boolean moatColInFrustum = strict360Eviction || colInFrustum;

            if (inBand) {
                expectedBandCols++;
                if (vramLod == 0) {
                    vramLod0Cols++;
                } else if (vramLod >= 1) {
                    vramMacroCols++;
                }
            }

            boolean submitted = bestSlot != null && submittedSlot[bestSlot];
            boolean occluded = bestSlot != null && occludedSlot[bestSlot];
            int px = bestSlot != null ? renderedPixels[bestSlot] : 0;

            if (topSlot != null
                    && slotUniformLight[topSlot]
                    && slotUniformLightByte[topSlot] == 0) {
                zeroLightSurface++;
                defects.add(
                        new FrameVramAuditAnalyzer.ColumnDefect(
                                col.chunkX(),
                                col.chunkZ(),
                                col.topNonAirSy(),
                                cheb,
                                col.liveLoaded(),
                                col.lightReady(),
                                vramLod,
                                submitted,
                                occluded,
                                px,
                                "ZERO_UNIFORM_LIGHT_SURFACE"));
            }

            if (col.liveLoaded() && col.lightReady() && strictlyInsideCylindricalRd && hasSurface) {
                if (topSlot == null) {
                    if (bestSlot != null
                            && (slotLod[bestSlot] & 0xFF) >= 1
                            && !col.topSurfaceL0Known()) {
                        insideRdVramMacroCols++;
                        if (colInFrustum) {
                            inFrustumInsideRdVramMacroCols++;
                        }
                        defects.add(
                                new FrameVramAuditAnalyzer.ColumnDefect(
                                        col.chunkX(),
                                        col.chunkZ(),
                                        col.topNonAirSy(),
                                        cheb,
                                        true,
                                        true,
                                        slotLod[bestSlot] & 0xFF,
                                        submittedSlot[bestSlot],
                                        occludedSlot[bestSlot],
                                        renderedPixels[bestSlot],
                                        "INSIDE_RD_VRAM_MACRO_LOD"));
                    } else if (surfaceInFrustum) {
                        missingCols++;
                        if (colInFrustum) {
                            inFrustumMissingCols++;
                        }
                        defects.add(
                                new FrameVramAuditAnalyzer.ColumnDefect(
                                        col.chunkX(),
                                        col.chunkZ(),
                                        col.topNonAirSy(),
                                        cheb,
                                        true,
                                        true,
                                        vramLod,
                                        submitted,
                                        occluded,
                                        px,
                                        vramLod < 0
                                                ? "MISSING_LIVE_SURFACE_IN_VRAM"
                                                : "MISSING_TOP_SURFACE_SECTION_IN_VRAM"));
                    }
                } else if ((slotLod[topSlot] & 0xFF) >= 1) {
                    insideRdVramMacroCols++;
                    if (colInFrustum || col.topSurfaceL0Known()) {
                        inFrustumInsideRdVramMacroCols++;
                    }
                    defects.add(
                            new FrameVramAuditAnalyzer.ColumnDefect(
                                    col.chunkX(),
                                    col.chunkZ(),
                                    col.topNonAirSy(),
                                    cheb,
                                    true,
                                    true,
                                    slotLod[topSlot] & 0xFF,
                                    submittedSlot[topSlot],
                                    occludedSlot[topSlot],
                                    renderedPixels[topSlot],
                                    "INSIDE_RD_VRAM_MACRO_LOD"));
                }
            } else if (inBand
                    && !col.liveLoaded()
                    && col.hasVclodData()
                    && vramLod < 0
                    && surfaceInFrustum) {
                missingCols++;
                if (colInFrustum) {
                    inFrustumMissingCols++;
                }
                defects.add(
                        new FrameVramAuditAnalyzer.ColumnDefect(
                                col.chunkX(),
                                col.chunkZ(),
                                col.topNonAirSy(),
                                cheb,
                                false,
                                false,
                                -1,
                                false,
                                false,
                                0,
                                "MISSING_HORIZON_BAND_IN_VRAM"));
            } else if (unbakedMoatCandidate && vramLod < 0 && moatColInFrustum) {
                missingCols++;
                if (colInFrustum) {
                    inFrustumMissingCols++;
                }
                unbakedMoatCols++;
                defects.add(
                        new FrameVramAuditAnalyzer.ColumnDefect(
                                col.chunkX(),
                                col.chunkZ(),
                                col.topNonAirSy(),
                                cheb,
                                false,
                                false,
                                -1,
                                false,
                                false,
                                0,
                                "UNBAKED_MOAT_NO_L0_OR_HORIZON"));
            }
        }
        defects.sort(Comparator.comparingInt(FrameVramAuditAnalyzer.ColumnDefect::chebDist));
        return new FrameVramAuditAnalyzer.TransitionBandSummary(
                minBand,
                maxBand,
                expectedBandCols,
                vramLod0Cols,
                vramMacroCols,
                missingCols,
                zeroLightSurface,
                unlitLiveCols,
                insideRdVramMacroCols,
                FrameVramAuditAnalyzer.truncate(defects),
                unbakedMoatCols,
                inFrustumMissingCols,
                inFrustumInsideRdVramMacroCols,
                vanillaUnloadedCols);
    }
}
