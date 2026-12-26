package dev.voxelc.adapter;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.texture.TierAPrewarmCircuitBreaker;
import dev.voxelc.adapter.texture.TierATextureCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import dev.voxelc.texture.cache.SpriteCompileInput;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.joml.Vector4f;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Release hardening tests verifying:
 *
 * <ol>
 *   <li>Clean OpenGL / non-Vulkan passthrough with zero ResourceManager block texture scans, zero
 *       Tier-A prewarm tasks or threads, and zero chunk/frame streaming work.
 *   <li>First-error circuit-breaker and dedup behavior when a {@link LinkageError} ({@link
 *       NoClassDefFoundError}) occurs during Tier-A prewarm while sibling threads read a live
 *       {@link FileSystem ZipFileSystem}.
 * </ol>
 */
final class ReleaseHardeningTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void openGlBackendRunsCleanPassthroughWithZeroTextureScansZeroPrewarmAndZeroStreaming(
            @TempDir Path tempDir) throws Exception {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);

        AtomicInteger blockTextureListCalls = new AtomicInteger();
        AtomicInteger texturePrefixListCalls = new AtomicInteger();
        byte[] samplePng = encodeSolidPng(16, 16, 128, 128, 128, 255);
        ResourceManager spyingRm =
                new ResourceManager() {
                    @Override
                    public Set<String> getNamespaces() {
                        return Set.of("minecraft");
                    }

                    @Override
                    public Optional<Resource> getResource(Identifier id) {
                        return Optional.empty();
                    }

                    @Override
                    public List<Resource> getResourceStack(Identifier id) {
                        return List.of();
                    }

                    @Override
                    public Map<Identifier, Resource> listResources(
                            String prefix, Selector selector) {
                        if (prefix != null && prefix.startsWith("textures")) {
                            texturePrefixListCalls.incrementAndGet();
                        }
                        if ("textures/block".equals(prefix)) {
                            blockTextureListCalls.incrementAndGet();
                            return Map.of(
                                    Identifier.fromNamespaceAndPath(
                                            "minecraft", "textures/block/stone.png"),
                                    new Resource(null, () -> new ByteArrayInputStream(samplePng)));
                        }
                        return Map.of();
                    }

                    @Override
                    public Map<Identifier, List<Resource>> listResourceStacks(
                            String prefix, Selector selector) {
                        return Map.of();
                    }

                    @Override
                    public Stream<PackResources> listPacks() {
                        return Stream.empty();
                    }
                };

        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        config,
                        TestHostPorts.fakeGraphicsPort(false, false, 0L, 0L),
                        StubShaderCompilerBackend::new,
                        System::nanoTime,
                        tempDir)) {
            // Lazy Tier-A initialization: constructing on OpenGL must not allocate compiler or
            // worker threads.
            Field compilerField = TierATextureCoordinator.class.getDeclaredField("compiler");
            compilerField.setAccessible(true);
            assertNull(
                    compilerField.get(runtime.tierATextureCoordinator()),
                    "TierATextureCoordinator must lazily defer compiler/thread creation on OpenGL");

            PreparableReloadListener.SharedState sharedState =
                    new PreparableReloadListener.SharedState(spyingRm);
            assertDoesNotThrow(() ->
                    runtime.lifecycleBus()
                            .reload(
                                    sharedState,
                                    Runnable::run,
                                    CompletableFuture::completedFuture,
                                    Runnable::run)
                            .get(10, TimeUnit.SECONDS));

            assertEquals(
                    0,
                    blockTextureListCalls.get(),
                    "OpenGL passthrough must perform ZERO listResources(\"textures/block\", ...) calls");
            assertEquals(
                    0,
                    texturePrefixListCalls.get(),
                    "OpenGL passthrough must perform ZERO texture resource scans");
            assertEquals(
                    0,
                    runtime.tierATextureCoordinator().prewarmedCount(),
                    "OpenGL passthrough must prewarm ZERO Tier-A sprites");
            assertNull(
                    compilerField.get(runtime.tierATextureCoordinator()),
                    "OpenGL reload must NOT initialize Tier-A compiler or spawn worker threads");

            // Chunk & world dirty hooks must short-circuit cleanly on OpenGL without queueing
            // sections.
            runtime.onChunkLoaded(null, 0, 0);
            runtime.onBlockDirty(BlockPos.ZERO);
            runtime.onSectionDirtyWithNeighbors(0, 4, 0);
            runtime.onSectionRangeDirty(0, 0, 0, 1, 1, 1);
            runtime.onLightUpdate(0, 4, 0);
            runtime.onBiomesReplaced(0, 0);

            assertEquals(
                    0,
                    runtime.framePipeline().streamDriver().scheduler().residency().dirtyCount(),
                    "OpenGL passthrough must queue ZERO dirty sections in streaming scheduler");
            assertEquals(
                    0,
                    runtime.terrainCoordinator().queuedCount(),
                    "OpenGL passthrough must enqueue ZERO sections in TerrainCoordinator");

            // Frame render hook must run cleanly with zero Tier-A promotion or section streaming.
            assertDoesNotThrow(() ->
                    runtime.onBeforeLevelRender(
                            new LevelRenderState(),
                            new CameraRenderState(),
                            new Vector4f(0.5f, 0.6f, 0.7f, 1.0f),
                            true));
            assertDoesNotThrow(runtime::onEndWorldRender);
            assertNull(
                    compilerField.get(runtime.tierATextureCoordinator()),
                    "OpenGL onBeforeLevelRender must leave Tier-A compiler uninitialized");
        }
    }

    @Test
    void circuitBreakerUnitInvariantsTripImmediatelyOnLinkageAndAfterThreeUnexpectedErrors() {
        TierAPrewarmCircuitBreaker linkageBreaker = new TierAPrewarmCircuitBreaker();
        assertFalse(linkageBreaker.isTripped());
        assertNull(linkageBreaker.firstFatal());
        assertEquals(0, linkageBreaker.suppressedCount());
        assertEquals(0, linkageBreaker.nonFatalCount());

        NoClassDefFoundError rootErr = new NoClassDefFoundError("org/lwjgl/util/ktx/KTX");
        assertTrue(
                linkageBreaker.recordFailure(new CompletionException(rootErr)),
                "1st LinkageError must trip immediately and return true strictly once");
        assertTrue(linkageBreaker.isTripped());
        assertTrue(linkageBreaker.isLinkageErrorTripped());
        assertSame(
                rootErr,
                linkageBreaker.firstFatal(),
                "Must unwrap CompletionException to root LinkageError");
        assertEquals(0, linkageBreaker.suppressedCount());

        assertFalse(
                linkageBreaker.recordFailure(
                        new ExecutionException(new NoClassDefFoundError("second"))),
                "2nd error after trip must return false without spamming logs");
        assertFalse(
                linkageBreaker.recordFailure(new IllegalStateException("third")),
                "3rd error after trip must return false without spamming logs");
        assertEquals(2, linkageBreaker.suppressedCount());

        TierAPrewarmCircuitBreaker unexpectedBreaker = new TierAPrewarmCircuitBreaker();
        assertFalse(unexpectedBreaker.recordFailure(new IllegalStateException("err-1")));
        assertFalse(unexpectedBreaker.isTripped());
        assertEquals(1, unexpectedBreaker.nonFatalCount());

        assertFalse(unexpectedBreaker.recordFailure(new IllegalStateException("err-2")));
        assertFalse(unexpectedBreaker.isTripped());
        assertEquals(2, unexpectedBreaker.nonFatalCount());

        IllegalStateException third = new IllegalStateException("err-3");
        assertTrue(
                unexpectedBreaker.recordFailure(third),
                "3rd unexpected Throwable must trip circuit breaker and return true strictly once");
        assertTrue(unexpectedBreaker.isTripped());
        assertFalse(unexpectedBreaker.isLinkageErrorTripped());
        assertSame(third, unexpectedBreaker.firstFatal());

        assertFalse(unexpectedBreaker.recordFailure(new IllegalStateException("err-4")));
        assertEquals(1, unexpectedBreaker.suppressedCount());
    }

    @Test
    void noClassDefFoundErrorDuringPrewarmTripsCleanlyPreservesZipFileSystemAndFallsBackToTierB(
            @TempDir Path tempDir) throws Exception {
        byte[] samplePng = encodeSolidPng(16, 16, 90, 140, 200, 255);
        Path zipPath = tempDir.resolve("mock_minecraft.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (int i = 0; i < 12; i++) {
                zos.putNextEntry(
                        new ZipEntry("assets/minecraft/textures/block/sprite_" + i + ".png"));
                zos.write(samplePng);
                zos.closeEntry();
            }
        }

        URI zipUri = URI.create("jar:" + zipPath.toUri());
        CountDownLatch siblingStarted = new CountDownLatch(1);
        AtomicInteger linkageThrowCount = new AtomicInteger();

        try (FileSystem zipFs = FileSystems.newFileSystem(zipUri, Map.of());
                TierATextureCoordinator coordinator =
                        new TierATextureCoordinator(tempDir.resolve("tierA-cache"), 3)) {

            Map<Identifier, Resource> resourceMap = new LinkedHashMap<>();
            // Sprite 0 simulates missing lwjgl-ktx LinkageError; siblings read real ZipFileSystem
            // entries concurrently.
            Identifier failingId =
                    Identifier.fromNamespaceAndPath("minecraft", "textures/block/sprite_0.png");
            resourceMap.put(
                    failingId,
                    new Resource(
                            null,
                            () -> {
                                try {
                                    siblingStarted.await(2, TimeUnit.SECONDS);
                                } catch (InterruptedException _) {
                                    Thread.currentThread().interrupt();
                                }
                                linkageThrowCount.incrementAndGet();
                                throw new NoClassDefFoundError("org/lwjgl/util/ktx/KTX");
                            }));

            for (int i = 1; i < 12; i++) {
                final int idx = i;
                Identifier id =
                        Identifier.fromNamespaceAndPath(
                                "minecraft", "textures/block/sprite_" + idx + ".png");
                Path zipEntryPath =
                        zipFs.getPath("/assets/minecraft/textures/block/sprite_" + idx + ".png");
                resourceMap.put(
                        id,
                        new Resource(
                                null,
                                () -> {
                                    siblingStarted.countDown();
                                    try {
                                        Thread.sleep(25L);
                                    } catch (InterruptedException _) {
                                        Thread.currentThread().interrupt();
                                    }
                                    InputStream in = Files.newInputStream(zipEntryPath);
                                    return in;
                                }));
            }

            ResourceManager zipBackedRm =
                    new ResourceManager() {
                        @Override
                        public Set<String> getNamespaces() {
                            return Set.of("minecraft");
                        }

                        @Override
                        public Optional<Resource> getResource(Identifier id) {
                            return Optional.empty();
                        }

                        @Override
                        public List<Resource> getResourceStack(Identifier id) {
                            return List.of();
                        }

                        @Override
                        public Map<Identifier, Resource> listResources(
                                String prefix, Selector selector) {
                            return "textures/block".equals(prefix) ? resourceMap : Map.of();
                        }

                        @Override
                        public Map<Identifier, List<Resource>> listResourceStacks(
                                String prefix, Selector selector) {
                            return Map.of();
                        }

                        @Override
                        public Stream<PackResources> listPacks() {
                            return Stream.empty();
                        }
                    };

            // Must NEVER throw out of prepareResourceReload to abort Minecraft's ResourceReload.
            TierATextureCoordinator.PreparedReload prepared =
                    assertDoesNotThrow(() -> coordinator.prepareResourceReload(zipBackedRm, null));
            assertNotNull(prepared);
            assertEquals(
                    0,
                    prepared.summary().prewarmedCount(),
                    "Tripped prepareResourceReload must return emptyNoOp PreparedReload");
            assertFalse(
                    coordinator.applyPreparedResourceReload(1L, prepared),
                    "emptyNoOp PreparedReload must not overwrite live state");
            assertTrue(
                    linkageThrowCount.get() >= 1,
                    "Simulated NoClassDefFoundError must have been hit");
            assertTrue(
                    coordinator.isFatalLinkageDisabled(),
                    "LinkageError must permanently disable Tier A for the session");
            assertFalse(
                    coordinator.isEnabled(),
                    "TextureRegistryApi.isEnabled() must report false once permanently disabled");

            // Real ZipFileSystem must stay 100% open & readable (no ClosedChannelException from
            // mid-read interrupt).
            assertTrue(
                    zipFs.isOpen(),
                    "ZipFileSystem must remain open after prepareResourceReload abort");
            byte[] postRead =
                    assertDoesNotThrow(() ->
                            Files.readAllBytes(
                                    zipFs.getPath(
                                            "/assets/minecraft/textures/block/sprite_1.png")));
            assertTrue(
                    postRead.length > 0,
                    "ZipFileSystem entries must remain readable without ClosedChannelException");

            // Subsequent runtime submissions must cleanly no-op onto Tier B without throwing or
            // spawning work.
            byte[] rgba = new byte[16 * 16 * 4];
            assertNull(
                    coordinator.submitSpriteForTierA(
                            new SpriteCompileInput(
                                    "minecraft:block/stone", 16, 16, 1, rgba, null, false, null)),
                    "Subsequent submitSpriteForTierA after fatal linkage disable must cleanly return null");
            assertTrue(
                    coordinator.resolveHandleForSprite("minecraft:block/stone", true).isTierB(),
                    "Sprite must cleanly fall back to Tier B block atlas");
        }
    }

    private static byte[] encodeSolidPng(int width, int height, int r, int g, int b, int a)
            throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        int argb = (a << 24) | (r << 16) | (g << 8) | b;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                img.setRGB(x, y, argb);
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", baos);
        return baos.toByteArray();
    }
}
