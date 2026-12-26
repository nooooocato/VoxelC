package dev.voxelc.api;

import dev.voxelc.api.automation.AutomationHostBridge;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight, zero-allocation service registry connecting {@code voxelc-core}/{@code
 * voxelc-adapter} with an optional {@code voxelc-agent} implementation.
 *
 * <p>Backing state is stored in a JVM-wide {@link System#getProperties()} map so bootstrap/app
 * {@code voxelc-agent} and Fabric's child-first {@code KnotClassLoader} share identical state.
 */
public final class DiagnosticsSpi {

    private DiagnosticsSpi() {}

    /**
     * Explicitly registers a {@link DiagnosticsProvider} (typically called from {@code
     * voxelc-agent}'s {@code premain} before mod initialization).
     *
     * @param provider non-null diagnostics provider
     */
    public static void registerProvider(DiagnosticsProvider provider) {
        Objects.requireNonNull(provider, "provider");
        String providerId = Objects.requireNonNull(provider.providerId(), "provider.providerId()");
        if (providerId.isBlank()) {
            throw new IllegalArgumentException("providerId must not be blank");
        }
        ConcurrentHashMap<String, Object> state = DiagnosticsSpiBridge.sharedState();
        synchronized (state) {
            Object previous = state.get(DiagnosticsSpiBridge.KEY_PROVIDER);
            if (previous != null && previous != provider) {
                DiagnosticsSpiBridge.invokeLifecycleDetach(previous);
            }
            state.put(DiagnosticsSpiBridge.KEY_PROVIDER, provider);
            state.put(DiagnosticsSpiBridge.KEY_PROVIDER_ID, providerId);
            Object sink = Objects.requireNonNullElse(provider.telemetrySink(), TelemetrySink.NO_OP);
            state.put(DiagnosticsSpiBridge.KEY_TELEMETRY_SINK, sink);
            DiagnosticsSpiBridge.telemetrySinkRef(state).set(sink);
            state.put(
                    DiagnosticsSpiBridge.KEY_DETAILED_HUD,
                    Objects.requireNonNullElse(
                            provider.detailedHudProvider(), DetailedHudProvider.NO_OP));
            state.put(
                    DiagnosticsSpiBridge.KEY_GPU_READER,
                    Objects.requireNonNullElse(
                            provider.gpuDiagnosticsReader(), GpuDiagnosticsReader.NO_OP));
            state.put(
                    DiagnosticsSpiBridge.KEY_SHADER_ISA_ENABLED,
                    provider.shaderIsaInspectionEnabled());
            state.put(
                    DiagnosticsSpiBridge.KEY_SHADER_INSPECTION_SINK,
                    Objects.requireNonNullElse(
                            provider.shaderInspectionSink(), ShaderInspectionSink.NO_OP));
            Object currentHost = state.get(DiagnosticsSpiBridge.KEY_CONTROL_HOST);
            if (currentHost != null && currentHost != ControlHostBridge.NO_OP) {
                DiagnosticsSpiBridge.invokeLifecycleAttach(provider, currentHost);
            }
        }
    }

    /**
     * Discovers and registers the first {@link DiagnosticsProvider} available on the current
     * thread's context class loader via {@link ServiceLoader} if no provider is currently attached.
     *
     * @return {@code true} if a provider was discovered and attached
     */
    public static boolean discoverFromServiceLoader() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = DiagnosticsSpi.class.getClassLoader();
        }
        return discoverFromServiceLoader(loader);
    }

    /**
     * Discovers and registers the first {@link DiagnosticsProvider} available on {@code
     * classLoader} via {@link ServiceLoader} if no provider is currently attached.
     *
     * @param classLoader class loader used to locate {@code META-INF/services} declarations
     * @return {@code true} if a provider was discovered and attached
     */
    public static boolean discoverFromServiceLoader(ClassLoader classLoader) {
        Objects.requireNonNull(classLoader, "classLoader");
        ConcurrentHashMap<String, Object> state = DiagnosticsSpiBridge.sharedState();
        synchronized (state) {
            if (state.containsKey(DiagnosticsSpiBridge.KEY_PROVIDER)) {
                return false;
            }
            ServiceLoader<DiagnosticsProvider> loader =
                    ServiceLoader.load(DiagnosticsProvider.class, classLoader);
            Optional<DiagnosticsProvider> first = loader.findFirst();
            if (first.isEmpty()) {
                return false;
            }
            registerProvider(first.get());
            return true;
        }
    }

    /**
     * Registers the active client {@link ControlHostBridge} and notifies any attached provider.
     *
     * @param hostBridge non-null control host bridge
     */
    public static void registerControlHost(ControlHostBridge hostBridge) {
        Objects.requireNonNull(hostBridge, "hostBridge");
        ConcurrentHashMap<String, Object> state = DiagnosticsSpiBridge.sharedState();
        synchronized (state) {
            state.put(DiagnosticsSpiBridge.KEY_CONTROL_HOST, hostBridge);
            Object provider = state.get(DiagnosticsSpiBridge.KEY_PROVIDER);
            if (provider != null && hostBridge != ControlHostBridge.NO_OP) {
                DiagnosticsSpiBridge.invokeLifecycleAttach(provider, hostBridge);
            }
        }
    }

    /**
     * Registers the active client {@link AutomationHostBridge} and immediately notifies it if a Web
     * Inspector port is already bound.
     *
     * @param hostBridge non-null automation host bridge
     */
    public static void registerAutomationHost(AutomationHostBridge hostBridge) {
        Objects.requireNonNull(hostBridge, "hostBridge");
        int currentPort = -1;
        ConcurrentHashMap<String, Object> state = DiagnosticsSpiBridge.sharedState();
        synchronized (state) {
            state.put(DiagnosticsSpiBridge.KEY_AUTOMATION_HOST, hostBridge);
            if (hostBridge != AutomationHostBridge.NO_OP
                    && state.get(DiagnosticsSpiBridge.KEY_INSPECTOR_PORT) instanceof Integer p
                    && p > 0) {
                currentPort = p;
            }
        }
        if (currentPort > 0) {
            hostBridge.onInspectorPortChanged(currentPort);
        }
    }

    /**
     * Publishes the active {@code voxelc-agent} Web Inspector TCP port (or {@code -1} when unbound)
     * and notifies any registered {@link AutomationHostBridge}.
     *
     * @param boundPort bound TCP port, or {@code <= 0} to clear
     */
    public static void publishInspectorPort(int boundPort) {
        AutomationHostBridge toNotify = null;
        int normalized = boundPort > 0 ? boundPort : -1;
        ConcurrentHashMap<String, Object> state = DiagnosticsSpiBridge.sharedState();
        synchronized (state) {
            if (normalized > 0) {
                state.put(DiagnosticsSpiBridge.KEY_INSPECTOR_PORT, normalized);
            } else {
                state.remove(DiagnosticsSpiBridge.KEY_INSPECTOR_PORT);
            }
            Object rawHost = state.get(DiagnosticsSpiBridge.KEY_AUTOMATION_HOST);
            if (rawHost != null && rawHost != AutomationHostBridge.NO_OP) {
                toNotify = DiagnosticsSpiBridge.adaptAutomationHost(rawHost);
            }
        }
        if (toNotify != null) {
            toNotify.onInspectorPortChanged(normalized);
        }
    }

    /**
     * Returns the bound {@code voxelc-agent} Web Inspector TCP port, or {@code -1} if unbound.
     *
     * @return bound TCP port or {@code -1}
     */
    public static int inspectorBoundPort() {
        Object val =
                DiagnosticsSpiBridge.sharedState().get(DiagnosticsSpiBridge.KEY_INSPECTOR_PORT);
        return val instanceof Integer p && p > 0 ? p : -1;
    }

    /**
     * Returns whether a {@link DiagnosticsProvider} is currently attached.
     *
     * @return {@code true} if an agent provider is registered
     */
    public static boolean isAgentAttached() {
        return DiagnosticsSpiBridge.sharedState().containsKey(DiagnosticsSpiBridge.KEY_PROVIDER);
    }

    /**
     * Returns the identifier of the active {@link DiagnosticsProvider}, if attached.
     *
     * @return optional provider id
     */
    public static Optional<String> activeProviderId() {
        Object id = DiagnosticsSpiBridge.sharedState().get(DiagnosticsSpiBridge.KEY_PROVIDER_ID);
        return id instanceof String s ? Optional.of(s) : Optional.empty();
    }

    /**
     * Returns the active {@link TelemetrySink}, defaulting to {@link TelemetrySink#NO_OP}.
     *
     * @return telemetry sink
     */
    public static TelemetrySink telemetrySink() {
        return DiagnosticsSpiBridge.fastTelemetrySink();
    }

    /**
     * Returns the active {@link DetailedHudProvider}, defaulting to {@link
     * DetailedHudProvider#NO_OP}.
     *
     * @return detailed HUD provider
     */
    public static DetailedHudProvider detailedHudProvider() {
        return DiagnosticsSpiBridge.adaptDetailedHud(
                DiagnosticsSpiBridge.sharedState().get(DiagnosticsSpiBridge.KEY_DETAILED_HUD));
    }

    /**
     * Returns the active {@link ControlHostBridge}, defaulting to {@link ControlHostBridge#NO_OP}.
     *
     * @return control host bridge
     */
    public static ControlHostBridge controlHostBridge() {
        return DiagnosticsSpiBridge.adaptControlHost(
                DiagnosticsSpiBridge.sharedState().get(DiagnosticsSpiBridge.KEY_CONTROL_HOST));
    }

    /**
     * Returns the active {@link AutomationHostBridge}, defaulting to {@link
     * AutomationHostBridge#NO_OP}.
     *
     * @return automation host bridge
     */
    public static AutomationHostBridge automationHostBridge() {
        return DiagnosticsSpiBridge.adaptAutomationHost(
                DiagnosticsSpiBridge.sharedState().get(DiagnosticsSpiBridge.KEY_AUTOMATION_HOST));
    }

    /**
     * Returns the active {@link GpuDiagnosticsReader}, defaulting to {@link
     * GpuDiagnosticsReader#NO_OP}.
     *
     * @return GPU diagnostics reader
     */
    public static GpuDiagnosticsReader gpuDiagnosticsReader() {
        return DiagnosticsSpiBridge.adaptGpuReader(
                DiagnosticsSpiBridge.sharedState().get(DiagnosticsSpiBridge.KEY_GPU_READER));
    }

    /**
     * Returns whether runtime shader ISA/statistics inspection is enabled by an attached agent.
     *
     * @return {@code true} when an attached provider requested shader ISA inspection
     */
    public static boolean isShaderIsaInspectionEnabled() {
        Object val =
                DiagnosticsSpiBridge.sharedState().get(DiagnosticsSpiBridge.KEY_SHADER_ISA_ENABLED);
        return Boolean.TRUE.equals(val);
    }

    /**
     * Returns the active {@link ShaderInspectionSink}, defaulting to {@link
     * ShaderInspectionSink#NO_OP}.
     *
     * @return shader inspection sink
     */
    public static ShaderInspectionSink shaderInspectionSink() {
        return DiagnosticsSpiBridge.adaptShaderInspectionSink(
                DiagnosticsSpiBridge.sharedState()
                        .get(DiagnosticsSpiBridge.KEY_SHADER_INSPECTION_SINK));
    }

    /**
     * Detaches any active provider and resets all SPI endpoints to zero-allocation {@code NO_OP}
     * defaults.
     */
    public static void reset() {
        ConcurrentHashMap<String, Object> state = DiagnosticsSpiBridge.sharedState();
        synchronized (state) {
            Object previous = state.remove(DiagnosticsSpiBridge.KEY_PROVIDER);
            state.remove(DiagnosticsSpiBridge.KEY_PROVIDER_ID);
            state.remove(DiagnosticsSpiBridge.KEY_TELEMETRY_SINK);
            DiagnosticsSpiBridge.telemetrySinkRef(state).set(null);
            state.remove(DiagnosticsSpiBridge.KEY_DETAILED_HUD);
            state.remove(DiagnosticsSpiBridge.KEY_GPU_READER);
            state.remove(DiagnosticsSpiBridge.KEY_SHADER_ISA_ENABLED);
            state.remove(DiagnosticsSpiBridge.KEY_SHADER_INSPECTION_SINK);
            state.remove(DiagnosticsSpiBridge.KEY_CONTROL_HOST);
            state.remove(DiagnosticsSpiBridge.KEY_AUTOMATION_HOST);
            state.remove(DiagnosticsSpiBridge.KEY_INSPECTOR_PORT);
            DiagnosticsSpiBridge.clearCaches();
            if (previous != null) {
                DiagnosticsSpiBridge.invokeLifecycleDetach(previous);
            }
        }
    }
}
