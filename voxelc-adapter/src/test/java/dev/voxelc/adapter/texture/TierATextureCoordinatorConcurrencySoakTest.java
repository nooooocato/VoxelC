package dev.voxelc.adapter.texture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.api.SpriteRegistration;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.material.DynamicAnimRegistry;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.texture.cache.SpriteCompileInput;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Headless L2 multi-threaded concurrency soak for {@link TierATextureCoordinator} (FR-2): drives
 * {@code >= 200} overlapping cycles of render-thread Stage-0 promotions and {@code
 * applyPreparedResourceReload}, concurrent mesher-thread {@code BlockMaterialRegistry} lock-held
 * binding/submission, asynchronous resource-pack reload preparation, mid-encode {@link
 * CompletableFuture} cancellation, and rapid pack-ID switches over pure-Java stub Vulkan ops, armed
 * with bounded timeouts and {@link ThreadMXBean#findDeadlockedThreads()} diagnostics.
 */
@Tag("integration")
final class TierATextureCoordinatorConcurrencySoakTest {

    private static final int TOTAL_RELOAD_CYCLES = 220;
    private static final long PHASE_TIMEOUT_SECONDS = 45L;

    private static final GpuTextureFormatNegotiator DESKTOP_BC_NEGOTIATOR =
            new GpuTextureFormatNegotiator(
                    new GpuTextureFormatNegotiator.CompressionCapabilities(
                            true, false, false, false));

    @TempDir Path tempDir;

    @Test
    void survivesOverlappingReloadCancelPackSwapAndApplyBindingsWithoutDeadlockOrPoolLeaks()
            throws Exception {
        TrackingPoolBackend poolBackend = new TrackingPoolBackend();
        TrackingBindlessBackend bindlessBackend = new TrackingBindlessBackend();
        BindlessTextureRegistry bindlessRegistry = new BindlessTextureRegistry(bindlessBackend);
        TierATextureArrayPoolManager poolManager =
                new TierATextureArrayPoolManager(bindlessRegistry, poolBackend);
        BlockMaterialRegistry blockMaterials = new BlockMaterialRegistry();
        MacroMaskRegistry macroMasks = new MacroMaskRegistry();
        DynamicAnimRegistry animRegistry = new DynamicAnimRegistry();

        // Pre-build 4 distinct resource packs (opaque, cutout, animated) in memory (zero Minecraft
        // launch).
        ResourceManager[] packs =
                new ResourceManager[] {
                    buildInMemoryPack("packA", 180, 70, 60),
                    buildInMemoryPack("packB", 60, 175, 85),
                    buildInMemoryPack("packC", 75, 110, 210),
                    buildInMemoryPack("packD", 210, 190, 65)
                };
        byte[] streamingRgba = TierATextureCoordinatorTest.solidRgba(8, 8, 120, 200, 90, 255);
        byte[] modSpriteRgba = TierATextureCoordinatorTest.solidRgba(8, 8, 220, 140, 40, 255);

        List<Throwable> uncaughtErrors = new CopyOnWriteArrayList<>();
        ConcurrentLinkedQueue<TierATextureCoordinator.PreparedReload> readyReloads =
                new ConcurrentLinkedQueue<>();
        AtomicBoolean reloadStormDone = new AtomicBoolean(false);
        AtomicInteger completedCycles = new AtomicInteger(0);
        AtomicInteger appliedReloads = new AtomicInteger(0);
        AtomicInteger cancelledFutures = new AtomicInteger(0);
        AtomicInteger promotedSpritesTotal = new AtomicInteger(0);
        AtomicLong frameClock = new AtomicLong(1L);

        ExecutorService reloadPool =
                Executors.newFixedThreadPool(
                        2,
                        r -> {
                            Thread t = new Thread(r, "tierA-soak-reload-worker");
                            t.setDaemon(true);
                            return t;
                        });

        try (TierATextureCoordinator coordinator =
                new TierATextureCoordinator(tempDir.resolve("soak-cache"), 2)) {
            coordinator.attachGpuBackend(
                    poolManager,
                    (img, layer, mip, w, h, bytes) -> {
                        if (poolBackend.isRetiredImage(img)) {
                            uncaughtErrors.add(
                                    new AssertionError(
                                            "Enqueued mip upload against already-retired pool image handle: "
                                                    + img));
                        }
                    },
                    DESKTOP_BC_NEGOTIATOR);
            assertTrue(
                    coordinator.registerSprite(
                            new SpriteRegistration(
                                    "soakmod:block/persistent_lamp",
                                    8,
                                    8,
                                    modSpriteRgba,
                                    SpriteCompressionProfile.LOSSLESS,
                                    1)));

            // Register initial materials bound to sprites so applyBindings exercises
            // BlockMaterialRegistry lock ordering.
            int matOpaque =
                    blockMaterials.registerDirect(
                            MaterialEntryLayout.TINT_NONE,
                            0,
                            List.of(
                                    MaterialTable.WeightedVariantInput.blockAtlas(
                                            0f, 0f, 0.25f, 0.25f, 0, 1)));
            int matCutout =
                    blockMaterials.registerDirect(
                            MaterialEntryLayout.TINT_FOLIAGE,
                            0,
                            List.of(
                                    MaterialTable.WeightedVariantInput.blockAtlas(
                                            0.25f, 0f, 0.5f, 0.25f, 0, 1)));

            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch workersDone = new CountDownLatch(3);

            // Thread 1 (Render thread): drains Stage-0 promotions, applies prepared reloads,
            // advances animations.
            Thread renderThread =
                    new Thread(
                            () -> {
                                try {
                                    startGate.await(5, TimeUnit.SECONDS);
                                    while (!reloadStormDone.get() || !readyReloads.isEmpty()) {
                                        long frame = frameClock.incrementAndGet();
                                        TierATextureCoordinator.PreparedReload prepared =
                                                readyReloads.poll();
                                        if (prepared != null) {
                                            coordinator.applyPreparedResourceReload(
                                                    frame, prepared);
                                            appliedReloads.incrementAndGet();
                                            // Re-bind materials after reload clears bindings
                                            // (matching live rebuild path).
                                            coordinator.bindMaterialToSprite(
                                                    "minecraft:block/soak_stone",
                                                    matOpaque,
                                                    new int[] {0});
                                            coordinator.bindMaterialToSprite(
                                                    "minecraft:block/soak_leaves",
                                                    matCutout,
                                                    new int[] {1});
                                            coordinator.queuePrewarmedForPromotionForTest(
                                                    "minecraft:block/soak_stone");
                                            coordinator.queuePrewarmedForPromotionForTest(
                                                    "minecraft:block/soak_leaves");
                                            coordinator.queuePrewarmedForPromotionForTest(
                                                    "minecraft:block/soak_anim");
                                        }
                                        int promoted =
                                                coordinator.drainAndPromoteAtStage0(
                                                        frame,
                                                        8,
                                                        blockMaterials,
                                                        macroMasks,
                                                        animRegistry);
                                        promotedSpritesTotal.addAndGet(promoted);
                                        coordinator.advanceAnimations(
                                                (frame % 120L) * 0.05f, animRegistry);
                                        if (frame % 17L == 0L) {
                                            coordinator.onWorldUnload();
                                        }
                                        verifyLivePoolsNotRetired(
                                                poolManager, poolBackend, bindlessBackend);
                                        Thread.onSpinWait();
                                    }
                                } catch (Throwable t) {
                                    uncaughtErrors.add(t);
                                } finally {
                                    workersDone.countDown();
                                }
                            },
                            "tierA-soak-render");

            // Thread 2 (Mesher thread): holds BlockMaterialRegistry monitor while calling
            // bindMaterialToSprite & submit
            // (directly stressing the historical AB-BA lock-order seam with render-thread
            // applyBindings).
            Thread mesherThread =
                    new Thread(
                            () -> {
                                try {
                                    startGate.await(5, TimeUnit.SECONDS);
                                    int iter = 0;
                                    while (!reloadStormDone.get()) {
                                        iter++;
                                        String dynamicKey = "minecraft:block/stream_" + (iter & 7);
                                        synchronized (blockMaterials) {
                                            coordinator.bindMaterialToSprite(
                                                    "minecraft:block/soak_stone",
                                                    matOpaque,
                                                    new int[] {0});
                                            coordinator.bindMaterialToSprite(
                                                    dynamicKey, matCutout, new int[] {1});
                                            coordinator.resolveHandleForSprite(
                                                    "minecraft:block/soak_stone", true);
                                            coordinator.resolveHandleForSprite(dynamicKey, true);
                                        }
                                        var streamFuture =
                                                coordinator.submitSpriteForTierA(
                                                        new SpriteCompileInput(
                                                                dynamicKey,
                                                                8,
                                                                8,
                                                                1,
                                                                streamingRgba,
                                                                null,
                                                                false,
                                                                SpriteCompressionProfile.LOSSLESS));
                                        if (streamFuture != null && (iter % 3 == 0)) {
                                            if (streamFuture.cancel(true)) {
                                                cancelledFutures.incrementAndGet();
                                            }
                                        }
                                        Thread.yield();
                                    }
                                } catch (Throwable t) {
                                    uncaughtErrors.add(t);
                                } finally {
                                    workersDone.countDown();
                                }
                            },
                            "tierA-soak-mesher");

            // Thread 3 (Async reload + pack-swap + mid-encode cancellation storm driver).
            Thread reloadStormThread =
                    new Thread(
                            () -> {
                                List<CompletableFuture<TierATextureCoordinator.PreparedReload>>
                                        inFlight = new ArrayList<>();
                                try {
                                    startGate.await(5, TimeUnit.SECONDS);
                                    for (int cycle = 0; cycle < TOTAL_RELOAD_CYCLES; cycle++) {
                                        ResourceManager pack = packs[cycle % packs.length];
                                        CompletableFuture<TierATextureCoordinator.PreparedReload>
                                                prepFuture =
                                                        CompletableFuture.supplyAsync(
                                                                () ->
                                                                        coordinator
                                                                                .prepareResourceReload(
                                                                                        pack, null),
                                                                reloadPool);
                                        inFlight.add(prepFuture);

                                        // Rapidly cancel ~35% of overlapping reload futures
                                        // mid-encode to verify leak-free abort.
                                        if (cycle % 3 == 1) {
                                            if (prepFuture.cancel(true)) {
                                                cancelledFutures.incrementAndGet();
                                            }
                                        } else {
                                            // Keep a small sliding window (<= 4) of concurrent
                                            // reload prepares so we get real overlap
                                            // without exhausting threads/memory on 6-core machines.
                                            if (inFlight.size() >= 4) {
                                                drainOldestPrepared(
                                                        inFlight.removeFirst(),
                                                        readyReloads,
                                                        cancelledFutures,
                                                        uncaughtErrors);
                                            }
                                        }
                                        completedCycles.incrementAndGet();
                                    }
                                    for (CompletableFuture<TierATextureCoordinator.PreparedReload>
                                            f : inFlight) {
                                        drainOldestPrepared(
                                                f, readyReloads, cancelledFutures, uncaughtErrors);
                                    }
                                } catch (Throwable t) {
                                    uncaughtErrors.add(t);
                                } finally {
                                    reloadStormDone.set(true);
                                    workersDone.countDown();
                                }
                            },
                            "tierA-soak-reload-storm");

            renderThread.start();
            mesherThread.start();
            reloadStormThread.start();
            startGate.countDown();

            awaitWithDeadlockDiagnostics(workersDone, PHASE_TIMEOUT_SECONDS);
            renderThread.join(5_000L);
            mesherThread.join(5_000L);
            reloadStormThread.join(5_000L);

            // Drain any residual prepared reloads cleanly and issue one final reload to retire
            // every pool.
            TierATextureCoordinator.PreparedReload leftover;
            while ((leftover = readyReloads.poll()) != null) {
                leftover.close();
            }
            coordinator.onResourceReload(frameClock.incrementAndGet(), null, null);

            assertEquals(
                    0,
                    poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.COLOR),
                    "All COLOR Tier-A pools must be retired after final empty reload");
            assertEquals(
                    0,
                    poolManager.poolCount(TierATextureArrayPoolManager.PoolKind.ALPHA),
                    "All ALPHA Tier-A pools must be retired after final empty reload");
            assertEquals(
                    poolBackend.createdCount(),
                    poolBackend.retiredCount(),
                    "Every created Tier-A pool must be retired with zero leaks (created="
                            + poolBackend.createdCount()
                            + ", retired="
                            + poolBackend.retiredCount()
                            + ")");
        } finally {
            reloadPool.shutdownNow();
            reloadPool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertNull(
                ManagementFactory.getThreadMXBean().findDeadlockedThreads(),
                "JVM ThreadMXBean detected deadlocked threads:\n" + dumpAllThreads());
        assertTrue(
                uncaughtErrors.isEmpty(),
                "Uncaught errors during Tier-A concurrency soak:\n" + formatErrors(uncaughtErrors));
        assertEquals(
                TOTAL_RELOAD_CYCLES,
                completedCycles.get(),
                "Expected all " + TOTAL_RELOAD_CYCLES + " reload cycles to execute");
        assertTrue(
                appliedReloads.get() >= 50,
                "Expected >= 50 applied prepared reloads across pack swaps, got "
                        + appliedReloads.get());
        assertTrue(
                cancelledFutures.get() > 0,
                "Expected mid-encode future cancellations to be exercised");
        assertTrue(
                promotedSpritesTotal.get() > 0,
                "Expected Tier-A sprites to promote during overlapping reload/render cycles");
        assertTrue(
                bindlessBackend.totalSet2Updates() > 0,
                "Expected Set-2 bindless pool descriptor updates during soak");
        assertFalse(
                bindlessBackend.hasMonotonicityViolation(),
                "Detected non-monotonic Set-2 pool binding regression: "
                        + bindlessBackend.firstViolation());
    }

    private static void drainOldestPrepared(
            CompletableFuture<TierATextureCoordinator.PreparedReload> future,
            ConcurrentLinkedQueue<TierATextureCoordinator.PreparedReload> readyReloads,
            AtomicInteger cancelledFutures,
            List<Throwable> uncaughtErrors) {
        if (future.isCancelled()) {
            return;
        }
        try {
            TierATextureCoordinator.PreparedReload prepared = future.get(15, TimeUnit.SECONDS);
            if (prepared != null) {
                readyReloads.add(prepared);
            }
        } catch (CancellationException _) {
            cancelledFutures.incrementAndGet();
        } catch (Throwable t) {
            uncaughtErrors.add(t);
        }
    }

    private static void verifyLivePoolsNotRetired(
            TierATextureArrayPoolManager poolManager,
            TrackingPoolBackend poolBackend,
            TrackingBindlessBackend bindlessBackend) {
        for (TierATextureArrayPoolManager.PoolKind kind :
                TierATextureArrayPoolManager.PoolKind.values()) {
            int count = poolManager.poolCount(kind);
            for (int poolId = 0; poolId < count; poolId++) {
                TierATextureArrayPoolManager.PoolGpuHandle handle =
                        poolManager.poolHandle(kind, poolId);
                if (handle != null) {
                    assertFalse(
                            poolBackend.isRetiredImage(handle.imageHandle()),
                            "Live pool "
                                    + kind
                                    + "["
                                    + poolId
                                    + "] references retired image "
                                    + handle.imageHandle());
                    bindlessBackend.verifyActiveBinding(kind, poolId, handle.imageViewHandle());
                }
            }
        }
    }

    private static void awaitWithDeadlockDiagnostics(CountDownLatch latch, long timeoutSeconds)
            throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        while (System.nanoTime() < deadlineNanos) {
            if (latch.await(250, TimeUnit.MILLISECONDS)) {
                return;
            }
            long[] deadlocked = mx.findDeadlockedThreads();
            if (deadlocked != null && deadlocked.length > 0) {
                fail(
                        "DEADLOCK DETECTED in TierATextureCoordinator concurrency soak! Thread IDs="
                                + Arrays.toString(deadlocked)
                                + "\n"
                                + dumpAllThreads());
            }
        }
        long[] deadlocked = mx.findDeadlockedThreads();
        fail(
                "TIMEOUT after "
                        + timeoutSeconds
                        + "s in TierATextureCoordinator concurrency soak"
                        + (deadlocked != null
                                ? " (deadlocked=" + Arrays.toString(deadlocked) + ")"
                                : "")
                        + "\n"
                        + dumpAllThreads());
    }

    private static String dumpAllThreads() {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        ThreadInfo[] infos = mx.dumpAllThreads(true, true);
        StringBuilder sb = new StringBuilder();
        for (ThreadInfo info : infos) {
            sb.append(info.toString());
        }
        return sb.toString();
    }

    private static String formatErrors(List<Throwable> errors) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t : errors) {
            sb.append("  ").append(t).append('\n');
            for (StackTraceElement ste : t.getStackTrace()) {
                sb.append("    at ").append(ste).append('\n');
                if (sb.length() > 4096) {
                    return sb.toString();
                }
            }
        }
        return sb.toString();
    }

    private static final class TrackingPoolBackend
            implements TierATextureArrayPoolManager.TierAArrayBackend {
        private final AtomicLong nextHandle = new AtomicLong(1_000L);
        private final AtomicInteger created = new AtomicInteger();
        private final AtomicInteger retired = new AtomicInteger();
        private final Set<Long> retiredImages = ConcurrentHashMap.newKeySet();

        @Override
        public TierATextureArrayPoolManager.PoolGpuHandle createPool(
                TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
            created.incrementAndGet();
            long base = nextHandle.getAndAdd(10L);
            return new TierATextureArrayPoolManager.PoolGpuHandle(
                    base, base + 1, base + 2, layerCapacity, mipLevels);
        }

        @Override
        public TierATextureArrayPoolManager.PoolGpuHandle growAndCopyPool(
                TierATextureArrayPoolManager.PoolKey key,
                TierATextureArrayPoolManager.PoolGpuHandle oldPool,
                int newLayerCapacity,
                int copyLayerCount,
                long currentFrame) {
            created.incrementAndGet();
            long base = nextHandle.getAndAdd(10L);
            return new TierATextureArrayPoolManager.PoolGpuHandle(
                    base, base + 1, oldPool.samplerHandle(), newLayerCapacity, oldPool.mipLevels());
        }

        @Override
        public void retirePool(TierATextureArrayPoolManager.PoolGpuHandle pool, long currentFrame) {
            if (retiredImages.add(pool.imageHandle())) {
                retired.incrementAndGet();
            }
        }

        boolean isRetiredImage(long imageHandle) {
            return retiredImages.contains(imageHandle);
        }

        int createdCount() {
            return created.get();
        }

        int retiredCount() {
            return retired.get();
        }
    }

    private static final class TrackingBindlessBackend
            implements BindlessTextureRegistry.BindlessBackend {
        private final Map<Integer, Long> lastColorViewByPool = new ConcurrentHashMap<>();
        private final Map<Integer, Long> lastAlphaViewByPool = new ConcurrentHashMap<>();
        private final AtomicInteger updates = new AtomicInteger();
        private volatile String violation;

        @Override
        public void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle) {}

        @Override
        public void updateColorArrayPool(int poolId, long imageViewHandle, long samplerHandle) {
            recordMonotonic(lastColorViewByPool, "COLOR", poolId, imageViewHandle);
        }

        @Override
        public void updateAlphaArrayPool(int poolId, long imageViewHandle, long samplerHandle) {
            recordMonotonic(lastAlphaViewByPool, "ALPHA", poolId, imageViewHandle);
        }

        private void recordMonotonic(
                Map<Integer, Long> map, String kind, int poolId, long newView) {
            updates.incrementAndGet();
            map.compute(
                    poolId,
                    (_, prev) -> {
                        if (prev != null && newView < prev) {
                            if (violation == null) {
                                violation =
                                        kind
                                                + " pool "
                                                + poolId
                                                + " regressed view handle "
                                                + prev
                                                + " -> "
                                                + newView;
                            }
                        }
                        return newView;
                    });
        }

        void verifyActiveBinding(
                TierATextureArrayPoolManager.PoolKind kind, int poolId, long expectedView) {
            Map<Integer, Long> map =
                    kind == TierATextureArrayPoolManager.PoolKind.COLOR
                            ? lastColorViewByPool
                            : lastAlphaViewByPool;
            Long bound = map.get(poolId);
            if (bound != null && bound != expectedView && violation == null) {
                violation =
                        kind
                                + " pool "
                                + poolId
                                + " active view="
                                + expectedView
                                + " != Set-2 bound="
                                + bound;
            }
        }

        int totalSet2Updates() {
            return updates.get();
        }

        boolean hasMonotonicityViolation() {
            return violation != null;
        }

        String firstViolation() {
            return violation;
        }
    }

    private static ResourceManager buildInMemoryPack(String packTag, int r, int g, int b)
            throws Exception {
        Map<Identifier, byte[]> entries = new LinkedHashMap<>();
        entries.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/soak_stone.png"),
                TierATextureCoordinatorTest.encodePng(
                        8, 8, TierATextureCoordinatorTest.solidRgba(8, 8, r, g, b, 255)));
        entries.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/soak_leaves.png"),
                TierATextureCoordinatorTest.encodePng(
                        8, 8, TierATextureCoordinatorTest.halfCutoutRgba(8, 8)));
        byte[] animStrip = new byte[8 * 16 * 4];
        System.arraycopy(
                TierATextureCoordinatorTest.solidRgba(8, 8, r, g, b, 255),
                0,
                animStrip,
                0,
                8 * 8 * 4);
        System.arraycopy(
                TierATextureCoordinatorTest.solidRgba(8, 8, b, r, g, 255),
                0,
                animStrip,
                8 * 8 * 4,
                8 * 8 * 4);
        entries.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/soak_anim.png"),
                TierATextureCoordinatorTest.encodePng(8, 16, animStrip));
        entries.put(
                Identifier.fromNamespaceAndPath("minecraft", "textures/block/soak_anim.png.mcmeta"),
                ("{\"animation\":{\"frametime\":4,\"interpolate\":true},\"pack\":\""
                                + packTag
                                + "\"}")
                        .getBytes(StandardCharsets.UTF_8));
        return TierATextureCoordinatorTest.inMemoryResourceManager(entries);
    }
}
