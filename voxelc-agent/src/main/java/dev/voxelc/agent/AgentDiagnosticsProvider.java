package dev.voxelc.agent;

import dev.voxelc.agent.inspector.ShaderIsaStore;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuDiagnosticsReader;
import dev.voxelc.api.ShaderInspectionSink;
import dev.voxelc.api.TelemetrySink;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Concrete {@link DiagnosticsProvider} registered by {@link VoxelCAgent} during {@code premain}.
 */
public final class AgentDiagnosticsProvider implements DiagnosticsProvider {

    public static final String PROVIDER_ID = "voxelc-agent";

    private final FrameTelemetryRing telemetryRing;
    private final FfmGpuDiagnosticsReader gpuDiagnosticsReader;
    private final DetailedF7HudFormatter detailedHudFormatter;
    private final AgentTelemetrySink telemetrySink;
    private final ShaderIsaStore shaderIsaStore;
    private volatile ControlHostBridge attachedHost = ControlHostBridge.NO_OP;

    /**
     * Creates a new agent diagnostics provider backed by the given rolling telemetry ring.
     *
     * @param telemetryRing 120-frame rolling ring buffer
     */
    public AgentDiagnosticsProvider(FrameTelemetryRing telemetryRing) {
        this(telemetryRing, new ShaderIsaStore());
    }

    /**
     * Creates a new agent diagnostics provider backed by the given telemetry ring and shader ISA store.
     *
     * @param telemetryRing  120-frame rolling ring buffer
     * @param shaderIsaStore store receiving captured pipeline executable reports
     */
    public AgentDiagnosticsProvider(FrameTelemetryRing telemetryRing, ShaderIsaStore shaderIsaStore) {
        this.telemetryRing = Objects.requireNonNull(telemetryRing, "telemetryRing");
        this.shaderIsaStore = Objects.requireNonNull(shaderIsaStore, "shaderIsaStore");
        this.gpuDiagnosticsReader = new FfmGpuDiagnosticsReader();
        this.detailedHudFormatter = new DetailedF7HudFormatter(telemetryRing);
        this.telemetrySink = new AgentTelemetrySink(telemetryRing);
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public TelemetrySink telemetrySink() {
        return telemetrySink;
    }

    @Override
    public DetailedHudProvider detailedHudProvider() {
        return detailedHudFormatter;
    }

    @Override
    public GpuDiagnosticsReader gpuDiagnosticsReader() {
        return gpuDiagnosticsReader;
    }

    @Override
    public boolean shaderIsaInspectionEnabled() {
        return true;
    }

    @Override
    public ShaderInspectionSink shaderInspectionSink() {
        return shaderIsaStore;
    }

    /**
     * Returns the backing {@link ShaderIsaStore}.
     *
     * @return shader ISA store
     */
    public ShaderIsaStore shaderIsaStore() {
        return shaderIsaStore;
    }

    @Override
    public void onAttach(ControlHostBridge hostBridge) {
        this.attachedHost = Objects.requireNonNullElse(hostBridge, ControlHostBridge.NO_OP);
    }

    @Override
    public void onDetach() {
        this.attachedHost = ControlHostBridge.NO_OP;
        this.telemetryRing.clear();
    }

    /**
     * Returns the backing rolling telemetry ring.
     *
     * @return telemetry ring
     */
    public FrameTelemetryRing telemetryRing() {
        return telemetryRing;
    }

    /**
     * Returns the currently attached {@link ControlHostBridge}.
     *
     * @return control host bridge
     */
    public ControlHostBridge attachedHost() {
        return attachedHost;
    }

    private static final class AgentTelemetrySink implements TelemetrySink {
        private final FrameTelemetryRing ring;
        private final ConcurrentHashMap<String, LongAdder> counters = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, LongAdder> spanTotalsNanos = new ConcurrentHashMap<>();

        private AgentTelemetrySink(FrameTelemetryRing ring) {
            this.ring = ring;
        }

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public void recordFrame(FrameTelemetryRecord record) {
            if (record != null) {
                ring.record(record);
            }
        }

        @Override
        public void recordSpan(String spanName, long durationNanos) {
            if (spanName != null && durationNanos >= 0L) {
                LongAdder adder = spanTotalsNanos.get(spanName);
                if (adder == null) {
                    adder = spanTotalsNanos.computeIfAbsent(spanName, _ -> new LongAdder());
                }
                adder.add(durationNanos);
            }
        }

        @Override
        public void recordCounter(String counterName, long delta) {
            if (counterName != null) {
                LongAdder adder = counters.get(counterName);
                if (adder == null) {
                    adder = counters.computeIfAbsent(counterName, _ -> new LongAdder());
                }
                adder.add(delta);
            }
        }
    }
}
