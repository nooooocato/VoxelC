package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.List;

/**
 * Binary Survival Key ({@code BSK-on-80B}) logarithmic {@code u8 dSurv} codec, quad field packer,
 * and zero-allocation {@code O(n + 256)} descending counting sorter ({@code [DEC-20261212-01]}).
 *
 * <p>Stores 255-level logarithmic survival keys at {@code +0 B} VRAM on existing {@code 80 B}
 * {@link GeneralQuadLayout.GeneralQuad}:
 *
 * <ul>
 *   <li>Non-translucent static quads ({@code OPAQUE}, {@code CUTOUT}): {@code packedColor[31:24]}
 *   <li>Cardinal translucent static quads ({@code TRANSLUCENT && dirHint < 6}): {@code
 *       packedLight[31:24]}
 *   <li>Non-cardinal translucent and dynamic Stream-2 quads: always {@link #KEY_ALWAYS_KEEP}
 *       ({@code 0xFF})
 * </ul>
 *
 * <p>Key mapping ({@code exp2(k * 9.0 / 254.0)}): {@code 0} = culled ({@code 0 m}), {@code 1..253}
 * = finite logarithmic survival distances ({@code ~1.025 m .. 499.6 m}), {@code 254} = prominent
 * {@code rank 0} flora bridge ({@code 1.0 * R_live}, {@code 512 m} cap), {@code 255} ({@code 0xFF})
 * = always-keep ({@code +inf}).
 */
public final class BskSurvivalCodec {

    /** Culled at 0 m (never emitted to GPU in production). */
    public static final int KEY_CULLED = 0;

    /** Smallest finite logarithmic survival key (~1.025 m). */
    public static final int KEY_MIN_FINITE = 1;

    /** Largest general finite survival key (~499.6 m). */
    public static final int KEY_MAX_FINITE = 253;

    /** Prominent {@code rank 0} flora bridge key extending up to {@code 1.0 * R_live}. */
    public static final int KEY_PROMINENT_BRIDGE = 254;

    /** Infinite / always-keep survival key ({@code 0xFF}). */
    public static final int KEY_ALWAYS_KEEP = 0xFF;

    /** Maximum finite distance representable by keys {@code 1..254} (blocks). */
    public static final float MAX_FINITE_METERS = 512.0f;

    /** Exponent range {@code log2(MAX_FINITE_METERS)} matching Slang {@code BSK_LOG2_SPAN}. */
    public static final float LOG2_SPAN = 9.0f;

    /**
     * Per-key log2 step ({@code 9.0 / 254.0}), identical to Slang {@code decodeBskSurvivalMeters}.
     */
    public static final float KEY_TO_LOG2_SCALE = LOG2_SPAN / 254.0f;

    private static final double INV_LOG2 = 1.0 / Math.log(2.0);
    private static final float LOG2_TO_KEY_SCALE = 254.0f / LOG2_SPAN;

    private static final class SortScratch {
        final int[] counts = new int[256];
        final int[] offsets = new int[256];
        int[] keys = new int[512];
        GeneralQuadLayout.GeneralQuad[] ordered = new GeneralQuadLayout.GeneralQuad[512];

        void ensureCapacity(int n) {
            if (keys.length < n) {
                int cap = Math.max(n, keys.length * 2);
                keys = new int[cap];
                ordered = new GeneralQuadLayout.GeneralQuad[cap];
            }
        }
    }

    private static final ThreadLocal<SortScratch> SORT_SCRATCH =
            ThreadLocal.withInitial(SortScratch::new);

    private BskSurvivalCodec() {}

    /**
     * Encodes a finite survival distance in meters into logarithmic {@code u8} key {@code
     * [0..254]}. Non-positive values return {@link #KEY_CULLED}; non-finite / {@code >=
     * Float.MAX_VALUE} values return {@link #KEY_ALWAYS_KEEP}.
     */
    public static int encodeMeters(float meters) {
        if (Float.isNaN(meters) || meters <= 0.0f) {
            return KEY_CULLED;
        }
        if (!Float.isFinite(meters)) {
            return KEY_ALWAYS_KEEP;
        }
        float clamped = Math.clamp(meters, 1.0f, MAX_FINITE_METERS);
        double log2 = Math.log(clamped) * INV_LOG2;
        int key = (int) Math.round(log2 * LOG2_TO_KEY_SCALE);
        return Math.clamp(key, KEY_MIN_FINITE, KEY_MAX_FINITE);
    }

    /**
     * Decodes a {@code u8} survival key into meters matching Slang {@code
     * decodeBskSurvivalMeters(uint)}.
     */
    public static float decodeMeters(int key) {
        int k = key & 0xFF;
        if (k == KEY_CULLED) {
            return 0.0f;
        }
        if (k >= KEY_ALWAYS_KEEP) {
            return Float.POSITIVE_INFINITY;
        }
        return (float) Math.pow(2.0, k * (double) KEY_TO_LOG2_SCALE);
    }

    /** Extracts the {@code u8 dSurv} survival key from a {@link GeneralQuadLayout.GeneralQuad}. */
    public static int unpackKey(GeneralQuadLayout.GeneralQuad q) {
        return unpackKey(q.packedMeta(), q.packedColor(), q.packedLight());
    }

    /** Extracts the {@code u8 dSurv} survival key from raw quad words. */
    public static int unpackKey(int packedMeta, int packedColor, int packedLight) {
        if (GeneralQuadLayout.isCameraRelative(packedMeta)) {
            return KEY_ALWAYS_KEEP;
        }
        int layer = GeneralQuadLayout.renderLayer(packedMeta);
        if (layer != GeneralQuadLayout.LAYER_TRANSLUCENT) {
            return (packedColor >>> 24) & 0xFF;
        }
        if (GeneralQuadLayout.normalDirHint(packedMeta) < GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            return (packedLight >>> 24) & 0xFF;
        }
        return KEY_ALWAYS_KEEP;
    }

    /** Packs {@code dSurv} into {@code packedColor[31:24]} for non-translucent static quads. */
    public static int packNonTranslucentColorWithKey(int packedColor, int dSurv) {
        return (packedColor & 0x00FFFFFF) | ((dSurv & 0xFF) << 24);
    }

    /**
     * Packs {@code dSurv} into {@code packedLight[31:24]} for cardinal translucent static quads.
     */
    public static int packCardinalTranslucentLightWithKey(int packedLight, int dSurv) {
        return (packedLight & 0x00FFFFFF) | ((dSurv & 0xFF) << 24);
    }

    /** Returns a copy of {@code q} with its layer-appropriate {@code u8 dSurv} field updated. */
    public static GeneralQuadLayout.GeneralQuad withKey(
            GeneralQuadLayout.GeneralQuad q, int dSurv) {
        int meta = q.packedMeta();
        if (GeneralQuadLayout.isCameraRelative(meta)) {
            return q;
        }
        int key = Math.clamp(dSurv, KEY_CULLED, KEY_ALWAYS_KEEP);
        int layer = GeneralQuadLayout.renderLayer(meta);
        if (layer != GeneralQuadLayout.LAYER_TRANSLUCENT) {
            int newColor = packNonTranslucentColorWithKey(q.packedColor(), key);
            if (newColor == q.packedColor()) {
                return q;
            }
            return new GeneralQuadLayout.GeneralQuad(
                    q.originX(),
                    q.originY(),
                    q.originZ(),
                    meta,
                    q.edgeUX(),
                    q.edgeUY(),
                    q.edgeUZ(),
                    newColor,
                    q.edgeVX(),
                    q.edgeVY(),
                    q.edgeVZ(),
                    q.packedLight(),
                    q.uvOriginU(),
                    q.uvOriginV(),
                    q.uvAxisUU(),
                    q.uvAxisUV(),
                    q.uvAxisVU(),
                    q.uvAxisVV(),
                    q.bakedShadeOrAux(),
                    q.auxFlags());
        }
        if (GeneralQuadLayout.normalDirHint(meta) < GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            int newLight = packCardinalTranslucentLightWithKey(q.packedLight(), key);
            if (newLight == q.packedLight()) {
                return q;
            }
            return new GeneralQuadLayout.GeneralQuad(
                    q.originX(),
                    q.originY(),
                    q.originZ(),
                    meta,
                    q.edgeUX(),
                    q.edgeUY(),
                    q.edgeUZ(),
                    q.packedColor(),
                    q.edgeVX(),
                    q.edgeVY(),
                    q.edgeVZ(),
                    newLight,
                    q.uvOriginU(),
                    q.uvOriginV(),
                    q.uvAxisUU(),
                    q.uvAxisUV(),
                    q.uvAxisVU(),
                    q.uvAxisVV(),
                    q.bakedShadeOrAux(),
                    q.auxFlags());
        }
        return q;
    }

    /**
     * Packs {@code SectionMeta.reserved.x}: {@code alwaysCount[15:0] | (maxFiniteKey[7:0] << 16)}.
     */
    public static int packSectionReservedX(int alwaysCount, int maxFiniteKey) {
        int clampedAlways = Math.clamp(alwaysCount, 0, 0xFFFF);
        int clampedMaxKey = Math.clamp(maxFiniteKey, 0, KEY_PROMINENT_BRIDGE);
        return clampedAlways | (clampedMaxKey << 16);
    }

    /** Unpacks {@code alwaysCount[15:0]} from {@code SectionMeta.reserved.x}. */
    public static int unpackAlwaysCount(int reservedX) {
        return reservedX & 0xFFFF;
    }

    /** Unpacks {@code maxFiniteKey[7:0]} from {@code SectionMeta.reserved.x}. */
    public static int unpackMaxFiniteKey(int reservedX) {
        return (reservedX >>> 16) & 0xFF;
    }

    /**
     * Stable {@code O(n + 256)} zero-allocation descending counting sort on {@code u8 dSurv}
     * ({@code 255} first, down to {@code 0}), returning packed {@code SectionMeta.reserved.x}
     * ({@code alwaysCount[15:0] | (maxFiniteKey[7:0] << 16)}), or {@code -1} if {@code n > 65535}.
     */
    public static int sortDescendingInPlacePacked(List<GeneralQuadLayout.GeneralQuad> quads) {
        int n = quads != null ? quads.size() : 0;
        if (n == 0) {
            return 0;
        }
        if (n == 1) {
            int k = unpackKey(quads.getFirst());
            int alwaysCount = (k == KEY_ALWAYS_KEEP) ? 1 : 0;
            int maxFinite = (k < KEY_ALWAYS_KEEP) ? k : 0;
            return packSectionReservedX(alwaysCount, maxFinite);
        }
        SortScratch sc = SORT_SCRATCH.get();
        sc.ensureCapacity(n);
        int[] counts = sc.counts;
        int[] offsets = sc.offsets;
        int[] keys = sc.keys;
        GeneralQuadLayout.GeneralQuad[] ordered = sc.ordered;
        for (int k = 0; k < 256; k++) {
            counts[k] = 0;
        }
        boolean alreadySorted = true;
        int prevKey = KEY_ALWAYS_KEEP;
        int maxFiniteKey = 0;
        for (int i = 0; i < n; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            int k = unpackKey(q);
            keys[i] = k;
            counts[k]++;
            if (k > prevKey) {
                alreadySorted = false;
            }
            prevKey = k;
            if (k < KEY_ALWAYS_KEEP && k > maxFiniteKey) {
                maxFiniteKey = k;
            }
        }
        int alwaysCount = counts[KEY_ALWAYS_KEEP];
        if (!alreadySorted) {
            int pos = 0;
            for (int k = 255; k >= 0; k--) {
                offsets[k] = pos;
                pos += counts[k];
            }
            for (int i = 0; i < n; i++) {
                int dst = offsets[keys[i]]++;
                ordered[dst] = quads.get(i);
            }
            for (int i = 0; i < n; i++) {
                quads.set(i, ordered[i]);
                ordered[i] = null;
            }
        }
        if (n > 0xFFFF) {
            return -1;
        }
        return packSectionReservedX(alwaysCount, maxFiniteKey);
    }

    /**
     * Stable {@code O(n + 256)} descending counting sort returning boxed {@link
     * SectionMetaLayout.Stream1Bounds}.
     */
    public static SectionMetaLayout.Stream1Bounds sortDescendingInPlace(
            List<GeneralQuadLayout.GeneralQuad> quads) {
        int packed = sortDescendingInPlacePacked(quads);
        return packed < 0
                ? SectionMetaLayout.Stream1Bounds.EMPTY
                : new SectionMetaLayout.Stream1Bounds(true, packed, 0);
    }

    /**
     * Verifies descending {@code u8 dSurv} monotonicity and computes {@code SectionMeta.reserved.x}
     * ({@code alwaysCount[15:0] | (maxFiniteKey[7:0] << 16)}).
     */
    public static SectionMetaLayout.Stream1Bounds computeBounds(
            List<GeneralQuadLayout.GeneralQuad> quads) {
        if (quads == null || quads.isEmpty()) {
            return new SectionMetaLayout.Stream1Bounds(true, 0, 0);
        }
        int n = quads.size();
        if (n > 0xFFFF) {
            return SectionMetaLayout.Stream1Bounds.EMPTY;
        }
        int prevKey = KEY_ALWAYS_KEEP;
        int alwaysCount = 0;
        int maxFiniteKey = 0;
        for (int i = 0; i < n; i++) {
            int k = unpackKey(quads.get(i));
            if (k > prevKey) {
                return SectionMetaLayout.Stream1Bounds.EMPTY;
            }
            prevKey = k;
            if (k == KEY_ALWAYS_KEEP) {
                alwaysCount++;
            } else if (k > maxFiniteKey) {
                maxFiniteKey = k;
            }
        }
        return new SectionMetaLayout.Stream1Bounds(
                true, packSectionReservedX(alwaysCount, maxFiniteKey), 0);
    }
}
