package dev.voxelc.lod;

import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;

/**
 * Pure stateless optical-matching helper for Stream-0 translucent solids (such as {@code ICE} and
 * {@code FROSTED_ICE}) whose {@code L0} appearance composites {@code srcOver(substrate, sprite)} in
 * {@code raster_translucent.slang} while {@code LOD 1..4} renders them on opaque Stream 0 with zero
 * shader changes via multiplicative biome-palette tinting.
 */
final class MacroOpticalTintHelper {

    static final float DEFAULT_TRANSLUCENT_SOLID_ALPHA = 190.0f / 255.0f; // vanilla ice.png alpha
    private static final float WATER_SPRITE_MEAN_LUMA = 0.72f;
    private static final double WATER_ABSORPTION_BETA = 0.22;
    private static final int DEEP_SEABED_FALLBACK_ARGB = 0xFF4A5044;
    private static final int UNCHANGED_TINT_THRESHOLD = 252;

    private MacroOpticalTintHelper() {}

    /** Returns {@code true} for Stream-0 translucent solids ({@code ICE}, {@code FROSTED_ICE}). */
    static boolean isStream0TranslucentSolid(long flags) {
        return BlockStateFlagBit.TRANSLUCENT.isSet(flags)
                && !BlockStateFlagBit.FLUID.isSet(flags)
                && !BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                && !BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags);
    }

    /**
     * Fast scan returning {@code true} iff any voxel in {@code stateIds[0..len)} is a Stream-0
     * translucent solid.
     */
    static boolean containsStream0TranslucentSolid(
            int[] stateIds, int len, BlockStateDescriptorTable descriptors) {
        for (int i = 0; i < len; i++) {
            int sid = stateIds[i];
            if (sid > 0 && isStream0TranslucentSolid(descriptors.flags(sid))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Probes the optical substrate directly beneath Stream-0 translucent solid columns in a macro
     * cell, scanning past consecutive translucent-solid layers to mirror {@code L0} {@code
     * CUBE_GLASS} inner-wall culling. Returns {@code 0} when floating over open air (stay untinted
     * white).
     */
    static int resolveTranslucentSolidSubstrateRgb(
            int[] haloStates,
            int[] cellStates,
            int baseX,
            int baseY,
            int baseZ,
            int cellDim,
            int sectionY,
            BlockStateDescriptorTable descriptors,
            SubmergedColumnCarrier submergedCarrier,
            int grassTintArgb,
            int waterTintArgb) {
        int n = Math.max(1, cellDim);
        int slice = n * n;
        int underR = 0;
        int underG = 0;
        int underB = 0;
        int underCount = 0;
        for (int dz = 0; dz < n; dz++) {
            for (int dx = 0; dx < n; dx++) {
                int lowestLy =
                        findLowestTranslucentSolidY(cellStates, dx, dz, n, slice, descriptors);
                if (lowestLy < 0) {
                    continue;
                }
                int subRgb =
                        haloStates != null
                                ? probeColumnInHalo(
                                        haloStates,
                                        baseX + dx,
                                        baseY + lowestLy,
                                        baseZ + dz,
                                        sectionY,
                                        descriptors,
                                        submergedCarrier,
                                        grassTintArgb,
                                        waterTintArgb)
                                : probeColumnInCell(
                                        cellStates,
                                        dx,
                                        lowestLy,
                                        dz,
                                        n,
                                        slice,
                                        descriptors,
                                        grassTintArgb,
                                        waterTintArgb);
                if (subRgb != 0) {
                    underR += (subRgb >>> 16) & 0xFF;
                    underG += (subRgb >>> 8) & 0xFF;
                    underB += subRgb & 0xFF;
                    underCount++;
                }
            }
        }
        if (underCount == 0) {
            return 0;
        }
        return MacroCellAggregator.packRgb(
                (underR + (underCount >>> 1)) / underCount,
                (underG + (underCount >>> 1)) / underCount,
                (underB + (underCount >>> 1)) / underCount);
    }

    /**
     * Computes the Beer-Lambert underwater radiance RGB matching {@code blit_voxel.slang} and
     * {@code raster_translucent.slang} ({@code 0.30} deep-body in-scatter + seabed transmission).
     */
    static int computeWaterSubstrateRgb(int waterTintArgb, int seabedRgb, int waterDepthBlocks) {
        float transmit = (float) Math.exp(-WATER_ABSORPTION_BETA * Math.max(1, waterDepthBlocks));
        float waterWeight = (0.797f - 0.087f * transmit) * WATER_SPRITE_MEAN_LUMA;
        float bedWeight = 0.29f * transmit;
        int tr = (waterTintArgb >>> 16) & 0xFF;
        int tg = (waterTintArgb >>> 8) & 0xFF;
        int tb = waterTintArgb & 0xFF;
        int sr = (seabedRgb >>> 16) & 0xFF;
        int sg = (seabedRgb >>> 8) & 0xFF;
        int sb = seabedRgb & 0xFF;
        return MacroCellAggregator.packRgb(
                Math.round(waterWeight * tr + bedWeight * sr),
                Math.round(waterWeight * tg + bedWeight * sg),
                Math.round(waterWeight * tb + bedWeight * sb));
    }

    /**
     * Computes the multiplicative opaque palette tint {@code 0xFFRRGGBB} such that {@code texRgb *
     * tintRgb ≈ alpha * surfaceRgb + (1 - alpha) * substrateRgb}. Collapses imperceptible deltas
     * ({@code >= 252} on all channels) back to {@code 0xFFFFFFFF}.
     */
    static int computeTranslucentSolidTintArgb(int surfaceProxyArgb, int substrateRgb) {
        if (substrateRgb == 0) {
            return 0xFFFFFFFF;
        }
        int alphaByte = (surfaceProxyArgb >>> 24) & 0xFF;
        float a =
                (alphaByte > 12 && alphaByte < 250)
                        ? (alphaByte / 255.0f)
                        : DEFAULT_TRANSLUCENT_SOLID_ALPHA;
        int sr = (surfaceProxyArgb >>> 16) & 0xFF;
        int sg = (surfaceProxyArgb >>> 8) & 0xFF;
        int sb = surfaceProxyArgb & 0xFF;
        if (sr == 0 && sg == 0 && sb == 0) {
            return 0xFFFFFFFF;
        }
        int ur = (substrateRgb >>> 16) & 0xFF;
        int ug = (substrateRgb >>> 8) & 0xFF;
        int ub = substrateRgb & 0xFF;
        int tintR = computeChannelTint(sr, ur, a);
        int tintG = computeChannelTint(sg, ug, a);
        int tintB = computeChannelTint(sb, ub, a);
        if (tintR >= UNCHANGED_TINT_THRESHOLD
                && tintG >= UNCHANGED_TINT_THRESHOLD
                && tintB >= UNCHANGED_TINT_THRESHOLD) {
            return 0xFFFFFFFF;
        }
        return MacroCellAggregator.packRgb(tintR, tintG, tintB);
    }

    private static int computeChannelTint(int surfaceChan, int underChan, float alpha) {
        float target = alpha * surfaceChan + (1.0f - alpha) * underChan;
        float denom = Math.max(24.0f, (float) surfaceChan);
        return Math.clamp(Math.round((255.0f * target) / denom), 64, 255);
    }

    private static int findLowestTranslucentSolidY(
            int[] cellStates,
            int dx,
            int dz,
            int n,
            int slice,
            BlockStateDescriptorTable descriptors) {
        int col = dz * n + dx;
        for (int ly = 0; ly < n; ly++) {
            int sid = cellStates[ly * slice + col];
            if (sid > 0 && isStream0TranslucentSolid(descriptors.flags(sid))) {
                return ly;
            }
        }
        return -1;
    }

    private static int probeColumnInHalo(
            int[] haloStates,
            int lx,
            int lowestY,
            int lz,
            int sectionY,
            BlockStateDescriptorTable descriptors,
            SubmergedColumnCarrier submergedCarrier,
            int grassTintArgb,
            int waterTintArgb) {
        int clampedX = Math.clamp(lx, 0, 15);
        int clampedZ = Math.clamp(lz, 0, 15);
        int colOff = (clampedZ + 1) * VoxelSectionSnapshot.HALO_DIM + (clampedX + 1);
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        for (int y = lowestY - 1; y >= -1; y--) {
            int sid = haloStates[(y + 1) * dY + colOff];
            if (sid <= 0) {
                return 0; // open air beneath ice
            }
            long flags = descriptors.flags(sid);
            if (BlockStateFlagBit.AIR.isSet(flags)) {
                return 0;
            }
            if (isStream0TranslucentSolid(flags)) {
                continue; // skip stacked ice-ice layers (matches L0 CUBE_GLASS inner culling)
            }
            if ((BlockStateFlagBit.FLUID.isSet(flags) && BlockStateFlagBit.TRANSLUCENT.isSet(flags))
                    || BlockStateFlagBit.SUBMERGED_FLORA.isSet(flags)) {
                return probeWaterBelowInHalo(
                        haloStates,
                        colOff,
                        dY,
                        y,
                        clampedX,
                        clampedZ,
                        sectionY,
                        descriptors,
                        submergedCarrier,
                        waterTintArgb);
            }
            if (isOpaqueSubstrate(flags, descriptors.opaqueRatio(sid))) {
                int raw = descriptors.proxyArgb(sid);
                return BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                        ? MacroVoxelDownsampler.multiplyArgb(raw, grassTintArgb)
                        : raw;
            }
        }
        return 0;
    }

    private static int probeWaterBelowInHalo(
            int[] haloStates,
            int colOff,
            int dY,
            int startY,
            int lx,
            int lz,
            int sectionY,
            BlockStateDescriptorTable descriptors,
            SubmergedColumnCarrier submergedCarrier,
            int waterTintArgb) {
        int localDepth = 0;
        int seabedRgb = DEEP_SEABED_FALLBACK_ARGB;
        boolean hitFloor = false;
        for (int y = startY; y >= -1; y--) {
            int sid = haloStates[(y + 1) * dY + colOff];
            if (sid <= 0) {
                continue;
            }
            long flags = descriptors.flags(sid);
            if (BlockStateFlagBit.FLUID.isSet(flags)
                    || BlockStateFlagBit.SUBMERGED_FLORA.isSet(flags)) {
                localDepth++;
            } else if (!isStream0TranslucentSolid(flags)
                    && isOpaqueSubstrate(flags, descriptors.opaqueRatio(sid))) {
                seabedRgb = descriptors.proxyArgb(sid);
                hitFloor = true;
                break;
            }
        }
        int effDepth;
        if (hitFloor) {
            effDepth = Math.max(1, localDepth);
        } else {
            int waterTopWorldY = (sectionY << 4) + startY;
            if (submergedCarrier != null
                    && submergedCarrier.seabedY(lx, lz) != SubmergedColumnCarrier.UNKNOWN_Y
                    && submergedCarrier.seabedY(lx, lz) < waterTopWorldY) {
                long resolved = submergedCarrier.resolveWaterColumn(lx, waterTopWorldY, lz);
                effDepth = (int) (resolved >>> 32);
                seabedRgb = (int) resolved;
            } else {
                effDepth = Math.max(1, localDepth + 8);
            }
        }
        return computeWaterSubstrateRgb(waterTintArgb, seabedRgb, effDepth);
    }

    private static int probeColumnInCell(
            int[] cellStates,
            int dx,
            int lowestLy,
            int dz,
            int n,
            int slice,
            BlockStateDescriptorTable descriptors,
            int grassTintArgb,
            int waterTintArgb) {
        int col = dz * n + dx;
        for (int ly = lowestLy - 1; ly >= 0; ly--) {
            int sid = cellStates[ly * slice + col];
            if (sid <= 0) {
                return 0;
            }
            long flags = descriptors.flags(sid);
            if (BlockStateFlagBit.AIR.isSet(flags)) {
                return 0;
            }
            if (isStream0TranslucentSolid(flags)) {
                continue;
            }
            if (BlockStateFlagBit.FLUID.isSet(flags)
                    && BlockStateFlagBit.TRANSLUCENT.isSet(flags)) {
                return computeWaterSubstrateRgb(waterTintArgb, DEEP_SEABED_FALLBACK_ARGB, 8);
            }
            if (isOpaqueSubstrate(flags, descriptors.opaqueRatio(sid))) {
                int raw = descriptors.proxyArgb(sid);
                return BlockStateFlagBit.BIOME_TINTED.isSet(flags)
                        ? MacroVoxelDownsampler.multiplyArgb(raw, grassTintArgb)
                        : raw;
            }
        }
        return 0;
    }

    private static boolean isOpaqueSubstrate(long flags, float opaqueRatio) {
        return !BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(flags)
                && !BlockStateFlagBit.BEACON_EMITTER.isSet(flags)
                && (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags) || opaqueRatio >= 0.45f);
    }
}
