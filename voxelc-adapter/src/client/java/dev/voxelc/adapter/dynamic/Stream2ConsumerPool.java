package dev.voxelc.adapter.dynamic;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.client.renderer.rendertype.RenderType;

/**
 * Per-frame zero-allocation pool of {@link MinecraftDynamicVertexConsumer} instances isolated by
 * {@code (RenderType, Stream2PipelineClassifier.BatchConfig)}. Rebinds cleanly whenever {@link
 * DynamicQuadRingBuffer} is reconstructed (for example when ReBAR {@code mapSlot} attaches).
 */
public final class Stream2ConsumerPool {

    /**
     * Sub-range of {@link DynamicQuadRingBuffer} captured during first-person hand rendering.
     *
     * @param quadOffset starting quad slot index inside {@link DynamicQuadRingBuffer}
     * @param quadCount number of captured quads belonging to the hand sub-frame
     */
    public record HandCaptureRange(int quadOffset, int quadCount) {
        /** Empty hand capture range. */
        public static final HandCaptureRange EMPTY = new HandCaptureRange(0, 0);
    }

    private static final class PoolSlot {
        final MinecraftDynamicVertexConsumer consumer;
        RenderType activeRenderType;
        Stream2PipelineClassifier.BatchConfig activeConfig;
        PoolSlot nextSameRenderType;

        PoolSlot(MinecraftDynamicVertexConsumer consumer) {
            this.consumer = consumer;
        }
    }

    private final List<PoolSlot> pool = new ArrayList<>();
    private final Map<RenderType, PoolSlot> headByRenderType = new IdentityHashMap<>();
    private DynamicQuadRingBuffer boundRingBuffer;
    private MinecraftDynamicVertexConsumer particleConsumer;
    private int usedSlotsThisFrame;

    /**
     * Ensures all pooled consumers point to {@code ringBuffer}, clearing stale pooled consumers if
     * the underlying {@link DynamicQuadRingBuffer} instance changed (e.g. ReBAR activation).
     */
    public void ensureRingBound(DynamicQuadRingBuffer ringBuffer) {
        Objects.requireNonNull(ringBuffer, "ringBuffer");
        if (boundRingBuffer != ringBuffer) {
            pool.clear();
            headByRenderType.clear();
            usedSlotsThisFrame = 0;
            boundRingBuffer = ringBuffer;
            particleConsumer = new MinecraftDynamicVertexConsumer(ringBuffer);
        } else if (particleConsumer == null) {
            particleConsumer = new MinecraftDynamicVertexConsumer(ringBuffer);
        }
    }

    /**
     * Acquires or reuses a {@link MinecraftDynamicVertexConsumer} isolated to {@code (renderType,
     * config)} for the current capture window and starts its batch.
     */
    public MinecraftDynamicVertexConsumer acquire(
            RenderType renderType,
            Stream2PipelineClassifier.BatchConfig config,
            VertexConsumer vanillaDelegate,
            DynamicQuadRingBuffer ringBuffer) {
        Objects.requireNonNull(renderType, "renderType");
        Objects.requireNonNull(config, "config");
        ensureRingBound(ringBuffer);

        PoolSlot head = headByRenderType.get(renderType);
        for (PoolSlot cur = head; cur != null; cur = cur.nextSameRenderType) {
            if (config.equals(cur.activeConfig)) {
                return cur.consumer.beginBatch(
                        config.renderLayer(),
                        config.alphaCutoffMode(),
                        config.doubleSided(),
                        config.disableDirShade(),
                        config.textureSlot(),
                        config.depthBiasTier(),
                        0,
                        config.forceFullBright(),
                        vanillaDelegate);
            }
        }

        PoolSlot slot;
        if (usedSlotsThisFrame < pool.size()) {
            slot = pool.get(usedSlotsThisFrame);
        } else {
            slot = new PoolSlot(new MinecraftDynamicVertexConsumer(ringBuffer));
            pool.add(slot);
        }
        usedSlotsThisFrame++;
        slot.activeRenderType = renderType;
        slot.activeConfig = config;
        slot.nextSameRenderType = head;
        headByRenderType.put(renderType, slot);

        return slot.consumer.beginBatch(
                config.renderLayer(),
                config.alphaCutoffMode(),
                config.doubleSided(),
                config.disableDirShade(),
                config.textureSlot(),
                config.depthBiasTier(),
                0,
                config.forceFullBright(),
                vanillaDelegate);
    }

    /** Returns the dedicated particle consumer bound to {@code ringBuffer}. */
    public MinecraftDynamicVertexConsumer particleConsumer(DynamicQuadRingBuffer ringBuffer) {
        ensureRingBound(ringBuffer);
        return particleConsumer;
    }

    /** Commits trailing vertices buffered in any active batch consumers. */
    public void flushPendingVertices() {
        for (int i = 0; i < usedSlotsThisFrame && i < pool.size(); i++) {
            pool.get(i).consumer.flushPendingVertex();
        }
    }

    /**
     * Ends the current capture phase, flushing active consumers and clearing per-frame slot keys.
     */
    public void endFrame() {
        for (int i = 0; i < usedSlotsThisFrame && i < pool.size(); i++) {
            PoolSlot slot = pool.get(i);
            slot.consumer.endFrame();
            slot.activeRenderType = null;
            slot.activeConfig = null;
            slot.nextSameRenderType = null;
        }
        headByRenderType.clear();
        usedSlotsThisFrame = 0;
        if (particleConsumer != null) {
            particleConsumer.endFrame();
        }
    }

    /** Releases all pooled consumers on teardown or sync replacement. */
    public void reset() {
        endFrame();
        pool.clear();
        particleConsumer = null;
        boundRingBuffer = null;
    }
}
