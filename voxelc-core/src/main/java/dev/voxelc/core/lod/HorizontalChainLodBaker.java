package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private horizontal (+X / +Z) 1D chain run detector and Stream 1 pre-baker helper.
 *
 * <p>Identifies contiguous full-cell horizontal spans sharing identical {@code blockStateHashes},
 * normal, quantized plane height, color, and UVs, promoting eligible cells to chain-stretching
 * profiles inside the parallel {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar} buffer.
 */
final class HorizontalChainLodBaker {

    private static final float POS_QUANT_SCALE = 64.0f;

    private record ChainRunKey(
            int blockStateHash, int dirHint, int quantY, int packedColor,
            int uo, int vo, int uu, int vu, int uv, int vv
    ) {
    }

    private record ChainCandidate(int listIdx, int x, int y, int z) {
    }

    private HorizontalChainLodBaker() {
    }

    static Stream1QuadList bake(
            Stream1QuadList stream1,
            int[] blockStateHashes,
            CompiledLodTable table
    ) {
        if (stream1 == null || stream1.size() < 2) {
            return stream1 != null ? stream1 : Stream1QuadList.EMPTY;
        }
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> mutableSidecars =
                new ArrayList<>(stream1.sidecars());
        bake(stream1.quads(), mutableSidecars, blockStateHashes, table);
        return Stream1QuadList.of(stream1.quads(), mutableSidecars);
    }

    static void bake(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            int[] blockStateHashes,
            CompiledLodTable table
    ) {
        if (stream1 == null || sidecars == null || stream1.size() < 2 || sidecars.size() != stream1.size()) {
            return;
        }
        int promotedChainSlot = table != null
                ? table.resolveSlot(new CompiledLodTable.MatchInput(
                        null, Set.of(), ModelPrototype.FLAT_SHEET, "CUTOUT", false, true, 0))
                : 0;
        Map<ChainRunKey, List<ChainCandidate>> groups = new HashMap<>();
        for (int i = 0; i < stream1.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = stream1.get(i);
            if (!GeneralQuadLayout.hasLodSidecar(q.packedMeta())) {
                continue;
            }
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc = sidecars.get(i);
            int slot = StaticGeneralLodSidecarLayout.lodProfileId(sc.lodMeta());
            if (slot == GeneralQuadLayout.CUTOUT_LOD_PROTECTED) {
                continue;
            }
            if (table != null) {
                LodRuleSpec spec = table.specForSlot(slot);
                boolean hasChain = spec != null && (spec.actionFlags() & LodProfileLayout.ACTION_CHAIN_STRETCH) != 0;
                boolean canPromote = spec != null
                        && spec.match().modelPrototypes().contains(ModelPrototype.FLAT_SHEET)
                        && (spec.actionFlags() & (LodProfileLayout.ACTION_SHELL_CULL
                                | LodProfileLayout.ACTION_PLANE_COLLAPSE
                                | LodProfileLayout.ACTION_SOLIDIFY_OPAQUE
                                | LodProfileLayout.ACTION_HOLE_RGB_FALLBACK
                                | LodProfileLayout.ACTION_TRANSLUCENT_TO_OPAQUE)) == 0
                        && promotedChainSlot != 0;
                if (!hasChain && !canPromote) {
                    continue;
                }
            }
            if (!isEligibleHorizontalChainQuad(q, sc)) {
                continue;
            }
            int stateHash = (blockStateHashes != null && i < blockStateHashes.length)
                    ? blockStateHashes[i]
                    : 0;
            float cx = q.originX() + 0.5f * (q.edgeUX() + q.edgeVX());
            float cy = q.originY() + 0.5f * (q.edgeUY() + q.edgeVY());
            float cz = q.originZ() + 0.5f * (q.edgeUZ() + q.edgeVZ());
            ChainRunKey key = new ChainRunKey(
                    stateHash,
                    GeneralQuadLayout.normalDirHint(q.packedMeta()),
                    Math.round(cy * POS_QUANT_SCALE),
                    q.packedColor(),
                    Float.floatToRawIntBits(q.uvOriginU()),
                    Float.floatToRawIntBits(q.uvOriginV()),
                    Float.floatToRawIntBits(q.uvAxisUU()),
                    Float.floatToRawIntBits(q.uvAxisUV()),
                    Float.floatToRawIntBits(q.uvAxisVU()),
                    Float.floatToRawIntBits(q.uvAxisVV())
            );
            groups.computeIfAbsent(key, _ -> new ArrayList<>()).add(new ChainCandidate(
                    i,
                    Math.clamp((int) Math.floor(cx), 0, 15),
                    Math.clamp((int) Math.floor(cy), 0, 15),
                    Math.clamp((int) Math.floor(cz), 0, 15)
            ));
        }
        if (groups.isEmpty()) {
            return;
        }
        boolean[] claimed = new boolean[stream1.size()];
        for (List<ChainCandidate> group : groups.values()) {
            if (group.size() < 2) {
                continue;
            }
            tagHorizontalAxisRuns(stream1, sidecars, group, claimed, GeneralQuadLayout.CHAIN_AXIS_X, table, promotedChainSlot);
            tagHorizontalAxisRuns(stream1, sidecars, group, claimed, GeneralQuadLayout.CHAIN_AXIS_Z, table, promotedChainSlot);
        }
    }

    private static boolean isEligibleHorizontalChainQuad(
            GeneralQuadLayout.GeneralQuad q,
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc
    ) {
        if (GeneralQuadLayout.renderLayer(q.packedMeta()) != GeneralQuadLayout.LAYER_CUTOUT
                || GeneralQuadLayout.isCameraRelative(q.packedMeta())
                || GeneralQuadLayout.normalDirHint(q.packedMeta()) >= 6) {
            return false;
        }
        // Preserve pre-baked vertical Y-axis chains (e.g. hanging vine curtains) when columns sit side-by-side.
        if (StaticGeneralLodSidecarLayout.canStretch(sc.lodMeta())
                && StaticGeneralLodSidecarLayout.chainAxis(sc.chainMeta()) == GeneralQuadLayout.CHAIN_AXIS_Y) {
            return false;
        }
        float maxHorizX = Math.max(Math.abs(q.edgeUX()), Math.abs(q.edgeVX()));
        float maxHorizZ = Math.max(Math.abs(q.edgeUZ()), Math.abs(q.edgeVZ()));
        return maxHorizX > 0.2f || maxHorizZ > 0.2f;
    }

    private static void tagHorizontalAxisRuns(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            List<ChainCandidate> group,
            boolean[] claimed,
            int axis,
            CompiledLodTable table,
            int promotedChainSlot
    ) {
        List<ChainCandidate> sorted = new ArrayList<>();
        for (ChainCandidate c : group) {
            if (!claimed[c.listIdx()]) {
                sorted.add(c);
            }
        }
        if (sorted.size() < 2) {
            return;
        }
        sorted.sort(axis == GeneralQuadLayout.CHAIN_AXIS_X
                ? Comparator.comparingInt(ChainCandidate::y)
                        .thenComparingInt(ChainCandidate::z)
                        .thenComparingInt(ChainCandidate::x)
                : Comparator.comparingInt(ChainCandidate::y)
                        .thenComparingInt(ChainCandidate::x)
                        .thenComparingInt(ChainCandidate::z));

        int i = 0;
        while (i < sorted.size()) {
            int j = i + 1;
            while (j < sorted.size() && isNextHorizontalCell(sorted.get(j - 1), sorted.get(j), axis)
                    && (j - i) < 16) {
                j++;
            }
            int runLen = j - i;
            if (runLen >= 2) {
                ChainCandidate start = sorted.get(i);
                int strandHash6 = ((start.x() * 17) ^ (start.y() * 31) ^ (start.z() * 13)) & 0x3F;
                for (int r = 0; r < runLen; r++) {
                    ChainCandidate c = sorted.get(i + r);
                    claimed[c.listIdx()] = true;
                    GeneralQuadLayout.GeneralQuad q = stream1.get(c.listIdx());
                    StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc = sidecars.get(c.listIdx());
                    float axisSpan = axis == GeneralQuadLayout.CHAIN_AXIS_X
                            ? Math.max(Math.abs(q.edgeUX()), Math.abs(q.edgeVX()))
                            : Math.max(Math.abs(q.edgeUZ()), Math.abs(q.edgeVZ()));
                    boolean fullCell = axisSpan >= QuadLodBaker.FULL_CELL_CHAIN_MIN_SPAN;
                    int curSlot = StaticGeneralLodSidecarLayout.lodProfileId(sc.lodMeta());
                    LodRuleSpec curSpec = table != null ? table.specForSlot(curSlot) : null;
                    boolean alreadyChain = curSpec != null
                            && (curSpec.actionFlags() & LodProfileLayout.ACTION_CHAIN_STRETCH) != 0;
                    int targetSlot = (fullCell && !alreadyChain && promotedChainSlot != 0)
                            ? promotedChainSlot
                            : curSlot;
                    int updatedLodMeta = StaticGeneralLodSidecarLayout.packLodMeta(
                            targetSlot,
                            StaticGeneralLodSidecarLayout.planeRank(sc.lodMeta()),
                            StaticGeneralLodSidecarLayout.facingGroup(sc.lodMeta()),
                            fullCell ? ((strandHash6 * 73) & 0xFF)
                                    : StaticGeneralLodSidecarLayout.coherentHash(sc.lodMeta()),
                            fullCell,
                            StaticGeneralLodSidecarLayout.solidifyPreblend(sc.lodMeta()),
                            StaticGeneralLodSidecarLayout.isOuterShell(sc.lodMeta()));
                    int updatedChainMeta = fullCell
                            ? StaticGeneralLodSidecarLayout.packChainMeta(r, runLen - 1 - r, axis, strandHash6)
                            : sc.chainMeta();
                    sidecars.set(c.listIdx(),
                            new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(
                                    updatedLodMeta, updatedChainMeta));
                }
            }
            i = j;
        }
    }

    private static boolean isNextHorizontalCell(ChainCandidate prev, ChainCandidate cur, int axis) {
        if (prev.y() != cur.y()) {
            return false;
        }
        return axis == GeneralQuadLayout.CHAIN_AXIS_X
                ? prev.z() == cur.z() && prev.x() + 1 == cur.x()
                : prev.x() == cur.x() && prev.z() + 1 == cur.z();
    }
}
