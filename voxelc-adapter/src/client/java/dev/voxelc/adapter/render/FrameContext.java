package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.Arrays;
import net.minecraft.client.renderer.Projection;
import org.joml.Matrix4f;

/**
 * Reusable zero-allocation per-frame context owned by {@link ClientFramePipeline} and passed
 * cleanly across all 4 frame stages and {@link GpuRenderSession}.
 *
 * <p>Replaces scattered per-frame mailbox fields on {@link RenderpearlCameraExtractor}, {@link
 * SkyAndCloudExtractor}, and the legacy GPU bridge, while reusing {@link Matrix4f} and {@code
 * float[24]} frustum plane buffers across frames with zero hot-path heap allocation.
 */
public final class FrameContext {

    private final Matrix4f levelProjection = new Matrix4f();
    private boolean hasLevelProjection;

    private final Matrix4f hudProjection = new Matrix4f();
    private boolean hasHudProjection;

    private final float[] frustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private boolean hasFrustumPlanes;

    private int viewportWidth;
    private int viewportHeight;
    private int clipmapViewportHeight;
    private float clipmapRingAbsProjM11;
    private boolean windowIconified;
    private long frameIndex;
    private float elapsedSeconds;
    private double frameIntervalMs;
    private double cpuTotalMs = Double.NaN;
    private long stage1CpuNanos;
    private DebugViewMode activeMode = DebugViewMode.OFF;
    private boolean diffCompare;
    private RenderDebugFilter renderDebugFilter = RenderDebugFilter.ALL;
    private boolean streamingFrozen;
    private double freezeOriginX;
    private double freezeOriginY;
    private double freezeOriginZ;

    private RenderpearlCameraExtractor.CapturedCameraFrame cameraFrame;
    private SkyAndCloudExtractor.CapturedSkyCloudState skyCloudState;

    private boolean stage1Prepared;
    private boolean stage2Executed;
    private boolean sectionsDrainedThisFrame;
    private boolean sectionsUploadedThisFrame;
    private boolean vanillaSolidPrepassed;
    private int dynamicQuadCount;
    private int handQuadOffset;
    private int handQuadCount;

    private int heavyTileChunkQuads = 512;
    private int microMaxPixels = RenderpearlCameraExtractor.DEFAULT_MICRO_MAX_PIXELS;
    private int microCutoutMaxPixels = RenderpearlCameraExtractor.DEFAULT_MICRO_CUTOUT_MAX_PIXELS;
    private float angularVelocityDegPerSec;
    private boolean cameraUnderSolidRoof;

    /**
     * Returns whether the real-time Vanilla pixel-diff heatmap is active: active only in {@link
     * DebugViewMode#SHADED} when F10 is toggled ON.
     */
    public static boolean isDiffCompareActive(DebugViewMode mode, ConfigTable config) {
        return mode == DebugViewMode.SHADED
                && config != null
                && config.getBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS);
    }

    /**
     * Copies {@code projection} into the reusable level projection matrix (zero heap allocation).
     */
    public void captureLevelProjection(Matrix4f projection) {
        if (projection != null) {
            this.levelProjection.set(projection);
            this.hasLevelProjection = true;
        }
    }

    /**
     * Copies {@code projection}'s matrix into the reusable HUD projection matrix (zero heap
     * allocation).
     */
    public void captureHudProjection(Projection projection) {
        if (projection != null) {
            projection.getMatrix(this.hudProjection);
            this.hasHudProjection = true;
        }
    }

    /** Copies {@code projection} into the reusable HUD projection matrix (zero heap allocation). */
    public void captureHudProjectionMatrix(Matrix4f projection) {
        if (projection != null) {
            this.hudProjection.set(projection);
            this.hasHudProjection = true;
        }
    }

    /** Returns the reusable level projection matrix instance if captured, else {@code null}. */
    public Matrix4f levelProjectionOrNull() {
        return hasLevelProjection ? levelProjection : null;
    }

    /** Returns the reusable HUD projection matrix instance if captured, else {@code null}. */
    public Matrix4f hudProjectionOrNull() {
        return hasHudProjection ? hudProjection : null;
    }

    /** Returns whether a level projection matrix has been captured for the active world. */
    public boolean hasLevelProjection() {
        return hasLevelProjection;
    }

    /** Returns whether a HUD projection matrix has been captured for the active world. */
    public boolean hasHudProjection() {
        return hasHudProjection;
    }

    /**
     * Initializes per-frame metadata and resets transient per-frame flags at the start of a frame.
     */
    public void beginFrame(
            long frameIndex,
            int viewportWidth,
            int viewportHeight,
            boolean windowIconified,
            DebugViewMode activeMode,
            boolean diffCompare,
            float elapsedSeconds) {
        beginFrame(
                frameIndex,
                viewportWidth,
                viewportHeight,
                windowIconified,
                activeMode,
                diffCompare,
                RenderDebugFilter.forDiffCompare(diffCompare),
                elapsedSeconds);
    }

    /**
     * Initializes per-frame metadata and resets transient per-frame flags at the start of a frame.
     */
    public void beginFrame(
            long frameIndex,
            int viewportWidth,
            int viewportHeight,
            boolean windowIconified,
            DebugViewMode activeMode,
            boolean diffCompare,
            RenderDebugFilter renderDebugFilter,
            float elapsedSeconds) {
        this.frameIndex = frameIndex;
        this.viewportWidth = Math.max(0, viewportWidth);
        this.viewportHeight = Math.max(0, viewportHeight);
        this.clipmapViewportHeight = Math.max(1, viewportHeight);
        this.windowIconified = windowIconified;
        this.activeMode = activeMode != null ? activeMode : DebugViewMode.OFF;
        this.diffCompare = diffCompare;
        this.renderDebugFilter =
                renderDebugFilter != null
                        ? renderDebugFilter
                        : RenderDebugFilter.forDiffCompare(diffCompare);
        this.elapsedSeconds = elapsedSeconds;
        this.frameIntervalMs = 0.0;
        this.cpuTotalMs = Double.NaN;
        this.stage1CpuNanos = 0L;
        this.stage1Prepared = false;
        this.stage2Executed = false;
        this.sectionsDrainedThisFrame = false;
        this.sectionsUploadedThisFrame = false;
        this.vanillaSolidPrepassed = false;
        this.dynamicQuadCount = 0;
        this.handQuadOffset = 0;
        this.handQuadCount = 0;
    }

    /** Updates Stage 2 viewport/mode/timing metadata without clearing Stage 1 drain status. */
    public void updateExecutionMetadata(
            int viewportWidth,
            int viewportHeight,
            DebugViewMode activeMode,
            boolean diffCompare,
            float elapsedSeconds) {
        updateExecutionMetadata(
                viewportWidth,
                viewportHeight,
                activeMode,
                diffCompare,
                RenderDebugFilter.forDiffCompare(diffCompare),
                elapsedSeconds);
    }

    /**
     * Updates Stage 2 viewport/mode/filter/timing metadata without clearing Stage 1 drain status.
     */
    public void updateExecutionMetadata(
            int viewportWidth,
            int viewportHeight,
            DebugViewMode activeMode,
            boolean diffCompare,
            RenderDebugFilter renderDebugFilter,
            float elapsedSeconds) {
        this.viewportWidth = Math.max(0, viewportWidth);
        this.viewportHeight = Math.max(0, viewportHeight);
        this.windowIconified = this.viewportWidth <= 0 || this.viewportHeight <= 0;
        this.activeMode = activeMode != null ? activeMode : DebugViewMode.OFF;
        this.diffCompare = diffCompare;
        this.renderDebugFilter =
                renderDebugFilter != null
                        ? renderDebugFilter
                        : RenderDebugFilter.forDiffCompare(diffCompare);
        this.elapsedSeconds = elapsedSeconds;
    }

    /**
     * Records the current frame's {@link RenderpearlCameraExtractor.CapturedCameraFrame} and
     * immediately extracts its 6 normalized Reversed-Z frustum planes into the reusable array.
     */
    public void setCameraFrame(RenderpearlCameraExtractor.CapturedCameraFrame frame) {
        this.cameraFrame = frame;
        if (frame != null) {
            RenderpearlCameraExtractor.extractReversedZFrustumPlanes(
                    frame.camRelViewProj(), this.frustumPlanes);
            this.hasFrustumPlanes = true;
        } else {
            this.hasFrustumPlanes = false;
        }
    }

    /** Records the current frame's sky &amp; cloud state. */
    public void setSkyCloudState(SkyAndCloudExtractor.CapturedSkyCloudState state) {
        this.skyCloudState = state;
    }

    /** Updates hardware/viewport adaptive shading &amp; raster parameters for the active frame. */
    public void setAdaptiveParams(
            int heavyTileChunkQuads, int microMaxPixels, int microCutoutMaxPixels) {
        this.heavyTileChunkQuads = heavyTileChunkQuads;
        this.microMaxPixels = microMaxPixels;
        this.microCutoutMaxPixels = microCutoutMaxPixels;
    }

    /** Marks Stage 1 frame preparation complete for the active frame. */
    public void markStage1Prepared() {
        this.stage1Prepared = true;
    }

    /** Returns whether Stage 1 ({@code onBeforeLevelRender}) prepared the active frame. */
    public boolean isStage1Prepared() {
        return stage1Prepared;
    }

    /**
     * Marks Stage 2 execution complete and stores frame wall/CPU timing metrics for Stage 4
     * telemetry.
     *
     * @param frameIntervalMs wall-clock interval since previous frame in milliseconds
     * @param cpuTotalMs CPU frame execution time in milliseconds (or {@link Double#NaN} when
     *     inactive)
     */
    public void markStage2Executed(double frameIntervalMs, double cpuTotalMs) {
        this.stage2Executed = true;
        this.frameIntervalMs = frameIntervalMs;
        this.cpuTotalMs = cpuTotalMs;
    }

    /** Returns whether Stage 2 executed for the active frame. */
    public boolean isStage2Executed() {
        return stage2Executed;
    }

    /** Records that section uploads were already drained once during the active frame. */
    public void markSectionsDrained() {
        this.sectionsDrainedThisFrame = true;
    }

    /** Returns whether section uploads were already drained during the active frame. */
    public boolean sectionsDrainedThisFrame() {
        return sectionsDrainedThisFrame;
    }

    /** Records whether at least one section upload occurred during the active frame. */
    public void markSectionsUploaded(boolean uploaded) {
        if (uploaded) {
            this.sectionsUploadedThisFrame = true;
        }
    }

    /** Returns whether any sections were uploaded to the GPU arena during the active frame. */
    public boolean sectionsUploadedThisFrame() {
        return sectionsUploadedThisFrame;
    }

    /**
     * Records that Vanilla {@code executeSolid} already ran inside VoxelC's solid prepass this
     * frame.
     */
    public void markVanillaSolidPrepassed() {
        this.vanillaSolidPrepassed = true;
    }

    /**
     * Returns and clears whether Vanilla {@code executeSolid} already ran in VoxelC's solid
     * prepass.
     *
     * @return {@code true} if the prepass ran and had not yet been consumed
     */
    public boolean consumeVanillaSolidPrepassed() {
        boolean was = this.vanillaSolidPrepassed;
        this.vanillaSolidPrepassed = false;
        return was;
    }

    /**
     * Returns whether Vanilla {@code executeSolid} is currently marked as prepassed for this frame.
     */
    public boolean isVanillaSolidPrepassed() {
        return vanillaSolidPrepassed;
    }

    /**
     * Sets the uploaded Stream 2 world dynamic quad count for the active frame.
     *
     * @param dynamicQuadCount uploaded world dynamic quad count (clamped to {@code >= 0})
     */
    public void setDynamicQuadCount(int dynamicQuadCount) {
        this.dynamicQuadCount = Math.max(0, dynamicQuadCount);
    }

    /**
     * Sets the uploaded Stream 2 first-person hand quad sub-range for the active frame.
     *
     * @param handQuadOffset starting quad index in the dynamic ring buffer
     * @param handQuadCount number of hand quads to rasterize
     */
    public void setHandQuadRange(int handQuadOffset, int handQuadCount) {
        this.handQuadOffset = Math.max(0, handQuadOffset);
        this.handQuadCount = Math.max(0, handQuadCount);
    }

    /** Updates current-frame streaming freeze state and locked ring origin. */
    public void setStreamingFreeze(boolean frozen, double originX, double originY, double originZ) {
        this.streamingFrozen = frozen;
        this.freezeOriginX = originX;
        this.freezeOriginY = originY;
        this.freezeOriginZ = originZ;
    }

    /**
     * Resets per-frame transient flags/counters at Stage 4 exit while retaining world camera/sky
     * snapshots.
     */
    public void endFrame() {
        this.stage1Prepared = false;
        this.stage2Executed = false;
        this.sectionsDrainedThisFrame = false;
        this.sectionsUploadedThisFrame = false;
        this.vanillaSolidPrepassed = false;
        this.streamingFrozen = false;
        this.dynamicQuadCount = 0;
        this.handQuadOffset = 0;
        this.handQuadCount = 0;
    }

    /** Updates instantaneous camera angular velocity ({@code deg/s}) for rotational edge guards. */
    public void setAngularVelocityDegPerSec(float angularVelocityDegPerSec) {
        this.angularVelocityDegPerSec =
                Float.isFinite(angularVelocityDegPerSec)
                        ? Math.max(0.0f, angularVelocityDegPerSec)
                        : 0.0f;
    }

    /** Clears all world-scoped camera, sky, projection, and frustum state on world unload. */
    public void resetWorld() {
        endFrame();
        this.cameraFrame = null;
        this.skyCloudState = null;
        this.hasLevelProjection = false;
        this.hasHudProjection = false;
        this.hasFrustumPlanes = false;
        this.angularVelocityDegPerSec = 0.0f;
        this.cameraUnderSolidRoof = false;
        Arrays.fill(this.frustumPlanes, 0.0f);
    }

    /** Returns the reusable 24-float normalized Reversed-Z frustum planes array. */
    public float[] frustumPlanes() {
        return frustumPlanes;
    }

    /** Returns whether {@link #frustumPlanes()} holds valid planes for the active camera. */
    public boolean hasFrustumPlanes() {
        return hasFrustumPlanes;
    }

    /** Returns the authoritative viewport width in pixels. */
    public int viewportWidth() {
        return viewportWidth;
    }

    /**
     * Records the resize-debounced viewport height used strictly for 360-degree Clipmap ring radii.
     */
    public void setClipmapViewportHeight(int clipmapViewportHeight) {
        this.clipmapViewportHeight = Math.max(1, clipmapViewportHeight);
    }

    /** Returns the resize-debounced viewport height used for Clipmap ring radii. */
    public int clipmapViewportHeight() {
        return clipmapViewportHeight > 0 ? clipmapViewportHeight : Math.max(1, viewportHeight);
    }

    /**
     * Records Stage-1's Spyglass-decoupled baseline {@code abs(proj.m11)} used for 360-degree
     * Clipmap rings.
     */
    public void setClipmapRingAbsProjM11(float clipmapRingAbsProjM11) {
        this.clipmapRingAbsProjM11 =
                Float.isFinite(clipmapRingAbsProjM11) && clipmapRingAbsProjM11 > 0.0f
                        ? clipmapRingAbsProjM11
                        : 0.0f;
    }

    /** Returns Stage-1's baseline {@code abs(proj.m11)} for Clipmap rings ({@code 0} if unset). */
    public float clipmapRingAbsProjM11() {
        return clipmapRingAbsProjM11;
    }

    /** Returns the authoritative viewport height in pixels. */
    public int viewportHeight() {
        return viewportHeight;
    }

    /** Returns whether the client window is currently iconified ({@code 0x0} viewport). */
    public boolean windowIconified() {
        return windowIconified;
    }

    /** Returns the monotonic client frame index. */
    public long frameIndex() {
        return frameIndex;
    }

    /** Returns elapsed render time since pipeline startup in seconds. */
    public float elapsedSeconds() {
        return elapsedSeconds;
    }

    /** Returns wall-clock frame interval sampled during Stage 2 in milliseconds. */
    public double frameIntervalMs() {
        return frameIntervalMs;
    }

    /**
     * Records elapsed Stage 0/1 Render-Thread CPU time in nanoseconds for full-frame CPU
     * accounting.
     */
    public void setStage1CpuNanos(long nanos) {
        this.stage1CpuNanos = Math.max(0L, nanos);
    }

    /**
     * Returns elapsed Stage 0/1 Render-Thread CPU time recorded for the current frame in
     * nanoseconds.
     */
    public long stage1CpuNanos() {
        return stage1CpuNanos;
    }

    /**
     * Returns combined Stage 0/1 + Stage 2 CPU execution time in milliseconds, or {@link
     * Double#NaN} when inactive.
     */
    public double cpuTotalMs() {
        return cpuTotalMs;
    }

    /** Returns the active {@link DebugViewMode} for this frame. */
    public DebugViewMode activeMode() {
        return activeMode;
    }

    /** Returns whether F10 Vanilla pixel-diff comparison is active this frame. */
    public boolean diffCompare() {
        return diffCompare;
    }

    /** Returns the active orthogonal {@link RenderDebugFilter} for this frame. */
    public RenderDebugFilter renderDebugFilter() {
        return renderDebugFilter;
    }

    /**
     * Returns {@code true} when world/LOD streaming and arena evictions are frozen for this frame.
     */
    public boolean streamingFrozen() {
        return streamingFrozen;
    }

    /**
     * Returns the locked freeze origin X coordinate (valid when {@link #streamingFrozen()} is
     * {@code true}).
     */
    public double freezeOriginX() {
        return freezeOriginX;
    }

    /**
     * Returns the locked freeze origin Y coordinate (valid when {@link #streamingFrozen()} is
     * {@code true}).
     */
    public double freezeOriginY() {
        return freezeOriginY;
    }

    /**
     * Returns the locked freeze origin Z coordinate (valid when {@link #streamingFrozen()} is
     * {@code true}).
     */
    public double freezeOriginZ() {
        return freezeOriginZ;
    }

    /**
     * Returns the current frame's {@link RenderpearlCameraExtractor.CapturedCameraFrame}, or {@code
     * null}.
     */
    public RenderpearlCameraExtractor.CapturedCameraFrame cameraFrame() {
        return cameraFrame;
    }

    /**
     * Returns the current frame's {@link SkyAndCloudExtractor.CapturedSkyCloudState}, or {@code
     * null}.
     */
    public SkyAndCloudExtractor.CapturedSkyCloudState skyCloudState() {
        return skyCloudState;
    }

    /** Returns the Stream 2 world dynamic quad count uploaded this frame. */
    public int dynamicQuadCount() {
        return dynamicQuadCount;
    }

    /** Returns the starting quad offset of the first-person hand sub-frame. */
    public int handQuadOffset() {
        return handQuadOffset;
    }

    /** Returns the quad count of the first-person hand sub-frame. */
    public int handQuadCount() {
        return handQuadCount;
    }

    /** Returns the solved adaptive heavy-tile chunk quad threshold. */
    public int heavyTileChunkQuads() {
        return heavyTileChunkQuads;
    }

    /** Returns the solved adaptive opaque micro-quad pixel threshold. */
    public int microMaxPixels() {
        return microMaxPixels;
    }

    /** Returns the solved adaptive cutout micro-quad pixel threshold. */
    public int microCutoutMaxPixels() {
        return microCutoutMaxPixels;
    }

    /** Returns instantaneous camera angular velocity ({@code deg/s}) sampled in Stage 1. */
    public float angularVelocityDegPerSec() {
        return angularVelocityDegPerSec;
    }

    /**
     * Records whether the camera sits beneath a solid cave roof for under-roof {@code L1}
     * suppression.
     */
    public void setCameraUnderSolidRoof(boolean underSolidRoof) {
        this.cameraUnderSolidRoof = underSolidRoof;
    }

    /**
     * Returns {@code true} when the camera sits beneath a solid roof ({@code bfsRadius} {@code L1}
     * suppression).
     */
    public boolean cameraUnderSolidRoof() {
        return cameraUnderSolidRoof;
    }
}
