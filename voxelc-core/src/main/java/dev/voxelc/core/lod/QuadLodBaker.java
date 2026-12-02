package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.QuadDirection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Pure Core Micro-LOD V3 CPU geometry pre-baker ({@code Spec FR-3 & FR-4}).
 *
 * <p>Resolves effective 4-bit GPU slots via {@link CompiledLodTable}, pairs thin-sheet front/back
 * faces under identical {@code planeRank}, derives camera-invariant {@code facingGroup} and
 * {@code coherentHash}, gates {@code canStretch} strictly on full-cell same-{@code BlockState}
 * 1D chains, packs {@code packedMeta[31:16]}, and partitions Stream 1 quads in O(N) survival order.
 */
public final class QuadLodBaker {

    private static final float AXIS_DOMINANT_THRESHOLD = 0.85f;
    private static final float OPPOSITE_NORMAL_DOT = -0.92f;
    private static final float COPLANAR_DIST_MAX = 0.12f;
    private static final float PAIR_CENTER_DIST_SQ_MAX = 0.25f;
    private static final float FULL_CELL_CHAIN_MIN_SPAN = 0.95f;
    private static final float POS_QUANT_SCALE = 64.0f;

    /**
     * Immutable Stream 1 input quad descriptor agnostic of Minecraft classes.
     *
     * @param p0x            corner 0 X
     * @param p0y            corner 0 Y
     * @param p0z            corner 0 Z
     * @param p1x            corner 1 X
     * @param p1y            corner 1 Y
     * @param p1z            corner 1 Z
     * @param p3x            corner 3 X
     * @param p3y            corner 3 Y
     * @param p3z            corner 3 Z
     * @param renderLayer    {@code 0=OPAQUE, 1=CUTOUT, 2=TRANSLUCENT}
     * @param alphaCutoffMode {@code GeneralQuadLayout.ALPHA_CUTOFF_*}
     * @param emissive       emissive flag
     * @param cardinalHint   explicit cardinal direction or {@code null}
     * @param packedColor    little-endian RGBA8 tint
     * @param cutoutMaskId   16-bit {@code CutoutAlphaMask} ID
     * @param uvOriginU      UV origin U
     * @param uvOriginV      UV origin V
     * @param uvAxisUU       UV U delta along edgeU
     * @param uvAxisUV       UV V delta along edgeU
     * @param uvAxisVU       UV U delta along edgeV
     * @param uvAxisVV       UV V delta along edgeV
     * @param bakedShadeWord 4x uint8 baked vertex shade multipliers
     * @param bakedLightWord 4x uint8 baked vertex light nibbles
     */
    public record InputQuad(
            float p0x, float p0y, float p0z,
            float p1x, float p1y, float p1z,
            float p3x, float p3y, float p3z,
            int renderLayer,
            int alphaCutoffMode,
            boolean emissive,
            QuadDirection cardinalHint,
            int packedColor,
            int cutoutMaskId,
            float uvOriginU, float uvOriginV,
            float uvAxisUU, float uvAxisUV,
            float uvAxisVU, float uvAxisVV,
            int bakedShadeWord,
            int bakedLightWord
    ) {
    }

    private QuadLodBaker() {
    }

    /**
     * Short-circuits blacklisted blocks to {@code 0 (protected)} without running
     * {@code matchInputSupplier} geometry analysis.
     *
     * @param table              compiled LOD runtime table
     * @param blockId            registry block ID
     * @param blockTags          block tags
     * @param matchInputSupplier lazy supplier invoked only if not blacklisted
     * @return resolved 4-bit GPU profile ID ({@code 0..15})
     */
    public static int resolveOrShortCircuit(
            CompiledLodTable table,
            String blockId,
            Set<String> blockTags,
            Supplier<CompiledLodTable.MatchInput> matchInputSupplier
    ) {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(matchInputSupplier, "matchInputSupplier");
        if (table.isDisabledBlock(blockId, blockTags)) {
            return GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }
        return table.resolveSlot(Objects.requireNonNull(matchInputSupplier.get(), "matchInput"));
    }

    /**
     * Infers a geometric fallback {@link ModelPrototype} from baked quads when JSON {@code parent}
     * scanning yields {@link ModelPrototype#UNKNOWN} (e.g. code-generated mod block models).
     */
    public static ModelPrototype inferBakedFallbackPrototype(
            List<InputQuad> quads,
            int cellX,
            int cellY,
            int cellZ,
            boolean blocksMotion,
            boolean volumetricCutout,
            boolean emissive
    ) {
        if (volumetricCutout) {
            return ModelPrototype.CUBE_VOLUMETRIC;
        }
        if (blocksMotion) {
            return ModelPrototype.CUBE_GLASS;
        }
        if (quads == null || quads.isEmpty()) {
            return ModelPrototype.UNKNOWN;
        }
        int wideEmissive = 0;
        int cropX = 0;
        int cropZ = 0;
        boolean hasCross = false;
        boolean hasSheet = false;
        for (InputQuad q : quads) {
            float euX = q.p1x() - q.p0x();
            float euY = q.p1y() - q.p0y();
            float euZ = q.p1z() - q.p0z();
            float evX = q.p3x() - q.p0x();
            float evY = q.p3y() - q.p0y();
            float evZ = q.p3z() - q.p0z();
            if ((emissive || q.emissive()) && (euX * euX + euY * euY + euZ * euZ) >= 0.25f
                    && (evX * evX + evY * evY + evZ * evZ) >= 0.25f) {
                wideEmissive++;
            }
            QuadDirection verticalDir = resolveDominantVerticalDir(euX, euY, euZ, evX, evY, evZ, q.cardinalHint());
            if (verticalDir != null) {
                float cx = 0.5f * (q.p1x() + q.p3x()) - cellX;
                float cz = 0.5f * (q.p1z() + q.p3z()) - cellZ;
                if ((verticalDir == QuadDirection.EAST || verticalDir == QuadDirection.WEST)
                        && cx > 0.15f && cx < 0.85f) {
                    cropX++;
                } else if ((verticalDir == QuadDirection.NORTH || verticalDir == QuadDirection.SOUTH)
                        && cz > 0.15f && cz < 0.85f) {
                    cropZ++;
                } else {
                    hasSheet = true;
                }
            } else if (q.cardinalHint() == null) {
                boolean uHoriz = Math.abs(euY) < Math.abs(evY);
                float hx = uHoriz ? euX : evX;
                float hz = uHoriz ? euZ : evZ;
                float vSpan = uHoriz ? Math.abs(evY) : Math.abs(euY);
                if (vSpan > 0.25f && Math.abs(hx) > 0.25f && Math.abs(hz) > 0.25f) {
                    hasCross = true;
                } else {
                    hasSheet = true;
                }
            } else {
                hasSheet = true;
            }
        }
        if (wideEmissive >= 2) {
            return ModelPrototype.FIRE_MULTIPLANE;
        }
        if (cropX >= 2 && cropZ >= 2) {
            return ModelPrototype.CROP_GRID;
        }
        if (hasCross) {
            return ModelPrototype.CROSS;
        }
        return hasSheet ? ModelPrototype.FLAT_SHEET : ModelPrototype.UNKNOWN;
    }

    /**
     * Bakes all Stream 1 {@link GeneralQuadLayout.GeneralQuad}s for one block cell, resolving the
     * active GPU slot, pairing front/back thin sheets to identical {@code planeRank}, computing
     * {@code facingGroup}, {@code coherentHash}, {@code isOuterShell}, and {@code solidifyPreblend}.
     */
    public static List<GeneralQuadLayout.GeneralQuad> bakeCellQuads(
            CompiledLodTable table,
            CompiledLodTable.MatchInput matchInput,
            int cellX,
            int cellY,
            int cellZ,
            int verticalRankFromStart,
            boolean verticalFullChain,
            List<InputQuad> inputs
    ) {
        return bakeCellQuads(
                table, matchInput, cellX, cellY, cellZ,
                verticalRankFromStart, 0, 0, verticalFullChain, inputs);
    }

    /**
     * Bakes all Stream 1 {@link GeneralQuadLayout.GeneralQuad}s for one block cell with explicit
     * vertical 1D chain rank/remaining/strand metadata.
     */
    public static List<GeneralQuadLayout.GeneralQuad> bakeCellQuads(
            CompiledLodTable table,
            CompiledLodTable.MatchInput matchInput,
            int cellX,
            int cellY,
            int cellZ,
            int verticalRankFromStart,
            int verticalRemaining,
            int verticalStrandHash,
            boolean verticalFullChain,
            List<InputQuad> inputs
    ) {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(matchInput, "matchInput");
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        int slot = table.isDisabledBlock(matchInput.blockId(), matchInput.blockTags())
                ? GeneralQuadLayout.CUTOUT_LOD_PROTECTED
                : table.resolveSlot(matchInput);
        boolean solidifyPreblend = table.isSolidifyPreblend(slot);
        boolean isOuterShell = matchInput.shellDepth() == 0;
        int coherentHash = computeCoherentHash(slot, cellX, cellY, cellZ);
        LodRuleSpec spec = table.specForSlot(slot);
        boolean profileAllowsStretch = spec != null
                && (spec.actionFlags() & LodProfileLayout.ACTION_CHAIN_STRETCH) != 0;

        int n = inputs.size();
        float[] nx = new float[n];
        float[] ny = new float[n];
        float[] nz = new float[n];
        float[] cx = new float[n];
        float[] cy = new float[n];
        float[] cz = new float[n];
        int[] facingGroups = new int[n];
        for (int i = 0; i < n; i++) {
            InputQuad q = inputs.get(i);
            float euX = q.p1x() - q.p0x();
            float euY = q.p1y() - q.p0y();
            float euZ = q.p1z() - q.p0z();
            float evX = q.p3x() - q.p0x();
            float evY = q.p3y() - q.p0y();
            float evZ = q.p3z() - q.p0z();
            float rx = euY * evZ - euZ * evY;
            float ry = euZ * evX - euX * evZ;
            float rz = euX * evY - euY * evX;
            float len = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (len > 1e-6f) {
                nx[i] = rx / len;
                ny[i] = ry / len;
                nz[i] = rz / len;
            }
            cx[i] = 0.5f * (q.p1x() + q.p3x());
            cy[i] = 0.5f * (q.p1y() + q.p3y());
            cz[i] = 0.5f * (q.p1z() + q.p3z());
            facingGroups[i] = resolveFacingGroup(q.cardinalHint(), nx[i], ny[i], nz[i], euX, euZ, evX, evZ);
        }

        int[] planeRanks = assignPairedPlaneRanks(
                inputs, matchInput.prototype(), matchInput.shellDepth(),
                cellX, cellZ, nx, ny, nz, cx, cy, cz, facingGroups);

        List<GeneralQuadLayout.GeneralQuad> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            InputQuad q = inputs.get(i);
            float euX = q.p1x() - q.p0x();
            float euY = q.p1y() - q.p0y();
            float euZ = q.p1z() - q.p0z();
            float evX = q.p3x() - q.p0x();
            float evY = q.p3y() - q.p0y();
            float evZ = q.p3z() - q.p0z();
            boolean fullVerticalSpan = Math.max(Math.abs(euY), Math.abs(evY)) >= FULL_CELL_CHAIN_MIN_SPAN;
            boolean canStretch = verticalFullChain && profileAllowsStretch && fullVerticalSpan;
            int bakedUpper = GeneralQuadLayout.packStream1LodMeta(
                    planeRanks[i], facingGroups[i], coherentHash,
                    canStretch, solidifyPreblend, isOuterShell);
            out.add(encodeStaticQuad(
                    q, slot, bakedUpper,
                    verticalRankFromStart, verticalRemaining, verticalStrandHash,
                    verticalFullChain && profileAllowsStretch && fullVerticalSpan));
        }
        return out;
    }

    /**
     * Scans {@code stream1} in-place for contiguous straight horizontal (+X or +Z) runs of length
     * {@code >= 2}, requiring identical {@code blockStateHashes}, normal, plane height, UVs, and
     * color. Strictly sets {@code canStretch = true} ONLY for full-cell spans ({@code >= 0.95}),
     * leaving blacklisted ({@code slot == 0}) and half-cell quads unstretched.
     */
    public static void bakeHorizontalChains(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            int[] blockStateHashes,
            CompiledLodTable table
    ) {
        if (stream1 == null || stream1.size() < 2) {
            return;
        }
        int promotedChainSlot = table != null
                ? table.resolveSlot(new CompiledLodTable.MatchInput(
                        null, Set.of(), ModelPrototype.FLAT_SHEET, "CUTOUT", false, true, 0))
                : 0;
        Map<ChainRunKey, List<ChainCandidate>> groups = new HashMap<>();
        for (int i = 0; i < stream1.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = stream1.get(i);
            int slot = GeneralQuadLayout.lodProfileId(q.packedMeta());
            if (slot == GeneralQuadLayout.CUTOUT_LOD_PROTECTED) {
                continue;
            }
            if (table != null) {
                LodRuleSpec spec = table.specForSlot(slot);
                boolean hasChain = spec != null && (spec.actionFlags() & LodProfileLayout.ACTION_CHAIN_STRETCH) != 0;
                boolean canPromote = spec != null
                        && (spec.actionFlags() & (LodProfileLayout.ACTION_SHELL_CULL
                                | LodProfileLayout.ACTION_PLANE_COLLAPSE)) == 0
                        && promotedChainSlot != 0;
                if (!hasChain && !canPromote) {
                    continue;
                }
            }
            if (!isEligibleHorizontalChainQuad(q)) {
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
            tagHorizontalAxisRuns(stream1, group, claimed, GeneralQuadLayout.CHAIN_AXIS_X, table, promotedChainSlot);
            tagHorizontalAxisRuns(stream1, group, claimed, GeneralQuadLayout.CHAIN_AXIS_Z, table, promotedChainSlot);
        }
    }

    /**
     * Partitions Stream 1 quads in-place by {@link CompiledLodTable#survivalBucket(int)} in O(N)
     * so GPU {@code quad_setup} skips distance-culled tail buckets without reading 80B structs.
     */
    @SuppressWarnings("unchecked")
    public static void sortStream1BySurvivalOrder(
            List<GeneralQuadLayout.GeneralQuad> quads,
            CompiledLodTable table
    ) {
        Objects.requireNonNull(table, "table");
        if (quads == null || quads.size() < 2) {
            return;
        }
        List<GeneralQuadLayout.GeneralQuad>[] buckets = new List[5];
        for (GeneralQuadLayout.GeneralQuad q : quads) {
            int bucket = table.survivalBucket(GeneralQuadLayout.lodProfileId(q.packedMeta()));
            List<GeneralQuadLayout.GeneralQuad> list = buckets[bucket];
            if (list == null) {
                list = new ArrayList<>();
                buckets[bucket] = list;
            }
            list.add(q);
        }
        int nonEmpty = 0;
        for (List<GeneralQuadLayout.GeneralQuad> b : buckets) {
            if (b != null) {
                nonEmpty++;
            }
        }
        if (nonEmpty <= 1) {
            return;
        }
        quads.clear();
        for (List<GeneralQuadLayout.GeneralQuad> b : buckets) {
            if (b != null) {
                quads.addAll(b);
            }
        }
    }

    private record ChainRunKey(
            int blockStateHash, int dirHint, int quantY, int packedColor,
            int uo, int vo, int uu, int vu, int uv, int vv
    ) {
    }

    private record ChainCandidate(int listIdx, int x, int y, int z) {
    }

    private static boolean isEligibleHorizontalChainQuad(GeneralQuadLayout.GeneralQuad q) {
        if (GeneralQuadLayout.renderLayer(q.packedMeta()) != GeneralQuadLayout.LAYER_CUTOUT
                || GeneralQuadLayout.isCameraRelative(q.packedMeta())
                || GeneralQuadLayout.normalDirHint(q.packedMeta()) >= 6) {
            return false;
        }
        float maxHorizX = Math.max(Math.abs(q.edgeUX()), Math.abs(q.edgeVX()));
        float maxHorizZ = Math.max(Math.abs(q.edgeUZ()), Math.abs(q.edgeVZ()));
        return maxHorizX > 0.2f && maxHorizZ > 0.2f;
    }

    private static void tagHorizontalAxisRuns(
            List<GeneralQuadLayout.GeneralQuad> stream1,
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
                ? Comparator.comparingInt(ChainCandidate::y).thenComparingInt(ChainCandidate::z).thenComparingInt(ChainCandidate::x)
                : Comparator.comparingInt(ChainCandidate::y).thenComparingInt(ChainCandidate::x).thenComparingInt(ChainCandidate::z));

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
                    float axisSpan = axis == GeneralQuadLayout.CHAIN_AXIS_X
                            ? Math.max(Math.abs(q.edgeUX()), Math.abs(q.edgeVX()))
                            : Math.max(Math.abs(q.edgeUZ()), Math.abs(q.edgeVZ()));
                    boolean fullCell = axisSpan >= FULL_CELL_CHAIN_MIN_SPAN;
                    int curSlot = GeneralQuadLayout.lodProfileId(q.packedMeta());
                    LodRuleSpec curSpec = table != null ? table.specForSlot(curSlot) : null;
                    boolean alreadyChain = curSpec != null
                            && (curSpec.actionFlags() & LodProfileLayout.ACTION_CHAIN_STRETCH) != 0;
                    int targetSlot = (fullCell && !alreadyChain && promotedChainSlot != 0)
                            ? promotedChainSlot
                            : curSlot;
                    int baseMeta = replaceLodSlot(q.packedMeta(), targetSlot);
                    int updatedMeta = GeneralQuadLayout.withStream1LodMeta(
                            baseMeta,
                            GeneralQuadLayout.lodPlaneRank(q.packedMeta()),
                            GeneralQuadLayout.lodFacingGroup(q.packedMeta()),
                            GeneralQuadLayout.lodCoherentHash(q.packedMeta()),
                            fullCell,
                            GeneralQuadLayout.lodSolidifyPreblend(q.packedMeta()),
                            GeneralQuadLayout.lodIsOuterShell(q.packedMeta()));
                    int updatedLight = fullCell
                            ? GeneralQuadLayout.packChain1dLight(
                                    q.packedLight() & 0xFFFF, r, runLen - 1 - r, axis, strandHash6)
                            : q.packedLight();
                    stream1.set(c.listIdx(), new GeneralQuadLayout.GeneralQuad(
                            q.originX(), q.originY(), q.originZ(), updatedMeta,
                            q.edgeUX(), q.edgeUY(), q.edgeUZ(), q.packedColor(),
                            q.edgeVX(), q.edgeVY(), q.edgeVZ(), updatedLight,
                            q.uvOriginU(), q.uvOriginV(),
                            q.uvAxisUU(), q.uvAxisUV(), q.uvAxisVU(), q.uvAxisVV(),
                            q.materialId(), q.animAndFlags()));
                }
            }
            i = j;
        }
    }

    private static int replaceLodSlot(int packedMeta, int targetSlot) {
        int cleared = packedMeta & ~(GeneralQuadLayout.LOD_PROFILE_HIGH_BIT
                | (GeneralQuadLayout.CUTOUT_LOD_MASK << GeneralQuadLayout.CUTOUT_LOD_SHIFT));
        int highBit = (targetSlot & 0x8) != 0 ? GeneralQuadLayout.LOD_PROFILE_HIGH_BIT : 0;
        return cleared | highBit | ((targetSlot & GeneralQuadLayout.CUTOUT_LOD_MASK) << GeneralQuadLayout.CUTOUT_LOD_SHIFT);
    }

    private static boolean isNextHorizontalCell(ChainCandidate prev, ChainCandidate cur, int axis) {
        if (prev.y() != cur.y()) {
            return false;
        }
        return axis == GeneralQuadLayout.CHAIN_AXIS_X
                ? prev.z() == cur.z() && prev.x() + 1 == cur.x()
                : prev.x() == cur.x() && prev.z() + 1 == cur.z();
    }

    private static int[] assignPairedPlaneRanks(
            List<InputQuad> inputs,
            ModelPrototype prototype,
            int shellDepth,
            int cellX,
            int cellZ,
            float[] nx, float[] ny, float[] nz,
            float[] cx, float[] cy, float[] cz,
            int[] facingGroups
    ) {
        int n = inputs.size();
        int[] ranks = new int[n];
        if (prototype == ModelPrototype.CUBE_VOLUMETRIC || prototype == ModelPrototype.CUBE_GLASS) {
            int clamped = Math.clamp(shellDepth, 0, GeneralQuadLayout.LOD_PLANE_RANK_MAX);
            java.util.Arrays.fill(ranks, clamped);
            return ranks;
        }

        // Union/pair front & back coplanar quads into physical thin sheets.
        int[] groupOf = new int[n];
        int groupCount = 0;
        java.util.Arrays.fill(groupOf, -1);
        for (int i = 0; i < n; i++) {
            if (groupOf[i] >= 0) {
                continue;
            }
            int gid = groupCount++;
            groupOf[i] = gid;
            for (int j = i + 1; j < n; j++) {
                if (groupOf[j] >= 0) {
                    continue;
                }
                if (arePairedThinSheetFaces(nx[i], ny[i], nz[i], cx[i], cy[i], cz[i],
                        nx[j], ny[j], nz[j], cx[j], cy[j], cz[j])) {
                    groupOf[j] = gid;
                }
            }
        }

        int[] groupRank = new int[groupCount];
        if (prototype == ModelPrototype.CROSS) {
            for (int i = 0; i < n; i++) {
                groupRank[groupOf[i]] = facingGroups[i] == GeneralQuadLayout.LOD_FACING_DIAGONAL_B ? 1 : 0;
            }
        } else if (prototype == ModelPrototype.CROP_GRID) {
            int xSeen = 0;
            int zSeen = 0;
            boolean[] assigned = new boolean[groupCount];
            for (int i = 0; i < n; i++) {
                int gid = groupOf[i];
                if (assigned[gid]) {
                    continue;
                }
                assigned[gid] = true;
                boolean xDom = Math.abs(nx[i]) >= Math.abs(nz[i]);
                if (xDom) {
                    int posBit = (cx[i] - cellX) >= 0.5f ? 2 : 0;
                    groupRank[gid] = (xSeen++ == 0) ? posBit : (posBit ^ 2);
                } else {
                    int posBit = (cz[i] - cellZ) >= 0.5f ? 2 : 0;
                    groupRank[gid] = 1 | ((zSeen++ == 0) ? posBit : (posBit ^ 2));
                }
            }
        } else {
            for (int gid = 0; gid < groupCount; gid++) {
                groupRank[gid] = gid & 0x3;
            }
        }

        for (int i = 0; i < n; i++) {
            ranks[i] = groupRank[groupOf[i]] & 0x3;
        }
        return ranks;
    }

    private static boolean arePairedThinSheetFaces(
            float nax, float nay, float naz, float cax, float cay, float caz,
            float nbx, float nby, float nbz, float cbx, float cby, float cbz
    ) {
        float dot = nax * nbx + nay * nby + naz * nbz;
        if (dot > OPPOSITE_NORMAL_DOT) {
            return false;
        }
        float dx = cax - cbx;
        float dy = cay - cby;
        float dz = caz - cbz;
        if (dx * dx + dy * dy + dz * dz > PAIR_CENTER_DIST_SQ_MAX) {
            return false;
        }
        float normalSep = Math.abs(dx * nax + dy * nay + dz * naz);
        return normalSep <= COPLANAR_DIST_MAX;
    }

    private static int resolveFacingGroup(
            QuadDirection cardinalHint,
            float nx, float ny, float nz,
            float euX, float euZ, float evX, float evZ
    ) {
        if (cardinalHint != null) {
            return cardinalHint.dir();
        }
        float ax = Math.abs(nx);
        float ay = Math.abs(ny);
        float az = Math.abs(nz);
        if (ax >= AXIS_DOMINANT_THRESHOLD && ax >= ay && ax >= az) {
            return nx >= 0f ? QuadDirection.EAST.dir() : QuadDirection.WEST.dir();
        }
        if (ay >= AXIS_DOMINANT_THRESHOLD && ay >= ax && ay >= az) {
            return ny >= 0f ? QuadDirection.UP.dir() : QuadDirection.DOWN.dir();
        }
        if (az >= AXIS_DOMINANT_THRESHOLD && az >= ax && az >= ay) {
            return nz >= 0f ? QuadDirection.SOUTH.dir() : QuadDirection.NORTH.dir();
        }
        boolean useU = (euX * euX + euZ * euZ) >= (evX * evX + evZ * evZ);
        float hx = useU ? euX : evX;
        float hz = useU ? euZ : evZ;
        return (hx * hz >= 0f)
                ? GeneralQuadLayout.LOD_FACING_DIAGONAL_A
                : GeneralQuadLayout.LOD_FACING_DIAGONAL_B;
    }

    private static QuadDirection resolveDominantVerticalDir(
            float euX, float euY, float euZ,
            float evX, float evY, float evZ,
            QuadDirection hint
    ) {
        if (hint != null) {
            return (hint == QuadDirection.UP || hint == QuadDirection.DOWN) ? null : hint;
        }
        if (Math.abs(euY) <= 0.25f && Math.abs(evY) <= 0.25f) {
            return null;
        }
        float rx = euY * evZ - euZ * evY;
        float ry = euZ * evX - euX * evZ;
        float rz = euX * evY - euY * evX;
        float lenSq = rx * rx + ry * ry + rz * rz;
        if (lenSq < 1e-10f) {
            return null;
        }
        float invLen = (float) (1.0 / Math.sqrt(lenSq));
        float nx = rx * invLen;
        float nz = rz * invLen;
        if (Math.abs(nx) >= 0.9f) {
            return nx > 0f ? QuadDirection.EAST : QuadDirection.WEST;
        }
        if (Math.abs(nz) >= 0.9f) {
            return nz > 0f ? QuadDirection.SOUTH : QuadDirection.NORTH;
        }
        return null;
    }

    private static int computeCoherentHash(int slot, int x, int y, int z) {
        int h = (slot * 73856093) ^ (x * 19349663) ^ (y * 83492791) ^ (z * 0x9E3779B1);
        h = ((h >>> 16) ^ h) * 0x45D9F3B;
        h = (h >>> 16) ^ h;
        return h & 0xFF;
    }

    private static GeneralQuadLayout.GeneralQuad encodeStaticQuad(
            InputQuad mq,
            int lodProfileId,
            int stream1Upper16,
            int verticalRank,
            int verticalRemaining,
            int verticalStrandHash,
            boolean encodeVerticalChain
    ) {
        float ox = mq.p0x();
        float oy = mq.p0y();
        float oz = mq.p0z();
        float euX = mq.p1x() - ox;
        float euY = mq.p1y() - oy;
        float euZ = mq.p1z() - oz;
        float evX = mq.p3x() - ox;
        float evY = mq.p3y() - oy;
        float evZ = mq.p3z() - oz;
        float uvOx = mq.uvOriginU();
        float uvOy = mq.uvOriginV();
        float uvUx = mq.uvAxisUU();
        float uvUy = mq.uvAxisUV();
        float uvVx = mq.uvAxisVU();
        float uvVy = mq.uvAxisVV();

        int dirHint = mq.cardinalHint() != null
                ? mq.cardinalHint().dir()
                : GeneralQuadLayout.NORMAL_DIR_HINT_OCT16;
        if (encodeVerticalChain && dirHint == GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            QuadDirection verticalDir = resolveDominantVerticalDir(euX, euY, euZ, evX, evY, evZ, null);
            if (verticalDir != null) {
                dirHint = verticalDir.dir();
            }
        }

        int bakedShadeWord = mq.bakedShadeWord();
        int bakedLightWord = mq.bakedLightWord();
        if (mq.cardinalHint() != null) {
            float nx = euY * evZ - euZ * evY;
            float ny = euZ * evX - euX * evZ;
            float nz = euX * evY - euY * evX;
            float dot = nx * mq.cardinalHint().normalX()
                    + ny * mq.cardinalHint().normalY()
                    + nz * mq.cardinalHint().normalZ();
            if (dot < 0f) {
                float tx = euX;
                float ty = euY;
                float tz = euZ;
                euX = evX;
                euY = evY;
                euZ = evZ;
                evX = tx;
                evY = ty;
                evZ = tz;

                float tu = uvUx;
                float tv = uvUy;
                uvUx = uvVx;
                uvUy = uvVy;
                uvVx = tu;
                uvVy = tv;

                bakedShadeWord = swapCorners1And3(bakedShadeWord);
                bakedLightWord = swapCorners1And3(bakedLightWord);
            }
        }

        int packedLight;
        if (encodeVerticalChain) {
            packedLight = GeneralQuadLayout.packChain1dLight(
                    mq.cutoutMaskId(), verticalRank, verticalRemaining,
                    GeneralQuadLayout.CHAIN_AXIS_Y, verticalStrandHash);
        } else if (dirHint < GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            packedLight = GeneralQuadLayout.packCutoutMaskAndOct16(mq.cutoutMaskId(), 128, 128);
        } else {
            packedLight = packOct16FromEdges(mq.cutoutMaskId(), euX, euY, euZ, evX, evY, evZ);
        }

        int packedMeta = GeneralQuadLayout.packMeta(
                mq.renderLayer(),
                mq.alphaCutoffMode(),
                false,
                false,
                false,
                mq.emissive(),
                dirHint,
                false,
                lodProfileId,
                stream1Upper16);

        return new GeneralQuadLayout.GeneralQuad(
                ox, oy, oz, packedMeta,
                euX, euY, euZ, mq.packedColor(),
                evX, evY, evZ, packedLight,
                uvOx, uvOy, uvUx, uvUy, uvVx, uvVy,
                bakedShadeWord, bakedLightWord);
    }

    private static int encodeOctByte(float val) {
        return Math.clamp(Math.round((val * 0.5f + 0.5f) * 255.0f), 0, 255);
    }

    private static int packOct16FromEdges(
            int cutoutMaskId, float euX, float euY, float euZ, float evX, float evY, float evZ
    ) {
        float rx = euY * evZ - euZ * evY;
        float ry = euZ * evX - euX * evZ;
        float rz = euX * evY - euY * evX;
        float l1 = Math.abs(rx) + Math.abs(ry) + Math.abs(rz);
        if (l1 < 1e-6f) {
            return GeneralQuadLayout.packCutoutMaskAndOct16(cutoutMaskId, 128, 128);
        }
        float ox = rx / l1;
        float oy = ry / l1;
        if (rz < 0f) {
            float tx = (1f - Math.abs(oy)) * (ox >= 0f ? 1f : -1f);
            float ty = (1f - Math.abs(ox)) * (oy >= 0f ? 1f : -1f);
            ox = tx;
            oy = ty;
        }
        return GeneralQuadLayout.packCutoutMaskAndOct16(cutoutMaskId, encodeOctByte(ox), encodeOctByte(oy));
    }

    /** Swaps byte lanes 1 and 3 in a 4-corner packed {@code shadeWord} or {@code lightWord}. */
    public static int swapCorners1And3(int packed4Bytes) {
        int b0 = packed4Bytes & 0xFF;
        int b1 = (packed4Bytes >>> 8) & 0xFF;
        int b2 = (packed4Bytes >>> 16) & 0xFF;
        int b3 = (packed4Bytes >>> 24) & 0xFF;
        return b0 | (b3 << 8) | (b2 << 16) | (b1 << 24);
    }
}
