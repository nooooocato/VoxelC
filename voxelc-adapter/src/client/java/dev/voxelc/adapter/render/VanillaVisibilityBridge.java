package dev.voxelc.adapter.render;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.SectionPos;

/**
 * Primary-camera native visibility dispatcher backed by {@link SectionVisibilityTraverser}
 * (zero-allocation synchronous CPU BFS with 15-bit cave culling and far/LOD frustum bypass, FR-4.3),
 * plus pre-takeover readiness coverage and vanilla compile short-circuit helpers.
 */
final class VanillaVisibilityBridge {

    static final int MAX_RECOVERY_PER_FRAME = 12;
    static final int MAX_VANILLA_REDRAW_PER_FRAME = 64;
    static final long RECOVERY_COOLDOWN_FRAMES = 60L;
    private static final int MAX_COOLDOWN_ENTRIES = 4096;

    @FunctionalInterface
    interface SectionCoordPredicate {
        boolean test(int sx, int sy, int sz);
    }

    @FunctionalInterface
    interface SectionRecoveryAction {
        void recover(int sx, int sy, int sz);
    }

    private final SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
    private final float[] lastCleanFrustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private final Long2LongOpenHashMap recoveryCooldownByNode = createCooldownMap();
    private double lastCleanCamX = Double.NaN;
    private double lastCleanCamY = Double.NaN;
    private double lastCleanCamZ = Double.NaN;
    private int lastCleanMaxDist = -1;
    private long lastCleanArenaVersion = -1L;
    private boolean lastCleanBypassCaveCulling;
    private int lastDispatchedCount = -1;
    private boolean lastDispatchWasClean;
    private boolean lastTraversalCappedRecovery;
    private long lastRecoveryFrame = Long.MIN_VALUE;
    private boolean nativeVisibilityEnabled = true;

    private static Long2LongOpenHashMap createCooldownMap() {
        Long2LongOpenHashMap map = new Long2LongOpenHashMap(256);
        map.defaultReturnValue(Long.MIN_VALUE);
        return map;
    }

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
        lastDispatchedCount = -1;
        lastDispatchWasClean = false;
        lastTraversalCappedRecovery = false;
        lastRecoveryFrame = Long.MIN_VALUE;
        recoveryCooldownByNode.clear();
    }

    /**
     * Resolves effective {@code hiZParams.x} mode respecting {@code config.twoPhaseHiZEnabled()}.
     */
    static int resolveEffectiveHiZMode(boolean twoPhaseHiZEnabled, boolean hiZPyramidPrimed) {
        return (twoPhaseHiZEnabled && hiZPyramidPrimed) ? 1 : 0;
    }

    /**
     * Returns {@code true} when {@code twoPhaseHiZEnabled} transitions from {@code false} to {@code true},
     * requiring one clean Phase-1 priming frame before Phase 2 activates.
     */
    static boolean shouldResetHiZPrimeOnToggle(boolean previousEnabled, boolean currentEnabled) {
        return !previousEnabled && currentEnabled;
    }

    /** Snapshot of visible non-empty frustum coverage in {@link VmaRegionArena}. */
    record VisibleCoverage(int visibleNonEmptyCount, int visibleResidentCount, int nearMissingCount) {
        boolean isNearReadyAndCovered(int minCoveragePercent) {
            if (visibleNonEmptyCount <= 0) {
                return false;
            }
            return nearMissingCount == 0
                    && (visibleResidentCount * 100L) >= ((long) visibleNonEmptyCount * minCoveragePercent);
        }
    }

    /**
     * Measures how many of Minecraft's currently visible non-empty sections are already resident
     * in {@code arena}, plus how many near-camera visible sections (within {@code nearRadius}) are
     * still missing (used only for initial world-load takeover readiness gating).
     */
    VisibleCoverage measureVisibleCoverage(
            Minecraft mc,
            VmaRegionArena arena,
            int camSecX,
            int camSecY,
            int camSecZ,
            int nearRadius
    ) {
        if (mc == null || mc.levelRenderer == null || arena == null) {
            return new VisibleCoverage(0, 0, 0);
        }
        ObjectArrayList<SectionRenderDispatcher.RenderSection> visible = mc.levelRenderer.visibleSections();
        if (visible == null || visible.isEmpty()) {
            return new VisibleCoverage(0, 0, 0);
        }
        int nonEmpty = 0;
        int resident = 0;
        int nearMissing = 0;
        for (int i = 0, n = visible.size(); i < n; i++) {
            SectionRenderDispatcher.RenderSection rs = visible.get(i);
            if (rs == null) {
                continue;
            }
            SectionMesh mesh = rs.getSectionMesh();
            long node = rs.getSectionNode();
            boolean nonEmptySection = (mesh != null && mesh.hasRenderableLayers())
                    || dev.voxelc.adapter.world.SectionCompileHooks.isSectionKnownNonEmpty(node);
            if (!nonEmptySection) {
                continue;
            }
            nonEmpty++;
            int sx = SectionPos.x(node);
            int sy = SectionPos.y(node);
            int sz = SectionPos.z(node);
            if (arena.containsSection(sx, sy, sz)) {
                resident++;
            } else {
                int dist = Math.max(Math.abs(sx - camSecX), Math.max(Math.abs(sy - camSecY), Math.abs(sz - camSecZ)));
                if (dist <= nearRadius) {
                    nearMissing++;
                }
            }
        }
        return new VisibleCoverage(nonEmpty, resident, nearMissing);
    }

    /**
     * Runs synchronous front-to-back CPU BFS via {@link SectionVisibilityTraverser} on the exact
     * current-frame camera and frustum (zero {@code LevelRenderer.visibleSections()} allow-list,
     * zero dirty-recovery loop).
     *
     * @return dispatched slot count in {@code [0, PrimId.MAX_RESIDENT_SECTIONS]}, or {@code -1} to
     * fall back to full-arena {@code SectionSortOrder}
     */
    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots
    ) {
        return preparePrimaryCameraDispatch(
                arena, maxFrustumDistance, frustumPlanes, camX, camY, camZ, outSlots,
                0L, null, null);
    }

    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            long frameIndex,
            SectionCoordPredicate trackedPredicate,
            SectionRecoveryAction recoveryAction
    ) {
        return preparePrimaryCameraDispatch(
                arena, maxFrustumDistance, frustumPlanes, camX, camY, camZ, outSlots,
                frameIndex, trackedPredicate, recoveryAction, false);
    }

    int preparePrimaryCameraDispatch(
            VmaRegionArena arena,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            long frameIndex,
            SectionCoordPredicate trackedPredicate,
            SectionRecoveryAction recoveryAction,
            boolean bypassCaveCulling
    ) {
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        Objects.requireNonNull(outSlots, "outSlots");
        if (!nativeVisibilityEnabled) {
            return -1;
        }
        long arenaVer = arena.mutationVersion();
        boolean needsRecoveryFollowUp = recoveryAction != null
                && lastTraversalCappedRecovery
                && (frameIndex - lastRecoveryFrame) >= 2L;
        if (!needsRecoveryFollowUp
                && lastCleanBypassCaveCulling == bypassCaveCulling
                && !isDispatchDirty(frustumPlanes, maxFrustumDistance, camX, camY, camZ, arenaVer)
                && lastDispatchedCount >= 0) {
            lastDispatchWasClean = true;
            return lastDispatchedCount;
        }
        lastDispatchWasClean = false;
        lastCleanBypassCaveCulling = bypassCaveCulling;

        if (recoveryCooldownByNode.size() > MAX_COOLDOWN_ENTRIES) {
            recoveryCooldownByNode.clear();
        }
        int[] recoveredCount = {0};
        SectionVisibilityTraverser.MissingSectionVisitor missingVisitor = (recoveryAction == null || bypassCaveCulling)
                ? null
                : (sx, sy, sz) -> {
                    long node = SectionPos.asLong(sx, sy, sz);
                    if (!SectionCompileHooks.isSectionKnownNonEmpty(node)) {
                        return true;
                    }
                    if (trackedPredicate != null && trackedPredicate.test(sx, sy, sz)) {
                        return true;
                    }
                    long prevFrame = recoveryCooldownByNode.get(node);
                    if (prevFrame != Long.MIN_VALUE && (frameIndex - prevFrame) < RECOVERY_COOLDOWN_FRAMES) {
                        return true;
                    }
                    recoveryCooldownByNode.put(node, frameIndex);
                    recoveryAction.recover(sx, sy, sz);
                    recoveredCount[0]++;
                    return recoveredCount[0] < MAX_RECOVERY_PER_FRAME;
                };

        int bfsMaxDist = Math.min(Math.max(1, maxFrustumDistance), SectionVisibilityTraverser.MAX_BFS_DISTANCE);
        int count = traverser.traverse(
                arena,
                frustumPlanes,
                camX,
                camY,
                camZ,
                bfsMaxDist,
                Math.max(1, maxFrustumDistance),
                outSlots,
                missingVisitor,
                bypassCaveCulling
        );
        if (bypassCaveCulling && recoveryAction != null) {
            recoveredCount[0] = recoverMissingInBypassMode(
                    arena, Math.max(1, maxFrustumDistance), frustumPlanes,
                    camX, camY, camZ, frameIndex, trackedPredicate, recoveryAction);
        }
        lastTraversalCappedRecovery = recoveredCount[0] >= MAX_RECOVERY_PER_FRAME;
        if (recoveredCount[0] > 0) {
            lastRecoveryFrame = frameIndex;
        }
        markDispatchClean(frustumPlanes, maxFrustumDistance, camX, camY, camZ, arenaVer);
        lastDispatchedCount = count;
        return count;
    }

    private final long[] bypassRecoveryNodes = new long[MAX_RECOVERY_PER_FRAME];
    private final long[] bypassRecoveryDistSq = new long[MAX_RECOVERY_PER_FRAME];

    private int recoverMissingInBypassMode(
            VmaRegionArena arena,
            int maxDist,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            long frameIndex,
            SectionCoordPredicate trackedPredicate,
            SectionRecoveryAction recoveryAction
    ) {
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int[] selected = {0};
        long[] worstDistSq = {Long.MIN_VALUE};
        int[] worstIdx = {0};

        SectionCompileHooks.forEachKnownNonEmpty(node -> {
            int sx = SectionPos.x(node);
            int sz = SectionPos.z(node);
            int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
            if (chebXz > maxDist) {
                return;
            }
            int sy = SectionPos.y(node);
            if (arena.containsSection(sx, sy, sz)) {
                return;
            }
            if (trackedPredicate != null && trackedPredicate.test(sx, sy, sz)) {
                return;
            }
            long prevFrame = recoveryCooldownByNode.get(node);
            if (prevFrame != Long.MIN_VALUE && (frameIndex - prevFrame) < RECOVERY_COOLDOWN_FRAMES) {
                return;
            }
            long dx = (long) sx - camSecX;
            long dy = (long) sy - camSecY;
            long dz = (long) sz - camSecZ;
            long distSq = dx * dx + dy * dy + dz * dz;
            if (selected[0] == MAX_RECOVERY_PER_FRAME && distSq >= worstDistSq[0]) {
                return;
            }
            if (chebXz > 1 && !SectionFrustumCuller.intersectsSection(
                    frustumPlanes, sx, sy, sz, camX, camY, camZ)) {
                return;
            }
            if (selected[0] < MAX_RECOVERY_PER_FRAME) {
                int idx = selected[0]++;
                bypassRecoveryNodes[idx] = node;
                bypassRecoveryDistSq[idx] = distSq;
                if (distSq > worstDistSq[0]) {
                    worstDistSq[0] = distSq;
                    worstIdx[0] = idx;
                }
            } else {
                bypassRecoveryNodes[worstIdx[0]] = node;
                bypassRecoveryDistSq[worstIdx[0]] = distSq;
                long newWorst = -1L;
                int newWorstIdx = 0;
                for (int i = 0; i < MAX_RECOVERY_PER_FRAME; i++) {
                    if (bypassRecoveryDistSq[i] > newWorst) {
                        newWorst = bypassRecoveryDistSq[i];
                        newWorstIdx = i;
                    }
                }
                worstDistSq[0] = newWorst;
                worstIdx[0] = newWorstIdx;
            }
        });

        int count = selected[0];
        for (int i = 0; i < count; i++) {
            long node = bypassRecoveryNodes[i];
            recoveryCooldownByNode.put(node, frameIndex);
            recoveryAction.recover(SectionPos.x(node), SectionPos.y(node), SectionPos.z(node));
        }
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
            long arenaMutationVersion
    ) {
        if (lastCleanMaxDist != maxFrustumDistance
                || lastCleanArenaVersion != arenaMutationVersion
                || Double.compare(lastCleanCamX, camX) != 0
                || Double.compare(lastCleanCamY, camY) != 0
                || Double.compare(lastCleanCamZ, camZ) != 0) {
            return true;
        }
        return Arrays.mismatch(
                lastCleanFrustumPlanes, 0, SectionFrustumCuller.FRUSTUM_PLANE_FLOATS,
                frustumPlanes, 0, SectionFrustumCuller.FRUSTUM_PLANE_FLOATS) >= 0;
    }

    void markDispatchClean(
            float[] frustumPlanes,
            int maxFrustumDistance,
            double camX,
            double camY,
            double camZ,
            long arenaMutationVersion
    ) {
        System.arraycopy(frustumPlanes, 0, lastCleanFrustumPlanes, 0, SectionFrustumCuller.FRUSTUM_PLANE_FLOATS);
        lastCleanMaxDist = maxFrustumDistance;
        lastCleanCamX = camX;
        lastCleanCamY = camY;
        lastCleanCamZ = camZ;
        lastCleanArenaVersion = arenaMutationVersion;
    }

    static boolean updateVanillaCompileShortCircuit(
            DebugViewMode currentMode,
            boolean backendActive,
            boolean vanillaSuppressionEffective,
            boolean diffCompareActive,
            boolean terrainReadyForTakeover,
            boolean wasShortCircuited,
            Runnable fallbackRebuild) {
        boolean vanillaSuppressed = currentMode.isEnabled() && backendActive && vanillaSuppressionEffective;
        boolean nowShortCircuited = dev.voxelc.adapter.world.SectionCompileHooks.shouldShortCircuitVanillaCompile(
                vanillaSuppressed, terrainReadyForTakeover, diffCompareActive);
        dev.voxelc.adapter.world.SectionCompileHooks.setVanillaCompileShortCircuited(nowShortCircuited);
        if (!nowShortCircuited && (wasShortCircuited || SectionCompileHooks.hasShortCircuitedSections())) {
            // Pace vanilla rebuilds to at most MAX_VANILLA_REDRAW_PER_FRAME per frame so toggling
            // F10 Diff View never floods Worker-Main and deadlocks PipelineCache.get().
            long[] shortCircuited = SectionCompileHooks.drainShortCircuitedSections(MAX_VANILLA_REDRAW_PER_FRAME);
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
                } catch (Throwable ignored) {
                }
            }
            if (wasShortCircuited && !dirtiedTargeted && fallbackRebuild != null) {
                fallbackRebuild.run();
            }
        }
        return nowShortCircuited;
    }
}
