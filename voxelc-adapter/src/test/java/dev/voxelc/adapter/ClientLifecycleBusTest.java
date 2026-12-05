package dev.voxelc.adapter;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ClientLifecycleBus}, ordered {@link ClientLifecycleParticipant} dispatch
 * across all 4 cold-path events ({@code ResourceReload}, idempotent {@code WorldUnload},
 * {@code ChunkUnload}, {@code ConfigChanged}), 3-frame deferred bindless reclaim, and Stage 0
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
        assertTrue(sync.syncBlockAtlasPin(3L, 0x300L, 0x200L),
                "Non-bindless mode must detect F3+T atlas view changes");
        assertEquals(genBefore, sync.bindlessGeneration(),
                "Pure descriptor sync must NOT invoke clearOnResourceReload internally");
    }

    @Test
    void resourceReloadUsesAuthoritativeFrameIndexForThreeFrameDeferredBindlessReclaim(@TempDir Path tempDir) {
        AtomicInteger slotUpdates = new AtomicInteger();
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        sync.attachBindlessBackend(new BindlessTextureRegistry.BindlessBackend() {
            @Override
            public void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle) {
                slotUpdates.incrementAndGet();
            }

            @Override
            public void updateColorArrayPool(int poolId, long imageViewHandle, long samplerHandle) { }

            @Override
            public void updateAlphaArrayPool(int poolId, long imageViewHandle, long samplerHandle) { }
        });

        int slot = sync.bindlessTextureRegistry().registerOrUpdate("minecraft:entity/pig", 0xABC1L, 0xABC2L);
        assertTrue(slot > 0);
        assertEquals(1, sync.bindlessTextureRegistry().activeDynamicCount());

        AtomicLong liveFrame = new AtomicLong(42L);
        ClientLifecycleBus bus = new ClientLifecycleBus(
                liveFrame::get,
                () -> new HostGraphicsPort.SamplerImageHandles(0x9001L, 0x9002L),
                List.of(new ClientLifecycleParticipant() {
                    @Override
                    public void onResourceReload(ClientLifecycleParticipant.ReloadContext ctx) {
                        assertEquals(42L, ctx.frameIndex());
                        sync.clearOnResourceReload(ctx.frameIndex(), ctx.atlasViewHandle(), ctx.atlasSamplerHandle());
                    }
                }));

        bus.onResourceManagerReload(null);
        assertEquals(0, sync.bindlessTextureRegistry().activeDynamicCount());
        assertEquals(1, sync.bindlessTextureRegistry().pendingReclamationCount());

        sync.reclaimRetiredBindlessSlots(42L);
        sync.reclaimRetiredBindlessSlots(43L);
        sync.reclaimRetiredBindlessSlots(44L);
        assertEquals(1, sync.bindlessTextureRegistry().pendingReclamationCount(),
                "3-frame fence guard must NOT reclaim before authoritative frameIndex + 3");

        sync.reclaimRetiredBindlessSlots(45L);
        assertEquals(0, sync.bindlessTextureRegistry().pendingReclamationCount(),
                "Retired slot must reclaim cleanly once frameIndex + 3 elapses");
    }

    @Test
    void microLodChangesDuringResourceReloadQueueShaderRecompileAndPreserveParticipantOrder() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        List<String> order = new ArrayList<>();
        boolean[] shaderReloadQueued = { false };

        String baseJson = MicroLodGsonLoader.readClasspathDefaultJson();
        String modifiedOverlay = """
                {
                  "globalTuning": {
                    "targetMaxPixels": 12.0
                  },
                  "rules": [
                    { "name": "test_custom_profile", "target": "leaves", "lodProfileId": 9 }
                  ]
                }
                """;
        List<List<String>> packFeed = new ArrayList<>();
        packFeed.add(List.of(baseJson, modifiedOverlay));

        ClientLifecycleBus bus = new ClientLifecycleBus(
                () -> 100L,
                () -> new HostGraphicsPort.SamplerImageHandles(0L, 0L),
                List.of(
                        participant("epoch", order, _ -> {}),
                        participant("session", order, _ -> {}),
                        participant("assets", order, ctx -> {
                            MicroLodGsonLoader.ReloadResult res = assets.reload(
                                    ctx.resourceManager(),
                                    _ -> packFeed.isEmpty() ? List.of(baseJson) : packFeed.removeFirst(),
                                    null);
                            if (res.requiresRemesh()) {
                                ctx.markMicroLodRequiresRemesh();
                            }
                        }),
                        participant("registry", order, _ -> {}),
                        participant("shaders", order, ctx -> {
                            if (ctx.microLodRequiresRemesh()) {
                                shaderReloadQueued[0] = true;
                            }
                        }),
                        participant("extractors", order, _ -> {}),
                        participant("terrain", order, _ -> {})));

        bus.onResourceManagerReload(null);
        assertEquals(
                List.of("epoch", "session", "assets", "registry", "shaders", "extractors", "terrain"),
                order);
        assertTrue(shaderReloadQueued[0],
                "MicroLodGsonLoader table change during F3+T reload must queue ShaderPipelineManager reload");
    }

    @Test
    void worldUnloadIsIdempotentAcrossThreeConsecutiveDisconnectsAndNeverReloadsResourcePackAssets() {
        List<String> events = new ArrayList<>();
        ClientLifecycleBus bus = new ClientLifecycleBus(
                () -> 10L,
                () -> new HostGraphicsPort.SamplerImageHandles(0L, 0L),
                List.of(new ClientLifecycleParticipant() {
                    @Override public void onWorldUnload() { events.add("unload"); }
                    @Override public void onChunkUnload(int cx, int cz) { events.add("chunk:" + cx + "," + cz); }
                    @Override public void onConfigChanged(TerrainConfig cfg) { events.add("cfg:" + cfg.twoPhaseHiZEnabled()); }
                }));

        // Simulate 3x consecutive Minecraft disconnect / resetData / AFTER_CLIENT_LEVEL_CHANGE(null)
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
        TerrainConfig cfg = new TerrainConfig();
        cfg.setTwoPhaseHiZEnabled(false);
        bus.onConfigChanged(cfg);
        assertEquals(List.of("unload", "unload", "chunk:3,-7", "cfg:false"), events);
    }

    @Test
    void resourceReloadPreservesSkyStateWhileWorldUnloadResetsWithoutReloadingPackAssets() throws Exception {
        assertThrows(NoSuchFieldException.class,
                () -> ClientFramePipeline.class.getDeclaredField("lastObservedLevel"));

        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        try (VoxelCClientRuntime runtime = VoxelCClientRuntime.createForTesting(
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
            assertEquals(packGenBeforeReload + 1L, runtime.resourcePackAssets().reloadGeneration(),
                    "onResourceReload must reload ResourcePackAssetContext exactly once");
            assertTrue(runtime.terrainCoordinator().worldEpoch() > epochBeforeReload,
                    "onResourceReload must advance TerrainCoordinator.worldEpoch");
            assertNotNull(runtime.framePipeline().frameContext().skyCloudState(),
                    "onResourceReload must preserve same-frame sky state (only invalidate bindless texture slots)");
            assertNotNull(runtime.framePipeline().frameContext().cameraFrame(),
                    "onResourceReload must preserve same-frame camera state");

            long packGenBeforeQuit = runtime.resourcePackAssets().reloadGeneration();
            long epochBeforeQuit = runtime.terrainCoordinator().worldEpoch();
            runtime.terrainCoordinator().enqueueSection(1, 2, 3, () -> null);

            // 3x consecutive quit hooks must execute world unload ONCE and NEVER reload ResourcePackAssetContext.
            ClientFrameLifecycleBridge.onWorldUnload();
            ClientFrameLifecycleBridge.onWorldUnload();
            ClientFrameLifecycleBridge.onClientLevelChanged(null);

            assertEquals(packGenBeforeQuit, runtime.resourcePackAssets().reloadGeneration(),
                    "onWorldUnload must NEVER reload ResourcePackAssetContext / Micro-LOD / vanilla models");
            assertEquals(epochBeforeQuit + 1L, runtime.terrainCoordinator().worldEpoch(),
                    "Idempotent 3x onWorldUnload must advance worldEpoch exactly once");
            assertNull(runtime.framePipeline().frameContext().skyCloudState(),
                    "onWorldUnload must clear sky state cleanly on Title Screen / dimension transition");
            assertNull(runtime.framePipeline().frameContext().cameraFrame(),
                    "onWorldUnload must clear camera state cleanly on Title Screen / dimension transition");
            assertEquals(0, runtime.framePipeline().residentSections());
            assertFalse(runtime.framePipeline().isTerrainReadyForTakeover());
        } finally {
            ClientFrameLifecycleBridge.bind(null);
        }

        assertNotNull(ResourceLoader.class);
        assertNotNull(ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE);
    }

    private static ClientLifecycleParticipant participant(
            String name,
            List<String> log,
            java.util.function.Consumer<ClientLifecycleParticipant.ReloadContext> onReload) {
        return new ClientLifecycleParticipant() {
            @Override
            public void onResourceReload(ReloadContext context) {
                log.add(name);
                onReload.accept(context);
            }
        };
    }
}
