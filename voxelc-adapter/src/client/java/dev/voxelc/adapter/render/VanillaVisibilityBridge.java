package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.visibility.CameraView;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;

/**
 * Primary-camera native visibility dispatcher backed by stateless {@link CameraView} and {@link
 * SectionVisibilityTraverser} ({@code FR-4}), supporting automatic masking of {@code LOD >= 1}
 * Clipmap rings during {@code F10} Diff View and vanilla compile short-circuit transitions.
 */
final class VanillaVisibilityBridge {

    static final int MAX_VANILLA_REDRAW_PER_FRAME = 64;

    /**
     * Cosine of 15 degrees: bypass Phase-1 Hi-Z when frame-to-frame camera rotation exceeds 15 deg.
     */
    static final float HIZ_ROTATION_BYPASS_COS = (float) Math.cos(Math.toRadians(15.0));

    private final SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
    private final float[] lastCleanFrustumPlanes =
            new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private double lastCleanCamX = Double.NaN;
    private double lastCleanCamY = Double.NaN;
    private double lastCleanCamZ = Double.NaN;
    private int lastCleanMaxDist = -1;
    private long lastCleanArenaVersion = -1L;
    private boolean lastCleanBypassCaveCulling;
    private boolean lastCleanUnderSolidRoof;
    private RenderDebugFilter lastCleanRenderFilter = RenderDebugFilter.ALL;
    private int lastDispatchedCount = -1;
    private boolean lastDispatchWasClean;
    private boolean nativeVisibilityEnabled = true;

    VanillaVisibilityBridge() {}

    VanillaVisibilityBridge(SectionCompileHooks ignored) {}

    boolean isNativeVisibilityEnabled() {
        return nativeVisibilityEnabled;
    }

    void setNativeVisibilityEnabled(boolean enabled) {
        this.nativeVisibilityEnabled = enabled;
    }

    /** Resets cached visibility state on world switch. */
    void reset() {
        lastCleanCamX = Double.NaN;
        lastCleanCamY = Double.NaN;
        lastCleanCamZ = Double.NaN;
        lastCleanMaxDist = -1;
        lastCleanArenaVersion = -1L;
        lastCleanBypassCaveCulling = false;
        lastCleanUnderSolidRoof = false;
        lastCleanRenderFilter = RenderDebugFilter.ALL;
        lastDispatchedCount = -1;
        lastDispatchWasClean = false;
    }

    /**
     * Resolves effective {@code hiZParams.x} mode respecting {@code config.twoPhaseHiZEnabled()}.
     */
    static int resolveEffectiveHiZMode(boolean twoPhaseHiZEnabled, boolean hiZPyramidPrimed) {
        return (twoPhaseHiZEnabled && hiZPyramidPrimed) ? 1 : 0;
    }

    /**
     * Resolves effective {@code hiZParams.x} mode, bypassing Phase-1 Hi-Z when {@code dot(currFwd,
     * prevFwd) < cos(15 deg)}.
     */
    static int resolveEffectiveHiZMode(
            boolean twoPhaseHiZEnabled, boolean hiZPyramidPrimed, float fwdDot) {
        if (!twoPhaseHiZEnabled
                || !hiZPyramidPrimed
                || !Float.isFinite(fwdDot)
                || fwdDot < HIZ_ROTATION_BYPASS_COS) {
            return 0;
        }
        return 1;
    }

    /**
     * Returns {@code true} when {@code twoPhaseHiZEnabled} transitions from {@code false} to {@code
     * true}, requiring one clean Phase-1 priming frame before Phase 2 activates.
     */
    static boolean shouldResetHiZPrimeOnToggle(boolean previousEnabled, boolean currentEnabled) {
        return !previousEnabled && currentEnabled;
    }

    /**
     * Runs synchronous front-to-back CPU BFS via {@link SectionVisibilityTraverser} over a
     * stateless {@link CameraView}, automatically masking {@code LOD >= 1} Clipmap rings when
     * {@code maskFarLodRings} is {@code true} ({@code F10} Diff View).
     *
     * @return dispatched slot count in {@code [0, outSlots.length]}, or {@code -1} to fall back to
     *     full-arena {@code SectionSortOrder}
     */
    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots) {
        return preparePrimaryCameraDispatch(
                arena, maxFrustumDistance, frustumPlanes, camX, camY, camZ, outSlots, false, false);
    }

    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            boolean bypassCaveCulling,
            boolean maskFarLodRings) {
        return preparePrimaryCameraDispatch(
                arena,
                maxFrustumDistance,
                frustumPlanes,
                camX,
                camY,
                camZ,
                outSlots,
                bypassCaveCulling,
                maskFarLodRings,
                0.0f);
    }

    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            boolean bypassCaveCulling,
            boolean maskFarLodRings,
            float angularVelocityDegPerSec) {
        return preparePrimaryCameraDispatch(
                arena,
                SectionVisibilityTraverser.MAX_BFS_DISTANCE,
                maxFrustumDistance,
                frustumPlanes,
                camX,
                camY,
                camZ,
                outSlots,
                bypassCaveCulling,
                maskFarLodRings,
                angularVelocityDegPerSec);
    }

    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxBfsRadiusCap,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            boolean bypassCaveCulling,
            boolean maskFarLodRings,
            float angularVelocityDegPerSec) {
        return preparePrimaryCameraDispatch(
                arena,
                maxBfsRadiusCap,
                maxFrustumDistance,
                frustumPlanes,
                camX,
                camY,
                camZ,
                outSlots,
                bypassCaveCulling,
                RenderDebugFilter.forDiffCompare(maskFarLodRings),
                angularVelocityDegPerSec);
    }

    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxBfsRadiusCap,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            boolean bypassCaveCulling,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec) {
        return preparePrimaryCameraDispatch(
                arena,
                maxBfsRadiusCap,
                maxFrustumDistance,
                frustumPlanes,
                camX,
                camY,
                camZ,
                outSlots,
                bypassCaveCulling,
                renderFilter,
                angularVelocityDegPerSec,
                false);
    }

    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxBfsRadiusCap,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            boolean bypassCaveCulling,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec,
            boolean cameraUnderSolidRoof) {
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        Objects.requireNonNull(outSlots, "outSlots");
        if (!nativeVisibilityEnabled) {
            return -1;
        }
        RenderDebugFilter effectiveFilter =
                renderFilter != null ? renderFilter : RenderDebugFilter.ALL;
        long arenaVer = arena.mutationVersion();
        if (lastCleanBypassCaveCulling == bypassCaveCulling
                && lastCleanUnderSolidRoof == cameraUnderSolidRoof
                && (lastCleanRenderFilter == effectiveFilter
                        || lastCleanRenderFilter.equals(effectiveFilter))
                && !isDispatchDirty(frustumPlanes, maxFrustumDistance, camX, camY, camZ, arenaVer)
                && lastDispatchedCount >= 0) {
            lastDispatchWasClean = true;
            return lastDispatchedCount;
        }
        lastDispatchWasClean = false;
        lastCleanBypassCaveCulling = bypassCaveCulling;
        lastCleanUnderSolidRoof = cameraUnderSolidRoof;
        lastCleanRenderFilter = effectiveFilter;

        int safeMaxDist = Math.max(1, maxFrustumDistance);
        int bfsCap = Math.clamp(maxBfsRadiusCap, 1, SectionVisibilityTraverser.MAX_BFS_DISTANCE);
        int bfsMaxDist = Math.min(safeMaxDist, bfsCap);
        CameraView view =
                CameraView.of(
                        camX,
                        camY,
                        camZ,
                        frustumPlanes,
                        bfsMaxDist,
                        safeMaxDist,
                        bypassCaveCulling,
                        effectiveFilter,
                        angularVelocityDegPerSec,
                        cameraUnderSolidRoof);
        int count = traverser.traverse(arena, view, outSlots);
        markDispatchClean(frustumPlanes, maxFrustumDistance, camX, camY, camZ, arenaVer);
        lastDispatchedCount = count;
        return count;
    }

    boolean wasLastDispatchClean() {
        return lastDispatchWasClean;
    }

    boolean isDispatchDirty(
            float[] frustumPlanes,
            int maxFrustumDistance,
            double camX,
            double camY,
            double camZ,
            long arenaMutationVersion) {
        if (lastCleanMaxDist != maxFrustumDistance
                || lastCleanArenaVersion != arenaMutationVersion
                || Double.compare(lastCleanCamX, camX) != 0
                || Double.compare(lastCleanCamY, camY) != 0
                || Double.compare(lastCleanCamZ, camZ) != 0) {
            return true;
        }
        return Arrays.mismatch(
                        lastCleanFrustumPlanes,
                        0,
                        SectionFrustumCuller.FRUSTUM_PLANE_FLOATS,
                        frustumPlanes,
                        0,
                        SectionFrustumCuller.FRUSTUM_PLANE_FLOATS)
                >= 0;
    }

    void markDispatchClean(
            float[] frustumPlanes,
            int maxFrustumDistance,
            double camX,
            double camY,
            double camZ,
            long arenaMutationVersion) {
        System.arraycopy(
                frustumPlanes,
                0,
                lastCleanFrustumPlanes,
                0,
                SectionFrustumCuller.FRUSTUM_PLANE_FLOATS);
        lastCleanMaxDist = maxFrustumDistance;
        lastCleanCamX = camX;
        lastCleanCamY = camY;
        lastCleanCamZ = camZ;
        lastCleanArenaVersion = arenaMutationVersion;
    }

    static boolean updateVanillaCompileShortCircuit(
            SectionCompileHooks sectionCompileHooks,
            DebugViewMode currentMode,
            boolean backendActive,
            boolean vanillaSuppressionEffective,
            boolean diffCompareActive,
            boolean terrainReadyForTakeover,
            boolean wasShortCircuited,
            Runnable fallbackRebuild) {
        boolean vanillaSuppressed =
                currentMode.isEnabled() && backendActive && vanillaSuppressionEffective;
        boolean nowShortCircuited =
                SectionCompileHooks.shouldShortCircuitVanillaCompile(
                        vanillaSuppressed, terrainReadyForTakeover, diffCompareActive);
        sectionCompileHooks.setVanillaCompileShortCircuited(nowShortCircuited);
        if (!nowShortCircuited
                && (wasShortCircuited || sectionCompileHooks.hasShortCircuitedSections())) {
            // Pace vanilla rebuilds to at most MAX_VANILLA_REDRAW_PER_FRAME per frame so toggling
            // F10 Diff View never floods Worker-Main and deadlocks PipelineCache.get().
            long[] shortCircuited =
                    sectionCompileHooks.drainShortCircuitedSections(MAX_VANILLA_REDRAW_PER_FRAME);
            boolean dirtiedTargeted = false;
            if (shortCircuited.length > 0) {
                try {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null && mc.level != null) {
                        for (long node : shortCircuited) {
                            int sx = SectionPos.x(node);
                            int sy = SectionPos.y(node);
                            int sz = SectionPos.z(node);
                            mc.level.setSectionRangeDirty(sx, sy, sz, sx, sy, sz);
                        }
                        dirtiedTargeted = true;
                    }
                } catch (Throwable _) {
                    // Fall back to full rebuild when targeted section dirtying is unavailable
                }
            }
            if (wasShortCircuited && !dirtiedTargeted && fallbackRebuild != null) {
                fallbackRebuild.run();
            }
        }
        return nowShortCircuited;
    }
}
