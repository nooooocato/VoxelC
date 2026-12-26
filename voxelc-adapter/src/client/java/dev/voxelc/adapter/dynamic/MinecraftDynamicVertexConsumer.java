package dev.voxelc.adapter.dynamic;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import java.util.Objects;

/**
 * Minecraft 26.3 {@link VertexConsumer} adapter streaming camera-relative dynamic vertices into
 * {@link DynamicVertexConsumer} (80B {@code GeneralQuad}s in Stream 2's triple-buffered ring).
 *
 * <p>Because Minecraft's {@link VertexConsumer} begins each vertex with {@link #addVertex(float,
 * float, float)} and supplies color/UV/overlay/light attributes afterwards, this adapter buffers
 * the active vertex and commits it on the next {@link #addVertex(float, float, float)} or {@link
 * #flushPendingVertex()}.
 *
 * <p>Optionally tees every call to a vanilla {@code delegate} (used when {@code F10} Diff Heatmap
 * or non-suppressed overlay mode is active).
 */
public final class MinecraftDynamicVertexConsumer implements VertexConsumer {

    private final DynamicVertexConsumer target;
    private VertexConsumer vanillaDelegate;

    private boolean hasPendingVertex;
    private float curX;
    private float curY;
    private float curZ;
    private int curR = 255;
    private int curG = 255;
    private int curB = 255;
    private int curA = 255;
    private float curU;
    private float curV;
    private int curOverlayU = DynamicVertexConsumer.NO_OVERLAY_U;
    private int curOverlayV = DynamicVertexConsumer.NO_OVERLAY_V;
    private int curBlockLight;
    private int curSkyLight = 15;
    private boolean forceFullBright;

    /**
     * Creates a Minecraft {@link VertexConsumer} backed by {@code ringBuffer}.
     *
     * @param ringBuffer Stream 2 dynamic quad ring buffer
     */
    public MinecraftDynamicVertexConsumer(DynamicQuadRingBuffer ringBuffer) {
        this(new DynamicVertexConsumer(Objects.requireNonNull(ringBuffer, "ringBuffer")));
    }

    /**
     * Creates a Minecraft {@link VertexConsumer} wrapping an existing {@link
     * DynamicVertexConsumer}.
     *
     * @param target underlying pooled 4-vertex quad accumulator
     */
    public MinecraftDynamicVertexConsumer(DynamicVertexConsumer target) {
        this.target = Objects.requireNonNull(target, "target");
    }

    /**
     * Flushes any pending vertex from the previous batch and reconfigures this consumer for a new
     * batch of dynamic quads.
     *
     * @param renderLayer {@code 0=OPAQUE, 1=CUTOUT, 2=TRANSLUCENT}
     * @param alphaCutoffMode {@code 0..3}
     * @param doubleSided double-sided flag
     * @param disableDirShade disable directional shading flag
     * @param textureSlot bindless texture slot ({@code 0 = uBlockAtlas})
     * @param depthBiasTier depth bias tier in {@code [0, 15]}
     * @param extraOverlayFlags additional overlay flag bits
     * @param vanillaDelegate optional vanilla consumer to tee vertices to ({@code null} when
     *     suppressed)
     * @return {@code this}
     */
    public MinecraftDynamicVertexConsumer beginBatch(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean disableDirShade,
            int textureSlot,
            int depthBiasTier,
            int extraOverlayFlags,
            VertexConsumer vanillaDelegate) {
        return beginBatch(
                renderLayer,
                alphaCutoffMode,
                doubleSided,
                disableDirShade,
                textureSlot,
                depthBiasTier,
                extraOverlayFlags,
                false,
                vanillaDelegate);
    }

    /**
     * Flushes any pending vertex from the previous batch and reconfigures this consumer for a new
     * batch of dynamic quads with optional full-bright override (for {@code EMISSIVE} pipelines).
     */
    public MinecraftDynamicVertexConsumer beginBatch(
            int renderLayer,
            int alphaCutoffMode,
            boolean doubleSided,
            boolean disableDirShade,
            int textureSlot,
            int depthBiasTier,
            int extraOverlayFlags,
            boolean forceFullBright,
            VertexConsumer vanillaDelegate) {
        flushPendingVertex();
        this.forceFullBright = forceFullBright;
        this.vanillaDelegate = vanillaDelegate;
        this.target.configureBatch(
                renderLayer,
                alphaCutoffMode,
                doubleSided,
                disableDirShade,
                textureSlot,
                depthBiasTier,
                extraOverlayFlags);
        resetVertexDefaults();
        return this;
    }

    /**
     * Commits the trailing buffered vertex (if any) into {@link DynamicVertexConsumer} so the final
     * quad in a batch is never dropped.
     */
    public void flushPendingVertex() {
        if (hasPendingVertex) {
            target.addVertex(
                    curX,
                    curY,
                    curZ,
                    curR,
                    curG,
                    curB,
                    curA,
                    curU,
                    curV,
                    curOverlayU,
                    curOverlayV,
                    forceFullBright ? 15 : curBlockLight,
                    forceFullBright ? 15 : curSkyLight);
            hasPendingVertex = false;
        }
    }

    /** Releases any held vanilla delegate reference at frame end. */
    public void endFrame() {
        flushPendingVertex();
        vanillaDelegate = null;
        target.resetForPool();
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        flushPendingVertex();
        curX = x;
        curY = y;
        curZ = z;
        resetVertexDefaults();
        hasPendingVertex = true;
        if (vanillaDelegate != null) {
            vanillaDelegate.addVertex(x, y, z);
        }
        return this;
    }

    @Override
    public VertexConsumer setColor(int r, int g, int b, int a) {
        curR = r;
        curG = g;
        curB = b;
        curA = a;
        if (vanillaDelegate != null) {
            vanillaDelegate.setColor(r, g, b, a);
        }
        return this;
    }

    @Override
    public VertexConsumer setColor(int argb) {
        curA = (argb >>> 24) & 0xFF;
        curR = (argb >>> 16) & 0xFF;
        curG = (argb >>> 8) & 0xFF;
        curB = argb & 0xFF;
        if (vanillaDelegate != null) {
            vanillaDelegate.setColor(argb);
        }
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        curU = u;
        curV = v;
        if (vanillaDelegate != null) {
            vanillaDelegate.setUv(u, v);
        }
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        curOverlayU = u;
        curOverlayV = v;
        if (vanillaDelegate != null) {
            vanillaDelegate.setUv1(u, v);
        }
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        curBlockLight = (u >>> 4) & 0xF;
        curSkyLight = (v >>> 4) & 0xF;
        if (vanillaDelegate != null) {
            vanillaDelegate.setUv2(u, v);
        }
        return this;
    }

    @Override
    public VertexConsumer setUv3(float u, float v) {
        if (vanillaDelegate != null) {
            vanillaDelegate.setUv3(u, v);
        }
        return this;
    }

    @Override
    public VertexConsumer setNormal(float nx, float ny, float nz) {
        if (vanillaDelegate != null) {
            vanillaDelegate.setNormal(nx, ny, nz);
        }
        return this;
    }

    @Override
    public VertexConsumer setLineWidth(float width) {
        if (vanillaDelegate != null) {
            vanillaDelegate.setLineWidth(width);
        }
        return this;
    }

    private void resetVertexDefaults() {
        curR = 255;
        curG = 255;
        curB = 255;
        curA = 255;
        curU = 0.0f;
        curV = 0.0f;
        curOverlayU = DynamicVertexConsumer.NO_OVERLAY_U;
        curOverlayV = DynamicVertexConsumer.NO_OVERLAY_V;
        curBlockLight = 0;
        curSkyLight = 15;
    }
}
