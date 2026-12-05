package dev.voxelc.adapter;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.VoxelCLiveRenderer;
import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.material.BindlessTextureRegistry;
import java.lang.reflect.Field;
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
import net.minecraft.server.packs.resources.ResourceManager;
import org.joml.Vector4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green TDD tests for Phase 2 Task 2 (FR-C3):
 * Fabric {@code v1} resource reload coordinator, ordered {@link ClientLifecycleParticipant} bus,
 * non-bindless F3+T fallback, authoritative 3-frame bindless reclamation, Micro-LOD Slang reload
 * trigger, synchronous dimension switch without mid-frame clobber, and singleplayer quit cleanup.
 */
@Tag("integration")
final class ClientLifecycleBusTest {

    @Test
    void nonBindlessAtlasHandleChangeIsDetectedWithoutBindlessBackendAndSyncPinIsPure() {
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        assertFalse(sync.isBindlessBackendAttached());

        // First non-zero atlas observation seeds pinned handles without flagging reload
        assertFalse(sync.syncBlockAtlasPin(1L, 0x100L, 0x200L));
        // Repeated identical handles return false
        assertFalse(sync.syncBlockAtlasPin(2L, 0x100L, 0x200L));
        // Even with liveBindlessBackend == null, changing atlas image view (F3+T) MUST trigger true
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

        // Register a pre-reload dynamic texture on slot > 0 at frame 42
        int slot = sync.bindlessTextureRegistry().registerOrUpdate("minecraft:entity/pig", 0xABC1L, 0xABC2L);
        assertTrue(slot > 0);
        assertEquals(1, sync.bindlessTextureRegistry().activeDynamicCount());

        AtomicLong liveFrame = new AtomicLong(42L);
        ClientResourceReloadCoordinator coordinator = new ClientResourceReloadCoordinator(
                liveFrame::get,
                () -> new RenderpearlCameraExtractor.SamplerHandles(0x9001L, 0x9002L),
                new MicroLodGsonLoader(),
                List.of(new ClientLifecycleParticipant() {
                    @Override
                    public void onResourceReload(ClientLifecycleParticipant.ReloadContext ctx) {
                        assertEquals(42L, ctx.frameIndex());
                        sync.clearOnResourceReload(ctx.frameIndex(), ctx.atlasViewHandle(), ctx.atlasSamplerHandle(), false);
                    }
                }));

        coordinator.onResourceManagerReload(null);
        // Active slot count cleared; pre-reload slot is retired at frame 42 + 3 = 45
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
        MicroLodGsonLoader loader = new MicroLodGsonLoader();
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
        // Toggle resource pack list on second reload so requiresRemesh flips true
        List<List<String>> packFeed = new ArrayList<>();
        packFeed.add(List.of(baseJson, modifiedOverlay));

        ClientResourceReloadCoordinator coordinator = new ClientResourceReloadCoordinator(
                () -> 100L,
                () -> RenderpearlCameraExtractor.SamplerHandles.NONE,
                loader,
                overlays -> packFeed.isEmpty() ? List.of(baseJson) : packFeed.removeFirst(),
                null,
                List.of(
                        participant("session", order, _ -> {}),
                        participant("registry", order, _ -> {}),
                        participant("shaders", order, ctx -> {
                            if (ctx.microLodRequiresRemesh()) {
                                shaderReloadQueued[0] = true;
                            }
                        }),
                        participant("extractors", order, _ -> {}),
                        participant("terrain", order, _ -> {})));

        coordinator.onResourceManagerReload(null);
        assertEquals(List.of("session", "registry", "shaders", "extractors", "terrain"), order);
        assertTrue(shaderReloadQueued[0],
                "MicroLodGsonLoader table change during F3+T reload must queue ShaderPipelineManager reload");
    }

    @Test
    void resourceReloadPreservesSkyStateWhileWorldUnloadResetsAndAvoidsMidFrameReset() throws Exception {
        // Verify VoxelCLiveRenderer has removed dead mid-frame level-polling field lastObservedLevel
        assertThrows(NoSuchFieldException.class,
                () -> VoxelCLiveRenderer.class.getDeclaredField("lastObservedLevel"));

        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        try (VoxelCClientRuntime runtime = VoxelCClientRuntime.createForTesting(
                config,
                TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                RefuxSlangBackend::new,
                System::nanoTime)) {
            ClientFrameLifecycleBridge.bind(runtime);
            runtime.liveRenderer().triggerAsyncShaderCompile().get(15, TimeUnit.SECONDS);
            runtime.liveRenderer().onLevelRenderFrame(1280, 720);

            // Capture sky & camera before resource reload
            LevelRenderState lrs = new LevelRenderState();
            CameraRenderState crs = new CameraRenderState();
            runtime.onBeforeLevelRender(lrs, crs, new Vector4f(0.1f, 0.2f, 0.3f, 1.0f), true);
            assertNotNull(runtime.skyAndCloudExtractor().latestState());
            assertNotNull(runtime.cameraExtractor().latestFrame());

            // Resource reload preserves sky & camera state while rebuilding sections cleanly
            runtime.reloadCoordinator().onResourceManagerReload(null);
            assertNotNull(runtime.skyAndCloudExtractor().latestState(),
                    "onResourceReload must preserve same-frame sky state (only invalidate bindless texture slots)");
            assertNotNull(runtime.cameraExtractor().latestFrame(),
                    "onResourceReload must preserve same-frame camera state");

            // Synchronous Save & Quit to Title / Dimension change clears world & frees arena state
            long epochBeforeQuit = runtime.terrainCoordinator().worldEpoch();
            runtime.terrainCoordinator().enqueueSection(1, 2, 3, () -> null);
            ClientFrameLifecycleBridge.onWorldUnload();
            assertNull(runtime.skyAndCloudExtractor().latestState(),
                    "onWorldUnload must clear sky state cleanly on Title Screen / dimension transition");
            assertNull(runtime.cameraExtractor().latestFrame(),
                    "onWorldUnload must clear camera state cleanly on Title Screen / dimension transition");
            assertEquals(0, runtime.liveRenderer().residentSections());
            assertFalse(runtime.liveRenderer().isTerrainReadyForTakeover());
            assertTrue(runtime.terrainCoordinator().worldEpoch() > epochBeforeQuit);
        } finally {
            ClientFrameLifecycleBridge.bind(null);
        }

        // Verify Fabric v1 API types referenced by VoxelCClientMod & coordinator resolve cleanly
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
