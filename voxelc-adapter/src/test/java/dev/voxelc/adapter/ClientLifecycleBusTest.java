package dev.voxelc.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.config.GsonConfigStore;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link ClientLifecycleBus}, ordered {@link ClientLifecycleParticipant} dispatch
 * across all 4 cold-path events ({@code ResourceReload}, idempotent {@code WorldUnload}, {@code
 * ChunkUnload}, {@code ConfigChanged}), 3-frame deferred bindless reclaim, and Stage 0
 * frame-boundary atlas diff safety.
 */
final class ClientLifecycleBusTest {

    @Test
    void nonBindlessAtlasHandleChangeIsDetectedWithoutBindlessBackendAndSyncPinIsPure() {
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        assertFalse(sync.isBindlessBackendAttached());

        assertFalse(sync.syncBlockAtlasPin(1L, 0x100L, 0x200L));
        assertFalse(sync.syncBlockAtlasPin(2L, 0x100L, 0x200L));
        long genBefore = sync.bindlessGeneration();
        assertTrue(
                sync.syncBlockAtlasPin(3L, 0x300L, 0x200L),
                "Non-bindless mode must detect F3+T atlas view changes");
        assertEquals(
                genBefore,
                sync.bindlessGeneration(),
                "Pure descriptor sync must NOT invoke clearOnResourceReload internally");
    }

    @Test
    void resourceReloadUsesAuthoritativeFrameIndexForThreeFrameDeferredBindlessReclaim(
            @TempDir Path tempDir) {
        AtomicInteger slotUpdates = new AtomicInteger();
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        sync.attachBindlessBackend(
                new BindlessTextureRegistry.BindlessBackend() {
                    @Override
                    public void updateDescriptorSlot(
                            int slot, long imageViewHandle, long samplerHandle) {
                        slotUpdates.incrementAndGet();
                    }

                    @Override
                    public void updateColorArrayPool(
                            int poolId, long imageViewHandle, long samplerHandle) {}

                    @Override
                    public void updateAlphaArrayPool(
                            int poolId, long imageViewHandle, long samplerHandle) {}
                });

        int slot =
                sync.bindlessTextureRegistry()
                        .registerOrUpdate("minecraft:entity/pig", 0xABC1L, 0xABC2L);
        assertTrue(slot > 0);
        assertEquals(1, sync.bindlessTextureRegistry().activeDynamicCount());

        AtomicLong liveFrame = new AtomicLong(42L);
        ClientLifecycleBus bus =
                new ClientLifecycleBus(
                        liveFrame::get,
                        () -> new HostGraphicsPort.SamplerImageHandles(0x9001L, 0x9002L),
                        List.of(
                                new ClientLifecycleParticipant() {
                                    @Override
                                    public void onResourceReload(
                                            ClientLifecycleParticipant.ReloadContext ctx) {
                                        assertEquals(42L, ctx.frameIndex());
                                        sync.clearOnResourceReload(
                                                ctx.frameIndex(),
                                                ctx.atlasViewHandle(),
                                                ctx.atlasSamplerHandle());
                                    }
                                }));

        bus.onResourceManagerReload(null);
        assertEquals(0, sync.bindlessTextureRegistry().activeDynamicCount());
        assertEquals(1, sync.bindlessTextureRegistry().pendingReclamationCount());

        sync.reclaimRetiredBindlessSlots(42L);
        sync.reclaimRetiredBindlessSlots(43L);
        sync.reclaimRetiredBindlessSlots(44L);
        assertEquals(
                1,
                sync.bindlessTextureRegistry().pendingReclamationCount(),
                "3-frame fence guard must NOT reclaim before authoritative frameIndex + 3");

        sync.reclaimRetiredBindlessSlots(45L);
        assertEquals(
                0,
                sync.bindlessTextureRegistry().pendingReclamationCount(),
                "Retired slot must reclaim cleanly once frameIndex + 3 elapses");
    }

    @Test
    void resourceReloadPreservesDeterministicParticipantOrder() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        List<String> order = new ArrayList<>();
        boolean[] shaderReloadQueued = {false};

        ClientLifecycleBus bus =
                new ClientLifecycleBus(
                        () -> 100L,
                        () -> new HostGraphicsPort.SamplerImageHandles(0L, 0L),
                        List.of(
                                participant("epoch", order, _ -> {}),
                                participant("session", order, _ -> {}),
                                participant(
                                        "assets",
                                        order,
                                        ctx -> {
                                            assets.reload(ctx.resourceManager());
                                            ctx.markMicroLodRequiresRemesh();
                                        }),
                                participant("registry", order, _ -> {}),
                                participant(
                                        "shaders",
                                        order,
                                        ctx -> {
                                            if (ctx.microLodRequiresRemesh()) {
                                                shaderReloadQueued[0] = true;
                                            }
                                        }),
                                participant("extractors", order, _ -> {}),
                                participant("terrain", order, _ -> {})));

        bus.onResourceManagerReload(null);
        assertEquals(
                List.of(
                        "epoch",
                        "session",
                        "assets",
                        "registry",
                        "shaders",
                        "extractors",
                        "terrain"),
                order);
        assertTrue(shaderReloadQueued[0]);
    }

    @Test
    void
            worldUnloadIsIdempotentAcrossThreeConsecutiveDisconnectsAndNeverReloadsResourcePackAssets() {
        List<String> events = new ArrayList<>();
        ClientLifecycleBus bus =
                new ClientLifecycleBus(
                        () -> 10L,
                        () -> new HostGraphicsPort.SamplerImageHandles(0L, 0L),
                        List.of(
                                new ClientLifecycleParticipant() {
                                    @Override
                                    public void onWorldUnload() {
                                        events.add("unload");
                                    }

                                    @Override
                                    public void onChunkUnload(int cx, int cz) {
                                        events.add("chunk:" + cx + "," + cz);
                                    }

                                    @Override
                                    public void onConfigChanged(ConfigTable cfg) {
                                        events.add(
                                                "cfg:"
                                                        + cfg.getBool(
                                                                ConfigKey.TWO_PHASE_HIZ_ENABLED));
                                    }
                                }));

        // Simulate 3x consecutive Minecraft disconnect / resetData /
        // AFTER_CLIENT_LEVEL_CHANGE(null)
        assertTrue(bus.onWorldUnload());
        assertFalse(bus.onWorldUnload(), "2nd consecutive disconnect must be an idempotent no-op");
        assertFalse(bus.onWorldUnload(), "3rd consecutive disconnect must be an idempotent no-op");
        assertEquals(List.of("unload"), events);

        // Entering a new world resets idempotency guard
        bus.markWorldActive();
        assertTrue(bus.onWorldUnload());
        assertEquals(List.of("unload", "unload"), events);

        // Chunk unload & config change fan out synchronously
        bus.onChunkUnload(3, -7);
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setBool(ConfigKey.TWO_PHASE_HIZ_ENABLED, false, ConfigKey.LAYER_SESSION);
        bus.onConfigChanged(cfg);
        assertEquals(List.of("unload", "unload", "chunk:3,-7", "cfg:false"), events);
    }

    @Test
    void resourceReloadPreservesSkyStateWhileWorldUnloadResetsWithoutReloadingPackAssets()
            throws Exception {
        assertThrows(
                NoSuchFieldException.class,
                () -> ClientFramePipeline.class.getDeclaredField("lastObservedLevel"));

        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        config,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            ClientFrameLifecycleBridge.bind(runtime);
            runtime.framePipeline().triggerAsyncShaderCompile().get(15, TimeUnit.SECONDS);
            runtime.framePipeline().onLevelRenderFrame(1280, 720);

            LevelRenderState lrs = new LevelRenderState();
            CameraRenderState crs = new CameraRenderState();
            runtime.onBeforeLevelRender(lrs, crs, new Vector4f(0.1f, 0.2f, 0.3f, 1.0f), true);
            assertNotNull(runtime.framePipeline().frameContext().skyCloudState());
            assertNotNull(runtime.framePipeline().frameContext().cameraFrame());

            long packGenBeforeReload = runtime.resourcePackAssets().reloadGeneration();
            long epochBeforeReload = runtime.terrainCoordinator().worldEpoch();
            runtime.lifecycleBus().onResourceManagerReload(null);
            assertEquals(
                    packGenBeforeReload + 1L,
                    runtime.resourcePackAssets().reloadGeneration(),
                    "onResourceReload must reload ResourcePackAssetContext exactly once");
            assertTrue(
                    runtime.terrainCoordinator().worldEpoch() > epochBeforeReload,
                    "onResourceReload must advance TerrainCoordinator.worldEpoch");
            assertNotNull(
                    runtime.framePipeline().frameContext().skyCloudState(),
                    "onResourceReload must preserve same-frame sky state (only invalidate bindless texture slots)");
            assertNotNull(
                    runtime.framePipeline().frameContext().cameraFrame(),
                    "onResourceReload must preserve same-frame camera state");

            long packGenBeforeQuit = runtime.resourcePackAssets().reloadGeneration();
            long epochBeforeQuit = runtime.terrainCoordinator().worldEpoch();
            runtime.terrainCoordinator().enqueueSection(1, 2, 3, () -> null);

            // 3x consecutive quit hooks must execute world unload ONCE and NEVER reload
            // ResourcePackAssetContext.
            ClientFrameLifecycleBridge.onWorldUnload();
            ClientFrameLifecycleBridge.onWorldUnload();
            ClientFrameLifecycleBridge.onClientLevelChanged(null);

            assertEquals(
                    packGenBeforeQuit,
                    runtime.resourcePackAssets().reloadGeneration(),
                    "onWorldUnload must NEVER reload ResourcePackAssetContext / Micro-LOD / vanilla models");
            assertEquals(
                    epochBeforeQuit + 1L,
                    runtime.terrainCoordinator().worldEpoch(),
                    "Idempotent 3x onWorldUnload must advance worldEpoch exactly once");
            assertNull(
                    runtime.framePipeline().frameContext().skyCloudState(),
                    "onWorldUnload must clear sky state cleanly on Title Screen / dimension transition");
            assertNull(
                    runtime.framePipeline().frameContext().cameraFrame(),
                    "onWorldUnload must clear camera state cleanly on Title Screen / dimension transition");
            assertEquals(0, runtime.framePipeline().residentSections());
            assertFalse(runtime.framePipeline().isTerrainReadyForTakeover());
        } finally {
            ClientFrameLifecycleBridge.bind(null);
        }

        assertNotNull(ResourceLoader.class);
        assertNotNull(ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE);
    }

    @Test
    void worldUnloadAdvancesEpochFirstPreservesResourcePackCachesAndCoalescesDuplicateTriggers()
            throws Exception {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        config,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            VoxelCRegistrySync sync = runtime.gpuSession().registrySync();
            BlockMaterialRegistry blockMaterials = runtime.resourcePackAssets().blockMaterials();
            AtomicInteger slot0Pins = new AtomicInteger();
            sync.attachBindlessBackend((slot, view, sampler) -> {
                if (slot == BindlessTextureRegistry.BLOCK_ATLAS_SLOT) {
                    slot0Pins.incrementAndGet();
                }
            });

            // 1. Verify Participant #1 advances worldEpoch BEFORE Participant #4 clears
            // VoxelCRegistrySync
            List<ClientLifecycleParticipant> participants = runtime.lifecycleBus().participants();
            assertEquals(7, participants.size());
            int dynSlotBeforeOrderCheck =
                    sync.bindlessTextureRegistry()
                            .registerOrUpdate("minecraft:entity/creeper", 0x5551L, 0x5552L);
            assertTrue(dynSlotBeforeOrderCheck > 0);
            long epochBeforeP1 = runtime.terrainCoordinator().worldEpoch();
            participants.get(0).onWorldUnload();
            assertEquals(
                    epochBeforeP1 + 1L,
                    runtime.terrainCoordinator().worldEpoch(),
                    "Participant #1 must advance worldEpoch FIRST before VoxelCRegistrySync clears");
            assertEquals(
                    1,
                    sync.bindlessTextureRegistry().activeDynamicCount(),
                    "VoxelCRegistrySync must still be intact until Participant #4 runs");
            participants.get(1).onWorldUnload();
            participants.get(2).onWorldUnload();
            participants.get(3).onWorldUnload();
            assertEquals(
                    0,
                    sync.bindlessTextureRegistry().activeDynamicCount(),
                    "Participant #4 must retire dynamic bindless slots on world unload");

            // 2. Populate resource-pack caches (BlockMaterialRegistry + CutoutAlphaMaskRegistry),
            //    world-scoped dynamic quads + dynamic bindless slot + pinned block atlas
            int customMatId = blockMaterials.registerDirect(0, 0.0f, 0.0f, 0.5f, 0.5f);
            int matCountBefore = blockMaterials.entryCount();
            int matVersionBefore = blockMaterials.version();
            assertTrue(customMatId > 0);

            byte[] alphaBytes = new byte[16 * 16];
            Arrays.fill(alphaBytes, (byte) 0xFF);
            alphaBytes[0] = 0;
            int maskId =
                    sync.macroMaskRegistry()
                            .registerOrGet(
                                    "voxelc:test/leaves",
                                    GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                                    16,
                                    16,
                                    alphaBytes,
                                    false);
            assertTrue(maskId > 0);
            int maskCountBefore = sync.macroMaskRegistry().size();

            assertFalse(sync.syncBlockAtlasPin(10L, 0x100L, 0x200L));
            int entitySlot =
                    sync.bindlessTextureRegistry()
                            .registerOrUpdate("minecraft:entity/zombie", 0x7771L, 0x7772L);
            assertTrue(entitySlot > 0);
            sync.beginDynamicFrame(11L);
            sync.dynamicQuadRing()
                    .appendQuadRaw(
                            1f, 0f, 0f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 0,
                            0);
            sync.endDynamicFrameAndUpload();
            assertEquals(1, sync.dynamicQuadRing().quadCount());
            assertEquals(1, sync.lastDynamicQuadCount());

            // Seed a Tier-A color & alpha pool to verify world unload preserves resource-pack
            // Tier-A bindings
            assertTrue(
                    sync.bindlessTextureRegistry()
                            .registerOrUpdateColorArrayPool(0, 0xA001L, 0xB001L));
            assertTrue(
                    sync.bindlessTextureRegistry()
                            .registerOrUpdateAlphaArrayPool(0, 0xC001L, 0xD001L));

            // 3. Calling runtime.onWorldUnload() 3x back-to-back must coalesce to EXACTLY ONE
            // teardown!
            long epochBeforeTriple = runtime.terrainCoordinator().worldEpoch();
            long genBeforeTriple = sync.bindlessGeneration();
            runtime.onWorldUnload();
            runtime.onWorldUnload();
            runtime.onWorldUnload();
            assertEquals(
                    epochBeforeTriple + 1L,
                    runtime.terrainCoordinator().worldEpoch(),
                    "3x consecutive onWorldUnload() must coalesce into a single world teardown");
            assertEquals(
                    genBeforeTriple + 1L,
                    sync.bindlessGeneration(),
                    "3x consecutive onWorldUnload() must bump bindlessGeneration exactly once");

            // Resource-pack caches MUST survive world unload untouched!
            assertEquals(
                    matCountBefore,
                    blockMaterials.entryCount(),
                    "onWorldUnload must preserve BlockMaterialRegistry entries");
            assertEquals(
                    matVersionBefore,
                    blockMaterials.version(),
                    "onWorldUnload must not reset BlockMaterialRegistry version");
            assertEquals(
                    maskCountBefore,
                    sync.macroMaskRegistry().size(),
                    "onWorldUnload must preserve CutoutAlphaMaskRegistry entries");

            // World-scoped dynamic quads and dynamic bindless slots MUST be cleared/retired
            assertEquals(
                    0,
                    sync.dynamicQuadRing().quadCount(),
                    "onWorldUnload must reset dynamicQuadRing quad count to 0");
            assertEquals(0, sync.lastDynamicQuadCount());
            assertEquals(
                    0,
                    sync.bindlessTextureRegistry().activeDynamicCount(),
                    "onWorldUnload must retire world-scoped dynamic bindless slots");
            assertEquals(
                    1,
                    sync.bindlessTextureRegistry().activeColorPoolCount(),
                    "onWorldUnload must preserve resource-pack-scoped Tier-A color pool tracking");
            assertEquals(
                    1,
                    sync.bindlessTextureRegistry().activeAlphaPoolCount(),
                    "onWorldUnload must preserve resource-pack-scoped Tier-A alpha pool tracking");

            // Next frame syncBlockAtlasPin must NOT trigger a spurious fallback resource reload
            int pinsBeforeNextFrame = slot0Pins.get();
            assertFalse(
                    sync.syncBlockAtlasPin(12L, 0x100L, 0x200L),
                    "Next frame after clearOnWorldUnload must NOT trigger spurious onFallbackAtlasChanged reload");
            assertEquals(
                    pinsBeforeNextFrame + 1,
                    slot0Pins.get(),
                    "Next frame after clearOnWorldUnload should cleanly re-pin block atlas slot 0");

            // 4. Starting a new world frame resets the idempotent guard so the next unload executes
            // again
            runtime.onBeforeLevelRender(
                    new LevelRenderState(),
                    new CameraRenderState(),
                    new Vector4f(0f, 0f, 0f, 1f),
                    true);
            long epochBeforeSecondUnload = runtime.terrainCoordinator().worldEpoch();
            runtime.onWorldUnload();
            assertEquals(
                    epochBeforeSecondUnload + 1L,
                    runtime.terrainCoordinator().worldEpoch(),
                    "After a new active frame, the next onWorldUnload() must execute teardown");

            // 5. Contrast: full onResourceReload() DOES clear CutoutAlphaMaskRegistry & reload
            // ResourcePackAssetContext
            runtime.lifecycleBus().onResourceManagerReload(null);
            assertEquals(
                    0,
                    sync.macroMaskRegistry().size(),
                    "onResourceReload must clear CutoutAlphaMaskRegistry");
            assertEquals(
                    0,
                    sync.bindlessTextureRegistry().activeColorPoolCount(),
                    "onResourceReload must clear Tier-A color pool tracking");
            assertEquals(
                    0,
                    sync.bindlessTextureRegistry().activeAlphaPoolCount(),
                    "onResourceReload must clear Tier-A alpha pool tracking");
        }
    }

    @Test
    void preparableReloadListenerRunsPrepareOffGameExecutorAndApplyOnGameExecutor()
            throws Exception {
        assertTrue(
                PreparableReloadListener.class.isAssignableFrom(ClientLifecycleBus.class),
                "ClientLifecycleBus must implement PreparableReloadListener");
        assertFalse(
                ResourceManagerReloadListener.class.isAssignableFrom(ClientLifecycleBus.class),
                "ClientLifecycleBus must NOT implement synchronous ResourceManagerReloadListener");

        AtomicReference<String> prepareThread = new AtomicReference<>();
        AtomicReference<String> applyThread = new AtomicReference<>();
        AtomicReference<Object> receivedPrepared = new AtomicReference<>();

        ClientLifecycleParticipant asyncParticipant =
                new ClientLifecycleParticipant() {
                    @Override
                    public Object prepareResourceReload(ResourceManager resourceManager) {
                        prepareThread.set(Thread.currentThread().getName());
                        return "prepared-tier-a-bundle";
                    }

                    @Override
                    public void onResourceReload(ReloadContext context) {
                        applyThread.set(Thread.currentThread().getName());
                        receivedPrepared.set(context.preparedData(this));
                    }
                };

        ClientLifecycleBus bus =
                new ClientLifecycleBus(
                        () -> 77L,
                        () -> new HostGraphicsPort.SamplerImageHandles(0x11L, 0x22L),
                        List.of(asyncParticipant));

        ExecutorService bgExec =
                Executors.newSingleThreadExecutor(r -> new Thread(r, "test-bg-executor"));
        ExecutorService gameExec =
                Executors.newSingleThreadExecutor(r -> new Thread(r, "test-game-executor"));
        try {
            PreparableReloadListener.SharedState sharedState =
                    new PreparableReloadListener.SharedState(null);
            PreparableReloadListener.PreparationBarrier barrier =
                    CompletableFuture::completedFuture;
            bus.reload(sharedState, bgExec, barrier, gameExec).get(10, TimeUnit.SECONDS);

            assertEquals(
                    "test-bg-executor",
                    prepareThread.get(),
                    "PreparableReloadListener.prepare must run off gameExecutor on backgroundExecutor");
            assertEquals(
                    "test-game-executor",
                    applyThread.get(),
                    "PreparableReloadListener.apply must run on gameExecutor");
            assertEquals(
                    "prepared-tier-a-bundle",
                    receivedPrepared.get(),
                    "Prepared payload must flow from prepare phase into apply ReloadContext");

            // If a reload fails at the barrier before apply, AutoCloseable prepared payloads must
            // be closed cleanly.
            AtomicInteger disposedCount = new AtomicInteger();
            AutoCloseable closeablePayload = disposedCount::incrementAndGet;
            ClientLifecycleBus failingBus =
                    new ClientLifecycleBus(
                            () -> 78L,
                            () -> new HostGraphicsPort.SamplerImageHandles(0x11L, 0x22L),
                            List.of(
                                    new ClientLifecycleParticipant() {
                                        @Override
                                        public Object prepareResourceReload(
                                                ResourceManager resourceManager) {
                                            return closeablePayload;
                                        }
                                    }));
            PreparableReloadListener.PreparationBarrier failingBarrier =
                    new PreparableReloadListener.PreparationBarrier() {
                        @Override
                        public <T> CompletableFuture<T> wait(T value) {
                            return CompletableFuture.failedFuture(
                                    new IllegalStateException("cancelled reload"));
                        }
                    };
            assertThrows(
                    Exception.class,
                    () ->
                            failingBus
                                    .reload(sharedState, bgExec, failingBarrier, gameExec)
                                    .get(10, TimeUnit.SECONDS));
            assertEquals(
                    1,
                    disposedCount.get(),
                    "Failed/cancelled reload before apply must dispose AutoCloseable prepared payloads");

            // Cancelling the returned future WHILE prepareResourceReload is still running must
            // still close the payload.
            CountDownLatch enteredPrepare = new CountDownLatch(1);
            CountDownLatch releasePrepare = new CountDownLatch(1);
            CountDownLatch disposedInFlight = new CountDownLatch(1);
            AtomicInteger inFlightDisposed = new AtomicInteger();
            ClientLifecycleBus cancelInFlightBus =
                    new ClientLifecycleBus(
                            () -> 79L,
                            () -> new HostGraphicsPort.SamplerImageHandles(0x11L, 0x22L),
                            List.of(
                                    new ClientLifecycleParticipant() {
                                        @Override
                                        public Object prepareResourceReload(
                                                ResourceManager resourceManager) {
                                            enteredPrepare.countDown();
                                            try {
                                                assertTrue(
                                                        releasePrepare.await(5, TimeUnit.SECONDS));
                                            } catch (InterruptedException e) {
                                                Thread.currentThread().interrupt();
                                            }
                                            return (AutoCloseable)
                                                    () -> {
                                                        inFlightDisposed.incrementAndGet();
                                                        disposedInFlight.countDown();
                                                    };
                                        }
                                    }));
            CompletableFuture<Void> inFlightFuture =
                    cancelInFlightBus.reload(sharedState, bgExec, barrier, gameExec);
            assertTrue(enteredPrepare.await(5, TimeUnit.SECONDS));
            assertTrue(inFlightFuture.cancel(true));
            releasePrepare.countDown();
            assertTrue(
                    disposedInFlight.await(5, TimeUnit.SECONDS),
                    "Payload produced after in-flight cancellation must be disposed immediately");
            assertEquals(1, inFlightDisposed.get());
        } finally {
            bgExec.shutdownNow();
            gameExec.shutdownNow();
        }
    }

    @Test
    void resourceReloadPropagatesUpdatedLodPolicyFileIntoResourcePackAssets(@TempDir Path tempDir)
            throws Exception {
        Path policyPath = tempDir.resolve(GsonConfigStore.POLICY_RELATIVE_PATH);
        Files.createDirectories(policyPath.getParent());
        Files.writeString(policyPath, "{\"solidifyFarMeters\": 96}\n");

        ConfigTable config = ConfigTable.defaults();
        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        config,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        StubShaderCompilerBackend::new,
                        System::nanoTime,
                        tempDir)) {
            assertEquals(96.0f, runtime.activePolicyTable().solidifyFarMeters(), 1e-4f);

            // Mutate lod_policy.json on disk and trigger resource reload -> must propagate into
            // activeStream1LodConfig
            Files.writeString(policyPath, "{\"solidifyFarMeters\": 132}\n");
            runtime.lifecycleBus().onResourceManagerReload(null);
            assertEquals(132.0f, runtime.activePolicyTable().solidifyFarMeters(), 1e-4f);
            assertEquals(
                    132.0f,
                    runtime.resourcePackAssets().activeStream1LodConfig().solidifyFarMeters(),
                    1e-4f,
                    "onResourceReload must forward updated activePolicyTable to ResourcePackAssetContext before reload");
        }
    }

    private static ClientLifecycleParticipant participant(
            String name,
            List<String> log,
            Consumer<ClientLifecycleParticipant.ReloadContext> onReload) {
        return new ClientLifecycleParticipant() {
            @Override
            public void onResourceReload(ReloadContext context) {
                log.add(name);
                onReload.accept(context);
            }
        };
    }
}
