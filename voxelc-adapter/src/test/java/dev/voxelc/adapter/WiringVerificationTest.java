package dev.voxelc.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.CompiledPipelineBundle;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuDiagnosticsReader;
import dev.voxelc.api.TelemetrySink;
import dev.voxelc.core.shader.ShaderPackHotReloadBridge;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Non-mock integration verification suite locking down VoxelC's Composition Root wiring, Mixin
 * visibility rules, cross-ClassLoader {@link DiagnosticsSpi} sharing, section ingestion, and
 * synchronous shader hot-reload swap (Track {@code m3_integration_wiring_20261127}).
 */
final class WiringVerificationTest {

    private static final VoxelCControlController.ClientRuntimeHooks NOOP_HOOKS =
            new VoxelCControlController.ClientRuntimeHooks() {
                @Override
                public boolean rebuildSections() {
                    return true;
                }

                @Override
                public boolean queueShaderReloadNextFrame() {
                    return true;
                }
            };

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void allClientMixinsLoadCleanlyAndDeclareNoNonPrivateStaticMethods() throws Exception {
        ClassLoader cl = getClass().getClassLoader();
        try (InputStream in = cl.getResourceAsStream("voxelc.client.mixins.json")) {
            assertNotNull(in, "voxelc.client.mixins.json must be on test classpath");
            JsonObject root =
                    JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8))
                            .getAsJsonObject();
            String pkg = root.get("package").getAsString();
            JsonArray clientMixins = root.getAsJsonArray("client");
            assertTrue(clientMixins.size() > 0, "Expected at least one client mixin");

            List<String> violations = new ArrayList<>();
            for (JsonElement elem : clientMixins) {
                String fqn = pkg + "." + elem.getAsString();
                Class<?> mixinClass = Class.forName(fqn, false, cl);
                if (mixinClass.isInterface()) {
                    continue;
                }
                for (Method m : mixinClass.getDeclaredMethods()) {
                    int mods = m.getModifiers();
                    if (Modifier.isStatic(mods) && !Modifier.isPrivate(mods)) {
                        violations.add(mixinClass.getSimpleName() + "." + m.getName() + "()");
                    }
                }
                for (Class<?> nested : mixinClass.getDeclaredClasses()) {
                    if (!Modifier.isPrivate(nested.getModifiers())) {
                        violations.add(mixinClass.getSimpleName() + "$" + nested.getSimpleName());
                    }
                }
            }
            assertTrue(
                    violations.isEmpty(),
                    "Non-interface @Mixin classes must not declare non-private static methods or nested types: "
                            + violations);
        }
    }

    @Test
    void diagnosticsSpiSharesStateAcrossChildFirstClassLoaderBoundary() throws Exception {
        DiagnosticsSpi.registerProvider(
                new DiagnosticsProvider() {
                    @Override
                    public String providerId() {
                        return "wiring-test-agent";
                    }

                    @Override
                    public TelemetrySink telemetrySink() {
                        return new TelemetrySink() {
                            @Override
                            public boolean isEnabled() {
                                return true;
                            }

                            @Override
                            public void recordFrame(FrameTelemetryRecord record) {}

                            @Override
                            public void recordSpan(String spanName, long durationNanos) {}

                            @Override
                            public void recordCounter(String counterName, long delta) {}
                        };
                    }

                    @Override
                    public DetailedHudProvider detailedHudProvider() {
                        return DetailedHudProvider.NO_OP;
                    }

                    @Override
                    public GpuDiagnosticsReader gpuDiagnosticsReader() {
                        return GpuDiagnosticsReader.NO_OP;
                    }
                });

        URL apiCodeSource =
                DiagnosticsSpi.class.getProtectionDomain().getCodeSource().getLocation();
        assertNotNull(apiCodeSource, "voxelc-api code source must be resolvable");

        try (ChildFirstApiClassLoader childLoader =
                new ChildFirstApiClassLoader(
                        new URL[] {apiCodeSource}, getClass().getClassLoader())) {
            Class<?> childSpi = Class.forName(DiagnosticsSpi.class.getName(), true, childLoader);
            assertNotSame(
                    DiagnosticsSpi.class,
                    childSpi,
                    "Child-first loader must load a distinct DiagnosticsSpi Class object");

            boolean attached = (boolean) childSpi.getMethod("isAgentAttached").invoke(null);
            assertTrue(
                    attached,
                    "Child-first DiagnosticsSpi must see provider registered in parent ClassLoader");

            @SuppressWarnings("unchecked")
            Optional<String> providerId =
                    (Optional<String>) childSpi.getMethod("activeProviderId").invoke(null);
            assertEquals(Optional.of("wiring-test-agent"), providerId);

            Object childSink = childSpi.getMethod("telemetrySink").invoke(null);
            Class<?> childSinkIface =
                    Class.forName(TelemetrySink.class.getName(), true, childLoader);
            boolean sinkEnabled = (boolean) childSinkIface.getMethod("isEnabled").invoke(childSink);
            assertTrue(
                    sinkEnabled,
                    "Child-first TelemetrySink must reflect parent provider's active sink");

            Class<?> childHostIface =
                    Class.forName(ControlHostBridge.class.getName(), true, childLoader);
            Class<?> childModeEnum =
                    Class.forName(DebugViewMode.class.getName(), true, childLoader);
            Object shadedEnum = Enum.valueOf(childModeEnum.asSubclass(Enum.class), "SHADED");
            Object childHostProxy =
                    Proxy.newProxyInstance(
                            childLoader,
                            new Class<?>[] {childHostIface},
                            (_, method, _) ->
                                    switch (method.getName()) {
                                        case "viewMode" -> shadedEnum;
                                        case "isVanillaSuppressionEffective",
                                                "rebuildSections",
                                                "reloadShaders",
                                                "resetDefaults",
                                                "applyConfigRawPatch" ->
                                                true;
                                        case "configRawBits", "configDefaultBits" ->
                                                new int[ConfigKey.COUNT];
                                        case "configClampedMask" -> 0L;
                                        default -> null;
                                    });
            childSpi.getMethod("registerControlHost", childHostIface).invoke(null, childHostProxy);

            assertEquals(
                    DebugViewMode.SHADED,
                    DiagnosticsSpi.controlHostBridge().viewMode(),
                    "Parent DiagnosticsSpi must observe ControlHostBridge registered in child ClassLoader");
        }
    }

    @Test
    void liveRendererWiresCowSectionStreamDriverOnInitAndResetsShortCircuitOnClose()
            throws Exception {
        SectionCompileHooks compileHooks = new SectionCompileHooks();
        compileHooks.setVanillaCompileShortCircuited(true);
        ConfigTable config = ConfigTable.defaults();
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        new RenderpearlCameraExtractor(),
                        new SkyAndCloudExtractor(),
                        compileHooks,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            assertNotNull(
                    renderer.streamDriver(),
                    "ClientFramePipeline must own an authoritative CowSectionStreamDriver on construction");
            assertNotNull(
                    renderer.streamDriver().scheduler(),
                    "CowSectionStreamDriver must expose its WorldStreamingScheduler");
        }
        assertFalse(
                compileHooks.isVanillaCompileShortCircuited(),
                "ClientFramePipeline.close() must release Vanilla compile short-circuiting");
    }

    @Test
    void syntheticSectionFlowsThroughProductionIngestionChainToMesh() throws Exception {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.BlockClassification stone = SubchunkExtractor.BlockClassification.SOLID;
        SubchunkExtractor.SubchunkSource source =
                new SubchunkExtractor.SubchunkSource() {
                    @Override
                    public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                        return (x >= 4 && x <= 5 && y >= 4 && y <= 5 && z >= 4 && z <= 5)
                                ? stone
                                : SubchunkExtractor.BlockClassification.AIR;
                    }

                    @Override
                    public int samplePackedLight(int x, int y, int z) {
                        return 0xF0;
                    }

                    @Override
                    public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(
                            int x, int y, int z, QuadDirection dir) {
                        return new SectionSnapshot.FaceMaterial(1, 0, false);
                    }

                    @Override
                    public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(
                            int x, int y, int z) {
                        return List.of();
                    }

                    @Override
                    public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                        return false;
                    }
                };

        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            TerrainCoordinator.SubmitResult submit =
                    coordinator.submitSection(
                            0, 4, 0, true, false, () -> SubchunkExtractor.extract(source, palette));
            assertEquals(TerrainCoordinator.SubmitResult.ACCEPTED, submit);

            List<TerrainCoordinator.CompletedSection> drained = List.of();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (drained.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(2);
                drained = coordinator.drainPendingUploads(8);
            }
            assertEquals(
                    1,
                    drained.size(),
                    "TerrainCoordinator must complete and drain synthetic section");
            assertTrue(
                    drained.getFirst().packed() != null
                            && drained.getFirst().packed().voxelQuadCount() >= 6,
                    "2x2x2 stone cube must emit at least 6 greedy quads");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void reloadShadersImmediatePublishesCompiledBundleIntoHotReloadBridge() throws Exception {
        ConfigTable config = ConfigTable.defaults();
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            renderer.triggerAsyncShaderCompile().get(15, TimeUnit.SECONDS);
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState());

            Field managerField = ClientFramePipeline.class.getDeclaredField("shaderManager");
            managerField.setAccessible(true);
            ShaderPipelineManager manager = (ShaderPipelineManager) managerField.get(renderer);
            Field bridgeField = ShaderPipelineManager.class.getDeclaredField("hotReloadBridge");
            bridgeField.setAccessible(true);
            ShaderPackHotReloadBridge<CompiledPipelineBundle> bridge =
                    (ShaderPackHotReloadBridge<CompiledPipelineBundle>) bridgeField.get(manager);
            CompiledPipelineBundle active =
                    bridge.activePack().orElse(CompiledPipelineBundle.EMPTY);
            assertTrue(
                    active.isCompiled(),
                    "reloadShadersImmediate() must swap the compiled bundle into hotReloadBridge");
        }
    }

    /**
     * Simulates Fabric's child-first {@code KnotClassLoader} loading a duplicate copy of {@code
     * dev.voxelc.api.*} while delegating {@code java.*} to the bootstrap classloader.
     */
    private static final class ChildFirstApiClassLoader extends URLClassLoader {

        private ChildFirstApiClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && name.startsWith("dev.voxelc.api.")) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException ignored) {
                        // Fall through to parent.
                    }
                }
                if (loaded == null) {
                    return super.loadClass(name, resolve);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }
}
