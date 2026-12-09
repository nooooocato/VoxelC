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

    /**
     * Reusable primitive SoA buffer for per-cell Stream 1 input quads, eliminating intermediate
     * {@code StaticModelQuad}, {@link InputQuad}, and {@link BakedQuadEntry} heap allocations
     * during background section extraction.
     */
    public static final class InputQuadBuffer {
        float[] p0x, p0y, p0z, p1x, p1y, p1z, p3x, p3y, p3z;
        int[] renderLayer, alphaCutoffMode, packedColor, cutoutMaskId, bakedShadeWord, bakedLightWord, materialId;
        boolean[] emissive;
        QuadDirection[] cardinalHint;
        float[] uvOriginU, uvOriginV, uvAxisUU, uvAxisUV, uvAxisVU, uvAxisVV;
        int size;

        public InputQuadBuffer(int initialCapacity) {
            allocate(Math.max(16, initialCapacity));
        }

        private void allocate(int cap) {
            p0x = new float[cap]; p0y = new float[cap]; p0z = new float[cap];
            p1x = new float[cap]; p1y = new float[cap]; p1z = new float[cap];
            p3x = new float[cap]; p3y = new float[cap]; p3z = new float[cap];
            renderLayer = new int[cap]; alphaCutoffMode = new int[cap];
            packedColor = new int[cap]; cutoutMaskId = new int[cap];
            bakedShadeWord = new int[cap]; bakedLightWord = new int[cap]; materialId = new int[cap];
            emissive = new boolean[cap]; cardinalHint = new QuadDirection[cap];
            uvOriginU = new float[cap]; uvOriginV = new float[cap];
            uvAxisUU = new float[cap]; uvAxisUV = new float[cap];
            uvAxisVU = new float[cap]; uvAxisVV = new float[cap];
        }

        public void clear() {
            size = 0;
        }

        public int size() {
            return size;
        }

        public boolean isEmpty() {
            return size == 0;
        }

        public QuadDirection cardinalHint(int i) { return cardinalHint[i]; }
        public int renderLayer(int i) { return renderLayer[i]; }
        public boolean emissive(int i) { return emissive[i]; }
        public int packedColor(int i) { return packedColor[i]; }
        public int cutoutMaskId(int i) { return cutoutMaskId[i]; }
        public int bakedShadeWord(int i) { return bakedShadeWord[i]; }
        public int bakedLightWord(int i) { return bakedLightWord[i]; }
        public float uvOriginU(int i) { return uvOriginU[i]; }
        public float uvOriginV(int i) { return uvOriginV[i]; }
        public float uvAxisUU(int i) { return uvAxisUU[i]; }
        public float uvAxisUV(int i) { return uvAxisUV[i]; }
        public float uvAxisVU(int i) { return uvAxisVU[i]; }
        public float uvAxisVV(int i) { return uvAxisVV[i]; }
        public float p0x(int i) { return p0x[i]; }
        public float p0y(int i) { return p0y[i]; }
        public float p0z(int i) { return p0z[i]; }
        public float p1x(int i) { return p1x[i]; }
        public float p1y(int i) { return p1y[i]; }
        public float p1z(int i) { return p1z[i]; }
        public float p3x(int i) { return p3x[i]; }
        public float p3y(int i) { return p3y[i]; }
        public float p3z(int i) { return p3z[i]; }

        void loadFromList(List<InputQuad> list) {
            clear();
            for (InputQuad q : list) {
                addWithCutoff(
                        q.p0x(), q.p0y(), q.p0z(), q.p1x(), q.p1y(), q.p1z(), q.p3x(), q.p3y(), q.p3z(),
                        q.renderLayer(), q.alphaCutoffMode(), q.emissive(), q.cardinalHint(),
                        q.packedColor(), q.cutoutMaskId(),
                        q.uvOriginU(), q.uvOriginV(), q.uvAxisUU(), q.uvAxisUV(), q.uvAxisVU(), q.uvAxisVV(),
                        q.bakedShadeWord(), q.bakedLightWord(), q.materialId());
            }
        }

        public void add(
                float p0x, float p0y, float p0z,
                float p1x, float p1y, float p1z,
                float p3x, float p3y, float p3z,
                int renderLayer, boolean emissive, QuadDirection cardinalHint,
                int packedColor, int cutoutMaskId,
                float uvOriginU, float uvOriginV,
                float uvAxisUU, float uvAxisUV, float uvAxisVU, float uvAxisVV,
                int bakedShadeWord, int bakedLightWord, int materialId
        ) {
            int cutoff = renderLayer == GeneralQuadLayout.LAYER_CUTOUT
                    ? (emissive ? GeneralQuadLayout.ALPHA_CUTOFF_0_1 : GeneralQuadLayout.ALPHA_CUTOFF_0_5)
                    : GeneralQuadLayout.ALPHA_CUTOFF_NONE;
            addWithCutoff(p0x, p0y, p0z, p1x, p1y, p1z, p3x, p3y, p3z,
                    renderLayer, cutoff, emissive, cardinalHint, packedColor, cutoutMaskId,
                    uvOriginU, uvOriginV, uvAxisUU, uvAxisUV, uvAxisVU, uvAxisVV,
                    bakedShadeWord, bakedLightWord, materialId);
        }

        private void addWithCutoff(
                float p0x, float p0y, float p0z,
                float p1x, float p1y, float p1z,
                float p3x, float p3y, float p3z,
                int renderLayer, int cutoffMode, boolean emissive, QuadDirection cardinalHint,
                int packedColor, int cutoutMaskId,
                float uvOriginU, float uvOriginV,
                float uvAxisUU, float uvAxisUV, float uvAxisVU, float uvAxisVV,
                int bakedShadeWord, int bakedLightWord, int materialId
        ) {
            if (size >= this.p0x.length) {
                grow(this.p0x.length * 2);
            }
            int i = size++;
            this.p0x[i] = p0x; this.p0y[i] = p0y; this.p0z[i] = p0z;
            this.p1x[i] = p1x; this.p1y[i] = p1y; this.p1z[i] = p1z;
            this.p3x[i] = p3x; this.p3y[i] = p3y; this.p3z[i] = p3z;
            this.renderLayer[i] = renderLayer;
            this.alphaCutoffMode[i] = cutoffMode;
            this.emissive[i] = emissive;
            this.cardinalHint[i] = cardinalHint;
            this.packedColor[i] = packedColor;
            this.cutoutMaskId[i] = cutoutMaskId;
            this.uvOriginU[i] = uvOriginU; this.uvOriginV[i] = uvOriginV;
            this.uvAxisUU[i] = uvAxisUU; this.uvAxisUV[i] = uvAxisUV;
            this.uvAxisVU[i] = uvAxisVU; this.uvAxisVV[i] = uvAxisVV;
            this.bakedShadeWord[i] = bakedShadeWord;
            this.bakedLightWord[i] = bakedLightWord;
            this.materialId[i] = materialId;
        }

        private void grow(int newCap) {
            p0x = java.util.Arrays.copyOf(p0x, newCap);
            p0y = java.util.Arrays.copyOf(p0y, newCap);
            p0z = java.util.Arrays.copyOf(p0z, newCap);
            p1x = java.util.Arrays.copyOf(p1x, newCap);
            p1y = java.util.Arrays.copyOf(p1y, newCap);
            p1z = java.util.Arrays.copyOf(p1z, newCap);
            p3x = java.util.Arrays.copyOf(p3x, newCap);
            p3y = java.util.Arrays.copyOf(p3y, newCap);
            p3z = java.util.Arrays.copyOf(p3z, newCap);
            renderLayer = java.util.Arrays.copyOf(renderLayer, newCap);
            alphaCutoffMode = java.util.Arrays.copyOf(alphaCutoffMode, newCap);
            packedColor = java.util.Arrays.copyOf(packedColor, newCap);
            cutoutMaskId = java.util.Arrays.copyOf(cutoutMaskId, newCap);
            bakedShadeWord = java.util.Arrays.copyOf(bakedShadeWord, newCap);
            bakedLightWord = java.util.Arrays.copyOf(bakedLightWord, newCap);
            materialId = java.util.Arrays.copyOf(materialId, newCap);
            emissive = java.util.Arrays.copyOf(emissive, newCap);
            cardinalHint = java.util.Arrays.copyOf(cardinalHint, newCap);
            uvOriginU = java.util.Arrays.copyOf(uvOriginU, newCap);
            uvOriginV = java.util.Arrays.copyOf(uvOriginV, newCap);
            uvAxisUU = java.util.Arrays.copyOf(uvAxisUU, newCap);
            uvAxisUV = java.util.Arrays.copyOf(uvAxisUV, newCap);
            uvAxisVU = java.util.Arrays.copyOf(uvAxisVU, newCap);
            uvAxisVV = java.util.Arrays.copyOf(uvAxisVV, newCap);
        }
    }

    private static final class CellScratch {
        final InputQuadBuffer compatInputBuf = new InputQuadBuffer(32);
        final Stream1QuadList.Builder compatOutBuf = Stream1QuadList.builder(32);
        float[] nx = new float[32], ny = new float[32], nz = new float[32];
        float[] cx = new float[32], cy = new float[32], cz = new float[32];
        int[] facingGroups = new int[32], ranks = new int[32], groupOf = new int[32], groupRank = new int[32];
        boolean[] assigned = new boolean[32];

        void ensure(int n) {
            if (nx.length < n) {
                int cap = Math.max(n, nx.length * 2);
                nx = new float[cap]; ny = new float[cap]; nz = new float[cap];
                cx = new float[cap]; cy = new float[cap]; cz = new float[cap];
                facingGroups = new int[cap]; ranks = new int[cap];
                groupOf = new int[cap]; groupRank = new int[cap];
                assigned = new boolean[cap];
            }
        }
    }

    private static final class SortScratch {
        @SuppressWarnings("unchecked")
        final List<GeneralQuadLayout.GeneralQuad>[] quadBuckets = new List[5];
        @SuppressWarnings("unchecked")
        final List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar>[] sidecarBuckets = new List[5];

        SortScratch() {
            for (int i = 0; i < 5; i++) {
                quadBuckets[i] = new ArrayList<>(64);
                sidecarBuckets[i] = new ArrayList<>(64);
            }
        }

        void clear() {
            for (int i = 0; i < 5; i++) {
                quadBuckets[i].clear();
                sidecarBuckets[i].clear();
            }
        }
    }

    private static final ThreadLocal<CellScratch> CELL_SCRATCH = ThreadLocal.withInitial(CellScratch::new);
    private static final ThreadLocal<SortScratch> SORT_SCRATCH = ThreadLocal.withInitial(SortScratch::new);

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
        if (quads == null || quads.isEmpty()) {
            return blocksMotion ? ModelPrototype.CUBE_GLASS : ModelPrototype.UNKNOWN;
        }
        InputQuadBuffer buf = CELL_SCRATCH.get().compatInputBuf;
        buf.loadFromList(quads);
        return inferBakedFallbackPrototype(buf, cellX, cellY, cellZ, blocksMotion, false, emissive);
    }

    /** Zero-allocation {@link InputQuadBuffer} overload of {@link #inferBakedFallbackPrototype}. */
    public static ModelPrototype inferBakedFallbackPrototype(
            InputQuadBuffer buf, int cellX, int cellY, int cellZ,
            boolean blocksMotion, boolean volumetricCutout, boolean emissive
    ) {
        if (volumetricCutout) {
            return ModelPrototype.CUBE_VOLUMETRIC;
        }
        int count = buf != null ? buf.size : 0;
        if (blocksMotion) {
            return hasOpposingInnerFaces(buf, count) ? ModelPrototype.UNKNOWN : ModelPrototype.CUBE_GLASS;
        }
        if (count == 0) {
            return ModelPrototype.UNKNOWN;
        }
        int wideEmissive = 0, cropX = 0, cropZ = 0;
        boolean hasCross = false, hasSheet = false;
        for (int i = 0; i < count; i++) {
            float euX = buf.p1x[i] - buf.p0x[i], euY = buf.p1y[i] - buf.p0y[i], euZ = buf.p1z[i] - buf.p0z[i];
            float evX = buf.p3x[i] - buf.p0x[i], evY = buf.p3y[i] - buf.p0y[i], evZ = buf.p3z[i] - buf.p0z[i];
            if ((emissive || buf.emissive[i]) && (euX * euX + euY * euY + euZ * euZ) >= 0.25f
                    && (evX * evX + evY * evY + evZ * evZ) >= 0.25f) {
                wideEmissive++;
            }
            QuadDirection verticalDir = GeneralQuadLodEncoder.resolveDominantVerticalDir(
                    euX, euY, euZ, evX, evY, evZ, buf.cardinalHint[i]);
            if (verticalDir != null) {
                float cx = 0.5f * (buf.p1x[i] + buf.p3x[i]) - cellX;
                float cz = 0.5f * (buf.p1z[i] + buf.p3z[i]) - cellZ;
                if ((verticalDir == QuadDirection.EAST || verticalDir == QuadDirection.WEST) && cx > 0.15f && cx < 0.85f) {
                    cropX++;
                } else if ((verticalDir == QuadDirection.NORTH || verticalDir == QuadDirection.SOUTH) && cz > 0.15f && cz < 0.85f) {
                    cropZ++;
                } else {
                    hasSheet = true;
                }
            } else if (buf.cardinalHint[i] == null) {
                boolean uHoriz = Math.abs(euY) < Math.abs(evY);
                float hx = uHoriz ? euX : evX, hz = uHoriz ? euZ : evZ;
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
        if (wideEmissive >= 2) return ModelPrototype.FIRE_MULTIPLANE;
        if (cropX >= 2 && cropZ >= 2) return ModelPrototype.CROP_GRID;
        if (hasCross) return ModelPrototype.CROSS;
        return hasSheet ? ModelPrototype.FLAT_SHEET : ModelPrototype.UNKNOWN;
    }

    /**
     * Bakes selected quads from {@link InputQuadBuffer} directly into {@code out} using reusable
     * thread-local scratch arrays (zero per-cell array or {@link BakedQuadEntry} allocations).
     */
    public static void bakeCellQuadsInto(
            CompiledLodTable table,
            CompiledLodTable.MatchInput matchInput,
            int cellX, int cellY, int cellZ,
            int verticalRankFromStart, int verticalRemaining, int verticalStrandHash,
            boolean verticalFullChain,
            InputQuadBuffer buf, int[] selectedIndices, int n,
            Stream1QuadList.Builder out, int maxQuads
    ) {
        if (n <= 0 || out.size() >= maxQuads) {
            return;
        }
        int slot = table.isDisabledBlock(matchInput.blockId(), matchInput.blockTags())
                ? GeneralQuadLayout.CUTOUT_LOD_PROTECTED
                : table.resolveSlot(matchInput);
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

        CellScratch sc = CELL_SCRATCH.get();
        sc.ensure(n);
        float[] nx = sc.nx, ny = sc.ny, nz = sc.nz;
        float[] cx = sc.cx, cy = sc.cy, cz = sc.cz;
        int[] facingGroups = sc.facingGroups;
        for (int i = 0; i < n; i++) {
            int qi = selectedIndices != null ? selectedIndices[i] : i;
            float euX = buf.p1x[qi] - buf.p0x[qi], euY = buf.p1y[qi] - buf.p0y[qi], euZ = buf.p1z[qi] - buf.p0z[qi];
            float evX = buf.p3x[qi] - buf.p0x[qi], evY = buf.p3y[qi] - buf.p0y[qi], evZ = buf.p3z[qi] - buf.p0z[qi];
            float rx = euY * evZ - euZ * evY;
            float ry = euZ * evX - euX * evZ;
            float rz = euX * evY - euY * evX;
            float len = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (len > 1e-6f) {
                nx[i] = rx / len; ny[i] = ry / len; nz[i] = rz / len;
            } else {
                nx[i] = 0f; ny[i] = 0f; nz[i] = 0f;
            }
            cx[i] = 0.5f * (buf.p1x[qi] + buf.p3x[qi]);
            cy[i] = 0.5f * (buf.p1y[qi] + buf.p3y[qi]);
            cz[i] = 0.5f * (buf.p1z[qi] + buf.p3z[qi]);
            facingGroups[i] = resolveFacingGroup(buf.cardinalHint[qi], nx[i], ny[i], nz[i], euX, euZ, evX, evZ);
        }

        int groupCount = assignPairedPlaneRanksInto(
                n, matchInput.prototype(), matchInput.shellDepth(), cellX, cellZ, sc);
        if (matchInput.prototype() == ModelPrototype.FIRE_MULTIPLANE
                && n >= 2
                && groupCount <= 1
                && spec != null
                && (spec.actionFlags() & ~LodProfileLayout.ACTION_ENABLED) == LodProfileLayout.ACTION_PLANE_COLLAPSE) {
            slot = GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        }

        int[] planeRanks = sc.ranks;
        for (int i = 0; i < n && out.size() < maxQuads; i++) {
            int qi = selectedIndices != null ? selectedIndices[i] : i;
            float euY = buf.p1y[qi] - buf.p0y[qi];
            float evY = buf.p3y[qi] - buf.p0y[qi];
            boolean fullVerticalSpan = Math.max(Math.abs(euY), Math.abs(evY)) >= FULL_CELL_CHAIN_MIN_SPAN;
            boolean canStretch = verticalFullChain && profileAllowsStretch && fullVerticalSpan;
            int lodMeta = slot != GeneralQuadLayout.CUTOUT_LOD_PROTECTED
                    ? StaticGeneralLodSidecarLayout.packLodMeta(
                            slot, planeRanks[i], facingGroups[i], coherentHash,
                            canStretch, isOuterShell)
                    : 0;
            GeneralQuadLodEncoder.encodeStaticQuadDirect(
                    buf.p0x[qi], buf.p0y[qi], buf.p0z[qi],
                    buf.p1x[qi], buf.p1y[qi], buf.p1z[qi],
                    buf.p3x[qi], buf.p3y[qi], buf.p3z[qi],
                    buf.renderLayer[qi], buf.alphaCutoffMode[qi], buf.emissive[qi], buf.cardinalHint[qi],
                    buf.packedColor[qi], buf.cutoutMaskId[qi],
                    buf.uvOriginU[qi], buf.uvOriginV[qi],
                    buf.uvAxisUU[qi], buf.uvAxisUV[qi], buf.uvAxisVU[qi], buf.uvAxisVV[qi],
                    buf.bakedShadeWord[qi], buf.bakedLightWord[qi], buf.materialId[qi],
                    slot, lodMeta, verticalRankFromStart, verticalRemaining, verticalStrandHash,
                    canStretch, out);
        }
    }

    private static boolean hasOpposingInnerFaces(InputQuadBuffer buf, int count) {
        if (buf == null || count <= 6) {
            return false;
        }
        CellScratch sc = CELL_SCRATCH.get();
        sc.ensure(count);
        float[] nx = sc.nx, ny = sc.ny, nz = sc.nz;
        float[] cx = sc.cx, cy = sc.cy, cz = sc.cz;
        for (int i = 0; i < count; i++) {
            float euX = buf.p1x[i] - buf.p0x[i], euY = buf.p1y[i] - buf.p0y[i], euZ = buf.p1z[i] - buf.p0z[i];
            float evX = buf.p3x[i] - buf.p0x[i], evY = buf.p3y[i] - buf.p0y[i], evZ = buf.p3z[i] - buf.p0z[i];
            float rx = euY * evZ - euZ * evY;
            float ry = euZ * evX - euX * evZ;
            float rz = euX * evY - euY * evX;
            float len = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (len > 1e-6f) {
                nx[i] = rx / len; ny[i] = ry / len; nz[i] = rz / len;
            } else {
                nx[i] = 0f; ny[i] = 0f; nz[i] = 0f;
            }
            cx[i] = 0.5f * (buf.p1x[i] + buf.p3x[i]);
            cy[i] = 0.5f * (buf.p1y[i] + buf.p3y[i]);
            cz[i] = 0.5f * (buf.p1z[i] + buf.p3z[i]);
            for (int j = 0; j < i; j++) {
                if (arePairedThinSheetFaces(nx[i], ny[i], nz[i], cx[i], cy[i], cz[i],
                        nx[j], ny[j], nz[j], cx[j], cy[j], cz[j])) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int assignPairedPlaneRanksInto(
            int n, ModelPrototype prototype, int shellDepth, int cellX, int cellZ, CellScratch sc) {
        int[] ranks = sc.ranks;
        if (prototype == ModelPrototype.CUBE_VOLUMETRIC || prototype == ModelPrototype.CUBE_GLASS) {
            int clamped = Math.clamp(shellDepth, 0, GeneralQuadLayout.LOD_PLANE_RANK_MAX);
            java.util.Arrays.fill(ranks, 0, n, clamped);
            return n;
        }
        float[] nx = sc.nx, ny = sc.ny, nz = sc.nz;
        float[] cx = sc.cx, cy = sc.cy, cz = sc.cz;
        int[] facingGroups = sc.facingGroups;
        int[] groupOf = sc.groupOf;
        int groupCount = 0;
        java.util.Arrays.fill(groupOf, 0, n, -1);
        for (int i = 0; i < n; i++) {
            if (groupOf[i] >= 0) continue;
            int gid = groupCount++;
            groupOf[i] = gid;
            for (int j = i + 1; j < n; j++) {
                if (groupOf[j] >= 0) continue;
                if (arePairedThinSheetFaces(nx[i], ny[i], nz[i], cx[i], cy[i], cz[i],
                        nx[j], ny[j], nz[j], cx[j], cy[j], cz[j])) {
                    groupOf[j] = gid;
                }
            }
        }
        int[] groupRank = sc.groupRank;
        java.util.Arrays.fill(groupRank, 0, groupCount, 0);
        if (prototype == ModelPrototype.CROSS) {
            for (int i = 0; i < n; i++) {
                groupRank[groupOf[i]] = facingGroups[i] == GeneralQuadLayout.LOD_FACING_DIAGONAL_B ? 1 : 0;
            }
        } else if (prototype == ModelPrototype.CROP_GRID) {
            int firstXRank = -1, firstZRank = -1;
            boolean[] assigned = sc.assigned;
            java.util.Arrays.fill(assigned, 0, groupCount, false);
            for (int i = 0; i < n; i++) {
                int gid = groupOf[i];
                if (assigned[gid]) continue;
                assigned[gid] = true;
                if (Math.abs(nx[i]) >= Math.abs(nz[i])) {
                    int posBit = (cx[i] - cellX) >= 0.5f ? 2 : 0;
                    if (firstXRank < 0) { firstXRank = posBit; groupRank[gid] = posBit; }
                    else { groupRank[gid] = (posBit == firstXRank) ? (firstXRank ^ 2) : posBit; }
                } else {
                    int posBit = (cz[i] - cellZ) >= 0.5f ? 2 : 0;
                    if (firstZRank < 0) { firstZRank = posBit; groupRank[gid] = 1 | posBit; }
                    else { groupRank[gid] = 1 | ((posBit == firstZRank) ? (firstZRank ^ 2) : posBit); }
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
        return groupCount;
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
        CellScratch sc = CELL_SCRATCH.get();
        sc.compatInputBuf.loadFromList(inputs);
        sc.compatOutBuf.clear();
        bakeCellQuadsInto(
                table, matchInput, cellX, cellY, cellZ,
                verticalRankFromStart, verticalRemaining, verticalStrandHash, verticalFullChain,
                sc.compatInputBuf, null, inputs.size(), sc.compatOutBuf, Integer.MAX_VALUE);
        int count = sc.compatOutBuf.size();
        List<BakedQuadEntry> out = new ArrayList<>(count);
        List<GeneralQuadLayout.GeneralQuad> qs = sc.compatOutBuf.mutableQuads();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> ss = sc.compatOutBuf.mutableSidecars();
        for (int i = 0; i < count; i++) {
            out.add(new BakedQuadEntry(qs.get(i), ss.get(i)));
        }
        sc.compatOutBuf.clear();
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
        int n = quads != null ? quads.size() : 0;
        if (n < 2) {
            return;
        }
        boolean hasSidecars = sidecars != null && sidecars.size() == n;
        int prevBucket = -1;
        boolean alreadySorted = true;
        for (int i = 0; i < n; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            int profileId = (GeneralQuadLayout.hasLodSidecar(q.packedMeta()) && hasSidecars)
                    ? StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(i).lodMeta())
                    : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            int bucket = table.survivalBucket(profileId);
            if (bucket < prevBucket) {
                alreadySorted = false;
                break;
            }
            prevBucket = bucket;
        }
        if (alreadySorted) {
            return;
        }
        SortScratch scratch = SORT_SCRATCH.get();
        scratch.clear();
        try {
            for (int i = 0; i < n; i++) {
                GeneralQuadLayout.GeneralQuad q = quads.get(i);
                int profileId = (GeneralQuadLayout.hasLodSidecar(q.packedMeta()) && hasSidecars)
                        ? StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(i).lodMeta())
                        : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
                int bucket = table.survivalBucket(profileId);
                scratch.quadBuckets[bucket].add(q);
                if (hasSidecars) {
                    scratch.sidecarBuckets[bucket].add(sidecars.get(i));
                }
            }
            quads.clear();
            if (hasSidecars) {
                sidecars.clear();
            }
            for (int b = 0; b < 5; b++) {
                if (!scratch.quadBuckets[b].isEmpty()) {
                    quads.addAll(scratch.quadBuckets[b]);
                    if (hasSidecars) {
                        sidecars.addAll(scratch.sidecarBuckets[b]);
                    }
                }
            }
        } finally {
            scratch.clear();
        }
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
