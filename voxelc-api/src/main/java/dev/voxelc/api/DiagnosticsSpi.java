package dev.voxelc.api;

import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Lightweight, zero-allocation service registry connecting {@code voxelc-core}/{@code voxelc-adapter}
 * with an optional {@code voxelc-agent} implementation.
 *
 * <p>When no provider is registered, all accessors return immutable zero-allocation {@code NO_OP}
 * singletons without allocating probe buffers, telemetry rings, or background threads.
 */
public final class DiagnosticsSpi {

    private static final Object LIFECYCLE_LOCK = new Object();

    private static volatile DiagnosticsProvider activeProvider;
    private static volatile TelemetrySink telemetrySink = TelemetrySink.NO_OP;
    private static volatile DetailedHudProvider detailedHudProvider = DetailedHudProvider.NO_OP;
    private static volatile GpuDiagnosticsReader gpuDiagnosticsReader = GpuDiagnosticsReader.NO_OP;
    private static volatile ControlHostBridge controlHostBridge = ControlHostBridge.NO_OP;

    private DiagnosticsSpi() {
    }

    /**
     * Explicitly registers a {@link DiagnosticsProvider} (typically called from {@code voxelc-agent}'s
     * {@code premain} before mod initialization).
     *
     * @param provider non-null diagnostics provider
     */
    public static void registerProvider(DiagnosticsProvider provider) {
        Objects.requireNonNull(provider, "provider");
        String providerId = Objects.requireNonNull(provider.providerId(), "provider.providerId()");
        if (providerId.isBlank()) {
            throw new IllegalArgumentException("providerId must not be blank");
        }
        synchronized (LIFECYCLE_LOCK) {
            DiagnosticsProvider previous = activeProvider;
            if (previous != null && previous != provider) {
                previous.onDetach();
            }
            activeProvider = provider;
            telemetrySink = Objects.requireNonNullElse(provider.telemetrySink(), TelemetrySink.NO_OP);
            detailedHudProvider = Objects.requireNonNullElse(
                    provider.detailedHudProvider(),
                    DetailedHudProvider.NO_OP
            );
            gpuDiagnosticsReader = Objects.requireNonNullElse(
                    provider.gpuDiagnosticsReader(),
                    GpuDiagnosticsReader.NO_OP
            );
            ControlHostBridge currentHost = controlHostBridge;
            if (currentHost != ControlHostBridge.NO_OP) {
                provider.onAttach(currentHost);
            }
        }
    }

    /**
     * Discovers and registers the first {@link DiagnosticsProvider} available on the current thread's
     * context class loader via {@link ServiceLoader} if no provider is currently attached.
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
     * Discovers and registers the first {@link DiagnosticsProvider} available on {@code classLoader}
     * via {@link ServiceLoader} if no provider is currently attached.
     *
     * @param classLoader class loader used to locate {@code META-INF/services} declarations
     * @return {@code true} if a provider was discovered and attached
     */
    public static boolean discoverFromServiceLoader(ClassLoader classLoader) {
        Objects.requireNonNull(classLoader, "classLoader");
        synchronized (LIFECYCLE_LOCK) {
            if (activeProvider != null) {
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
        synchronized (LIFECYCLE_LOCK) {
            controlHostBridge = hostBridge;
            DiagnosticsProvider provider = activeProvider;
            if (provider != null && hostBridge != ControlHostBridge.NO_OP) {
                provider.onAttach(hostBridge);
            }
        }
    }

    /**
     * Returns whether a {@link DiagnosticsProvider} is currently attached.
     *
     * @return {@code true} if an agent provider is registered
     */
    public static boolean isAgentAttached() {
        return activeProvider != null;
    }

    /**
     * Returns the identifier of the active {@link DiagnosticsProvider}, if attached.
     *
     * @return optional provider id
     */
    public static Optional<String> activeProviderId() {
        DiagnosticsProvider provider = activeProvider;
        return provider == null ? Optional.empty() : Optional.of(provider.providerId());
    }

    /**
     * Returns the active {@link TelemetrySink}, defaulting to {@link TelemetrySink#NO_OP}.
     *
     * @return telemetry sink
     */
    public static TelemetrySink telemetrySink() {
        return telemetrySink;
    }

    /**
     * Returns the active {@link DetailedHudProvider}, defaulting to {@link DetailedHudProvider#NO_OP}.
     *
     * @return detailed HUD provider
     */
    public static DetailedHudProvider detailedHudProvider() {
        return detailedHudProvider;
    }

    /**
     * Returns the active {@link ControlHostBridge}, defaulting to {@link ControlHostBridge#NO_OP}.
     *
     * @return control host bridge
     */
    public static ControlHostBridge controlHostBridge() {
        return controlHostBridge;
    }

    /**
     * Returns the active {@link GpuDiagnosticsReader}, defaulting to {@link GpuDiagnosticsReader#NO_OP}.
     *
     * @return GPU diagnostics reader
     */
    public static GpuDiagnosticsReader gpuDiagnosticsReader() {
        return gpuDiagnosticsReader;
    }

    /**
     * Detaches any active provider and resets all SPI endpoints to zero-allocation {@code NO_OP} defaults.
     */
    public static void reset() {
        synchronized (LIFECYCLE_LOCK) {
            DiagnosticsProvider previous = activeProvider;
            activeProvider = null;
            telemetrySink = TelemetrySink.NO_OP;
            detailedHudProvider = DetailedHudProvider.NO_OP;
            gpuDiagnosticsReader = GpuDiagnosticsReader.NO_OP;
            controlHostBridge = ControlHostBridge.NO_OP;
            if (previous != null) {
                previous.onDetach();
            }
        }
    }
}
