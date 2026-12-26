package dev.voxelc.adapter.dynamic;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.adapter.backend.vulkan.RenderpearlHandleUnwrapper;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;

/**
 * Instance-scoped finite-state machine coordinating Stream 2 dynamic geometry capture across {@link
 * State#WORLD_3D}, {@link State#WORLD_FLUSHED}, and {@link State#FIRST_PERSON_HAND}.
 *
 * <p>Safely handles non-F10 debug views, F1/F5/spectator skipped hand passes, post-world-switch
 * mid-frame readiness, and unconditional {@link #endFrameOrAbort()} guards protecting 2D GUI and
 * {@code ScreenEffectRenderer}, while throwing {@link IllegalStateException} on true re-entrancy.
 */
public final class DynamicFrameCaptureSession {

    /** Explicit lifecycle state of a single frame's Stream 2 dynamic capture. */
    public enum State {
        IDLE,
        WORLD_3D,
        WORLD_FLUSHED,
        FIRST_PERSON_HAND
    }

    private final Stream2PipelineClassifier classifier = new Stream2PipelineClassifier();
    private final Stream2ConsumerPool consumerPool = new Stream2ConsumerPool();

    private DynamicCaptureRegistry activeSync;
    private State state = State.IDLE;
    private boolean suppressVanillaDraws;
    private boolean vanillaSolidFallbackSeen;
    private boolean world3DCapturedThisFrame;
    private int handStartQuadOffset;
    private long capturedFrameIndex = -1L;

    /**
     * Returns whether an un-captured non-blended Vanilla solid feature was observed during {@code
     * WORLD_3D}.
     */
    public boolean hasVanillaSolidFallback() {
        return vanillaSolidFallbackSeen;
    }

    /** Returns whether {@code WORLD_3D} capture was active for the current frame. */
    public boolean wasWorld3DCapturedThisFrame() {
        return world3DCapturedThisFrame;
    }

    /** Returns the current FSM {@link State}. */
    public State state() {
        return state;
    }

    /** Returns whether Stream 2 vertex capture is actively recording world or hand geometry. */
    public boolean isCaptureActive() {
        return (state == State.WORLD_3D || state == State.FIRST_PERSON_HAND) && activeSync != null;
    }

    /** Returns whether captured Stream 2 draws currently suppress vanilla submission. */
    public boolean shouldSuppressVanillaDraws() {
        return isCaptureActive() && suppressVanillaDraws;
    }

    /**
     * Attempts transition {@code IDLE -> WORLD_3D}. Remains {@code IDLE} when preconditions fail
     * (null/non-bindless sync, takeover not ready, disabled view mode, or iconified window).
     *
     * @throws IllegalStateException on true illegal re-entrancy from {@code WORLD_3D} or {@code
     *     FIRST_PERSON_HAND}
     */
    public boolean beginWorld3D(
            DynamicCaptureRegistry sync,
            long frameIndex,
            boolean suppressVanilla,
            boolean takeoverReady,
            boolean modeEnabled,
            boolean windowIconified) {
        if (state == State.WORLD_3D || state == State.FIRST_PERSON_HAND) {
            throw new IllegalStateException(
                    "Illegal re-entry into beginWorld3D from state " + state);
        }
        if (!takeoverReady
                || !modeEnabled
                || windowIconified
                || sync == null
                || !sync.isBindlessBackendAttached()) {
            state = State.IDLE;
            suppressVanillaDraws = false;
            vanillaSolidFallbackSeen = false;
            world3DCapturedThisFrame = false;
            capturedFrameIndex = -1L;
            return false;
        }
        if (activeSync != sync) {
            consumerPool.reset();
            classifier.invalidateCache();
            activeSync = sync;
        }
        consumerPool.ensureRingBound(sync.dynamicQuadRing());
        suppressVanillaDraws = suppressVanilla;
        vanillaSolidFallbackSeen = false;
        world3DCapturedThisFrame = true;
        handStartQuadOffset = 0;
        capturedFrameIndex = frameIndex;
        sync.beginDynamicFrame(frameIndex);
        state = State.WORLD_3D;
        return true;
    }

    /**
     * Flushes and uploads world quads ({@code WORLD_3D -> WORLD_FLUSHED}), or no-ops returning 0 if
     * idle.
     */
    public int finishWorld3DAndUpload() {
        if (state != State.WORLD_3D) {
            return 0;
        }
        consumerPool.endFrame();
        state = State.WORLD_FLUSHED;
        return activeSync != null ? activeSync.endDynamicFrameAndUpload() : 0;
    }

    /**
     * Flushes world quads if currently in {@code WORLD_3D}; safe no-op returning 0 from {@code
     * IDLE}/{@code WORLD_FLUSHED}.
     */
    public int finishWorld3DIfActive() {
        return state == State.WORLD_3D ? finishWorld3DAndUpload() : 0;
    }

    /**
     * Attempts transition {@code WORLD_FLUSHED -> FIRST_PERSON_HAND}. Refuses gracefully returning
     * {@code false} from {@code IDLE} (e.g. post-world-switch frame-1 mid-frame readiness), on
     * frame index mismatch, or when hand recording is inactive.
     *
     * @throws IllegalStateException on true illegal re-entrancy from {@code WORLD_3D} or {@code
     *     FIRST_PERSON_HAND}
     */
    public boolean beginFirstPersonHand(
            DynamicCaptureRegistry sync,
            long currentFrameIndex,
            boolean suppressVanilla,
            boolean recordModeEnabled) {
        if (state == State.WORLD_3D || state == State.FIRST_PERSON_HAND) {
            throw new IllegalStateException(
                    "Illegal re-entry into beginFirstPersonHand from state " + state);
        }
        if (state != State.WORLD_FLUSHED
                || !recordModeEnabled
                || sync == null
                || sync != activeSync
                || !sync.isBindlessBackendAttached()
                || capturedFrameIndex != currentFrameIndex) {
            return false;
        }
        consumerPool.ensureRingBound(sync.dynamicQuadRing());
        suppressVanillaDraws = suppressVanilla;
        handStartQuadOffset = sync.beginFirstPersonHand();
        state = State.FIRST_PERSON_HAND;
        return true;
    }

    /**
     * Uploads hand sub-range ({@code FIRST_PERSON_HAND -> IDLE}); closes {@code WORLD_FLUSHED ->
     * IDLE} if unentered.
     */
    public Stream2ConsumerPool.HandCaptureRange finishHandAndUpload() {
        if (state != State.FIRST_PERSON_HAND) {
            if (state == State.WORLD_FLUSHED) {
                state = State.IDLE;
                capturedFrameIndex = -1L;
            }
            return Stream2ConsumerPool.HandCaptureRange.EMPTY;
        }
        consumerPool.endFrame();
        state = State.IDLE;
        capturedFrameIndex = -1L;
        DynamicCaptureRegistry sync = activeSync;
        if (sync == null) {
            return Stream2ConsumerPool.HandCaptureRange.EMPTY;
        }
        int start = handStartQuadOffset;
        sync.endFirstPersonHandAndUpload(start);
        int count = Math.max(0, sync.dynamicQuadRing().quadCount() - start);
        return new Stream2ConsumerPool.HandCaptureRange(start, count);
    }

    /**
     * Finishes first-person hand capture cleanly without throwing from {@code WORLD_FLUSHED} or
     * {@code IDLE}.
     */
    public Stream2ConsumerPool.HandCaptureRange finishHandIfActive() {
        return finishHandAndUpload();
    }

    /** Unconditionally resets any active or flushed capture state back to {@link State#IDLE}. */
    public void endFrameOrAbort() {
        consumerPool.endFrame();
        if (activeSync != null) {
            activeSync.resetDynamicQuadRing();
        }
        suppressVanillaDraws = false;
        vanillaSolidFallbackSeen = false;
        world3DCapturedThisFrame = false;
        handStartQuadOffset = 0;
        capturedFrameIndex = -1L;
        state = State.IDLE;
    }

    /**
     * Invalidates cached {@link RenderType} classifications (e.g. on world switch or resource
     * reload).
     */
    public void invalidateCache() {
        classifier.invalidateCache();
    }

    /**
     * Resets all pooled consumers, cached classifications, and state back to clean initial values.
     */
    public void reset() {
        endFrameOrAbort();
        consumerPool.reset();
        classifier.invalidateCache();
        activeSync = null;
    }

    /** Attempts suppressed capture during {@code WORLD_3D} or {@code FIRST_PERSON_HAND}. */
    public VertexConsumer tryCaptureSuppressed(FeatureRenderer<?> renderer, RenderType renderType) {
        if (!isCaptureActive() || !suppressVanillaDraws) {
            return null;
        }
        Stream2PipelineClassifier.BatchConfig config =
                classifier.classify(
                        activeSync, activeCategory(), renderer, renderType, state.name());
        if (config == null) {
            if (state == State.WORLD_3D
                    && renderType != null
                    && !renderType.isOutline()
                    && !renderType.hasBlending()
                    && Stream2PipelineClassifier.writesColor(renderType)) {
                vanillaSolidFallbackSeen = true;
            }
            return null;
        }
        return consumerPool.acquire(renderType, config, null, activeSync.dynamicQuadRing());
    }

    /**
     * Wraps {@code vanillaDelegate} in tee mode when capture is active and vanilla draws remain
     * enabled.
     */
    public VertexConsumer wrapTeeIfActive(
            FeatureRenderer<?> renderer, RenderType renderType, VertexConsumer vanillaDelegate) {
        if (!isCaptureActive() || suppressVanillaDraws || vanillaDelegate == null) {
            return vanillaDelegate;
        }
        Stream2PipelineClassifier.BatchConfig config =
                classifier.classify(
                        activeSync, activeCategory(), renderer, renderType, state.name());
        if (config == null) {
            return vanillaDelegate;
        }
        return consumerPool.acquire(
                renderType, config, vanillaDelegate, activeSync.dynamicQuadRing());
    }

    /**
     * Commits any trailing buffered vertices across active consumers at {@code prepareGroup}
     * return.
     */
    public void flushCurrentBatch() {
        if (isCaptureActive()) {
            consumerPool.flushPendingVertices();
        }
    }

    /** Captures quad particle submits during {@link State#WORLD_3D} only. */
    public boolean captureParticles(List<QuadParticleFeatureRenderer.Submit> submits) {
        if (state != State.WORLD_3D || activeSync == null || submits == null || submits.isEmpty()) {
            return false;
        }
        DynamicCaptureRegistry sync = activeSync;
        if (!sync.dynamicCollectionController().shouldIntercept(DynamicCategory.PARTICLE)) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getTextureManager() == null) {
            return false;
        }
        MinecraftDynamicVertexConsumer particleConsumer =
                consumerPool.particleConsumer(sync.dynamicQuadRing());
        boolean capturedAny = false;
        boolean missedAnyLayer = false;
        for (QuadParticleFeatureRenderer.Submit submit : submits) {
            if (submit == null) {
                continue;
            }
            QuadParticleRenderState stateObj = submit.particles();
            if (stateObj == null || stateObj.isEmpty()) {
                continue;
            }
            for (SingleQuadParticle.Layer layer : stateObj.layers()) {
                if (layer == null || layer.translucent() != submit.translucent()) {
                    continue;
                }
                int texSlot = resolveTextureIdentifierSlot(mc, sync, layer.textureAtlasLocation());
                if (texSlot < 0) {
                    missedAnyLayer = true;
                    continue;
                }
                int renderLayer =
                        layer.translucent()
                                ? GeneralQuadLayout.LAYER_TRANSLUCENT
                                : GeneralQuadLayout.LAYER_CUTOUT;
                particleConsumer.beginBatch(
                        renderLayer,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_1,
                        true,
                        true,
                        texSlot,
                        0,
                        0,
                        null);
                stateObj.buildLayer(layer, particleConsumer);
                particleConsumer.flushPendingVertex();
                capturedAny = true;
            }
        }
        boolean suppressed = capturedAny && !missedAnyLayer && suppressVanillaDraws;
        if (!suppressed && suppressVanillaDraws) {
            for (QuadParticleFeatureRenderer.Submit submit : submits) {
                if (submit != null
                        && !submit.translucent()
                        && submit.particles() != null
                        && !submit.particles().isEmpty()) {
                    vanillaSolidFallbackSeen = true;
                    break;
                }
            }
        }
        return suppressed;
    }

    private DynamicCategory activeCategory() {
        return state == State.FIRST_PERSON_HAND
                ? DynamicCategory.FIRST_PERSON_HAND
                : DynamicCategory.ENTITY;
    }

    private static int resolveTextureIdentifierSlot(
            Minecraft mc, DynamicCaptureRegistry sync, Identifier location) {
        if (location == null) {
            return -1;
        }
        AbstractTexture texture = mc.getTextureManager().getTexture(location);
        if (texture == null) {
            return -1;
        }
        long viewHandle = RenderpearlHandleUnwrapper.unwrapView(texture.getTextureView());
        long samplerHandle = RenderpearlHandleUnwrapper.unwrapSampler(texture.getSampler());
        if (viewHandle == 0L || samplerHandle == 0L) {
            return -1;
        }
        return sync.bindlessTextureRegistry()
                .registerOrUpdate(location.toString(), viewHandle, samplerHandle);
    }
}
