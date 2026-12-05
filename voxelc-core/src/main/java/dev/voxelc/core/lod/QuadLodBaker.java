package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Pure Core Micro-LOD V3 CPU geometry pre-baker ({@code Spec FR-3 & FR-4}).
 *
 * <p>Resolves effective 4-bit GPU slots via {@link CompiledLodTable}, pairs thin-sheet front/back
 * faces under identical {@code planeRank}, derives camera-invariant {@code facingGroup} and
 * {@code coherentHash}, gates {@code canStretch} strictly on full-cell same-{@code BlockState}
 * 1D chains, populates parallel 8B {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar}
 * entries, and partitions Stream 1 quads + sidecars in O(N) survival order.
 */
public final class QuadLodBaker {

    private static final float AXIS_DOMINANT_THRESHOLD = 0.85f;
    private static final float OPPOSITE_NORMAL_DOT = -0.92f;
    private static final float COPLANAR_DIST_MAX = 0.12f;
    private static final float PAIR_CENTER_DIST_SQ_MAX = 0.25f;
    static final float FULL_CELL_CHAIN_MIN_SPAN = 0.95f;

    /**
     * Pair of baked Stream 1 {@link GeneralQuadLayout.GeneralQuad} and its parallel
     * {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar}.
     *
     * @param quad    cleaned 80B {@code GeneralQuad}
     * @param sidecar 8B {@code StaticGeneralLodSidecar} ({@link StaticGeneralLodSidecarLayout#EMPTY} if unprotected/no LOD)
     */
    public record BakedQuadEntry(
            GeneralQuadLayout.GeneralQuad quad,
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar
    ) {
    }

    /**
     * Immutable Stream 1 input quad descriptor agnostic of Minecraft classes.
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
            int bakedLightWord,
            int materialId
    ) {
        /** Backward-compatible constructor defaulting {@code materialId} to {@code 0}. */
        public InputQuad(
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
            this(p0x, p0y, p0z, p1x, p1y, p1z, p3x, p3y, p3z,
                    renderLayer, alphaCutoffMode, emissive, cardinalHint,
                    packedColor, cutoutMaskId,
                    uvOriginU, uvOriginV, uvAxisUU, uvAxisUV, uvAxisVU, uvAxisVV,
                    bakedShadeWord, bakedLightWord, 0);
        }
    }

    private QuadLodBaker() {
    }

    /**
     * Short-circuits blacklisted blocks to {@code 0 (protected)} without running
     * {@code matchInputSupplier} geometry analysis.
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
     * scanning yields {@link ModelPrototype#UNKNOWN}.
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
            return hasOpposingInnerFaces(quads) ? ModelPrototype.UNKNOWN : ModelPrototype.CUBE_GLASS;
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
            QuadDirection verticalDir = GeneralQuadLodEncoder.resolveDominantVerticalDir(
                    euX, euY, euZ, evX, evY, evZ, q.cardinalHint());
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
     * Bakes all Stream 1 quads for one block cell returning only {@link GeneralQuadLayout.GeneralQuad}s.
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
     * Bakes all Stream 1 quads for one block cell returning only {@link GeneralQuadLayout.GeneralQuad}s.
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
        List<BakedQuadEntry> entries = bakeCellQuadsWithSidecars(
                table, matchInput, cellX, cellY, cellZ,
                verticalRankFromStart, verticalRemaining, verticalStrandHash, verticalFullChain, inputs);
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>(entries.size());
        for (BakedQuadEntry e : entries) {
            quads.add(e.quad());
        }
        return quads;
    }

    /**
     * Bakes all Stream 1 {@link GeneralQuadLayout.GeneralQuad}s and parallel
     * {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar}s for one block cell.
     */
    public static List<BakedQuadEntry> bakeCellQuadsWithSidecars(
            CompiledLodTable table,
            CompiledLodTable.MatchInput matchInput,
            int cellX,
            int cellY,
            int cellZ,
            int verticalRankFromStart,
            boolean verticalFullChain,
            List<InputQuad> inputs
    ) {
        return bakeCellQuadsWithSidecars(
                table, matchInput, cellX, cellY, cellZ,
                verticalRankFromStart, 0, 0, verticalFullChain, inputs);
    }

    /**
     * Bakes all Stream 1 {@link GeneralQuadLayout.GeneralQuad}s and parallel
     * {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar}s for one block cell with
     * explicit vertical 1D chain rank/remaining/strand metadata.
     */
    public static List<BakedQuadEntry> bakeCellQuadsWithSidecars(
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
        boolean columnCoherent = verticalFullChain
                || matchInput.chain1d()
                || (verticalStrandHash != 0 && (verticalRankFromStart > 0 || verticalRemaining > 0));
        int coherentHash = columnCoherent
                ? computeCoherentHash(slot, cellX, 0, cellZ)
                : computeCoherentHash(slot, cellX, cellY, cellZ);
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

        PlaneRankResult rankResult = assignPairedPlaneRanks(
                inputs, matchInput.prototype(), matchInput.shellDepth(),
                cellX, cellZ, nx, ny, nz, cx, cy, cz, facingGroups);
        int[] planeRanks = rankResult.ranks();
        if (matchInput.prototype() == ModelPrototype.FIRE_MULTIPLANE
                && n >= 2
                && rankResult.groupCount() <= 1
                && spec != null
                && (spec.actionFlags() & ~LodProfileLayout.ACTION_ENABLED) == LodProfileLayout.ACTION_PLANE_COLLAPSE) {
            slot = GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }

        List<BakedQuadEntry> out = new ArrayList<>(n);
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
            int lodMeta = slot != GeneralQuadLayout.CUTOUT_LOD_PROTECTED
                    ? StaticGeneralLodSidecarLayout.packLodMeta(
                            slot, planeRanks[i], facingGroups[i], coherentHash,
                            canStretch, solidifyPreblend, isOuterShell)
                    : 0;
            out.add(GeneralQuadLodEncoder.encodeStaticQuad(
                    q, slot, lodMeta,
                    verticalRankFromStart, verticalRemaining, verticalStrandHash,
                    canStretch));
        }
        return out;
    }

    /**
     * Scans {@code stream1} for contiguous horizontal (+X / +Z) 1D chain runs and returns a
     * lockstep {@link Stream1QuadList} with updated sidecars.
     */
    public static Stream1QuadList bakeHorizontalChains(
            Stream1QuadList stream1,
            int[] blockStateHashes,
            CompiledLodTable table
    ) {
        Objects.requireNonNull(stream1, "stream1");
        return HorizontalChainLodBaker.bake(stream1, blockStateHashes, table);
    }

    /**
     * Scans {@code stream1} and parallel {@code sidecars} in-place for contiguous horizontal
     * (+X / +Z) 1D chain runs.
     */
    public static void bakeHorizontalChains(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            int[] blockStateHashes,
            CompiledLodTable table
    ) {
        HorizontalChainLodBaker.bake(stream1, sidecars, blockStateHashes, table);
    }

    /**
     * Partitions a lockstep {@link Stream1QuadList} by {@link CompiledLodTable#survivalBucket(int)} in O(N).
     */
    public static Stream1QuadList sortStream1BySurvivalOrder(
            Stream1QuadList stream1,
            CompiledLodTable table
    ) {
        Objects.requireNonNull(stream1, "stream1");
        Objects.requireNonNull(table, "table");
        if (stream1.size() < 2) {
            return stream1;
        }
        List<GeneralQuadLayout.GeneralQuad> mutableQuads = new ArrayList<>(stream1.quads());
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> mutableSidecars =
                new ArrayList<>(stream1.sidecars());
        sortStream1BySurvivalOrder(mutableQuads, mutableSidecars, table);
        return Stream1QuadList.of(mutableQuads, mutableSidecars);
    }

    /**
     * Partitions Stream 1 quads and parallel sidecars in-place by
     * {@link CompiledLodTable#survivalBucket(int)} in O(N).
     */
    @SuppressWarnings("unchecked")
    public static void sortStream1BySurvivalOrder(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            CompiledLodTable table
    ) {
        Objects.requireNonNull(table, "table");
        if (quads == null || quads.size() < 2) {
            return;
        }
        boolean hasSidecars = sidecars != null && sidecars.size() == quads.size();
        List<GeneralQuadLayout.GeneralQuad>[] quadBuckets = new List[5];
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar>[] sidecarBuckets =
                hasSidecars ? new List[5] : null;
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            int profileId = (GeneralQuadLayout.hasLodSidecar(q.packedMeta()) && hasSidecars)
                    ? StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(i).lodMeta())
                    : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            int bucket = table.survivalBucket(profileId);
            if (quadBuckets[bucket] == null) {
                quadBuckets[bucket] = new ArrayList<>();
                if (hasSidecars) {
                    sidecarBuckets[bucket] = new ArrayList<>();
                }
            }
            quadBuckets[bucket].add(q);
            if (hasSidecars) {
                sidecarBuckets[bucket].add(sidecars.get(i));
            }
        }
        int nonEmpty = 0;
        for (List<GeneralQuadLayout.GeneralQuad> b : quadBuckets) {
            if (b != null) {
                nonEmpty++;
            }
        }
        if (nonEmpty <= 1) {
            return;
        }
        quads.clear();
        if (hasSidecars) {
            sidecars.clear();
        }
        for (int b = 0; b < 5; b++) {
            if (quadBuckets[b] != null) {
                quads.addAll(quadBuckets[b]);
                if (hasSidecars) {
                    sidecars.addAll(sidecarBuckets[b]);
                }
            }
        }
    }

    private record PlaneRankResult(int[] ranks, int groupCount) {
    }

    private static boolean hasOpposingInnerFaces(List<InputQuad> quads) {
        if (quads == null || quads.size() <= 6) {
            return false;
        }
        int count = quads.size();
        float[] nx = new float[count];
        float[] ny = new float[count];
        float[] nz = new float[count];
        float[] cx = new float[count];
        float[] cy = new float[count];
        float[] cz = new float[count];
        for (int i = 0; i < count; i++) {
            InputQuad q = quads.get(i);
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
            for (int j = 0; j < i; j++) {
                if (arePairedThinSheetFaces(
                        nx[i], ny[i], nz[i], cx[i], cy[i], cz[i],
                        nx[j], ny[j], nz[j], cx[j], cy[j], cz[j])) {
                    return true;
                }
            }
        }
        return false;
    }

    private static PlaneRankResult assignPairedPlaneRanks(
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
            return new PlaneRankResult(ranks, n);
        }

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
            int firstXRank = -1;
            int firstZRank = -1;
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
                    if (firstXRank < 0) {
                        firstXRank = posBit;
                        groupRank[gid] = posBit;
                    } else {
                        groupRank[gid] = (posBit == firstXRank) ? (firstXRank ^ 2) : posBit;
                    }
                } else {
                    int posBit = (cz[i] - cellZ) >= 0.5f ? 2 : 0;
                    if (firstZRank < 0) {
                        firstZRank = posBit;
                        groupRank[gid] = 1 | posBit;
                    } else {
                        groupRank[gid] = 1 | ((posBit == firstZRank) ? (firstZRank ^ 2) : posBit);
                    }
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
        return new PlaneRankResult(ranks, groupCount);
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

    private static int computeCoherentHash(int slot, int x, int y, int z) {
        int h = (slot * 73856093) ^ (x * 19349663) ^ (y * 83492791) ^ (z * 0x9E3779B1);
        h = ((h >>> 16) ^ h) * 0x45D9F3B;
        h = (h >>> 16) ^ h;
        return h & 0xFF;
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
