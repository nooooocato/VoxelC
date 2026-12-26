package dev.voxelc.adapter.dynamic;

import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.Oct16NormalCodec;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Pooled, zero-allocation 4-vertex accumulator converting Stream 2 dynamic quads into 80-byte
 * {@link GeneralQuadLayout.GeneralQuad} entries (Spec Sections 4.3 & 5.3).
 *
 * <p>Preserves all Spec 5.3 regressions:
 *
 * <ul>
 *   <li>Initializes and resets overlay coordinates to {@code NO_OVERLAY = (0, 10)} so un-reset
 *       consumers never emit hurt flash.
 *   <li>Computes the camera-relative geometric normal {@code normalize(edgeU x edgeV)} rather than
 *       trusting stale/view-rotated submitted normals.
 *   <li>Checks degenerate cross-product squared length {@code <= 1e-12} and invokes {@link
 *       DynamicQuadRingBuffer#rollbackLastQuad()} so 3-frame-old stale slot data never surfaces.
 *   <li>Writes {@code isCameraRelative=1}, {@code useSmoothLightGrid=0}, {@code normalDirHint=6}
 *       (oct16), and {@code depthBiasTier} in {@code overlayFlags[11:8]}.
 * </ul>
 */
public final class DynamicVertexConsumer {

    /** Vanilla {@code OverlayTexture.NO_OVERLAY} U coordinate ({@code 0}). */
    public static final int NO_OVERLAY_U = 0;

    /** Vanilla {@code OverlayTexture.NO_OVERLAY} V coordinate ({@code 10}). */
    public static final int NO_OVERLAY_V = 10;

    /** Vanilla hurt-flash overlay V row ({@code 3}). */
    public static final int HURT_OVERLAY_V = 3;

    /** Degenerate cross-product squared-length threshold (Spec 4.3). */
    public static final float DEGENERATE_CROSS_LEN_SQ = 1e-12f;

    private final DynamicQuadRingBuffer ringBuffer;
    private final Consumer<GeneralQuadLayout.GeneralQuad> onEmitListener;
    private final Runnable onRollbackListener;

    private final float[] px = new float[4];
    private final float[] py = new float[4];
    private final float[] pz = new float[4];
    private final float[] u = new float[4];
    private final float[] v = new float[4];
    private final int[] rgba = new int[4];
    private final int[] blockLight = new int[4];
    private final int[] skyLight = new int[4];

    private int vertexIndex;
    private int currentOverlayU = NO_OVERLAY_U;
    private int currentOverlayV = NO_OVERLAY_V;

    private int renderLayer = GeneralQuadLayout.LAYER_OPAQUE;
    private int alphaCutoffMode = GeneralQuadLayout.ALPHA_CUTOFF_NONE;
    private boolean doubleSided;
    private boolean disableDirShade;
    private int textureSlot;
    private int depthBiasTier;
    private int extraOverlayFlags;

    /**
     * Creates a pooled vertex consumer backed by {@code ringBuffer}.
     *
     * @param ringBuffer target Stream 2 dynamic quad ring buffer
     */
    public DynamicVertexConsumer(DynamicQuadRingBuffer ringBuffer) {
        this(ringBuffer, null, null);
    }

    /**
     * Creates a pooled vertex consumer with optional emit/rollback observers (useful for tests).
     *
     * @param ringBuffer target Stream 2 dynamic quad ring buffer
     * @param onEmitListener optional observer invoked on each surviving quad
     * @param onRollbackListener optional observer invoked when a degenerate quad is rolled back
     */
    public DynamicVertexConsumer(
            DynamicQuadRingBuffer ringBuffer,
            Consumer<GeneralQuadLayout.GeneralQuad> onEmitListener,
            Runnable onRollbackListener) {
        this.ringBuffer = Objects.requireNonNull(ringBuffer, "ringBuffer");
        this.onEmitListener = onEmitListener;
        this.onRollbackListener = onRollbackListener;
        resetForPool();
    }

    /** Resets pooled state for reuse, restoring {@code NO_OVERLAY = (0, 10)}. */
    public void resetForPool() {
        vertexIndex = 0;
        currentOverlayU = NO_OVERLAY_U;
        currentOverlayV = NO_OVERLAY_V;
        renderLayer = GeneralQuadLayout.LAYER_OPAQUE;
        alphaCutoffMode = GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        doubleSided = false;
        disableDirShade = false;
        textureSlot = 0;
        depthBiasTier = 0;
        extraOverlayFlags = 0;
    }

    /**
     * Configures per-batch render state before streaming vertices.
     *
     * @param renderLayer {@code 0=OPAQUE, 1=CUTOUT, 2=TRANSLUCENT}
     * @param alphaCutoffMode {@code 0..3}
     * @param doubleSided double-sided flag
     * @param disableDirShade disable directional shading flag
     * @param textureSlot bindless texture slot ({@code 0 = uBlockAtlas})
     * @param depthBiasTier depth bias tier in {@code [0, 15]}
     * @param extraOverlayFlags additional overlay flag bits (e.g. {@code OVERLAY_ENCHANT_GLINT})
     * @return {@code this}
     */
    public DynamicVertexConsumer configureBatch(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean disableDirShade,
            int textureSlot,
            int depthBiasTier,
            int extraOverlayFlags) {
        if (textureSlot < 0 || textureSlot >= BindlessTextureRegistry.MAX_SLOTS) {
            throw new IllegalArgumentException(
                    "textureSlot must be in [0, "
                            + (BindlessTextureRegistry.MAX_SLOTS - 1)
                            + "], got "
                            + textureSlot);
        }
        this.renderLayer = renderLayer;
        this.alphaCutoffMode = alphaCutoffMode;
        this.doubleSided = doubleSided;
        this.disableDirShade = disableDirShade;
        this.textureSlot = textureSlot;
        this.depthBiasTier = Math.clamp(depthBiasTier, 0, 15);
        this.extraOverlayFlags = extraOverlayFlags & 0xF;
        this.vertexIndex = 0;
        this.currentOverlayU = NO_OVERLAY_U;
        this.currentOverlayV = NO_OVERLAY_V;
        return this;
    }

    /**
     * Appends one camera-relative vertex. After every 4th vertex, emits one 80B {@code GeneralQuad}
     * (or rolls back if the geometric cross product is degenerate).
     *
     * @param x camera-relative X
     * @param y camera-relative Y
     * @param z camera-relative Z
     * @param r red {@code 0..255}
     * @param g green {@code 0..255}
     * @param b blue {@code 0..255}
     * @param a alpha {@code 0..255}
     * @param texU texture U
     * @param texV texture V
     * @param overlayU overlay U ({@code 0} = none, {@code >0} = white flash intensity)
     * @param overlayV overlay V ({@code 10} = none, {@code 3} = hurt flash)
     * @param bl block light {@code 0..15}
     * @param sl sky light {@code 0..15}
     * @return {@code this}
     */
    public DynamicVertexConsumer addVertex(
            float x,
            float y,
            float z,
            int r,
            int g,
            int b,
            int a,
            float texU,
            float texV,
            int overlayU,
            int overlayV,
            int bl,
            int sl) {
        int i = vertexIndex;
        px[i] = x;
        py[i] = y;
        pz[i] = z;
        u[i] = texU;
        v[i] = texV;
        rgba[i] =
                GeneralQuadLayout.packRgba8(
                        Math.clamp(r, 0, 255),
                        Math.clamp(g, 0, 255),
                        Math.clamp(b, 0, 255),
                        Math.clamp(a, 0, 255));
        blockLight[i] = Math.clamp(bl, 0, 15);
        skyLight[i] = Math.clamp(sl, 0, 15);
        currentOverlayU = overlayU;
        currentOverlayV = overlayV;

        vertexIndex = i + 1;
        if (vertexIndex == 4) {
            flushQuad();
            vertexIndex = 0;
            currentOverlayU = NO_OVERLAY_U;
            currentOverlayV = NO_OVERLAY_V;
        }
        return this;
    }

    /**
     * @return current overlay U (resets to {@link #NO_OVERLAY_U} after each quad / pool reset).
     */
    public int currentOverlayU() {
        return currentOverlayU;
    }

    /**
     * @return current overlay V (resets to {@link #NO_OVERLAY_V} after each quad / pool reset).
     */
    public int currentOverlayV() {
        return currentOverlayV;
    }

    private void flushQuad() {
        float euX = px[1] - px[0];
        float euY = py[1] - py[0];
        float euZ = pz[1] - pz[0];
        float evX = px[3] - px[0];
        float evY = py[3] - py[0];
        float evZ = pz[3] - pz[0];

        float cx = euY * evZ - euZ * evY;
        float cy = euZ * evX - euX * evZ;
        float cz = euX * evY - euY * evX;
        float lenSq = cx * cx + cy * cy + cz * cz;

        int packedMeta =
                GeneralQuadLayout.packMeta(
                        renderLayer,
                        alphaCutoffMode,
                        doubleSided,
                        true, // isCameraRelative = 1 (Stream 2)
                        false, // useSmoothLightGrid = 0
                        disableDirShade,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        false,
                        textureSlot);

        int overlayFlags = computeOverlayFlags();
        int animAndFlags = (overlayFlags & 0xFFFF) << 16;

        if (lenSq <= DEGENERATE_CROSS_LEN_SQ) {
            // Degenerate cross product: no need to allocate or emit a placeholder quad.
            if (onRollbackListener != null) {
                int slot =
                        ringBuffer.appendQuadRaw(
                                px[0],
                                py[0],
                                pz[0],
                                packedMeta,
                                euX,
                                euY,
                                euZ,
                                rgba[0],
                                evX,
                                evY,
                                evZ,
                                0,
                                u[0],
                                v[0],
                                u[1] - u[0],
                                v[1] - v[0],
                                u[3] - u[0],
                                v[3] - v[0],
                                0,
                                animAndFlags);
                if (slot >= 0) {
                    ringBuffer.rollbackLastQuad();
                }
                onRollbackListener.run();
            }
            return;
        }

        float invLen = (float) (1.0 / Math.sqrt(lenSq));
        int oct16 = Oct16NormalCodec.encodeOct16(cx * invLen, cy * invLen, cz * invLen);
        int octX = Oct16NormalCodec.octX(oct16);
        int octY = Oct16NormalCodec.octY(oct16);
        int avgBlockLight =
                (blockLight[0] + blockLight[1] + blockLight[2] + blockLight[3] + 2) >>> 2;
        int avgSkyLight = (skyLight[0] + skyLight[1] + skyLight[2] + skyLight[3] + 2) >>> 2;
        int packedLight =
                GeneralQuadLayout.packBlockSkyLightAndOct16(avgBlockLight, avgSkyLight, octX, octY);
        int avgRgba = averageRgba4(rgba[0], rgba[1], rgba[2], rgba[3]);

        float duU = u[1] - u[0];
        float dvU = v[1] - v[0];
        float duV = u[3] - u[0];
        float dvV = v[3] - v[0];
        int idx =
                ringBuffer.appendQuadRaw(
                        px[0],
                        py[0],
                        pz[0],
                        packedMeta,
                        euX,
                        euY,
                        euZ,
                        avgRgba,
                        evX,
                        evY,
                        evZ,
                        packedLight,
                        u[0],
                        v[0],
                        duU,
                        dvU,
                        duV,
                        dvV,
                        0,
                        animAndFlags);
        if (idx >= 0 && onEmitListener != null) {
            onEmitListener.accept(
                    new GeneralQuadLayout.GeneralQuad(
                            px[0],
                            py[0],
                            pz[0],
                            packedMeta,
                            euX,
                            euY,
                            euZ,
                            avgRgba,
                            evX,
                            evY,
                            evZ,
                            packedLight,
                            u[0],
                            v[0],
                            duU,
                            dvU,
                            duV,
                            dvV,
                            0,
                            animAndFlags));
        }
    }

    private static int averageRgba4(int c0, int c1, int c2, int c3) {
        if (c0 == c1 && c0 == c2 && c0 == c3) {
            return c0;
        }
        int r = ((c0 & 0xFF) + (c1 & 0xFF) + (c2 & 0xFF) + (c3 & 0xFF) + 2) >>> 2;
        int g =
                (((c0 >>> 8) & 0xFF)
                                + ((c1 >>> 8) & 0xFF)
                                + ((c2 >>> 8) & 0xFF)
                                + ((c3 >>> 8) & 0xFF)
                                + 2)
                        >>> 2;
        int b =
                (((c0 >>> 16) & 0xFF)
                                + ((c1 >>> 16) & 0xFF)
                                + ((c2 >>> 16) & 0xFF)
                                + ((c3 >>> 16) & 0xFF)
                                + 2)
                        >>> 2;
        int a =
                (((c0 >>> 24) & 0xFF)
                                + ((c1 >>> 24) & 0xFF)
                                + ((c2 >>> 24) & 0xFF)
                                + ((c3 >>> 24) & 0xFF)
                                + 2)
                        >>> 2;
        return GeneralQuadLayout.packRgba8(r, g, b, a);
    }

    private int computeOverlayFlags() {
        int flags = extraOverlayFlags;
        if (currentOverlayV < 8) {
            flags |= GeneralQuadLayout.OVERLAY_HURT_FLASH;
        } else if (currentOverlayU > 0) {
            int intensity = Math.clamp(currentOverlayU, 0, 15);
            flags |= GeneralQuadLayout.OVERLAY_WHITE_FLASH | (intensity << 4);
        }
        flags |= (depthBiasTier & 0xF) << 8;
        return flags;
    }
}
