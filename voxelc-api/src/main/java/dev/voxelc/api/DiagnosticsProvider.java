package dev.voxelc.api;

/**
 * Service Provider Interface implemented by {@code voxelc-agent} and registered either explicitly
 * during {@code premain} or via {@link java.util.ServiceLoader}.
 */
public interface DiagnosticsProvider {

    /**
     * Returns a stable identifier for this diagnostics provider (for example, {@code "voxelc-agent"}).
     *
     * @return non-blank provider identifier
     */
    String providerId();

    /**
     * Returns the {@link TelemetrySink} supplied by this provider.
     *
     * @return telemetry sink, defaulting to {@link TelemetrySink#NO_OP}
     */
    default TelemetrySink telemetrySink() {
        return TelemetrySink.NO_OP;
    }

    /**
     * Returns the {@link DetailedHudProvider} supplied by this provider.
     *
     * @return detailed HUD provider, defaulting to {@link DetailedHudProvider#NO_OP}
     */
    default DetailedHudProvider detailedHudProvider() {
        return DetailedHudProvider.NO_OP;
    }

    /**
     * Returns the {@link GpuDiagnosticsReader} supplied by this provider.
     *
     * @return GPU diagnostics reader, defaulting to {@link GpuDiagnosticsReader#NO_OP}
     */
    default GpuDiagnosticsReader gpuDiagnosticsReader() {
        return GpuDiagnosticsReader.NO_OP;
    }

    /**
     * Returns whether runtime Vulkan pipeline executable ISA/statistics capture should be enabled.
     *
     * @return {@code true} to enable {@code VK_KHR_pipeline_executable_properties} capture
     */
    default boolean shaderIsaInspectionEnabled() {
        return false;
    }

    /**
     * Returns the {@link ShaderInspectionSink} supplied by this provider.
     *
     * @return shader inspection sink, defaulting to {@link ShaderInspectionSink#NO_OP}
     */
    default ShaderInspectionSink shaderInspectionSink() {
        return ShaderInspectionSink.NO_OP;
    }

    /**
     * Callback invoked when a client {@link ControlHostBridge} is available for this provider.
     *
     * @param hostBridge active control host bridge
     */
    default void onAttach(ControlHostBridge hostBridge) {
    }

    /**
     * Callback invoked when this provider is detached or {@link DiagnosticsSpi#reset()} is called.
     */
    default void onDetach() {
    }
}
