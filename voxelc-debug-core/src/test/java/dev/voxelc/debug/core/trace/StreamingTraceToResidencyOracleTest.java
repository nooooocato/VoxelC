package dev.voxelc.debug.core.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.lod.harness.ReferenceMonotoneController;
import dev.voxelc.lod.harness.ResidencyFuzzOracle;
import dev.voxelc.lod.harness.ResidencyFuzzVerdict;
import dev.voxelc.lod.harness.ResidencyTimelineGenerator;
import dev.voxelc.lod.harness.TimelineFrame;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies round-trip {@code .vctrace} export/read and consumption by {@link ResidencyFuzzOracle}.
 */
final class StreamingTraceToResidencyOracleTest {

    @Test
    void exportedVctraceConvertsIntoTimelineAndPassesResidencyFuzzOracle(@TempDir Path tempDir)
            throws Exception {
        StreamingTrace trace =
                StreamingTraceScenarios.create(StreamingTraceScenarios.HIGH_RD_FLIGHT, 8, 120, 42L);
        Path traceFile = tempDir.resolve("high_rd_flight.vctrace");
        StreamingTraceCodec.write(traceFile, trace);
        StreamingTrace loaded = StreamingTraceCodec.read(traceFile);

        List<ResidencyTimelineGenerator.TraceTickInput> inputs =
                new ArrayList<>(loaded.ticks().size());
        int rd = loaded.header().renderDistance();
        for (StreamingTrace.TraceTick tick : loaded.ticks()) {
            List<Long> arrived = new ArrayList<>();
            List<Long> unloaded = new ArrayList<>();
            for (StreamingTrace.TraceEvent ev : tick.events()) {
                if (ev.kind() == StreamingTrace.EVENT_CHUNK_LOAD) {
                    arrived.add(PackedNodeKey.packLod0(ev.x(), 4, ev.z()));
                } else if (ev.kind() == StreamingTrace.EVENT_CHUNK_UNLOAD) {
                    unloaded.add(PackedNodeKey.packLod0(ev.x(), 4, ev.z()));
                }
            }
            float yawDeg = (float) Math.toDegrees(Math.atan2(tick.fwdX(), -tick.fwdZ()));
            inputs.add(
                    new ResidencyTimelineGenerator.TraceTickInput(
                            tick.tickIndex(),
                            tick.camX(),
                            tick.camY(),
                            tick.camZ(),
                            yawDeg,
                            0.0f,
                            rd,
                            toArray(arrived),
                            toArray(unloaded)));
        }

        List<TimelineFrame> timeline = ResidencyTimelineGenerator.fromTraceTicks(inputs, 6);
        assertEquals(120, timeline.size());
        ResidencyFuzzVerdict verdict =
                ResidencyFuzzOracle.run(
                        42L,
                        timeline,
                        new InMemoryHorizonArenaOracle(),
                        new ReferenceMonotoneController());
        assertTrue(
                verdict.passed(),
                "Exported .vctrace must pass ResidencyFuzzOracle: " + verdict.toJson());
    }

    private static long[] toArray(List<Long> list) {
        long[] out = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            out[i] = list.get(i);
        }
        return out;
    }
}
