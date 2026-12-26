package dev.voxelc.agent;

import dev.voxelc.agent.inspector.ClassHotReloader;
import dev.voxelc.agent.inspector.MetricsJsonSerializer;
import dev.voxelc.agent.inspector.ShaderIsaStore;
import dev.voxelc.agent.inspector.WebInspectorServer;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.VoxelCApi;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.util.List;

/**
 * Post-bootstrap runtime wiring for {@link VoxelCAgent}. Loaded strictly after {@code voxelc-api}
 * has been placed on the Bootstrap ClassLoader so {@link DiagnosticsSpi} is never split across
 * {@code AppClassLoader} and Fabric's {@code KnotClassLoader}.
 */
public final class AgentRuntime {

    private static final Object LOCK = new Object();
    private static volatile boolean attached;
    private static volatile boolean shutdownHookRegistered;
    private static volatile Instrumentation activeInstrumentation;
    private static volatile ClassHotReloader activeHotReloader;
    private static volatile AgentDiagnosticsProvider activeProvider;
    private static volatile VoxelCBytecodeProbeTransformer activeTransformer;
    private static volatile WebInspectorServer activeInspector;

    private AgentRuntime() {}

    public static void attach(String agentArgs, Instrumentation instrumentation) {
        synchronized (LOCK) {
            closeActiveInspector();

            FrameTelemetryRing ring = new FrameTelemetryRing();
            ShaderIsaStore isaStore = new ShaderIsaStore();
            AgentDiagnosticsProvider provider = new AgentDiagnosticsProvider(ring, isaStore);
            DiagnosticsSpi.registerProvider(provider);

            VoxelCBytecodeProbeTransformer transformer =
                    VoxelCBytecodeProbeTransformer.defaultTransformer();
            if (instrumentation != null) {
                instrumentation.addTransformer(transformer, false);
            }
            ClassHotReloader hotReloader = new ClassHotReloader(instrumentation);

            int requestedPort = parseRequestedPort(agentArgs);
            WebInspectorServer inspector =
                    startInspector(requestedPort, ring, isaStore, hotReloader);
            ensureShutdownHook();

            activeInstrumentation = instrumentation;
            activeHotReloader = hotReloader;
            activeProvider = provider;
            activeTransformer = transformer;
            activeInspector = inspector;
            attached = true;

            if (inspector != null) {
                System.out.println(
                        "[VoxelC-Agent] Attached (Web Inspector: http://"
                                + WebInspectorServer.BIND_HOST
                                + ":"
                                + inspector.boundPort()
                                + ")");
            } else {
                System.out.println("[VoxelC-Agent] Attached (Web Inspector disabled/unavailable)");
            }
        }
    }

    public static void detach() {
        synchronized (LOCK) {
            closeActiveInspector();
            attached = false;
            activeInstrumentation = null;
            activeHotReloader = null;
            activeProvider = null;
            activeTransformer = null;
            DiagnosticsSpi.reset();
            ProbeRuntime.reset();
        }
    }

    public static boolean isAttached() {
        return attached;
    }

    public static int inspectorPort() {
        WebInspectorServer inspector = activeInspector;
        return inspector != null ? inspector.boundPort() : -1;
    }

    public static AgentDiagnosticsProvider activeProvider() {
        return activeProvider;
    }

    public static VoxelCBytecodeProbeTransformer activeTransformer() {
        return activeTransformer;
    }

    /**
     * @return active JVM {@link Instrumentation} handle, or {@code null} when detached.
     */
    public static Instrumentation activeInstrumentation() {
        return activeInstrumentation;
    }

    /**
     * @return active {@link ClassHotReloader}, or {@code null} when detached.
     */
    public static ClassHotReloader activeHotReloader() {
        return activeHotReloader;
    }

    public static String targetModId() {
        return VoxelCApi.MOD_ID;
    }

    public static int parseRequestedPort(String agentArgs) {
        if (agentArgs == null || agentArgs.isBlank()) {
            return WebInspectorServer.DEFAULT_PORT;
        }
        for (String token : agentArgs.split(",")) {
            String trimmed = token.trim();
            if ("noInspector".equalsIgnoreCase(trimmed)) {
                return -1;
            }
            if (trimmed.startsWith("port=")) {
                try {
                    return Integer.parseInt(trimmed.substring("port=".length()).trim());
                } catch (NumberFormatException _) {
                    return WebInspectorServer.DEFAULT_PORT;
                }
            }
        }
        return WebInspectorServer.DEFAULT_PORT;
    }

    private static WebInspectorServer startInspector(
            int requestedPort,
            FrameTelemetryRing ring,
            ShaderIsaStore isaStore,
            ClassHotReloader hotReloader) {
        if (requestedPort < 0) {
            return null;
        }
        ControlHostBridge dynamicHost = new DelegatingControlHostBridge();
        WebInspectorServer server =
                new WebInspectorServer(
                        requestedPort,
                        dynamicHost,
                        () -> buildMetricsSnapshot(ring),
                        Runnable::run,
                        WebInspectorServer.DEFAULT_CLIENT_TIMEOUT,
                        isaStore,
                        hotReloader);
        // Start from a daemon thread so HttpServer's internal HTTP-Dispatcher inherits daemon=true
        // and never blocks JVM exit (e.g. standalone -javaagent runs).
        IOException[] failure = new IOException[1];
        Thread starter =
                Thread.ofPlatform()
                        .daemon(true)
                        .name("voxelc-agent-inspector-init")
                        .start(() -> {
                            try {
                                server.start();
                            } catch (IOException e) {
                                failure[0] = e;
                            }
                        });
        try {
            starter.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            server.close();
            System.err.println("[VoxelC-Agent] Interrupted while starting Web Inspector");
            return null;
        }
        if (failure[0] != null) {
            System.err.println(
                    "[VoxelC-Agent] Failed to start Web Inspector: " + failure[0].getMessage());
            return null;
        }
        return server;
    }

    private static void ensureShutdownHook() {
        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            Runtime.getRuntime()
                    .addShutdownHook(
                            Thread.ofPlatform()
                                    .daemon(true)
                                    .name("voxelc-agent-shutdown")
                                    .unstarted(AgentRuntime::closeActiveInspector));
        }
    }

    private static WebInspectorServer.MetricsSnapshot buildMetricsSnapshot(
            FrameTelemetryRing ring) {
        FrameTelemetryRecord latest = ring.latest().orElse(null);
        List<FrameTelemetryRecord> history = ring.snapshot(MetricsJsonSerializer.MAX_HISTORY);
        HardwareSnapshot hardware =
                latest != null ? latest.hardwareSnapshot() : HardwareSnapshot.UNKNOWN;
        return new WebInspectorServer.MetricsSnapshot(latest, history, hardware);
    }

    private static void closeActiveInspector() {
        WebInspectorServer inspector = activeInspector;
        activeInspector = null;
        if (inspector != null) {
            inspector.close();
        }
    }

    private static final class DelegatingControlHostBridge implements ControlHostBridge {
        @Override
        public DebugViewMode viewMode() {
            return DiagnosticsSpi.controlHostBridge().viewMode();
        }

        @Override
        public void setViewMode(DebugViewMode mode) {
            DiagnosticsSpi.controlHostBridge().setViewMode(mode);
        }

        @Override
        public boolean isVanillaSuppressionEffective() {
            return DiagnosticsSpi.controlHostBridge().isVanillaSuppressionEffective();
        }

        @Override
        public boolean rebuildSections() {
            return DiagnosticsSpi.controlHostBridge().rebuildSections();
        }

        @Override
        public boolean reloadShaders() {
            return DiagnosticsSpi.controlHostBridge().reloadShaders();
        }

        @Override
        public boolean resetDefaults() {
            return DiagnosticsSpi.controlHostBridge().resetDefaults();
        }

        @Override
        public int[] configRawBits() {
            return DiagnosticsSpi.controlHostBridge().configRawBits();
        }

        @Override
        public int[] configDefaultBits() {
            return DiagnosticsSpi.controlHostBridge().configDefaultBits();
        }

        @Override
        public long configClampedMask() {
            return DiagnosticsSpi.controlHostBridge().configClampedMask();
        }

        @Override
        public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
            return DiagnosticsSpi.controlHostBridge().applyConfigRawPatch(rawBits, presentMask);
        }

        @Override
        public String inspectCrosshair() {
            return DiagnosticsSpi.controlHostBridge().inspectCrosshair();
        }
    }
}
