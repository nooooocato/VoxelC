package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;

/**
 * Pure-Java {@code BSK-on-80B} Stream-1 survival and topological rules ({@code [DEC-20261212-01]}):
 *
 * <ul>
 *   <li>FM-1a strict full-cube {@code CUBE_GLASS} inner-wall static cull ({@code 0 m} same-state)
 *       and distinct-color cardinal interface survival ({@code ~48-52 m}).
 *   <li>V1 bottom-up anchor-retracting vines ({@code key_k = D_chain * (1 - 0.6 * k / N)} on
 *       horizontal {@code d_xz} + shared column hash) with V2 whole-strand config option.
 *   <li>Progressive plane ranks: cross ({@code 2 -> 1 -> 0}, prominent {@code rank 0} bridging to
 *       {@code 1.0 * R_live}), crop ({@code 4 -> 2 -> 0}), fire ({@code 5 -> 2}).
 *   <li>Cell-level emissive lifetime pairing decoupled from {@code !q.shade} and {@code
 *       ALPHA_CUTOFF_0_1} so emissive silhouettes never detach prematurely.
 * </ul>
 */
public final class Stream1BskRules {

    /**
     * Default distinct-color glass inner interface survival distance (48 m, matching
     * pre-terrain-LOD default.json).
     */
    public static final float DEFAULT_DISTINCT_GLASS_INNER_METERS = 48.0f;

    /**
     * Default BSK survival distance (44 m, matching {@code leaves_shell_2}) for Shell-2 faces &
     * tilted bushy cards.
     */
    public static final float DEFAULT_BUSHY_INTERIOR_CARD_METERS = 44.0f;

    /** Default BSK survival distance (44 m, matching {@code leaves_shell_2.stage1Dist}). */
    public static final float DEFAULT_SHELL2_METERS = 44.0f;

    /** Default BSK survival distance (24 m, matching {@code leaves_shell_3.stage1Dist}). */
    public static final float DEFAULT_SHELL3_METERS = 24.0f;

    private static final float IN_CELL_TOLERANCE = 0.02f;
    private static final float AXIAL_SHELL_OVERHANG_TOLERANCE = 0.20f;
    private static final float OUTER_FACE_MIN_POS = 0.78f;
    private static final float OUTER_FACE_MAX_NEG = 0.22f;

    /**
     * Resource-pack-agnostic 3D geometric classification of a volumetric canopy quad:
     *
     * <ul>
     *   <li>{@link #IN_CELL_CUBE_FACE}: axial face near the unit-cube boundary with all 4 vertices
     *       inside {@code [0, 1]^3} (safe for {@code Shell 0/1} split and far {@code holeFill4}
     *       solidification, regardless of whether the pack authored {@code cullface}).
     *   <li>{@link #PROTRUDING_AXIAL_CARD}: axial outer fringe card extending outside {@code [0,
     *       1]^3} (never solidified; finite BSK cull when facing solid/canopy, {@code 0xFF} when
     *       facing air).
     *   <li>{@link #TILTED_OR_INTERIOR_CARD}: non-axial tilted card or mid-cell interior plane
     *       (never solidified; finite {@code 44 m} BSK distance decimation).
     * </ul>
     */
    public enum CanopyQuadKind {
        IN_CELL_CUBE_FACE,
        PROTRUDING_AXIAL_CARD,
        TILTED_OR_INTERIOR_CARD
    }

    /** Result of strict {@code CUBE_GLASS} face evaluation. */
    public enum GlassFaceDecision {
        /** Outer specular shell or unloaded neighbor border -> keep indefinitely ({@code 0xFF}). */
        OUTER_KEEP,
        /** Same-{@code BlockState} inner wall -> statically cull at {@code 0 m}. */
        SAME_STATE_STATIC_CULL,
        /**
         * Distinct-color glass/ice/slime/honey cardinal interface -> finite {@code u8 dSurv} (~50
         * m).
         */
        DISTINCT_INNER_FINITE
    }

    private Stream1BskRules() {}

    /**
     * Strict FM-1a predicate: only true full-cube glass/ice/slime/honey blocks may classify as
     * {@code CUBE_GLASS}. Slabs, trapdoors, farmland, mud, and unknown models are strictly
     * rejected.
     */
    public static boolean isStrictCubeGlass(
            boolean hasGlassShellFlag,
            boolean isFullCollisionCube,
            boolean isSolidOpaque,
            boolean isFluid,
            boolean isVolumetricCanopy,
            boolean hasBlockEntity) {
        return hasGlassShellFlag
                && isFullCollisionCube
                && !isSolidOpaque
                && !isFluid
                && !isVolumetricCanopy
                && !hasBlockEntity;
    }

    /**
     * Classifies one cardinal face of a strict {@code CUBE_GLASS} block against its neighbor.
     *
     * @param selfStateId dense block-state ID of this glass block
     * @param neighborStateId dense block-state ID of the neighbor across {@code dir}
     * @param neighborIsStrictGlass whether the neighbor is also a strict {@code CUBE_GLASS} block
     * @param neighborIsSolidOpaque whether the neighbor is a full opaque solid cube
     * @param borderFacesUnloaded {@code true} when {@code dir} crosses into an unloaded chunk
     */
    public static GlassFaceDecision classifyStrictGlassFace(
            int selfStateId,
            int neighborStateId,
            boolean neighborIsStrictGlass,
            boolean neighborIsSolidOpaque,
            boolean borderFacesUnloaded) {
        if (borderFacesUnloaded) {
            return GlassFaceDecision.OUTER_KEEP;
        }
        if (neighborIsSolidOpaque) {
            return GlassFaceDecision.SAME_STATE_STATIC_CULL;
        }
        if (!neighborIsStrictGlass) {
            return GlassFaceDecision.OUTER_KEEP;
        }
        if (selfStateId > 0 && selfStateId == neighborStateId) {
            return GlassFaceDecision.SAME_STATE_STATIC_CULL;
        }
        return GlassFaceDecision.DISTINCT_INNER_FINITE;
    }

    /**
     * Computes the {@code u8 dSurv} survival key for a vine / vertical hanging strand block.
     *
     * <p>Under {@link Stream1LodConfig.VineRetractionMode#V1_ANCHOR_RETRACT} (default), blocks
     * retract monotonically from bottom tip ({@code k = N - 1}) upward toward the top anchor
     * ({@code k = 0}): {@code d_k = D_chain * (1.0 - 0.6 * k / N)}.
     *
     * @param rankFromTop zero-based distance below top anchor ({@code 0} = top anchor)
     * @param strandLength total vertical strand length {@code N >= 1}
     * @param dChainMeters base strand survival distance {@code D_chain}
     * @param mode V1 anchor-retract (default) or V2 whole-strand
     */
    public static int computeVineSurvivalKey(
            int rankFromTop,
            int strandLength,
            float dChainMeters,
            Stream1LodConfig.VineRetractionMode mode) {
        if (mode == null || mode == Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING) {
            return BskSurvivalCodec.KEY_ALWAYS_KEEP;
        }
        float base = Math.max(4.0f, dChainMeters);
        if (mode == Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND) {
            return BskSurvivalCodec.encodeMeters(base);
        }
        int n = Math.max(1, strandLength);
        int k = Math.clamp(rankFromTop, 0, n);
        float factor = 1.0f - (0.6f * k) / (float) n;
        return BskSurvivalCodec.encodeMeters(base * Math.max(0.25f, factor));
    }

    /**
     * Evaluates V1 vine survival on horizontal distance {@code d_xz} with a shared column XZ hash
     * {@code columnHash01 in [0, 1]} matching {@code quad_setup_general.slang}'s smooth fade
     * window.
     */
    public static boolean survivesVineAtHorizontalDist(
            float dXzEff, int survivalKey, float rLiveBlocks, float columnHash01) {
        if (survivalKey >= BskSurvivalCodec.KEY_ALWAYS_KEEP) {
            return true;
        }
        if (survivalKey <= BskSurvivalCodec.KEY_CULLED) {
            return false;
        }
        float dBase = BskSurvivalCodec.decodeMeters(survivalKey);
        float dMax = Math.min(dBase, 0.85f * Math.max(1.0f, rLiveBlocks));
        float fadeStart = 0.65f * dMax;
        float h = Math.clamp(columnHash01, 0.0f, 1.0f);
        float threshold = fadeStart + (dMax - fadeStart) * h;
        return dXzEff <= threshold;
    }

    /**
     * Computes progressive plane-rank {@code u8 dSurv} for cross flora ({@code 2 -> 1 -> 0}).
     *
     * @param planeRank zero-based plane rank within the cell ({@code 0} = primary, {@code >= 1} =
     *     secondary)
     * @param prominent {@code true} for tall/prominent flora bridging to {@code 1.0 * R_live}
     * @param config active {@link Stream1LodConfig}
     */
    public static int computeCrossPlaneSurvivalKey(
            int planeRank, boolean prominent, Stream1LodConfig config) {
        Stream1LodConfig cfg = config != null ? config : Stream1LodConfig.DEFAULTS;
        if (planeRank <= 0) {
            return prominent
                    ? BskSurvivalCodec.KEY_PROMINENT_BRIDGE
                    : BskSurvivalCodec.encodeMeters(
                            Math.max(cfg.crossSecondaryMeters() * 1.6f, 72.0f));
        }
        return BskSurvivalCodec.encodeMeters(cfg.crossSecondaryMeters());
    }

    /**
     * Computes progressive plane-rank {@code u8 dSurv} for 4-plane crops ({@code 4 -> 2 -> 0}):
     * planes {@code 0..1} survive to {@code cropPrimaryMeters}, planes {@code 2..3} thin at {@code
     * cropSecondaryMeters}.
     */
    public static int computeCropPlaneSurvivalKey(int planeRank, Stream1LodConfig config) {
        Stream1LodConfig cfg = config != null ? config : Stream1LodConfig.DEFAULTS;
        return planeRank < 2
                ? BskSurvivalCodec.encodeMeters(cfg.cropPrimaryMeters())
                : BskSurvivalCodec.encodeMeters(cfg.cropSecondaryMeters());
    }

    /**
     * Computes progressive plane-rank {@code u8 dSurv} for 5-plane fire ({@code 5 -> 2}): core
     * planes {@code 0..1} remain always-keep, outer flicker planes {@code 2..4} thin at {@code
     * fireOuterMeters}.
     */
    public static int computeFirePlaneSurvivalKey(int planeRank, Stream1LodConfig config) {
        Stream1LodConfig cfg = config != null ? config : Stream1LodConfig.DEFAULTS;
        return planeRank < 2
                ? BskSurvivalCodec.KEY_ALWAYS_KEEP
                : BskSurvivalCodec.encodeMeters(cfg.fireOuterMeters());
    }

    /**
     * Determines cell-level emissive lifetime pairing decoupled strictly from {@code !q.shade},
     * {@code ALPHA_CUTOFF_0_1}, and per-quad {@code light_emission} on low-emission flora: only
     * true light-source blocks ({@code stateLightEmission >= 4} or explicit {@code
     * cellEmissiveProtect}, e.g., lanterns, torches, fire, campfires) protect every quad in the
     * cell, while low-emission {@code cross_emissive} plants ({@code firefly_bush} light=2, {@code
     * open_eyeblossom} light=0) enter normal grass {@code CROSS} LOD with coplanar plane pairing.
     */
    public static boolean resolveCellEmissivePaired(
            boolean cellEmissiveProtect, int stateLightEmission, Stream1InputQuadBuffer cellBuf) {
        return cellEmissiveProtect
                || stateLightEmission >= TopologicalQuadClassifier.EMISSIVE_PROTECT_MIN_LIGHT;
    }

    /**
     * Assigns deterministic progressive plane ranks ({@code 0..N-1}) for {@code cellBuf} by
     * grouping opposite double-sided faces sharing the same spatial plane so front/back faces of a
     * plane thin together instead of flickering one-sided.
     */
    public static void assignPlaneRanks(Stream1InputQuadBuffer buf, int[] outPlaneRanks) {
        int n = buf != null ? buf.size() : 0;
        if (n <= 0 || outPlaneRanks == null) {
            return;
        }
        int distinctPlanes = 0;
        for (int i = 0; i < n; i++) {
            float euX = buf.p1x(i) - buf.p0x(i);
            float euY = buf.p1y(i) - buf.p0y(i);
            float euZ = buf.p1z(i) - buf.p0z(i);
            float evX = buf.p3x(i) - buf.p0x(i);
            float evY = buf.p3y(i) - buf.p0y(i);
            float evZ = buf.p3z(i) - buf.p0z(i);
            float nx = euY * evZ - euZ * evY;
            float ny = euZ * evX - euX * evZ;
            float nz = euX * evY - euY * evX;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 1e-5f) {
                float inv = 1.0f / len;
                nx *= inv;
                ny *= inv;
                nz *= inv;
            }
            float cx = buf.p0x(i) + 0.5f * (euX + evX);
            float cy = buf.p0y(i) + 0.5f * (euY + evY);
            float cz = buf.p0z(i) + 0.5f * (euZ + evZ);

            int matchedRank = -1;
            for (int j = 0; j < i; j++) {
                float jeuX = buf.p1x(j) - buf.p0x(j);
                float jeuY = buf.p1y(j) - buf.p0y(j);
                float jeuZ = buf.p1z(j) - buf.p0z(j);
                float jevX = buf.p3x(j) - buf.p0x(j);
                float jevY = buf.p3y(j) - buf.p0y(j);
                float jevZ = buf.p3z(j) - buf.p0z(j);
                float jnx = jeuY * jevZ - jeuZ * jevY;
                float jny = jeuZ * jevX - jeuX * jevZ;
                float jnz = jeuX * jevY - jeuY * jevX;
                float jlen = (float) Math.sqrt(jnx * jnx + jny * jny + jnz * jnz);
                if (jlen > 1e-5f) {
                    float jinv = 1.0f / jlen;
                    jnx *= jinv;
                    jny *= jinv;
                    jnz *= jinv;
                }
                float jcx = buf.p0x(j) + 0.5f * (jeuX + jevX);
                float jcy = buf.p0y(j) + 0.5f * (jeuY + jevY);
                float jcz = buf.p0z(j) + 0.5f * (jeuZ + jevZ);
                float dot = Math.abs(nx * jnx + ny * jny + nz * jnz);
                float distSq =
                        (cx - jcx) * (cx - jcx) + (cy - jcy) * (cy - jcy) + (cz - jcz) * (cz - jcz);
                if (dot > 0.96f && distSq < 0.01f) {
                    matchedRank = outPlaneRanks[j];
                    break;
                }
            }
            outPlaneRanks[i] = matchedRank >= 0 ? matchedRank : distinctPlanes++;
        }
    }

    /**
     * Returns {@code true} if a cardinal face at {@code (x, y, z)} crosses into an unloaded
     * neighbor chunk.
     */
    public static boolean isBorderFacingUnloadedNeighbor(
            QuadDirection dir, int x, int y, int z, int residentNeighborMask) {
        if ((residentNeighborMask & 0x3F) == 0x3F || dir == null) {
            return false;
        }
        int nx = x + dir.normalX();
        int ny = y + dir.normalY();
        int nz = z + dir.normalZ();
        boolean crossesBorder = nx < 0 || nx > 15 || ny < 0 || ny > 15 || nz < 0 || nz > 15;
        return crossesBorder && ((residentNeighborMask & (1 << dir.dir())) == 0);
    }

    /**
     * Resolves an axial cardinal direction from explicit {@code cardinalHint} or, when omitted
     * ({@code null}, e.g. non-cullface 3D resource-pack models), directly from the quad's geometric
     * outward normal {@code (p1 - p0) x (p3 - p0)}.
     */
    public static QuadDirection resolveGeometricAxialDirection(
            QuadDirection cardinalHint,
            float p0x,
            float p0y,
            float p0z,
            float p1x,
            float p1y,
            float p1z,
            float p3x,
            float p3y,
            float p3z) {
        if (cardinalHint != null) {
            return cardinalHint;
        }
        float euX = p1x - p0x, euY = p1y - p0y, euZ = p1z - p0z;
        float evX = p3x - p0x, evY = p3y - p0y, evZ = p3z - p0z;
        float nx = euY * evZ - euZ * evY;
        float ny = euZ * evX - euX * evZ;
        float nz = euX * evY - euY * evX;
        float lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq <= 1e-10f) {
            return null;
        }
        float thresh = 0.98f * lenSq;
        if (nx * nx > thresh) {
            return nx > 0.0f ? QuadDirection.EAST : QuadDirection.WEST;
        }
        if (ny * ny > thresh) {
            return ny > 0.0f ? QuadDirection.UP : QuadDirection.DOWN;
        }
        if (nz * nz > thresh) {
            return nz > 0.0f ? QuadDirection.SOUTH : QuadDirection.NORTH;
        }
        return null;
    }

    /**
     * Classifies a volumetric canopy quad purely from its 4 local vertices relative to {@code
     * (cellX, cellY, cellZ)} and its {@code axialDir} ({@code 0 B} allocation).
     */
    public static CanopyQuadKind classifyCanopyQuadKind(
            int cellX,
            int cellY,
            int cellZ,
            float p0x,
            float p0y,
            float p0z,
            float p1x,
            float p1y,
            float p1z,
            float p3x,
            float p3y,
            float p3z,
            QuadDirection axialDir) {
        if (axialDir == null) {
            return CanopyQuadKind.TILTED_OR_INTERIOR_CARD;
        }
        float x0 = p0x - cellX, y0 = p0y - cellY, z0 = p0z - cellZ;
        float x1 = p1x - cellX, y1 = p1y - cellY, z1 = p1z - cellZ;
        float x3 = p3x - cellX, y3 = p3y - cellY, z3 = p3z - cellZ;
        float x2 = x1 + x3 - x0, y2 = y1 + y3 - y0, z2 = z1 + z3 - z0;

        float faceCoord =
                switch (axialDir) {
                    case EAST, WEST -> 0.25f * (x0 + x1 + x2 + x3);
                    case UP, DOWN -> 0.25f * (y0 + y1 + y2 + y3);
                    case SOUTH, NORTH -> 0.25f * (z0 + z1 + z2 + z3);
                };
        boolean positiveFace =
                axialDir == QuadDirection.EAST
                        || axialDir == QuadDirection.UP
                        || axialDir == QuadDirection.SOUTH;
        boolean nearOuterFace =
                positiveFace
                        ? (faceCoord >= OUTER_FACE_MIN_POS)
                        : (faceCoord <= OUTER_FACE_MAX_NEG);
        if (!nearOuterFace) {
            return CanopyQuadKind.TILTED_OR_INTERIOR_CARD;
        }
        boolean inCell =
                inRange(x0, IN_CELL_TOLERANCE)
                        && inRange(x1, IN_CELL_TOLERANCE)
                        && inRange(x2, IN_CELL_TOLERANCE)
                        && inRange(x3, IN_CELL_TOLERANCE)
                        && inRange(y0, IN_CELL_TOLERANCE)
                        && inRange(y1, IN_CELL_TOLERANCE)
                        && inRange(y2, IN_CELL_TOLERANCE)
                        && inRange(y3, IN_CELL_TOLERANCE)
                        && inRange(z0, IN_CELL_TOLERANCE)
                        && inRange(z1, IN_CELL_TOLERANCE)
                        && inRange(z2, IN_CELL_TOLERANCE)
                        && inRange(z3, IN_CELL_TOLERANCE);
        if (inCell) {
            return CanopyQuadKind.IN_CELL_CUBE_FACE;
        }
        boolean inAxialShellBox =
                inRange(x0, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(x1, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(x2, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(x3, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(y0, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(y1, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(y2, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(y3, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(z0, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(z1, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(z2, AXIAL_SHELL_OVERHANG_TOLERANCE)
                        && inRange(z3, AXIAL_SHELL_OVERHANG_TOLERANCE);
        return inAxialShellBox
                ? CanopyQuadKind.PROTRUDING_AXIAL_CARD
                : CanopyQuadKind.TILTED_OR_INTERIOR_CARD;
    }

    /**
     * Returns {@code true} if {@code kind} is one of the 6 axial canopy shell box faces (flush
     * vanilla cube face, inset face, or slight-overhang {@code [-0.20..1.20]^3} bushy side wall)
     * that must participate symmetrically across X/Y/Z in the 4-shell inside-out hierarchy.
     */
    public static boolean isAxialCanopyShellFace(CanopyQuadKind kind) {
        return kind == CanopyQuadKind.IN_CELL_CUBE_FACE
                || kind == CanopyQuadKind.PROTRUDING_AXIAL_CARD;
    }

    private static boolean inRange(float v, float tol) {
        return v >= -tol && v <= (1.0f + tol);
    }

    /**
     * Returns {@code true} when a translucent quad should set Way-A {@code packedMeta[15]}
     * solid-alpha skip.
     */
    public static boolean isWayASolidAlphaTranslucent(
            int renderLayer, int alphaCutoffMode, boolean hasNoZeroAlpha) {
        return renderLayer == GeneralQuadLayout.LAYER_TRANSLUCENT
                && alphaCutoffMode == GeneralQuadLayout.ALPHA_CUTOFF_NONE
                && hasNoZeroAlpha;
    }
}
