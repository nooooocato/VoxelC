package dev.voxelc.adapter.render;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.arena.VmaRegionArena.ResidentSection;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.SectionPos;

/**
 * Primary-camera-only hybrid visibility bridge combining Minecraft's {@code LevelRenderer.visibleSections()}
 * (within {@code effectiveRenderDistance}) with GPU frustum filtering for resident sections beyond
 * vanilla render distance, plus budgeted missing-section recovery after 180° turns.
 */
final class VanillaVisibilityBridge {

    static final long DEFAULT_RECOVERY_COOLDOWN_FRAMES = 30L;

    private final boolean[] seenSlots = new boolean[PrimId.MAX_RESIDENT_SECTIONS];
    private final long[] sortKeys = new long[PrimId.MAX_RESIDENT_SECTIONS];
    private long[] frameVisibleNodes = new long[2048];
    private long[] frameNonEmptyVisibleNodes = new long[2048];
    private final Long2LongOpenHashMap recoveryCooldownByNode = new Long2LongOpenHashMap();
    private final List<SectionKey> frameVisibleKeys = new ArrayList<>(1024);
    private long[] lastCleanNodes = new long[0];
    private int lastCleanNodeCount = -1;
    private double lastCleanCamX = Double.NaN;
    private double lastCleanCamY = Double.NaN;
    private double lastCleanCamZ = Double.NaN;
    private long lastCleanArenaVersion = -1L;
    private int lastDispatchedCount = -1;
    private boolean lastDispatchWasClean;
    private boolean hybridCpuOcclusionEnabled = true;

    boolean isHybridCpuOcclusionEnabled() {
        return hybridCpuOcclusionEnabled;
    }

    void setHybridCpuOcclusionEnabled(boolean enabled) {
        this.hybridCpuOcclusionEnabled = enabled;
    }

    /** Resets cached visibility state and recovery cooldowns on world switch. */
    void reset() {
        recoveryCooldownByNode.clear();
        lastCleanNodeCount = -1;
        lastCleanArenaVersion = -1L;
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
     * Returns {@code true} when {@code twoPhaseHiZEnabled} transitions from {@code false} to {@code true},
     * requiring one clean Phase-1 priming frame before Phase 2 activates.
     */
    static boolean shouldResetHiZPrimeOnToggle(boolean previousEnabled, boolean currentEnabled) {
        return !previousEnabled && currentEnabled;
    }

    /** Predicate checking whether a section is already queued/in-flight/pending in the coordinator. */
    @FunctionalInterface
    interface SectionTrackedPredicate {
        boolean isTracked(int sectionX, int sectionY, int sectionZ);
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
     * still missing.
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
     * Captures primary-camera {@code LevelRenderer.visibleSections()}, selects compact front-to-back
     * resident slots, and requests budgeted re-extraction for missing non-empty visible sections.
     *
     * @return dispatched slot count in {@code [0, PrimId.MAX_RESIDENT_SECTIONS]}, or {@code -1} to
     * fall back to full-arena {@code SectionSortOrder}
     */
    int preparePrimaryCameraDispatch(
            Minecraft mc,
            VmaRegionArena arena,
            int maxFrustumDistance,
            int maxUploadsPerFrame,
            long frameIndex,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots
    ) {
        return preparePrimaryCameraDispatch(
                mc, arena, maxFrustumDistance, maxUploadsPerFrame, frameIndex,
                frustumPlanes, camX, camY, camZ, outSlots, (_, _, _) -> false);
    }

    /**
     * Captures primary-camera {@code LevelRenderer.visibleSections()}, selects compact front-to-back
     * resident slots, and requests budgeted re-extraction for missing non-empty visible sections
     * that are not already tracked by {@code trackedPredicate}.
     */
    int preparePrimaryCameraDispatch(
            Minecraft mc,
            VmaRegionArena arena,
            int maxFrustumDistance,
            int maxUploadsPerFrame,
            long frameIndex,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots,
            SectionTrackedPredicate trackedPredicate
    ) {
        if (!hybridCpuOcclusionEnabled || mc == null || mc.levelRenderer == null || mc.options == null) {
            return -1;
        }
        LevelRenderer levelRenderer = mc.levelRenderer;
        ObjectArrayList<SectionRenderDispatcher.RenderSection> visible = levelRenderer.visibleSections();
        if (visible == null || visible.isEmpty()) {
            return -1;
        }

        int visibleCount = 0;
        int nonEmptyCount = 0;
        for (int i = 0, n = visible.size(); i < n; i++) {
            SectionRenderDispatcher.RenderSection rs = visible.get(i);
            if (rs == null) {
                continue;
            }
            long node = rs.getSectionNode();
            if (visibleCount >= frameVisibleNodes.length) {
                frameVisibleNodes = Arrays.copyOf(frameVisibleNodes, frameVisibleNodes.length * 2);
            }
            frameVisibleNodes[visibleCount++] = node;
            SectionMesh mesh = rs.getSectionMesh();
            if ((mesh != null && mesh.hasRenderableLayers())
                    || dev.voxelc.adapter.world.SectionCompileHooks.isSectionKnownNonEmpty(node)) {
                if (nonEmptyCount >= frameNonEmptyVisibleNodes.length) {
                    frameNonEmptyVisibleNodes = Arrays.copyOf(
                            frameNonEmptyVisibleNodes, frameNonEmptyVisibleNodes.length * 2);
                }
                frameNonEmptyVisibleNodes[nonEmptyCount++] = node;
            }
        }

        if (maxUploadsPerFrame > 0 && nonEmptyCount > 0 && mc.level != null) {
            collectMissingRecoveryNodes(
                    frameNonEmptyVisibleNodes,
                    nonEmptyCount,
                    arena,
                    frameIndex,
                    maxUploadsPerFrame,
                    DEFAULT_RECOVERY_COOLDOWN_FRAMES,
                    recoveryCooldownByNode,
                    trackedPredicate != null ? trackedPredicate : (_, _, _) -> false,
                    node -> mc.level.setSectionRangeDirty(
                            SectionPos.x(node), SectionPos.y(node), SectionPos.z(node),
                            SectionPos.x(node), SectionPos.y(node), SectionPos.z(node))
            );
        }

        long arenaVer = arena.mutationVersion();
        if (!isDispatchDirty(frameVisibleNodes, visibleCount, camX, camY, camZ, arenaVer)
                && lastDispatchedCount >= 0) {
            lastDispatchWasClean = true;
            return lastDispatchedCount;
        }
        lastDispatchWasClean = false;

        int effectiveRenderDistance = Math.max(1, mc.options.getEffectiveRenderDistance());
        int count = selectDispatchSlotsFromNodes(
                arena,
                frameVisibleNodes,
                visibleCount,
                effectiveRenderDistance,
                maxFrustumDistance,
                frustumPlanes,
                camX,
                camY,
                camZ,
                outSlots
        );
        if (count >= 0) {
            markDispatchClean(frameVisibleNodes, visibleCount, camX, camY, camZ, arenaVer);
            lastDispatchedCount = count;
        }
        return count;
    }

    boolean wasLastDispatchClean() {
        return lastDispatchWasClean;
    }

    boolean isDispatchDirty(
            long[] visibleNodes, int count, double camX, double camY, double camZ, long arenaMutationVersion) {
        if (lastCleanNodeCount != count
                || lastCleanArenaVersion != arenaMutationVersion
                || Double.compare(lastCleanCamX, camX) != 0
                || Double.compare(lastCleanCamY, camY) != 0
                || Double.compare(lastCleanCamZ, camZ) != 0) {
            return true;
        }
        return Arrays.mismatch(lastCleanNodes, 0, count, visibleNodes, 0, count) >= 0;
    }

    void markDispatchClean(
            long[] visibleNodes, int count, double camX, double camY, double camZ, long arenaMutationVersion) {
        if (lastCleanNodes.length < count) {
            lastCleanNodes = new long[count];
        }
        System.arraycopy(visibleNodes, 0, lastCleanNodes, 0, count);
        lastCleanNodeCount = count;
        lastCleanCamX = camX;
        lastCleanCamY = camY;
        lastCleanCamZ = camZ;
        lastCleanArenaVersion = arenaMutationVersion;
    }

    private static void collectMissingRecoveryNodes(
            long[] visibleNonEmptyNodes,
            int count,
            VmaRegionArena arena,
            long currentFrame,
            int maxUploadsPerFrame,
            long cooldownFrames,
            Long2LongOpenHashMap cooldownUntilFrame,
            SectionTrackedPredicate trackedPredicate,
            java.util.function.LongConsumer onRecover
    ) {
        if (maxUploadsPerFrame <= 0 || count <= 0) {
            return;
        }
        if (cooldownUntilFrame.size() > 2048 && (currentFrame % 60L) == 0L) {
            cooldownUntilFrame.long2LongEntrySet().removeIf(e -> e.getLongValue() <= currentFrame);
        }
        int emitted = 0;
        for (int i = 0; i < count && emitted < maxUploadsPerFrame; i++) {
            long node = visibleNonEmptyNodes[i];
            int sx = SectionPos.x(node);
            int sy = SectionPos.y(node);
            int sz = SectionPos.z(node);
            if (arena.containsSection(sx, sy, sz) || trackedPredicate.isTracked(sx, sy, sz)) {
                continue;
            }
            long until = cooldownUntilFrame.getOrDefault(node, -1L);
            if (until >= 0L && currentFrame < until) {
                continue;
            }
            cooldownUntilFrame.put(node, currentFrame + cooldownFrames);
            onRecover.accept(node);
            emitted++;
        }
    }

    /**
     * Pure selection helper: maps {@code vanillaVisibleKeys} to resident arena slots, appends any
     * resident slots beyond {@code effectiveRenderDistance} (and within {@code maxFrustumDistance})
     * intersecting {@code frustumPlanes}, and sorts front-to-back into {@code outSlots}.
     *
     * @return compact slot count, or {@code -1} when hybrid CPU occlusion is disabled or unavailable
     */
    int selectDispatchSlots(
            VmaRegionArena arena,
            Collection<SectionKey> vanillaVisibleKeys,
            int effectiveRenderDistance,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots
    ) {
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        Objects.requireNonNull(outSlots, "outSlots");
        if (!hybridCpuOcclusionEnabled || vanillaVisibleKeys == null) {
            return -1;
        }

        int bound = arena.activeSectionSlotBound();
        Arrays.fill(seenSlots, 0, bound, false);
        int count = 0;

        for (SectionKey key : vanillaVisibleKeys) {
            int slot = arena.findSectionSlot(key.sx(), key.sy(), key.sz());
            if (slot >= 0 && slot < bound && !seenSlots[slot] && count < outSlots.length) {
                seenSlots[slot] = true;
                sortKeys[count++] = packSortKey(slot, key, camX, camY, camZ);
            }
        }
        return finishSelectDispatchSlots(
                arena, bound, count, effectiveRenderDistance, maxFrustumDistance,
                frustumPlanes, camX, camY, camZ, outSlots);
    }

    private int selectDispatchSlotsFromNodes(
            VmaRegionArena arena,
            long[] visibleNodes,
            int nodeCount,
            int effectiveRenderDistance,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots
    ) {
        int bound = arena.activeSectionSlotBound();
        Arrays.fill(seenSlots, 0, bound, false);
        int count = 0;
        for (int i = 0; i < nodeCount; i++) {
            long node = visibleNodes[i];
            int sx = SectionPos.x(node);
            int sy = SectionPos.y(node);
            int sz = SectionPos.z(node);
            int slot = arena.findSectionSlot(sx, sy, sz);
            if (slot >= 0 && slot < bound && !seenSlots[slot] && count < outSlots.length) {
                seenSlots[slot] = true;
                sortKeys[count++] = packSortKey(slot, sx, sy, sz, camX, camY, camZ);
            }
        }
        return finishSelectDispatchSlots(
                arena, bound, count, effectiveRenderDistance, maxFrustumDistance,
                frustumPlanes, camX, camY, camZ, outSlots);
    }

    private int finishSelectDispatchSlots(
            VmaRegionArena arena,
            int bound,
            int count,
            int effectiveRenderDistance,
            int maxFrustumDistance,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int[] outSlots
    ) {

        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        for (int slot = 0; slot < bound; slot++) {
            if (seenSlots[slot] || !arena.isActive(slot)) {
                continue;
            }
            int sx = arena.sectionX(slot);
            int sz = arena.sectionZ(slot);
            int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
            if (chebXz <= effectiveRenderDistance || chebXz > maxFrustumDistance) {
                continue;
            }
            int sy = arena.sectionY(slot);
            if (SectionFrustumCuller.intersectsSection(frustumPlanes, sx, sy, sz, camX, camY, camZ)) {
                if (count < outSlots.length) {
                    sortKeys[count++] = packSortKey(slot, sx, sy, sz, camX, camY, camZ);
                }
            }
        }

        Arrays.sort(sortKeys, 0, count);
        for (int i = 0; i < count; i++) {
            outSlots[i] = (int) (sortKeys[i] & PrimId.MAX_OWNER_SLOT);
        }
        return count;
    }

    /**
     * Collects up to {@code maxUploadsPerFrame} non-empty visible sections missing from {@code arena},
     * applying per-section cooldown deduplication.
     */
    static void collectMissingRecoveryKeys(
            List<SectionKey> visibleNonEmptyKeys,
            VmaRegionArena arena,
            long currentFrame,
            int maxUploadsPerFrame,
            long cooldownFrames,
            Map<SectionKey, Long> cooldownUntilFrame,
            Consumer<SectionKey> onRecover
    ) {
        if (maxUploadsPerFrame <= 0 || visibleNonEmptyKeys.isEmpty()) {
            return;
        }
        if (cooldownUntilFrame.size() > 2048 && (currentFrame % 60L) == 0L) {
            cooldownUntilFrame.entrySet().removeIf(e -> e.getValue() <= currentFrame);
        }

        int emitted = 0;
        for (int i = 0, n = visibleNonEmptyKeys.size(); i < n && emitted < maxUploadsPerFrame; i++) {
            SectionKey key = visibleNonEmptyKeys.get(i);
            if (arena.findSection(key).isPresent()) {
                continue;
            }
            Long until = cooldownUntilFrame.get(key);
            if (until != null && currentFrame < until) {
                continue;
            }
            cooldownUntilFrame.put(key, currentFrame + cooldownFrames);
            onRecover.accept(key);
            emitted++;
        }
    }

    private static long packSortKey(int slot, SectionKey key, double camX, double camY, double camZ) {
        return packSortKey(slot, key.sx(), key.sy(), key.sz(), camX, camY, camZ);
    }

    private static long packSortKey(int slot, int sx, int sy, int sz, double camX, double camY, double camZ) {
        double dx = (sx * 16.0 + 8.0) - camX;
        double dy = (sy * 16.0 + 8.0) - camY;
        double dz = (sz * 16.0 + 8.0) - camZ;
        long maxDistSq = (1L << (63 - PrimId.OWNER_SLOT_BITS)) - 1L;
        long distSq = Math.min(maxDistSq, Math.round(dx * dx + dy * dy + dz * dz));
        return (distSq << PrimId.OWNER_SLOT_BITS) | (long) slot;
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
        if (wasShortCircuited && !nowShortCircuited) {
            long[] shortCircuited = dev.voxelc.adapter.world.SectionCompileHooks.drainShortCircuitedSections();
            boolean dirtiedTargeted = false;
            if (shortCircuited.length > 0) {
                try {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null && mc.level != null) {
                        for (long node : shortCircuited) {
                            int sx = net.minecraft.core.SectionPos.x(node);
                            int sy = net.minecraft.core.SectionPos.y(node);
                            int sz = net.minecraft.core.SectionPos.z(node);
                            mc.level.setSectionRangeDirty(sx, sy, sz, sx, sy, sz);
                        }
                        dirtiedTargeted = true;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!dirtiedTargeted && fallbackRebuild != null) {
                fallbackRebuild.run();
            }
        }
        return nowShortCircuited;
    }
}
