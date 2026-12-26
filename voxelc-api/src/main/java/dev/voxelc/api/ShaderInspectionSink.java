package dev.voxelc.api;

/**
 * SPI sink receiving captured {@link PipelineExecutableReport} instances when {@code voxelc-agent}
 * is attached and shader ISA inspection is active.
 */
public interface ShaderInspectionSink {

    /** Zero-allocation no-op sink used when {@code voxelc-agent} is detached. */
    ShaderInspectionSink NO_OP =
            new ShaderInspectionSink() {
                @Override
                public void publishReport(PipelineExecutableReport report) {}

                @Override
                public void clearReports() {}
            };

    /**
     * Publishes a captured pipeline executable report.
     *
     * @param report immutable executable report
     */
    void publishReport(PipelineExecutableReport report);

    /** Clears previously published reports (e.g., before a full shader hot-reload). */
    default void clearReports() {}

    /**
     * Publishes the effective compute pipeline compile configuration for observability parity.
     *
     * @param config resolved compile configuration
     */
    default void publishCompileConfig(PipelineCompileConfig config) {}
}
