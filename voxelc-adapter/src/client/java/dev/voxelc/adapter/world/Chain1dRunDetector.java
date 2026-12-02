package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure geometric 1D continuous chain detector for horizontal X and Z runs (straight rails,
 * same-power redstone dust, horizontal trim/cables) inside a {@code 16^3} section.
 *
 * <p>Automatically breaks chains on any normal, plane-height, sprite UV, or vertex-color mismatch
 * (protecting curved rails, slopes, junctions, and redstone power-level gradients) with zero
 * block-ID hardcoding. Strictly guards {@code dirHint < 6} so {@code oct16} normals are never
 * overwritten.
 */
public final class Chain1dRunDetector {

    private static final float AXIS_SPAN_EPS = 0.05f;
    private static final float POS_QUANT_SCALE = 64.0f;

    private Chain1dRunDetector() {
    }

    private record RunGroupKey(
            int blockStateHash,
            int dirHint,
            int quantPlaneCoord,
            int packedColor,
            int uvOxBits,
            int uvOyBits,
            int uvUxBits,
            int uvUyBits,
            int uvVxBits,
            int uvVyBits
    ) {
    }

    private record Candidate(int listIdx, int cellX, int cellY, int cellZ) {
    }

    /**
     * Scans {@code stream1} in-place for contiguous straight horizontal (+X or +Z) runs of length
     * {@code >= 2} among eligible cardinal {@code LAYER_CUTOUT} quads.
     */
    public static void detectAndTagHorizontalChains(List<GeneralQuadLayout.GeneralQuad> stream1) {
        detectAndTagHorizontalChains(stream1, null);
    }

    /**
     * Scans {@code stream1} in-place for contiguous straight horizontal (+X or +Z) runs of length
     * {@code >= 2}, strictly breaking chains whenever {@code blockStateHashes} (exact BlockState
     * identity), normal, plane height, sprite UV, or vertex color differ.
     *
     * @param stream1          Stream 1 quad list
     * @param blockStateHashes optional per-quad {@code BlockState} identity hashes (nullable)
     */
    public static void detectAndTagHorizontalChains(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            int[] blockStateHashes
    ) {
        if (stream1 == null || stream1.size() < 2) {
            return;
        }
        Map<RunGroupKey, List<Candidate>> groups = new HashMap<>();
        for (int i = 0; i < stream1.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = stream1.get(i);
            if (!isEligibleHorizontalChainQuad(q)) {
                continue;
            }
            int stateHash = (blockStateHashes != null && i < blockStateHashes.length)
                    ? blockStateHashes[i]
                    : 0;
            int dirHint = GeneralQuadLayout.normalDirHint(q.packedMeta());
            float cx = q.originX() + 0.5f * (q.edgeUX() + q.edgeVX());
            float cy = q.originY() + 0.5f * (q.edgeUY() + q.edgeVY());
            float cz = q.originZ() + 0.5f * (q.edgeUZ() + q.edgeVZ());
            int cellX = Math.clamp((int) Math.floor(cx), 0, 15);
            int cellY = Math.clamp((int) Math.floor(cy), 0, 15);
            int cellZ = Math.clamp((int) Math.floor(cz), 0, 15);
            int quantY = Math.round(cy * POS_QUANT_SCALE);
            RunGroupKey key = new RunGroupKey(
                    stateHash,
                    dirHint,
                    quantY,
                    q.packedColor(),
                    Float.floatToRawIntBits(q.uvOriginU()),
                    Float.floatToRawIntBits(q.uvOriginV()),
                    Float.floatToRawIntBits(q.uvAxisUU()),
                    Float.floatToRawIntBits(q.uvAxisUV()),
                    Float.floatToRawIntBits(q.uvAxisVU()),
                    Float.floatToRawIntBits(q.uvAxisVV())
            );
            groups.computeIfAbsent(key, _ -> new ArrayList<>()).add(new Candidate(i, cellX, cellY, cellZ));
        }

        if (groups.isEmpty()) {
            return;
        }

        boolean[] claimed = new boolean[stream1.size()];
        for (List<Candidate> group : groups.values()) {
            if (group.size() < 2) {
                continue;
            }
            // Prefer longer contiguous +X runs first, then +Z runs on remaining unclaimed quads.
            tagRunsAlongAxis(stream1, group, claimed, GeneralQuadLayout.CHAIN_AXIS_X);
            tagRunsAlongAxis(stream1, group, claimed, GeneralQuadLayout.CHAIN_AXIS_Z);
        }
    }

    private static void tagRunsAlongAxis(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<Candidate> group,
            boolean[] claimed,
            int axis
    ) {
        List<Candidate> sorted = new ArrayList<>();
        for (Candidate c : group) {
            if (!claimed[c.listIdx()]) {
                sorted.add(c);
            }
        }
        if (sorted.size() < 2) {
            return;
        }
        if (axis == GeneralQuadLayout.CHAIN_AXIS_X) {
            sorted.sort(Comparator.comparingInt(Candidate::cellY)
                    .thenComparingInt(Candidate::cellZ)
                    .thenComparingInt(Candidate::cellX));
        } else {
            sorted.sort(Comparator.comparingInt(Candidate::cellY)
                    .thenComparingInt(Candidate::cellX)
                    .thenComparingInt(Candidate::cellZ));
        }

        int i = 0;
        while (i < sorted.size()) {
            int j = i + 1;
            while (j < sorted.size() && isNextInRun(sorted.get(j - 1), sorted.get(j), axis)
                    && (j - i) < 16) {
                j++;
            }
            int runLen = j - i;
            if (runLen >= 2) {
                Candidate start = sorted.get(i);
                int strandHash6 = ((start.cellX() * 17) ^ (start.cellY() * 31) ^ (start.cellZ() * 13)) & 0x3F;
                for (int r = 0; r < runLen; r++) {
                    Candidate c = sorted.get(i + r);
                    claimed[c.listIdx()] = true;
                    stream1.set(c.listIdx(), retagAsChain1d(
                            stream1.get(c.listIdx()), r, runLen - 1 - r, axis, strandHash6));
                }
            }
            i = j;
        }
    }

    private static boolean isNextInRun(Candidate prev, Candidate next, int axis) {
        if (prev.cellY() != next.cellY()) {
            return false;
        }
        if (axis == GeneralQuadLayout.CHAIN_AXIS_X) {
            return prev.cellZ() == next.cellZ() && next.cellX() == prev.cellX() + 1;
        }
        return prev.cellX() == next.cellX() && next.cellZ() == prev.cellZ() + 1;
    }

    private static boolean isEligibleHorizontalChainQuad(GeneralQuadLayout.GeneralQuad q) {
        int meta = q.packedMeta();
        if (GeneralQuadLayout.renderLayer(meta) != GeneralQuadLayout.LAYER_CUTOUT) {
            return false;
        }
        if (GeneralQuadLayout.isTriangle(meta) || GeneralQuadLayout.isCameraRelative(meta)) {
            return false;
        }
        int dirHint = GeneralQuadLayout.normalDirHint(meta);
        if (dirHint >= GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            return false;
        }
        int profileId = GeneralQuadLayout.lodProfileId(meta);
        if (profileId != GeneralQuadLayout.CUTOUT_LOD_OVERLAY
                && profileId != GeneralQuadLayout.CUTOUT_LOD_CLUTTER) {
            return false;
        }
        // Require a flat unit-cell horizontal span (~1.0 along X or Z) with negligible vertical slope.
        if (Math.abs(q.edgeUY()) > AXIS_SPAN_EPS || Math.abs(q.edgeVY()) > AXIS_SPAN_EPS) {
            return false;
        }
        float spanX = Math.max(Math.abs(q.edgeUX()), Math.abs(q.edgeVX()));
        float spanZ = Math.max(Math.abs(q.edgeUZ()), Math.abs(q.edgeVZ()));
        return Math.abs(spanX - 1.0f) <= AXIS_SPAN_EPS || Math.abs(spanZ - 1.0f) <= AXIS_SPAN_EPS;
    }

    private static GeneralQuadLayout.GeneralQuad retagAsChain1d(
            GeneralQuadLayout.GeneralQuad q, int rank, int remaining, int axis, int strandHash6) {
        int oldMeta = q.packedMeta();
        int clearedMeta = oldMeta
                & ~(GeneralQuadLayout.CUTOUT_LOD_MASK << GeneralQuadLayout.CUTOUT_LOD_SHIFT)
                & ~GeneralQuadLayout.LOD_PROFILE_HIGH_BIT;
        int newMeta = clearedMeta
                | ((GeneralQuadLayout.CUTOUT_LOD_VINE & GeneralQuadLayout.CUTOUT_LOD_MASK)
                        << GeneralQuadLayout.CUTOUT_LOD_SHIFT);
        int cutoutMaskId = q.packedLight() & 0xFFFF;
        int newLight = GeneralQuadLayout.packChain1dLight(
                cutoutMaskId, rank, remaining, axis, strandHash6);
        return new GeneralQuadLayout.GeneralQuad(
                q.originX(), q.originY(), q.originZ(), newMeta,
                q.edgeUX(), q.edgeUY(), q.edgeUZ(), q.packedColor(),
                q.edgeVX(), q.edgeVY(), q.edgeVZ(), newLight,
                q.uvOriginU(), q.uvOriginV(),
                q.uvAxisUU(), q.uvAxisUV(),
                q.uvAxisVU(), q.uvAxisVV(),
                q.materialId(), q.animAndFlags()
        );
    }
}
