package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-Java {@code GOAL-5} sparse horizon beacon extractor &amp; camera-facing dynamic Stream-2
 * beam emitter ({@code Track U3.1 FR-5}):
 *
 * <ul>
 *   <li>Detects sky-unobstructed {@link BlockStateFlagBit#BEACON_EMITTER} blocks inside {@code
 *       16^3} chunk sections and inherits topmost stained glass tint above the emitter.
 *   <li>Deduplicates by {@code (worldX, worldZ)} keeping highest Y and enforces the sparse {@link
 *       VclodV5Codec#MAX_PAGE_BEACONS} ({@code <= 8}) per-{@code 256 m} page ceiling.
 *   <li>Emits translucent emissive camera-facing billboard quads directly into Stream 2 {@link
 *       DynamicQuadSink} from {@code worldY + 1} to {@link #MAX_BEACON_TOP_Y} ({@code Y = 320})
 *       outside live {@code LOD 0} radius, retiring noisy static {@code MacroCard16} beacons.
 * </ul>
 */
public final class HorizonBeaconStream2Emitter {

    /** Maximum beam world Y ceiling ({@code Overworld Y = 320}). */
    public static final float MAX_BEACON_TOP_Y = 320.0f;

    /**
     * Minimum horizontal margin inside {@code liveRadiusBlocks} before skipping vanilla-handled
     * beacons.
     */
    private static final double LIVE_OVERLAP_MARGIN_BLOCKS = 4.0;

    /**
     * Maximum horizon beacons emitted into Stream 2 per frame (bounding per-frame dynamic quad
     * cost).
     */
    public static final int MAX_FRAME_BEAM_QUADS = 64;

    private HorizonBeaconStream2Emitter() {}

    /**
     * Scans interior {@code [0..15]^3} of {@code snapshot} for sky-unobstructed beacon blocks,
     * preserving stained glass beam tinting and capping output strictly at {@code maxCount}.
     */
    public static List<MacroVoxelDownsampler.LocalBeacon> extractLocalBeacons(
            VoxelSectionView snapshot,
            int[] haloStates,
            BlockStateDescriptorTable descriptors,
            int maxCount) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(descriptors, "descriptors");
        int cap = Math.max(0, Math.min(VclodV5Codec.MAX_PAGE_BEACONS, maxCount));
        if (cap == 0) {
            return List.of();
        }
        List<MacroVoxelDownsampler.LocalBeacon> found = null;
        for (int y = 0; y < 16; y++) {
            int yBase = (y + 1) * VoxelSectionSnapshot.HALO_SLICE;
            for (int z = 0; z < 16; z++) {
                int rowBase = yBase + (z + 1) * VoxelSectionSnapshot.HALO_DIM + 1;
                for (int x = 0; x < 16; x++) {
                    int sid =
                            haloStates != null
                                    ? haloStates[rowBase + x]
                                    : snapshot.blockStateId(x, y, z);
                    if (sid <= 0
                            || !BlockStateFlagBit.BEACON_EMITTER.isSet(descriptors.flags(sid))) {
                        continue;
                    }
                    int beamRgb =
                            resolveSkyUnobstructedBeamRgb(
                                    snapshot, haloStates, descriptors, x, y, z);
                    if (beamRgb == 0) {
                        continue;
                    }
                    if (found == null) {
                        found = new ArrayList<>(Math.min(cap, 4));
                    }
                    found.add(new MacroVoxelDownsampler.LocalBeacon(x, y, z, beamRgb));
                    if (found.size() >= cap) {
                        return List.copyOf(found);
                    }
                }
            }
        }
        return found != null ? List.copyOf(found) : List.of();
    }

    /**
     * Returns opaque beam {@code ARGB} ({@code 0xFFRRGGBB}), or {@code 0} when blocked from sky.
     */
    private static int resolveSkyUnobstructedBeamRgb(
            VoxelSectionView snapshot,
            int[] haloStates,
            BlockStateDescriptorTable descriptors,
            int x,
            int y,
            int z) {
        int aboveSky = (snapshot.packedLight(x, Math.min(15, y + 1), z) >>> 4) & 0xF;
        if (aboveSky < 14) {
            return 0;
        }
        int tintArgb = 0xFFFFFFFF;
        for (int ay = y + 1; ay < 16; ay++) {
            int aboveSid =
                    haloStates != null
                            ? haloStates[
                                    (ay + 1) * VoxelSectionSnapshot.HALO_SLICE
                                            + (z + 1) * VoxelSectionSnapshot.HALO_DIM
                                            + (x + 1)]
                            : snapshot.blockStateId(x, ay, z);
            if (aboveSid <= 0) {
                continue;
            }
            long f = descriptors.flags(aboveSid);
            if (BlockStateFlagBit.GLASS_SHELL.isSet(f)) {
                int glassRgb = descriptors.proxyArgb(aboveSid);
                if (glassRgb != 0) {
                    tintArgb = glassRgb | 0xFF000000;
                }
                continue;
            }
            if (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(f)) {
                return 0;
            }
        }
        int haloTopSid =
                haloStates != null
                        ? haloStates[
                                17 * VoxelSectionSnapshot.HALO_SLICE
                                        + (z + 1) * VoxelSectionSnapshot.HALO_DIM
                                        + (x + 1)]
                        : snapshot.blockStateId(x, 16, z);
        if (haloTopSid > 0
                && BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(descriptors.flags(haloTopSid))) {
            return 0;
        }
        return tintArgb;
    }

    /**
     * Deduplicates beacons by {@code (worldX, worldZ)} keeping highest Y, capped at {@code
     * maxCount}.
     */
    public static List<VclodV5Codec.PageBeacon> deduplicateAndCapBeacons(
            List<VclodV5Codec.PageBeacon> input, int maxCount) {
        if (input == null || input.isEmpty() || maxCount <= 0) {
            return List.of();
        }
        Map<Long, VclodV5Codec.PageBeacon> byCol =
                new LinkedHashMap<>(Math.min(maxCount, input.size()));
        for (VclodV5Codec.PageBeacon b : input) {
            if (b == null) {
                continue;
            }
            long colKey = (((long) b.worldX()) << 32) | (b.worldZ() & 0xFFFFFFFFL);
            VclodV5Codec.PageBeacon prev = byCol.get(colKey);
            if (prev == null || b.worldY() > prev.worldY()) {
                if (prev == null && byCol.size() >= maxCount) {
                    continue;
                }
                byCol.put(colKey, b);
            }
        }
        return byCol.isEmpty() ? List.of() : List.copyOf(byCol.values());
    }

    /**
     * Emits camera-facing translucent emissive dynamic Stream-2 quads for horizon beacons beyond
     * live vanilla coverage ({@code distXZ > liveRadiusBlocks - 4}) up to {@code MAX_BEACON_TOP_Y}.
     */
    public static int emitCameraFacingBeams(
            List<VclodV5Codec.PageBeacon> beacons,
            double camX,
            double camY,
            double camZ,
            double liveRadiusBlocks,
            double maxHorizonMeters,
            float whiteU,
            float whiteV,
            DynamicQuadSink quadSink) {
        if (beacons == null || beacons.isEmpty() || quadSink == null) {
            return 0;
        }
        double minDist = Math.max(0.0, liveRadiusBlocks - LIVE_OVERLAP_MARGIN_BLOCKS);
        double minDistSq = minDist * minDist;
        double maxDistSq =
                maxHorizonMeters > 0.0
                        ? maxHorizonMeters * maxHorizonMeters
                        : Double.POSITIVE_INFINITY;
        int packedMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        true,
                        true,
                        false,
                        true,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        0);
        int packedLight = GeneralQuadLayout.packBlockSkyLightAndOct16(15, 15, 0, 0);

        int emitted = 0;
        for (VclodV5Codec.PageBeacon b : beacons) {
            if (b == null) {
                continue;
            }
            double cx = b.worldX() + 0.5 - camX;
            double cz = b.worldZ() + 0.5 - camZ;
            double distSq = cx * cx + cz * cz;
            if (distSq <= minDistSq || distSq > maxDistSq || distSq < 1e-4) {
                continue;
            }
            float baseWorldY = b.worldY() + 1.0f;
            float height = MAX_BEACON_TOP_Y - baseWorldY;
            if (height <= 0.5f) {
                continue;
            }
            double dist = Math.sqrt(distSq);
            double invDist = 1.0 / dist;
            float px = (float) (-cz * invDist);
            float pz = (float) (cx * invDist);
            float halfW = Math.clamp((float) (dist * 0.0018), 0.25f, 2.2f);
            float ox = (float) cx - px * halfW;
            float oy = (float) (baseWorldY - camY);
            float oz = (float) cz - pz * halfW;
            float ux = px * (halfW * 2.0f);
            float uz = pz * (halfW * 2.0f);

            int rgb = b.rgb();
            int packedRgba =
                    GeneralQuadLayout.packRgba8(
                            (rgb >>> 16) & 0xFF, (rgb >>> 8) & 0xFF, rgb & 0xFF, 0xB0);
            int slot =
                    quadSink.appendQuadRaw(
                            ox,
                            oy,
                            oz,
                            packedMeta,
                            ux,
                            0.0f,
                            uz,
                            packedRgba,
                            0.0f,
                            height,
                            0.0f,
                            packedLight,
                            whiteU,
                            whiteV,
                            0.0f,
                            0.0f,
                            0.0f,
                            0.0f,
                            0,
                            0);
            if (slot < 0) {
                break;
            }
            emitted++;
            if (emitted >= MAX_FRAME_BEAM_QUADS) {
                break;
            }
        }
        return emitted;
    }
}
