package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.Oct16NormalCodec;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

/**
 * Canonical {@code 16 B} ({@code 4 × uint32}) {@code LOD 1..2} Stream-1 macro proxy card (Track
 * {@code U3} {@code FR-2b}):
 *
 * <ul>
 *   <li>{@code w0}: {@code ox9[8:0] | oy9[17:9] | oz9[26:18]} ({@code 0.25 m} grid, {@code
 *       0..127.75 m}) {@code | orient3[29:27]} ({@code 0..5} cardinal, {@code 6..7} diagonal
 *       axis-span) {@code | biasMode2[31:30]}.
 *   <li>{@code w1}: {@code (spanU-1)[7:0] | (spanV-1)[15:8]} ({@code <= 64 m}) {@code |
 *       regionMatIdx12[27:16]} {@code | layer2[29:28] | dbl1[30] | noDirShade1[31]}.
 *   <li>{@code w2}: {@code tintRgb24[23:0]} (direct to {@code GeneralQuad.packedColor.rgb}) {@code
 *       | dSurv8[31:24]}.
 *   <li>{@code w3}: {@code light8[7:0]} ({@code sky4|blk4}) {@code | uvTemplate4[11:8] |
 *       tilePitchLog2U[13:12]} {@code | tilePitchLog2V[15:14] | prio2[17:16] | depthBias2[19:18] |
 *       emit1[20] | lattice1[21] | alphaMode2[23:22] | rsv8[31:24]}.
 * </ul>
 *
 * <p>Stores zero atlas UVs on disk, supports exact integer {@code 2×2×2} coplanar span stitching,
 * and expands directly into {@code 80 B} {@link GeneralQuadLayout} structs with {@code 0 B} Java
 * heap.
 */
public final class MacroCard16 {

    /** Byte size of one canonical {@code MacroCard16} record ({@code 4 × 4 B = 16 B}). */
    public static final int BYTE_SIZE = 16;

    /** Number of {@code int} words per {@code MacroCard16}. */
    public static final int INT_STRIDE = 4;

    /** Quantization scale: {@code 4} integer units per meter ({@code 0.25 m} step). */
    public static final int UNITS_PER_METER = 4;

    /** Quarter-meter scalar ({@code 0.25f}). */
    public static final float QUARTER_METER = 0.25f;

    /** Maximum origin coordinate in {@code 0.25 m} units ({@code 511 = 127.75 m}). */
    public static final int MAX_ORIGIN_Q = 511;

    /** Maximum span length in {@code 0.25 m} units ({@code 256 = 64.0 m}). */
    public static final int MAX_SPAN_Q = 256;

    /** Diagonal X+Z cutout orientation A ({@code +X,+Z}, stores axis-aligned span units). */
    public static final int ORIENT_DIAGONAL_A = 6;

    /** Diagonal X-Z cutout orientation B ({@code +X,-Z}, stores axis-aligned span units). */
    public static final int ORIENT_DIAGONAL_B = 7;

    /** {@code biasMode2}: no geometric offset. */
    public static final int BIAS_NONE = 0;

    /** {@code biasMode2}: {@code +1/16 m} hull outset along face normal (vines, glass shells). */
    public static final int BIAS_HULL_OUTSET = 1;

    /**
     * {@code biasMode2}: {@code +0.01 m} vertical lift above resolved Stream-0 hull
     * (crops/flowers).
     */
    public static final int BIAS_CROP_LIFT = 2;

    /** {@code biasMode2}: {@code -1/16 m} inset along face normal. */
    public static final int BIAS_INSET = 3;

    /** Priority {@code P0}: clear/stained glass, panes, ice, portals. */
    public static final int PRIO_P0_GLASS_PORTAL = 0;

    /** Priority {@code P1}: fences, iron bars, chains, grates, mangrove roots, scaffolding. */
    public static final int PRIO_P1_FENCE_GRATE = 1;

    /** Priority {@code P2}: bamboo, sugarcane, hanging vines. */
    public static final int PRIO_P2_BAMBOO_VINE = 2;

    /** Priority {@code P3}: crops/wheat, flowers, tall grass staggered ribbons. */
    public static final int PRIO_P3_CROP_FLORA = 3;

    /**
     * Default {@code 1440p} {@code FOV=70} vertical focal length ({@code 0.5 * 1440 * 1.428148 ≈
     * 1028.27 px}).
     */
    public static final float DEFAULT_FOCAL_LENGTH_Y_1440P = 1028.2666f;

    /** {@code +1/16 m} hull outset distance in meters. */
    public static final float HULL_OUTSET_METERS = 1.0f / 16.0f;

    /** {@code +0.01 m} crop ribbon lift above resolved {@code MacroCellGridSoa} surface. */
    public static final float CROP_LIFT_METERS = 0.01f;

    /** MaterialKey suffix for {@code K3a} reload-baked {@code 1.0 m} wooden fence cutout panels. */
    public static final String FENCE_LOD1_SUFFIX = "#fence_lod1";

    private static final int DIAG_A_OCT16_SHIFTED =
            Oct16NormalCodec.encodeOct16(0.7071f, 0.0f, -0.7071f) << 16;
    private static final int DIAG_B_OCT16_SHIFTED =
            Oct16NormalCodec.encodeOct16(0.7071f, 0.0f, 0.7071f) << 16;
    private static final float[] INV_POW2 = {1.0f, 0.5f, 0.25f, 0.125f};

    private MacroCard16() {}

    /** Packs {@code w0}: {@code ox9 | oy9 | oz9 | orient3 | biasMode2}. */
    public static int packW0(int oxQ, int oyQ, int ozQ, int orient3, int biasMode2) {
        return (Math.clamp(oxQ, 0, MAX_ORIGIN_Q) & 0x1FF)
                | ((Math.clamp(oyQ, 0, MAX_ORIGIN_Q) & 0x1FF) << 9)
                | ((Math.clamp(ozQ, 0, MAX_ORIGIN_Q) & 0x1FF) << 18)
                | ((orient3 & 0x7) << 27)
                | ((biasMode2 & 0x3) << 30);
    }

    /**
     * Packs {@code w1}: {@code (spanU-1)8 | (spanV-1)8 | regionMatIdx12 | layer2 | dbl1 |
     * noDirShade1}.
     */
    public static int packW1(
            int spanUQ,
            int spanVQ,
            int regionMatIdx12,
            int layer2,
            boolean doubleSided,
            boolean noDirShade) {
        int su = Math.clamp(spanUQ, 1, MAX_SPAN_Q) - 1;
        int sv = Math.clamp(spanVQ, 1, MAX_SPAN_Q) - 1;
        return (su & 0xFF)
                | ((sv & 0xFF) << 8)
                | ((regionMatIdx12 & 0xFFF) << 16)
                | ((layer2 & 0x3) << 28)
                | (doubleSided ? (1 << 30) : 0)
                | (noDirShade ? (1 << 31) : 0);
    }

    /** Packs {@code w2}: {@code tintRgb24 | dSurv8}. */
    public static int packW2(int tintRgb24, int dSurv8) {
        return (tintRgb24 & 0x00FFFFFF) | ((dSurv8 & 0xFF) << 24);
    }

    /**
     * Packs {@code w3}: {@code light8 | uvTemplate4 | tilePitchLog2U2 | tilePitchLog2V2 | prio2 |
     * depthBias2 | emit1 | lattice1 | alphaMode2}.
     */
    public static int packW3(
            int sky4,
            int blk4,
            int uvTemplate4,
            int tilePitchLog2U,
            int tilePitchLog2V,
            int prio2,
            int depthBias2,
            boolean emissive,
            boolean structuralLattice,
            int alphaMode2) {
        int light8 = ((sky4 & 0xF) << 4) | (blk4 & 0xF);
        return light8
                | ((uvTemplate4 & 0xF) << 8)
                | ((tilePitchLog2U & 0x3) << 12)
                | ((tilePitchLog2V & 0x3) << 14)
                | ((prio2 & 0x3) << 16)
                | ((depthBias2 & 0x3) << 18)
                | (emissive ? (1 << 20) : 0)
                | (structuralLattice ? (1 << 21) : 0)
                | ((alphaMode2 & 0x3) << 22);
    }

    public static int unpackOxQ(int w0) {
        return w0 & 0x1FF;
    }

    public static int unpackOyQ(int w0) {
        return (w0 >>> 9) & 0x1FF;
    }

    public static int unpackOzQ(int w0) {
        return (w0 >>> 18) & 0x1FF;
    }

    public static int unpackOrient3(int w0) {
        return (w0 >>> 27) & 0x7;
    }

    public static int unpackBiasMode2(int w0) {
        return (w0 >>> 30) & 0x3;
    }

    public static int unpackSpanUQ(int w1) {
        return (w1 & 0xFF) + 1;
    }

    public static int unpackSpanVQ(int w1) {
        return ((w1 >>> 8) & 0xFF) + 1;
    }

    public static int unpackRegionMatIdx12(int w1) {
        return (w1 >>> 16) & 0xFFF;
    }

    public static int unpackLayer2(int w1) {
        return (w1 >>> 28) & 0x3;
    }

    public static boolean unpackDoubleSided(int w1) {
        return (w1 & (1 << 30)) != 0;
    }

    public static boolean unpackNoDirShade(int w1) {
        return (w1 & (1 << 31)) != 0;
    }

    public static int unpackTintRgb24(int w2) {
        return w2 & 0x00FFFFFF;
    }

    public static int unpackDSurv8(int w2) {
        return (w2 >>> 24) & 0xFF;
    }

    public static int unpackLight8(int w3) {
        return w3 & 0xFF;
    }

    public static int unpackSky4(int w3) {
        return (w3 >>> 4) & 0xF;
    }

    public static int unpackBlk4(int w3) {
        return w3 & 0xF;
    }

    public static int unpackUvTemplate4(int w3) {
        return (w3 >>> 8) & 0xF;
    }

    public static int unpackTilePitchLog2U(int w3) {
        return (w3 >>> 12) & 0x3;
    }

    public static int unpackTilePitchLog2V(int w3) {
        return (w3 >>> 14) & 0x3;
    }

    public static int unpackPrio2(int w3) {
        return (w3 >>> 16) & 0x3;
    }

    public static int unpackDepthBias2(int w3) {
        return (w3 >>> 18) & 0x3;
    }

    public static boolean unpackEmissive(int w3) {
        return (w3 & (1 << 20)) != 0;
    }

    public static boolean unpackLattice(int w3) {
        return (w3 & (1 << 21)) != 0;
    }

    /**
     * Unpacks the full 16-bit in-memory runtime {@code materialId} ({@code w1[27:16] | (w3[27:24]
     * << 12)}).
     */
    public static int unpackRuntimeMatId16(int w1, int w3) {
        return unpackRegionMatIdx12(w1) | (((w3 >>> 24) & 0xF) << 12);
    }

    /**
     * Packs upper 4 bits of an in-memory 16-bit runtime {@code materialId} into {@code w3[27:24]}
     * ({@code rsv8}).
     */
    public static int packRuntimeMatHi4(int w3, int runtimeMatId) {
        return (w3 & 0xF0FF_FFFF) | (((runtimeMatId >>> 12) & 0xF) << 24);
    }

    /**
     * Clears in-memory runtime material high bits {@code w3[27:24]} before writing canonical {@code
     * .vclod} v5 bytes.
     */
    public static int clearRuntimeMatHi4(int w3) {
        return w3 & 0xF0FF_FFFF;
    }

    public static int unpackAlphaMode2(int w3) {
        return (w3 >>> 22) & 0x3;
    }

    /**
     * Encodes survival distance {@code dMaxMeters} into {@code dSurv8} via {@code exp2(code *
     * 0.0625)} ({@code 0 = always keep}).
     */
    public static int encodeSurvivalDistMeters(float dMaxMeters) {
        if (!Float.isFinite(dMaxMeters) || dMaxMeters <= 0.0f) {
            return 0;
        }
        double code = Math.log(Math.max(1.0, dMaxMeters)) / Math.log(2.0) * 16.0;
        return Math.clamp((int) Math.round(code), 1, 255);
    }

    /** Decodes {@code dSurv8} back to meters ({@code Float.POSITIVE_INFINITY} for {@code 0}). */
    public static float decodeSurvivalDistMeters(int dSurv8) {
        int c = dSurv8 & 0xFF;
        if (c == 0) {
            return Float.POSITIVE_INFINITY;
        }
        return (float) Math.pow(2.0, c * 0.0625);
    }

    /**
     * Unified anti-shimmer physics law ({@code FR-2b}): {@code d_max = f_y * H_card * clamp(0.72 *
     * opaqueRatio, 0.18, 0.38)}.
     *
     * <p>At {@code 1440p FOV 70} ({@code f_y ≈ 1028.3}) and {@code H_card = 1.0 m}: wooden fences
     * ({@code opaqueRatio ≈ 0.53}) yield {@code ~390 m} ({@code ~380–400 m}), while thin iron bars
     * / chains ({@code opaqueRatio ≈ 0.25..0.34}) yield {@code ~185–252 m}.
     */
    public static float computeFenceAntiShimmerDMax(
            float focalLengthY, float cardHeightMeters, float opaqueRatio) {
        float clampedFill = Math.clamp(0.72f * opaqueRatio, 0.18f, 0.38f);
        return Math.max(16.0f, focalLengthY * Math.max(0.25f, cardHeightMeters) * clampedFill);
    }

    /**
     * Performs exact integer coplanar span stitching on a flat {@code int[cardCount * 4]} card
     * array (used for greedy {@code LOD 1} emission and {@code 2×2×2} parent rollup without float
     * drift).
     *
     * @return stitched card count {@code <= cardCount} (written in-place into {@code cards4})
     */
    public static int stitchCoplanarCards(int[] cards4, int cardCount) {
        if (cards4 == null || cardCount <= 1) {
            return Math.max(0, cardCount);
        }
        boolean[] dead = new boolean[cardCount];
        boolean mergedAny;
        do {
            mergedAny = false;
            for (int i = 0; i < cardCount; i++) {
                if (dead[i]) {
                    continue;
                }
                int bi = i * INT_STRIDE;
                int w0a = cards4[bi],
                        w1a = cards4[bi + 1],
                        w2a = cards4[bi + 2],
                        w3a = cards4[bi + 3];
                int orient = unpackOrient3(w0a);
                if (orient >= ORIENT_DIAGONAL_A) {
                    continue;
                }
                for (int j = i + 1; j < cardCount; j++) {
                    if (dead[j]) {
                        continue;
                    }
                    int bj = j * INT_STRIDE;
                    if (tryMergeCoplanarPair(cards4, bi, bj, w0a, w1a, w2a, w3a, orient)) {
                        dead[j] = true;
                        w0a = cards4[bi];
                        w1a = cards4[bi + 1];
                        mergedAny = true;
                    }
                }
            }
        } while (mergedAny);

        int out = 0;
        for (int i = 0; i < cardCount; i++) {
            if (!dead[i]) {
                if (out != i) {
                    System.arraycopy(cards4, i * INT_STRIDE, cards4, out * INT_STRIDE, INT_STRIDE);
                }
                out++;
            }
        }
        return out;
    }

    private static boolean tryMergeCoplanarPair(
            int[] cards4, int bi, int bj, int w0a, int w1a, int w2a, int w3a, int orient) {
        int w0b = cards4[bj], w1b = cards4[bj + 1], w2b = cards4[bj + 2], w3b = cards4[bj + 3];
        if (w2a != w2b || w3a != w3b) {
            return false;
        }
        if (unpackOrient3(w0b) != orient || unpackBiasMode2(w0a) != unpackBiasMode2(w0b)) {
            return false;
        }
        if ((w1a & 0xFFFF0000) != (w1b & 0xFFFF0000)) {
            return false;
        }
        int ax = unpackOxQ(w0a), ay = unpackOyQ(w0a), az = unpackOzQ(w0a);
        int bx = unpackOxQ(w0b), by = unpackOyQ(w0b), bz = unpackOzQ(w0b);
        int au = unpackSpanUQ(w1a), av = unpackSpanVQ(w1a);
        int bu = unpackSpanUQ(w1b), bv = unpackSpanVQ(w1b);

        int planeA = planeCoord(orient, ax, ay, az);
        int planeB = planeCoord(orient, bx, by, bz);
        if (planeA != planeB) {
            return false;
        }
        int uA = uCoord(orient, ax, ay, az), vA = vCoord(orient, ax, ay, az);
        int uB = uCoord(orient, bx, by, bz), vB = vCoord(orient, bx, by, bz);

        int newU = uA, newV = vA, newSpanU = au, newSpanV = av;
        if (vA == vB && av == bv && (uA + au == uB || uB + bu == uA) && au + bu <= MAX_SPAN_Q) {
            newU = Math.min(uA, uB);
            newSpanU = au + bu;
        } else if (uA == uB
                && au == bu
                && (vA + av == vB || vB + bv == vA)
                && av + bv <= MAX_SPAN_Q) {
            newV = Math.min(vA, vB);
            newSpanV = av + bv;
        } else {
            return false;
        }
        int nx = coordXFromUv(orient, planeA, newU, newV);
        int ny = coordYFromUv(orient, planeA, newU, newV);
        int nz = coordZFromUv(orient, planeA, newU, newV);
        cards4[bi] = packW0(nx, ny, nz, orient, unpackBiasMode2(w0a));
        cards4[bi + 1] =
                packW1(
                        newSpanU,
                        newSpanV,
                        unpackRegionMatIdx12(w1a),
                        unpackLayer2(w1a),
                        unpackDoubleSided(w1a),
                        unpackNoDirShade(w1a));
        return true;
    }

    /**
     * Expands one {@code MacroCard16} ({@code 16 B}) directly into an {@code 80 B} {@code
     * GeneralQuad} inside {@code dst} (little-endian) with {@code 0 B} Java heap allocation.
     */
    public static void expandCardToGeneralQuadBuffer(
            int w0, int w1, int w2, int w3, int runtimeMatId, ByteBuffer dst) {
        expandCardToGeneralQuadBuffer(w0, w1, w2, w3, runtimeMatId, null, null, dst);
    }

    /**
     * Expands one {@code MacroCard16} ({@code 16 B}) directly into an {@code 80 B} {@code
     * GeneralQuad} resolving optional Tier-B atlas UV bounds via {@code uvLookup}, populating
     * {@code u8 × u8 tileSpan} in {@code bakedShadeOrAux}, {@code depthBias2} in {@code
     * auxFlags[27:24]}, and full-range {@code dSurv8} ({@code exp2(code * 0.0625)}, {@code 0 ->
     * 0xFF} always-keep) without {@code 512 m} truncation.
     */
    public static void expandCardToGeneralQuadBuffer(
            int w0,
            int w1,
            int w2,
            int w3,
            int runtimeMatId,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            float[] uvScratch4,
            ByteBuffer dst) {
        float u0 = 0.0f, v0 = 0.0f, u1 = 1.0f, v1 = 1.0f;
        if (uvLookup != null && runtimeMatId > 0) {
            float[] uv = uvScratch4 != null && uvScratch4.length >= 4 ? uvScratch4 : new float[4];
            if (uvLookup.resolveAtlasUv(runtimeMatId, uv)) {
                u0 = uv[0];
                v0 = uv[1];
                u1 = uv[2];
                v1 = uv[3];
            }
        }
        expandCardWithResolvedUv(w0, w1, w2, w3, runtimeMatId, u0, v0, u1, v1, dst);
    }

    private static void expandCardWithResolvedUv(
            int w0,
            int w1,
            int w2,
            int w3,
            int runtimeMatId,
            float u0,
            float v0,
            float u1,
            float v1,
            ByteBuffer dst) {
        int orient = unpackOrient3(w0);
        int biasMode = unpackBiasMode2(w0);
        float ox = unpackOxQ(w0) * QUARTER_METER;
        float oy = unpackOyQ(w0) * QUARTER_METER;
        float oz = unpackOzQ(w0) * QUARTER_METER;
        float spanU = unpackSpanUQ(w1) * QUARTER_METER;
        float spanV = unpackSpanVQ(w1) * QUARTER_METER;

        float ux, uy, uz, vx, vy, vz, nx, ny, nz;
        int normalDirHint;
        switch (orient) {
            case 0 -> { // EAST (+X): origin at +spanU along Z, edgeU=-Z, edgeV=+Y -> cross(u,v) =
                // +X
                oz += spanU;
                ux = 0f;
                uy = 0f;
                uz = -spanU;
                vx = 0f;
                vy = spanV;
                vz = 0f;
                nx = 1f;
                ny = 0f;
                nz = 0f;
                normalDirHint = QuadDirection.EAST.dir();
            }
            case 1 -> { // WEST (-X): edgeU=+Z, edgeV=+Y -> cross(u,v) = -X
                ux = 0f;
                uy = 0f;
                uz = spanU;
                vx = 0f;
                vy = spanV;
                vz = 0f;
                nx = -1f;
                ny = 0f;
                nz = 0f;
                normalDirHint = QuadDirection.WEST.dir();
            }
            case 2 -> { // UP (+Y): origin at +spanV along Z, edgeU=+X, edgeV=-Z -> cross(u,v) = +Y
                oz += spanV;
                ux = spanU;
                uy = 0f;
                uz = 0f;
                vx = 0f;
                vy = 0f;
                vz = -spanV;
                nx = 0f;
                ny = 1f;
                nz = 0f;
                normalDirHint = QuadDirection.UP.dir();
            }
            case 3 -> { // DOWN (-Y): edgeU=+X, edgeV=+Z -> cross(u,v) = -Y
                ux = spanU;
                uy = 0f;
                uz = 0f;
                vx = 0f;
                vy = 0f;
                vz = spanV;
                nx = 0f;
                ny = -1f;
                nz = 0f;
                normalDirHint = QuadDirection.DOWN.dir();
            }
            case 4 -> { // SOUTH (+Z): edgeU=+X, edgeV=+Y -> cross(u,v) = +Z
                ux = spanU;
                uy = 0f;
                uz = 0f;
                vx = 0f;
                vy = spanV;
                vz = 0f;
                nx = 0f;
                ny = 0f;
                nz = 1f;
                normalDirHint = QuadDirection.SOUTH.dir();
            }
            case 5 -> { // NORTH (-Z): origin at +spanU along X, edgeU=-X, edgeV=+Y -> cross(u,v) =
                // -Z
                ox += spanU;
                ux = -spanU;
                uy = 0f;
                uz = 0f;
                vx = 0f;
                vy = spanV;
                vz = 0f;
                nx = 0f;
                ny = 0f;
                nz = -1f;
                normalDirHint = QuadDirection.NORTH.dir();
            }
            case ORIENT_DIAGONAL_A -> { // Diagonal (+X,+Z) storing axis-aligned spanU
                ux = spanU;
                uy = 0f;
                uz = spanU;
                vx = 0f;
                vy = spanV;
                vz = 0f;
                nx = 0f;
                ny = 0f;
                nz = 0f;
                normalDirHint = GeneralQuadLayout.NORMAL_DIR_HINT_OCT16;
            }
            default -> { // ORIENT_DIAGONAL_B (+X,-Z)
                ux = spanU;
                uy = 0f;
                uz = -spanU;
                vx = 0f;
                vy = spanV;
                vz = 0f;
                nx = 0f;
                ny = 0f;
                nz = 0f;
                normalDirHint = GeneralQuadLayout.NORMAL_DIR_HINT_OCT16;
            }
        }

        if (biasMode == BIAS_HULL_OUTSET) {
            ox += nx * HULL_OUTSET_METERS;
            oy += ny * HULL_OUTSET_METERS;
            oz += nz * HULL_OUTSET_METERS;
        } else if (biasMode == BIAS_CROP_LIFT) {
            oy += CROP_LIFT_METERS;
        } else if (biasMode == BIAS_INSET) {
            ox -= nx * HULL_OUTSET_METERS;
            oy -= ny * HULL_OUTSET_METERS;
            oz -= nz * HULL_OUTSET_METERS;
        }

        int layer2 = unpackLayer2(w1);
        int alphaMode2 = unpackAlphaMode2(w3);
        int packedMeta =
                (layer2 & 0x3)
                        | ((alphaMode2 & 0x3) << 2)
                        | (unpackDoubleSided(w1) ? GeneralQuadLayout.META_DOUBLE_SIDED : 0)
                        | (unpackNoDirShade(w1) ? GeneralQuadLayout.META_DISABLE_DIR_SHADE : 0)
                        | ((normalDirHint & 0x7) << 8)
                        | (unpackLattice(w3) ? GeneralQuadLayout.META_STRUCTURAL_LATTICE : 0)
                        | (unpackEmissive(w3) ? GeneralQuadLayout.META_EMISSIVE_PROTECT : 0)
                        | ((runtimeMatId & 0xFFFF) << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);

        int rawSurv8 = unpackDSurv8(w2);
        int gpuSurvKey =
                rawSurv8 == 0 ? BskSurvivalCodec.KEY_ALWAYS_KEEP : Math.clamp(rawSurv8, 1, 254);
        int tint = unpackTintRgb24(w2);
        int r = (tint >>> 16) & 0xFF;
        int g = (tint >>> 8) & 0xFF;
        int b = tint & 0xFF;
        int packedColor = 0xFF000000 | (b << 16) | (g << 8) | r;
        if (layer2 != GeneralQuadLayout.LAYER_TRANSLUCENT) {
            packedColor = BskSurvivalCodec.packNonTranslucentColorWithKey(packedColor, gpuSurvKey);
        }

        int sky4 = unpackSky4(w3);
        int blk4 = unpackBlk4(w3);
        int packedLight = (blk4 & 0xF) | ((sky4 & 0xF) << 8);
        if (orient >= ORIENT_DIAGONAL_A) {
            packedLight |=
                    (orient == ORIENT_DIAGONAL_A ? DIAG_A_OCT16_SHIFTED : DIAG_B_OCT16_SHIFTED);
        } else if (layer2 == GeneralQuadLayout.LAYER_TRANSLUCENT) {
            packedLight =
                    BskSurvivalCodec.packCardinalTranslucentLightWithKey(packedLight, gpuSurvKey);
        }

        float uvOriginV = v1;
        float uvAxisVV = v0 - v1;
        int tileSpanU = Math.clamp(Math.round(spanU * INV_POW2[unpackTilePitchLog2U(w3)]), 1, 255);
        int tileSpanV = Math.clamp(Math.round(spanV * INV_POW2[unpackTilePitchLog2V(w3)]), 1, 255);
        int bakedShadeOrAux = (tileSpanU & 0xFF) | ((tileSpanV & 0xFF) << 8);
        int auxFlags = (unpackDepthBias2(w3) & 0xF) << 24;

        dst.putFloat(ox).putFloat(oy).putFloat(oz).putInt(packedMeta);
        dst.putFloat(ux).putFloat(uy).putFloat(uz).putInt(packedColor);
        dst.putFloat(vx).putFloat(vy).putFloat(vz).putInt(packedLight);
        dst.putFloat(u0).putFloat(uvOriginV).putFloat(u1 - u0).putFloat(0.0f);
        dst.putFloat(0.0f).putFloat(uvAxisVV).putInt(bakedShadeOrAux).putInt(auxFlags);
    }

    /**
     * Reads one 80-byte little-endian {@link GeneralQuadLayout.GeneralQuad} from {@code buf} at
     * {@code offset}.
     */
    public static GeneralQuadLayout.GeneralQuad readGeneralQuad(ByteBuffer buf, int offset) {
        return new GeneralQuadLayout.GeneralQuad(
                buf.getFloat(offset),
                buf.getFloat(offset + 4),
                buf.getFloat(offset + 8),
                buf.getInt(offset + 12),
                buf.getFloat(offset + 16),
                buf.getFloat(offset + 20),
                buf.getFloat(offset + 24),
                buf.getInt(offset + 28),
                buf.getFloat(offset + 32),
                buf.getFloat(offset + 36),
                buf.getFloat(offset + 40),
                buf.getInt(offset + 44),
                buf.getFloat(offset + 48),
                buf.getFloat(offset + 52),
                buf.getFloat(offset + 56),
                buf.getFloat(offset + 60),
                buf.getFloat(offset + 64),
                buf.getFloat(offset + 68),
                buf.getInt(offset + 72),
                buf.getInt(offset + 76));
    }

    /**
     * Expands a packed {@code MacroCard16} array into an immutable {@link Stream1QuadList} sorted
     * in BSK order.
     */
    public static Stream1QuadList expandToStream1QuadList(
            int[] cards4, int cardCount, IntUnaryOperator regionMatToRuntimeMat) {
        return expandToStream1QuadList(cards4, cardCount, regionMatToRuntimeMat, null);
    }

    /**
     * Expands a packed {@code MacroCard16} array into an immutable {@link Stream1QuadList} with
     * atlas UV resolution.
     */
    public static Stream1QuadList expandToStream1QuadList(
            int[] cards4,
            int cardCount,
            IntUnaryOperator regionMatToRuntimeMat,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        if (cards4 == null || cardCount <= 0) {
            return Stream1QuadList.EMPTY;
        }
        ByteBuffer tmp =
                ByteBuffer.allocate(GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        float[] uvScratch = new float[4];
        Stream1QuadList.Builder builder = Stream1QuadList.builder(cardCount);
        for (int i = 0; i < cardCount; i++) {
            int base = i * INT_STRIDE;
            int w0 = cards4[base],
                    w1 = cards4[base + 1],
                    w2 = cards4[base + 2],
                    w3 = cards4[base + 3];
            int regionMat = unpackRegionMatIdx12(w1);
            int runtimeMat =
                    regionMatToRuntimeMat != null
                            ? regionMatToRuntimeMat.applyAsInt(regionMat)
                            : regionMat;
            if (runtimeMat <= 0) {
                continue;
            }
            tmp.clear();
            expandCardToGeneralQuadBuffer(w0, w1, w2, w3, runtimeMat, uvLookup, uvScratch, tmp);
            builder.add(readGeneralQuad(tmp, 0));
        }
        BskSurvivalCodec.sortDescendingInPlace(builder.mutableQuads());
        return builder.build();
    }

    /**
     * Returns the BSK survival key {@code [1..255]} encoded in {@code MacroCard16 word2} ({@code 0
     * -> 0xFF}).
     */
    public static int gpuSurvKey(int w2) {
        int rawSurv8 = unpackDSurv8(w2);
        return rawSurv8 == 0 ? BskSurvivalCodec.KEY_ALWAYS_KEEP : Math.clamp(rawSurv8, 1, 254);
    }

    /**
     * Sorts packed {@code MacroCard16} tuples in-place by {@code (gpuSurvKey DESC, prio2 ASC)}
     * (guaranteeing {@code P0} sits strictly ahead of {@code 0xFF P1} fixtures in contiguous slice
     * {@code [0 .. p0Count)}) and returns {@code p0Count}.
     */
    public static int sortCardsBySurvivalAndPrio(int[] cards4, int cardCount) {
        if (cards4 == null || cardCount <= 0) {
            return 0;
        }
        int clamped = Math.min(cardCount, cards4.length / INT_STRIDE);
        DirectPackScratch sc = DIRECT_PACK_SCRATCH.get();
        sc.ensureCapacity(clamped);
        int[] ranks = sc.keys;
        int p0Count = 0;
        boolean alreadySorted = true;
        int prevRank = -1;
        int minRank = 1024;
        int maxRank = -1;
        for (int i = 0; i < clamped; i++) {
            int base = i * INT_STRIDE;
            int prio2 = unpackPrio2(cards4[base + 3]);
            int rank = ((255 - gpuSurvKey(cards4[base + 2])) << 2) | prio2;
            ranks[i] = rank;
            if (rank < prevRank) {
                alreadySorted = false;
            }
            if (rank < minRank) minRank = rank;
            if (rank > maxRank) maxRank = rank;
            prevRank = rank;
            if (prio2 == PRIO_P0_GLASS_PORTAL) {
                p0Count++;
            }
        }
        if (!alreadySorted && clamped > 1) {
            int[] counts = sc.counts;
            int[] offsets = sc.offsets;
            for (int i = 0; i < clamped; i++) {
                counts[ranks[i]]++;
            }
            int pos = 0;
            for (int r = minRank; r <= maxRank; r++) {
                offsets[r] = pos;
                pos += counts[r];
                counts[r] = 0;
            }
            int[] sorted = sc.sortedCardScratch(clamped * INT_STRIDE);
            for (int i = 0; i < clamped; i++) {
                int dstCard = offsets[ranks[i]]++;
                System.arraycopy(cards4, i * INT_STRIDE, sorted, dstCard * INT_STRIDE, INT_STRIDE);
            }
            System.arraycopy(sorted, 0, cards4, 0, clamped * INT_STRIDE);
        }
        return p0Count;
    }

    /** Counts leading {@code P0} glass/portal cards in a packed {@code MacroCard16[]} buffer. */
    public static int countP0Cards(int[] cards4) {
        if (cards4 == null || cards4.length < INT_STRIDE) {
            return 0;
        }
        int count = cards4.length / INT_STRIDE;
        int p0 = 0;
        for (int i = 0; i < count; i++) {
            if (unpackPrio2(cards4[i * INT_STRIDE + 3]) == PRIO_P0_GLASS_PORTAL) {
                p0++;
            }
        }
        return p0;
    }

    /**
     * Synthesizes Stream-0 {@code MAT_CLASS_GLASS} {@code QuadData} words from {@code P0} {@code
     * MacroCard16} proxies appended to {@code existingVoxelQuads} for emergency {@code >= 85%}
     * zero-sky-hole fallback.
     */
    public static int[] synthesizeStream0GlassQuadsFromP0Cards(
            int[] cards4, int lodLevel, int[] existingVoxelQuads) {
        int baseLen = existingVoxelQuads != null ? existingVoxelQuads.length : 0;
        if (cards4 == null || cards4.length < INT_STRIDE) {
            return existingVoxelQuads != null ? existingVoxelQuads : new int[0];
        }
        int clampedLod = Math.clamp(lodLevel, 0, 4);
        int cellMeters = 1 << clampedLod;
        int gridDim = Math.max(1, 16 / cellMeters);
        int cardCount = cards4.length / INT_STRIDE;
        int p0Count = 0;
        for (int i = 0; i < cardCount; i++) {
            if (unpackPrio2(cards4[i * INT_STRIDE + 3]) == PRIO_P0_GLASS_PORTAL) {
                p0Count++;
            }
        }
        if (p0Count == 0) {
            return existingVoxelQuads != null ? existingVoxelQuads : new int[0];
        }
        int[] out = new int[baseLen + p0Count * 2];
        if (baseLen > 0) {
            System.arraycopy(existingVoxelQuads, 0, out, 0, baseLen);
        }
        int cursor = baseLen;
        for (int i = 0; i < cardCount; i++) {
            int b = i * INT_STRIDE;
            int w3 = cards4[b + 3];
            if (unpackPrio2(w3) != PRIO_P0_GLASS_PORTAL) {
                continue;
            }
            int w0 = cards4[b], w1 = cards4[b + 1];
            int orient = unpackOrient3(w0);
            int dir = orient < 6 ? orient : 2;
            int runtimeMat = unpackRuntimeMatId16(w1, w3);
            if (runtimeMat <= 0) {
                runtimeMat = 1;
            }
            int cx =
                    Math.clamp(
                            Math.round((unpackOxQ(w0) * 0.25f) / cellMeters) - (dir == 0 ? 1 : 0),
                            0,
                            gridDim - 1);
            int cy =
                    Math.clamp(
                            Math.round((unpackOyQ(w0) * 0.25f) / cellMeters) - (dir == 2 ? 1 : 0),
                            0,
                            gridDim - 1);
            int cz =
                    Math.clamp(
                            Math.round((unpackOzQ(w0) * 0.25f) / cellMeters) - (dir == 4 ? 1 : 0),
                            0,
                            gridDim - 1);
            int cw = Math.clamp(Math.round((unpackSpanUQ(w1) * 0.25f) / cellMeters), 1, gridDim);
            int ch = Math.clamp(Math.round((unpackSpanVQ(w1) * 0.25f) / cellMeters), 1, gridDim);
            int light = ((unpackSky4(w3) & 0xF) << 4) | (unpackBlk4(w3) & 0xF);
            out[cursor++] = QuadData.packWord0Raw(cx, cy, cz, cw, ch, dir, light, false);
            out[cursor++] = QuadData.packWord1Raw(runtimeMat, false, false, 0, 3, 0);
        }
        return out;
    }

    /**
     * Pre-expanded BSK-sorted {@code 80 B} {@code GeneralQuad} bytes produced with zero {@code
     * GeneralQuad} records.
     */
    public record ExpandedGeneralBytes(
            byte[] generalQuads, int generalQuadCount, boolean hasTranslucent, int p0Count) {
        public ExpandedGeneralBytes(
                byte[] generalQuads, int generalQuadCount, boolean hasTranslucent) {
            this(generalQuads, generalQuadCount, hasTranslucent, 0);
        }

        public static final ExpandedGeneralBytes EMPTY =
                new ExpandedGeneralBytes(new byte[0], 0, false, 0);
    }

    private static final class DirectPackScratch {
        final int[] counts = new int[1024];
        final int[] offsets = new int[1024];
        final float[] uvScratch = new float[4];
        final int[] meta3 = new int[3];
        int[] cardIndices = new int[256];
        int[] keys = new int[256];
        int[] orderedIndices = new int[256];
        int[] sortedWords = new int[256 * INT_STRIDE];

        void ensureCapacity(int n) {
            if (cardIndices.length < n) {
                int cap = Math.max(n, cardIndices.length << 1);
                cardIndices = new int[cap];
                keys = new int[cap];
                orderedIndices = new int[cap];
            }
        }

        int[] sortedCardScratch(int neededInts) {
            if (sortedWords.length < neededInts) {
                sortedWords = new int[Math.max(neededInts, sortedWords.length << 1)];
            }
            return sortedWords;
        }
    }

    private static final ThreadLocal<DirectPackScratch> DIRECT_PACK_SCRATCH =
            ThreadLocal.withInitial(DirectPackScratch::new);

    /**
     * Expands packed {@code MacroCard16} records directly into BSK-sorted little-endian {@code 80
     * B} {@code GeneralQuad} bytes with zero intermediate {@link GeneralQuadLayout.GeneralQuad}
     * record allocations or {@link Stream1QuadList} copies.
     */
    public static ExpandedGeneralBytes expandToPackedGeneralBytes(
            int[] cards4, int cardCount, MacroVoxelDownsampler.MaterialUvLookup uvLookup) {
        int[] meta = DIRECT_PACK_SCRATCH.get().meta3;
        byte[][] outHolder = new byte[1][];
        ByteBuffer dst =
                expandToPackedGeneralBuffer(
                        cards4,
                        cardCount,
                        uvLookup,
                        byteLen -> {
                            byte[] arr = new byte[byteLen];
                            outHolder[0] = arr;
                            return ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN);
                        },
                        meta);
        if (dst == null || meta[0] == 0) {
            return ExpandedGeneralBytes.EMPTY;
        }
        return new ExpandedGeneralBytes(outHolder[0], meta[0], meta[2] != 0, meta[1]);
    }

    /**
     * Zero-allocation buffer variant expanding packed {@code MacroCard16} records into a
     * caller-provided little-endian {@link ByteBuffer} supplied by {@code
     * bufferProvider.apply(byteLen)}. Writes {@code outMeta3[0] = generalQuadCount}, {@code
     * outMeta3[1] = p0Count}, and {@code outMeta3[2] = hasTranslucent ? 1 : 0}; returns the flipped
     * buffer or {@code null} if empty.
     */
    public static ByteBuffer expandToPackedGeneralBuffer(
            int[] cards4,
            int cardCount,
            MacroVoxelDownsampler.MaterialUvLookup uvLookup,
            IntFunction<ByteBuffer> bufferProvider,
            int[] outMeta3) {
        outMeta3[0] = 0;
        outMeta3[1] = 0;
        outMeta3[2] = 0;
        if (cards4 == null || cardCount <= 0) {
            return null;
        }
        int clampedCount = Math.min(cardCount, cards4.length / INT_STRIDE);
        if (clampedCount <= 0) {
            return null;
        }
        DirectPackScratch sc = DIRECT_PACK_SCRATCH.get();
        sc.ensureCapacity(clampedCount);
        int[] validIdx = sc.cardIndices;
        int[] keys = sc.keys;
        int validCount = 0;
        boolean hasTranslucent = false;
        boolean alreadySorted = true;
        int prevRank = -1;
        int minRank = 1024;
        int maxRank = -1;
        int p0Count = 0;

        for (int i = 0; i < clampedCount; i++) {
            int base = i * INT_STRIDE;
            int w0 = cards4[base];
            int w1 = cards4[base + 1];
            int w2 = cards4[base + 2];
            int w3 = cards4[base + 3];
            int runtimeMat = unpackRuntimeMatId16(w1, w3);
            if (runtimeMat <= 0) {
                continue;
            }
            int layer2 = unpackLayer2(w1);
            if (layer2 == GeneralQuadLayout.LAYER_TRANSLUCENT) {
                hasTranslucent = true;
            }
            int orient = unpackOrient3(w0);
            int key =
                    (layer2 == GeneralQuadLayout.LAYER_TRANSLUCENT && orient >= ORIENT_DIAGONAL_A)
                            ? BskSurvivalCodec.KEY_ALWAYS_KEEP
                            : gpuSurvKey(w2);
            int prio2 = unpackPrio2(w3);
            if (prio2 == PRIO_P0_GLASS_PORTAL) {
                p0Count++;
            }
            int rank = ((255 - key) << 2) | prio2;
            validIdx[validCount] = i;
            keys[validCount] = rank;
            if (rank < prevRank) {
                alreadySorted = false;
            }
            if (rank < minRank) minRank = rank;
            if (rank > maxRank) maxRank = rank;
            prevRank = rank;
            validCount++;
        }
        if (validCount == 0) {
            return null;
        }
        int[] emitOrder = validIdx;
        if (!alreadySorted && validCount > 1) {
            if (validCount <= 32) {
                for (int i = 1; i < validCount; i++) {
                    int rk = keys[i];
                    int ci = validIdx[i];
                    int j = i - 1;
                    while (j >= 0 && keys[j] > rk) {
                        keys[j + 1] = keys[j];
                        validIdx[j + 1] = validIdx[j];
                        j--;
                    }
                    keys[j + 1] = rk;
                    validIdx[j + 1] = ci;
                }
            } else {
                int[] counts = sc.counts;
                int[] offsets = sc.offsets;
                for (int i = 0; i < validCount; i++) {
                    counts[keys[i]]++;
                }
                int pos = 0;
                for (int r = minRank; r <= maxRank; r++) {
                    offsets[r] = pos;
                    pos += counts[r];
                    counts[r] = 0;
                }
                int[] ordered = sc.orderedIndices;
                for (int i = 0; i < validCount; i++) {
                    ordered[offsets[keys[i]]++] = validIdx[i];
                }
                emitOrder = ordered;
            }
        }
        int byteLen = validCount * GeneralQuadLayout.BYTE_SIZE;
        ByteBuffer dst = bufferProvider.apply(byteLen);
        dst.position(0).limit(byteLen);
        float[] uvScratch = sc.uvScratch;
        int cachedMatId = -1;
        float cU0 = 0.0f, cV0 = 0.0f, cU1 = 1.0f, cV1 = 1.0f;
        for (int i = 0; i < validCount; i++) {
            int base = emitOrder[i] * INT_STRIDE;
            int w0 = cards4[base];
            int w1 = cards4[base + 1];
            int w2 = cards4[base + 2];
            int w3 = cards4[base + 3];
            int matId = unpackRuntimeMatId16(w1, w3);
            if (uvLookup != null && matId != cachedMatId) {
                cachedMatId = matId;
                if (uvLookup.resolveAtlasUv(matId, uvScratch)) {
                    cU0 = uvScratch[0];
                    cV0 = uvScratch[1];
                    cU1 = uvScratch[2];
                    cV1 = uvScratch[3];
                } else {
                    cU0 = 0.0f;
                    cV0 = 0.0f;
                    cU1 = 1.0f;
                    cV1 = 1.0f;
                }
            }
            expandCardWithResolvedUv(w0, w1, w2, w3, matId, cU0, cV0, cU1, cV1, dst);
        }
        dst.position(0).limit(byteLen);
        outMeta3[0] = validCount;
        outMeta3[1] = p0Count;
        outMeta3[2] = hasTranslucent ? 1 : 0;
        return dst;
    }

    /** Copies the active prefix {@code cardCount * 4} into a trimmed {@code int[]}. */
    public static int[] trimCopy(int[] cards4, int cardCount) {
        return cardCount <= 0 ? new int[0] : Arrays.copyOf(cards4, cardCount * INT_STRIDE);
    }

    /**
     * Interleaves 16-bit block X and Z coordinates into a 2D Morton Z-order index for stratified
     * sampling.
     */
    public static int encodeMortonXZ(int x, int z) {
        return part1By1(x & 0xFFFF) | (part1By1(z & 0xFFFF) << 1);
    }

    private static int part1By1(int n) {
        int x = n & 0xFFFF;
        x = (x | (x << 8)) & 0x00FF00FF;
        x = (x | (x << 4)) & 0x0F0F0F0F;
        x = (x | (x << 2)) & 0x33333333;
        x = (x | (x << 1)) & 0x55555555;
        return x;
    }

    /**
     * Selects up to {@code keepCount} {@link #PRIO_P3_CROP_FLORA} cards in stratified 2D Morton
     * Z-order, preserving long-range {@code evenPitch} ({@code >= 600 m}) cards ahead of
     * short-range {@code oddPitch} cards so heavy node trims never cause half-chunk baldness.
     */
    public static int selectStratifiedP3Cards(
            int[] srcCards4,
            int srcCardCount,
            int keepCount,
            int minDSurv8,
            int[] dstCards4,
            int dstCardOffset) {
        if (keepCount <= 0 || srcCards4 == null || srcCardCount <= 0) {
            return 0;
        }
        int evenThresh = encodeSurvivalDistMeters(580.0f);
        int[] evenIdx = new int[srcCardCount];
        int[] oddIdx = new int[srcCardCount];
        int evenCount = 0;
        int oddCount = 0;
        for (int i = 0; i < srcCardCount; i++) {
            int b = i * INT_STRIDE;
            if (unpackPrio2(srcCards4[b + 3]) != PRIO_P3_CROP_FLORA) {
                continue;
            }
            int dCode = gpuSurvKey(srcCards4[b + 2]);
            if (minDSurv8 > 0 && dCode > 0 && dCode < minDSurv8) {
                continue;
            }
            if (dCode == 0 || dCode >= evenThresh) {
                evenIdx[evenCount++] = i;
            } else {
                oddIdx[oddCount++] = i;
            }
        }
        sortIndicesByMortonXZ(srcCards4, evenIdx, evenCount);
        sortIndicesByMortonXZ(srcCards4, oddIdx, oddCount);
        int takeEven = Math.min(evenCount, keepCount);
        int written =
                copyStratifiedSample(
                        srcCards4, evenIdx, evenCount, takeEven, dstCards4, dstCardOffset);
        int rem = keepCount - written;
        if (rem > 0 && oddCount > 0) {
            int takeOdd = Math.min(oddCount, rem);
            written +=
                    copyStratifiedSample(
                            srcCards4,
                            oddIdx,
                            oddCount,
                            takeOdd,
                            dstCards4,
                            dstCardOffset + written);
        }
        return written;
    }

    /**
     * Filters {@code LOD 2} {@link #PRIO_P3_CROP_FLORA} cards at rollup/pack time: retains
     * non-{@code P3} cards untouched and either strips all {@code P3} cards ({@code !allowLod2P3})
     * or keeps stratified {@code evenPitch} ({@code >= 520 m && <= maxDSurvMeters}) cards capped at
     * {@code maxP3PerNode}.
     */
    public static int[] filterLod2P3Cards(
            int[] cards4, int maxP3PerNode, boolean allowLod2P3, float maxDSurvMeters) {
        if (cards4 == null || cards4.length < INT_STRIDE) {
            return new int[0];
        }
        int total = cards4.length / INT_STRIDE;
        int[] out = new int[total * INT_STRIDE];
        int outCount = 0;
        int p3MinCode = encodeSurvivalDistMeters(520.0f);
        int p3MaxCode = encodeSurvivalDistMeters(maxDSurvMeters);
        int[] p3Candidates = null;
        int p3CandCount = 0;
        for (int i = 0; i < total; i++) {
            int b = i * INT_STRIDE;
            int w3 = cards4[b + 3];
            if (unpackPrio2(w3) != PRIO_P3_CROP_FLORA) {
                System.arraycopy(cards4, b, out, outCount * INT_STRIDE, INT_STRIDE);
                outCount++;
            } else if (allowLod2P3 && maxP3PerNode > 0) {
                int dCode = gpuSurvKey(cards4[b + 2]);
                if (dCode >= p3MinCode && (p3MaxCode <= 0 || dCode <= p3MaxCode)) {
                    if (p3Candidates == null) {
                        p3Candidates = new int[(total - i) * INT_STRIDE];
                    }
                    System.arraycopy(cards4, b, p3Candidates, p3CandCount * INT_STRIDE, INT_STRIDE);
                    p3CandCount++;
                }
            }
        }
        if (allowLod2P3 && p3CandCount > 0 && maxP3PerNode > 0) {
            outCount +=
                    selectStratifiedP3Cards(
                            p3Candidates,
                            p3CandCount,
                            Math.min(maxP3PerNode, p3CandCount),
                            p3MinCode,
                            out,
                            outCount);
        }
        return trimCopy(out, outCount);
    }

    private static void sortIndicesByMortonXZ(int[] cards4, int[] idx, int count) {
        for (int i = 1; i < count; i++) {
            int keyIdx = idx[i];
            int keyMorton =
                    encodeMortonXZ(
                            unpackOxQ(cards4[keyIdx * INT_STRIDE]) >>> 3,
                            unpackOzQ(cards4[keyIdx * INT_STRIDE]) >>> 3);
            int j = i - 1;
            while (j >= 0) {
                int jIdx = idx[j];
                int jMorton =
                        encodeMortonXZ(
                                unpackOxQ(cards4[jIdx * INT_STRIDE]) >>> 3,
                                unpackOzQ(cards4[jIdx * INT_STRIDE]) >>> 3);
                if (jMorton <= keyMorton) {
                    break;
                }
                idx[j + 1] = jIdx;
                j--;
            }
            idx[j + 1] = keyIdx;
        }
    }

    private static int copyStratifiedSample(
            int[] srcCards4,
            int[] sortedIdx,
            int avail,
            int take,
            int[] dstCards4,
            int dstCardOffset) {
        if (take <= 0 || avail <= 0) {
            return 0;
        }
        int copied = 0;
        for (int k = 0; k < take; k++) {
            int pick = (take == avail) ? k : (int) (((long) k * avail) / take);
            int srcBase = sortedIdx[pick] * INT_STRIDE;
            System.arraycopy(
                    srcCards4,
                    srcBase,
                    dstCards4,
                    (dstCardOffset + copied) * INT_STRIDE,
                    INT_STRIDE);
            copied++;
        }
        return copied;
    }

    private static int planeCoord(int orient, int x, int y, int z) {
        return switch (orient) {
            case 0, 1 -> x;
            case 2, 3 -> y;
            default -> z;
        };
    }

    private static int uCoord(int orient, int x, int y, int z) {
        return switch (orient) {
            case 0, 1 -> z;
            default -> x;
        };
    }

    private static int vCoord(int orient, int x, int y, int z) {
        return switch (orient) {
            case 2, 3 -> z;
            default -> y;
        };
    }

    private static int coordXFromUv(int orient, int plane, int u, int v) {
        return (orient == 0 || orient == 1) ? plane : u;
    }

    private static int coordYFromUv(int orient, int plane, int u, int v) {
        return (orient == 2 || orient == 3) ? plane : v;
    }

    private static int coordZFromUv(int orient, int plane, int u, int v) {
        return switch (orient) {
            case 0, 1 -> u;
            case 2, 3 -> v;
            default -> plane;
        };
    }
}
