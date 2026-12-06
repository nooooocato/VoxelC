package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.Arrays;
import net.minecraft.client.renderer.Projection;
import org.joml.Matrix4f;

/**
 * Reusable zero-allocation per-frame context owned by {@link ClientFramePipeline} and passed
 * cleanly across all 4 frame stages and {@link GpuRenderSession}.
 *
 * <p>Replaces scattered per-frame mailbox fields on {@link RenderpearlCameraExtractor},
 * {@link SkyAndCloudExtractor}, and the legacy GPU bridge, while reusing {@link Matrix4f} and
 * {@code float[24]} frustum plane buffers across frames with zero hot-path heap allocation.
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
    private boolean windowIconified;
    private long frameIndex;
    private float elapsedSeconds;
    private double frameIntervalMs;
    private double cpuTotalMs = Double.NaN;
    private DebugViewMode activeMode = DebugViewMode.OFF;
    private boolean diffCompare;

    private RenderpearlCameraExtractor.CapturedCameraFrame cameraFrame;
    private SkyAndCloudExtractor.CapturedSkyCloudState skyCloudState;

    private boolean stage1Prepared;
    private boolean stage2Executed;
    private boolean sectionsDrainedThisFrame;
    private boolean vanillaSolidPrepassed;
    private int dynamicQuadCount;
    private int handQuadOffset;
    private int handQuadCount;

    private int heavyTileChunkQuads = 512;
    private int microMaxPixels = RenderpearlCameraExtractor.DEFAULT_MICRO_MAX_PIXELS;
    private int microCutoutMaxPixels = RenderpearlCameraExtractor.DEFAULT_MICRO_CUTOUT_MAX_PIXELS;

    /**
     * Returns whether the real-time Vanilla pixel-diff heatmap is active:
     * active only in {@link DebugViewMode#SHADED} when F10 is toggled ON.
     */
    public static boolean isDiffCompareActive(DebugViewMode mode, TerrainConfig config) {
        return mode == DebugViewMode.SHADED && config != null && config.suppressVanillaFullBlocks();
    }

    /** Copies {@code projection} into the reusable level projection matrix (zero heap allocation). */
    public void captureLevelProjection(Matrix4f projection) {
        if (projection != null) {
            this.levelProjection.set(projection);
            this.hasLevelProjection = true;
        }
    }

    /** Copies {@code projection}'s matrix into the reusable HUD projection matrix (zero heap allocation). */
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
            float elapsedSeconds
    ) {
        this.frameIndex = frameIndex;
        this.viewportWidth = Math.max(0, viewportWidth);
        this.viewportHeight = Math.max(0, viewportHeight);
        this.windowIconified = windowIconified;
        this.activeMode = activeMode != null ? activeMode : DebugViewMode.OFF;
        this.diffCompare = diffCompare;
        this.elapsedSeconds = elapsedSeconds;
        this.frameIntervalMs = 0.0;
        this.cpuTotalMs = Double.NaN;
        this.stage1Prepared = false;
        this.stage2Executed = false;
        this.sectionsDrainedThisFrame = false;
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
            float elapsedSeconds
    ) {
        this.viewportWidth = Math.max(0, viewportWidth);
        this.viewportHeight = Math.max(0, viewportHeight);
        this.windowIconified = this.viewportWidth <= 0 || this.viewportHeight <= 0;
        this.activeMode = activeMode != null ? activeMode : DebugViewMode.OFF;
        this.diffCompare = diffCompare;
        this.elapsedSeconds = elapsedSeconds;
    }

    /**
     * Records the current frame's {@link RenderpearlCameraExtractor.CapturedCameraFrame} and
     * immediately extracts its 6 normalized Reversed-Z frustum planes into the reusable array.
     */
    public void setCameraFrame(RenderpearlCameraExtractor.CapturedCameraFrame frame) {
        this.cameraFrame = frame;
        if (frame != null) {
            RenderpearlCameraExtractor.extractReversedZFrustumPlanes(frame.camRelViewProj(), this.frustumPlanes);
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
    public void setAdaptiveParams(int heavyTileChunkQuads, int microMaxPixels, int microCutoutMaxPixels) {
        this.heavyTileChunkQuads = heavyTileChunkQuads;
        this.microMaxPixels = microMaxPixels;
        this.microCutoutMaxPixels = microCutoutMaxPixels;
    }

    public void markStage1Prepared() {
        this.stage1Prepared = true;
    }

    public boolean isStage1Prepared() {
        return stage1Prepared;
    }

    public void markStage2Executed(double frameIntervalMs, double cpuTotalMs) {
        this.stage2Executed = true;
        this.frameIntervalMs = frameIntervalMs;
        this.cpuTotalMs = cpuTotalMs;
    }

    public boolean isStage2Executed() {
        return stage2Executed;
    }

    public void markSectionsDrained() {
        this.sectionsDrainedThisFrame = true;
    }

    public boolean sectionsDrainedThisFrame() {
        return sectionsDrainedThisFrame;
    }

    public void markVanillaSolidPrepassed() {
        this.vanillaSolidPrepassed = true;
    }

    public boolean consumeVanillaSolidPrepassed() {
        boolean was = this.vanillaSolidPrepassed;
        this.vanillaSolidPrepassed = false;
        return was;
    }

    public boolean isVanillaSolidPrepassed() {
        return vanillaSolidPrepassed;
    }

    public void setDynamicQuadCount(int dynamicQuadCount) {
        this.dynamicQuadCount = Math.max(0, dynamicQuadCount);
    }

    public void setHandQuadRange(int handQuadOffset, int handQuadCount) {
        this.handQuadOffset = Math.max(0, handQuadOffset);
        this.handQuadCount = Math.max(0, handQuadCount);
    }

    /** Resets per-frame transient flags/counters at Stage 4 exit while retaining world camera/sky snapshots. */
    public void endFrame() {
        this.stage1Prepared = false;
        this.stage2Executed = false;
        this.sectionsDrainedThisFrame = false;
        this.vanillaSolidPrepassed = false;
        this.dynamicQuadCount = 0;
        this.handQuadOffset = 0;
        this.handQuadCount = 0;
    }

    /** Clears all world-scoped camera, sky, projection, and frustum state on world unload. */
    public void resetWorld() {
        endFrame();
        this.cameraFrame = null;
        this.skyCloudState = null;
        this.hasLevelProjection = false;
        this.hasHudProjection = false;
        this.hasFrustumPlanes = false;
        Arrays.fill(this.frustumPlanes, 0.0f);
    }

    public float[] frustumPlanes() { return frustumPlanes; }
    public boolean hasFrustumPlanes() { return hasFrustumPlanes; }
    public int viewportWidth() { return viewportWidth; }
    public int viewportHeight() { return viewportHeight; }
    public boolean windowIconified() { return windowIconified; }
    public long frameIndex() { return frameIndex; }
    public float elapsedSeconds() { return elapsedSeconds; }
    public double frameIntervalMs() { return frameIntervalMs; }
    public double cpuTotalMs() { return cpuTotalMs; }
    public DebugViewMode activeMode() { return activeMode; }
    public boolean diffCompare() { return diffCompare; }
    public RenderpearlCameraExtractor.CapturedCameraFrame cameraFrame() { return cameraFrame; }
    public SkyAndCloudExtractor.CapturedSkyCloudState skyCloudState() { return skyCloudState; }
    public int dynamicQuadCount() { return dynamicQuadCount; }
    public int handQuadOffset() { return handQuadOffset; }
    public int handQuadCount() { return handQuadCount; }
    public int heavyTileChunkQuads() { return heavyTileChunkQuads; }
    public int microMaxPixels() { return microMaxPixels; }
    public int microCutoutMaxPixels() { return microCutoutMaxPixels; }
}
