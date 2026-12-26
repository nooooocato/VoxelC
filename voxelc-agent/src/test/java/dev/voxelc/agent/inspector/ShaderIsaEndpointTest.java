package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.agent.AgentDiagnosticsProvider;
import dev.voxelc.agent.FrameTelemetryRing;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.ExecutableStatistic;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.InternalRepresentation;
import dev.voxelc.api.PipelineCompileConfig;
import dev.voxelc.api.PipelineExecutableReport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ShaderIsaEndpointTest {

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void agentProviderEnablesShaderIsaAndWebInspectorServesAnalysisProfileAndAssets()
            throws Exception {
        ShaderIsaStore store = new ShaderIsaStore();
        AgentDiagnosticsProvider provider =
                new AgentDiagnosticsProvider(new FrameTelemetryRing(), store);
        DiagnosticsSpi.registerProvider(provider);

        assertTrue(DiagnosticsSpi.isShaderIsaInspectionEnabled());

        DiagnosticsSpi.shaderInspectionSink()
                .publishCompileConfig(
                        new PipelineCompileConfig(
                                "IMR_SSBO_MINMAX",
                                Map.of("RASTER_BATCH_SIZE", "12", "TRANSLUCENT_BATCH_SIZE", "4"),
                                Map.of("kHeavyTileChunkQuads", "256", "kEnableDiagCounters", "1")));

        DiagnosticsSpi.shaderInspectionSink()
                .publishReport(
                        new PipelineExecutableReport(
                                "QUAD_SETUP",
                                "main",
                                "COMPUTE",
                                32,
                                List.of(
                                        new ExecutableStatistic(
                                                "Register Count", "NV regs", "UINT64", "56"),
                                        new ExecutableStatistic(
                                                "Local Memory Size",
                                                "NV lmem",
                                                "UINT64",
                                                "68719476832"),
                                        new ExecutableStatistic(
                                                "Shared Memory Size", "NV smem", "UINT64", "4992"),
                                        new ExecutableStatistic(
                                                "Workgroup Threads", "SPIR-V", "UINT64", "64")),
                                List.of(
                                        new InternalRepresentation(
                                                "ISA",
                                                "Driver assembly",
                                                true,
                                                "s_mov_b32 s0, 0\ns_endpgm",
                                                "s_mov_b32 s0, 0\ns_endpgm"
                                                        .getBytes(StandardCharsets.UTF_8)))));

        HardwareSnapshot gtx1070 =
                new HardwareSnapshot(
                        "NVIDIA GeForce GTX 1070",
                        0x10DE,
                        "IMR_DISCRETE",
                        "1.4.312",
                        15,
                        32,
                        49_152,
                        8L << 30,
                        true,
                        false,
                        true,
                        true,
                        16,
                        8,
                        256,
                        8,
                        4);
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        timings[1] = 0.85;
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        counters[5] = 128;
        counters[6] = 100;
        counters[7] = 1600;
        FrameTelemetryRecord telemetry =
                new FrameTelemetryRecord(
                        10L,
                        DebugViewMode.SHADED,
                        8.33,
                        0.9,
                        1 << 1,
                        timings,
                        counters,
                        0.85,
                        1.0,
                        1920,
                        1080,
                        40,
                        64,
                        0L,
                        true,
                        gtx1070);

        WebInspectorServer server =
                new WebInspectorServer(
                        0,
                        ControlHostBridge.NO_OP,
                        () ->
                                new WebInspectorServer.MetricsSnapshot(
                                        telemetry, List.of(telemetry), gtx1070),
                        Runnable::run,
                        Duration.ofSeconds(5),
                        store);
        server.start();
        try (server) {
            int port = server.boundPort();
            HttpClient client = HttpClient.newHttpClient();

            HttpResponse<String> jsonResp =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:" + port + "/api/shader-isa"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, jsonResp.statusCode());
            assertTrue(jsonResp.body().contains("\"archProfile\":\"sm_61\""));
            assertTrue(jsonResp.body().contains("\"localMemoryBytes\":96"));
            assertTrue(jsonResp.body().contains("\"localMemoryFlaggedHigh32\":true"));
            assertTrue(jsonResp.body().contains("\"localMemoryRegression\":true"));
            assertTrue(
                    jsonResp.body()
                            .contains("\"compileConfig\":{\"backendProfile\":\"IMR_SSBO_MINMAX\""));

            HttpResponse<String> textResp =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/shader-isa?format=text"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, textResp.statusCode());
            assertTrue(textResp.body().contains("; CompileConfig: backendProfile=IMR_SSBO_MINMAX"));
            assertTrue(textResp.body().contains("=== QUAD_SETUP"));
            assertTrue(textResp.body().contains("s_endpgm"));

            HttpResponse<String> profileResp =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/gpu-profile"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, profileResp.statusCode());
            assertTrue(profileResp.body().contains("\"recommendedTool\":\"NVIDIA Nsight Graphics"));
            assertTrue(
                    profileResp
                            .body()
                            .contains("\"compileConfig\":{\"backendProfile\":\"IMR_SSBO_MINMAX\""));
            assertTrue(profileResp.body().contains("\"archProfiles\":["));
            assertTrue(profileResp.body().contains("\"sm_120\""));
            assertTrue(profileResp.body().contains("\"gfx1200\""));
            assertTrue(profileResp.body().contains("\"xe_hpg\""));
            assertTrue(profileResp.body().contains("\"BARRIER_STALL\""));
            assertTrue(
                    profileResp
                            .body()
                            .contains("smsp__warp_issue_stalled_barrier_per_warp_active"));
            assertTrue(profileResp.body().contains("\"passOrdinals\":{"));
            assertTrue(profileResp.body().contains("\"QUAD_SETUP\":1"));

            // Unmodeled GPU (e.g. Apple M3 Max) must report archProfile=unmodeled &
            // limiter=Unmodeled cleanly
            HardwareSnapshot appleGpu =
                    new HardwareSnapshot(
                            "Apple M3 Max",
                            0x106B,
                            "TBDR",
                            "1.2.0",
                            40,
                            32,
                            32_768,
                            32L << 30,
                            true,
                            false,
                            true,
                            false,
                            16,
                            8,
                            256,
                            8,
                            4);
            String appleIsaJson = store.toJson(appleGpu);
            assertTrue(appleIsaJson.contains("\"archProfile\":\"unmodeled\""));
            assertTrue(appleIsaJson.contains("\"limiter\":\"Unmodeled\""));
            assertTrue(appleIsaJson.contains("\"occupancyPct\":null"));

            HttpResponse<String> profileMdResp =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/gpu-profile?format=markdown"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, profileMdResp.statusCode());
            assertTrue(
                    profileMdResp
                            .body()
                            .contains(
                                    "# VoxelC Runtime GPU Microarchitecture & PMU Triage Report"));
            assertTrue(profileMdResp.body().contains("BackendProfile=IMR_SSBO_MINMAX"));

            HttpResponse<String> jsResp =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/gpu_profiler.js"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, jsResp.statusCode());
            assertTrue(
                    jsResp.headers()
                            .firstValue("content-type")
                            .orElse("")
                            .contains("text/javascript"));
            assertTrue(jsResp.body().contains("computeWhatIfOccupancy"));

            HttpResponse<String> postIsa =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:" + port + "/api/shader-isa"))
                                    .POST(HttpRequest.BodyPublishers.noBody())
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(405, postIsa.statusCode());

            HttpResponse<String> postProf =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + port
                                                            + "/api/gpu-profile"))
                                    .POST(HttpRequest.BodyPublishers.noBody())
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(405, postProf.statusCode());
        }
    }

    @Test
    void suppressesFalsePositivesAndFlagsRealRegressionsInPmuAdvisor() {
        HardwareSnapshot gtx1070 =
                new HardwareSnapshot(
                        "NVIDIA GeForce GTX 1070",
                        0x10DE,
                        "IMR_DISCRETE",
                        "1.4.312",
                        15,
                        32,
                        49_152,
                        8L << 30,
                        true,
                        false,
                        true,
                        true,
                        16,
                        8,
                        256,
                        8,
                        4);
        PipelineExecutableReport quadSetupOk =
                new PipelineExecutableReport(
                        "QUAD_SETUP",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "56"),
                                new ExecutableStatistic(
                                        "Local Memory Size", "", "UINT64", "68719476736"),
                                new ExecutableStatistic("Shared Memory Size", "", "UINT64", "4992"),
                                new ExecutableStatistic("Workgroup Threads", "", "UINT64", "64")),
                        List.of());
        PipelineExecutableReport hizOk =
                new PipelineExecutableReport(
                        "HIZ_BUILD",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "37"),
                                new ExecutableStatistic(
                                        "Local Memory Size", "", "UINT64", "68719476736"),
                                new ExecutableStatistic(
                                        "Shared Memory Size", "", "UINT64", "20480"),
                                new ExecutableStatistic("Workgroup Threads", "", "UINT64", "256")),
                        List.of());

        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        timings[4] = 1.20; // RASTER_LARRABEE
        timings[8] = 1.50; // BLIT_GENERAL > BLIT_VOXEL
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        counters[5] = 128;
        counters[6] = 100;
        counters[7] = 1600;
        counters[17] = 105_000; // 1050 writes/tile (1.03/px <= 3.0/px)
        FrameTelemetryRecord cleanTelemetry =
                new FrameTelemetryRecord(
                        10L,
                        DebugViewMode.SHADED,
                        8.33,
                        2.7,
                        (1 << 4) | (1 << 8),
                        timings,
                        counters,
                        2.7,
                        2.8,
                        1920,
                        1080,
                        40,
                        64,
                        0L,
                        true,
                        gtx1070);

        GpuMicroarchAdvisor.ProfileSnapshot cleanSnap =
                GpuMicroarchAdvisor.analyze(
                        new WebInspectorServer.MetricsSnapshot(
                                cleanTelemetry, List.of(cleanTelemetry), gtx1070),
                        List.of(quadSetupOk, hizOk));

        assertEquals("OK", findSignal(cleanSnap, "lds_bank_conflict").severity());
        assertEquals("RASTER_LARRABEE", findSignal(cleanSnap, "lds_bank_conflict").targetPass());
        assertEquals("OK", findSignal(cleanSnap, "driver_isa_pressure").severity());
        assertEquals("BLIT_GENERAL", findSignal(cleanSnap, "coalescing_cache").targetPass());
        assertTrue(findSignal(cleanSnap, "coalescing_cache").measuredValue().contains("est>="));

        // Regressed local memory on RASTER_LARRABEE -> CRIT; high shared atomics -> WARN
        PipelineExecutableReport larrabeeRegressed =
                new PipelineExecutableReport(
                        "RASTER_LARRABEE",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "41"),
                                new ExecutableStatistic(
                                        "Local Memory Size", "", "UINT64", "68719476752"),
                                new ExecutableStatistic("Shared Memory Size", "", "UINT64", "8924"),
                                new ExecutableStatistic("Workgroup Threads", "", "UINT64", "128")),
                        List.of());
        int[] highAtomicCounters = counters.clone();
        highAtomicCounters[17] = 400_000; // 4000 writes/tile (3.91/px > 3.0/px)
        FrameTelemetryRecord highAtomicTelemetry =
                new FrameTelemetryRecord(
                        11L,
                        DebugViewMode.SHADED,
                        8.33,
                        2.7,
                        (1 << 4) | (1 << 8),
                        timings,
                        highAtomicCounters,
                        2.7,
                        2.8,
                        1920,
                        1080,
                        40,
                        64,
                        0L,
                        true,
                        gtx1070);

        GpuMicroarchAdvisor.ProfileSnapshot warnSnap =
                GpuMicroarchAdvisor.analyze(
                        new WebInspectorServer.MetricsSnapshot(
                                highAtomicTelemetry, List.of(highAtomicTelemetry), gtx1070),
                        List.of(larrabeeRegressed));

        assertEquals("WARN", findSignal(warnSnap, "lds_bank_conflict").severity());
        assertEquals("CRIT", findSignal(warnSnap, "driver_isa_pressure").severity());
        assertTrue(
                findSignal(warnSnap, "driver_isa_pressure")
                        .measuredValue()
                        .contains("RASTER_LARRABEE(regressed)"));
    }

    @Test
    void surfacesNonIsaTimedPassesInTopHotPassesWithTimestampOnlyLimiter() {
        HardwareSnapshot gtx1070 =
                new HardwareSnapshot(
                        "NVIDIA GeForce GTX 1070",
                        0x10DE,
                        "IMR_DISCRETE",
                        "1.4.312",
                        15,
                        32,
                        49_152,
                        8L << 30,
                        true,
                        false,
                        true,
                        true,
                        true,
                        16,
                        8,
                        256,
                        12,
                        4);
        PipelineExecutableReport clearReport =
                new PipelineExecutableReport(
                        "CLEAR",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "14"),
                                new ExecutableStatistic("Workgroup Threads", "", "UINT64", "64")),
                        List.of());

        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        timings[0] = 0.05; // CLEAR (ISA)
        timings[6] = 1.90; // PHASE2 (non-ISA)
        timings[10] = 2.40; // RESOLVE (non-ISA)
        timings[14] = 0.80; // TRANSFER (non-ISA)
        timings[18] = 1.10; // HAND_SUBFRAME (non-ISA)
        int mask = (1 << 0) | (1 << 6) | (1 << 10) | (1 << 14) | (1 << 18);
        FrameTelemetryRecord telemetry =
                new FrameTelemetryRecord(
                        20L,
                        DebugViewMode.SHADED,
                        8.33,
                        1.0,
                        mask,
                        timings,
                        new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT],
                        5.15,
                        5.5,
                        1920,
                        1080,
                        40,
                        64,
                        0L,
                        true,
                        gtx1070);

        PipelineCompileConfig cfg =
                new PipelineCompileConfig(
                        "IMR_SSBO_MINMAX",
                        Map.of("RASTER_BATCH_SIZE", "12"),
                        Map.of("kHeavyTileChunkQuads", "256"));
        WebInspectorServer.MetricsSnapshot snapshot =
                new WebInspectorServer.MetricsSnapshot(telemetry, List.of(telemetry), gtx1070);

        GpuMicroarchAdvisor.ProfileSnapshot profile =
                GpuMicroarchAdvisor.analyze(snapshot, List.of(clearReport), cfg);
        assertEquals(2, profile.topHotPasses().size());
        assertEquals("RESOLVE", profile.topHotPasses().get(0).passName());
        assertEquals("PHASE2", profile.topHotPasses().get(1).passName());
        assertEquals("Timestamp-Only", profile.topHotPasses().get(0).occupancy().limiter());

        String json = GpuMicroarchAdvisor.toJson(snapshot, List.of(clearReport), cfg);
        assertTrue(
                json.contains(
                        "\"passName\":\"RESOLVE\",\"gpuMs\":2.4,\"vgprs\":0,\"occupancyPct\":null,\"limiter\":\"Timestamp-Only\""));
        assertTrue(json.contains("\"compileConfig\":{\"backendProfile\":\"IMR_SSBO_MINMAX\""));

        String md = GpuMicroarchAdvisor.toMarkdownReport(snapshot, List.of(clearReport), cfg);
        assertTrue(
                md.contains(
                        "**`RESOLVE`** (2.400 ms, VGPR=0, SGPR=-, LDS=0 B, Occ=Timestamp-Only)"));
    }

    @Test
    void recommendsBandwidthAndCacheCountersForSeedVanillaSolidHotPass() {
        HardwareSnapshot gtx1070 =
                new HardwareSnapshot(
                        "NVIDIA GeForce GTX 1070",
                        0x10DE,
                        "IMR_DISCRETE",
                        "1.4.312",
                        15,
                        32,
                        49_152,
                        8L << 30,
                        true,
                        false,
                        true,
                        true,
                        true,
                        16,
                        8,
                        256,
                        12,
                        4);
        PipelineExecutableReport seedReport =
                new PipelineExecutableReport(
                        "SEED_VANILLA_SOLID",
                        "main",
                        "COMPUTE",
                        32,
                        List.of(
                                new ExecutableStatistic("Register Count", "", "UINT64", "28"),
                                new ExecutableStatistic("Workgroup Threads", "", "UINT64", "64")),
                        List.of());

        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        timings[19] = 1.75; // SEED_VANILLA_SOLID
        FrameTelemetryRecord telemetry =
                new FrameTelemetryRecord(
                        21L,
                        DebugViewMode.SHADED,
                        8.33,
                        1.0,
                        1 << 19,
                        timings,
                        new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT],
                        1.75,
                        1.9,
                        1920,
                        1080,
                        40,
                        64,
                        0L,
                        true,
                        gtx1070);

        String nvJson =
                GpuMicroarchAdvisor.toJson(
                        new WebInspectorServer.MetricsSnapshot(
                                telemetry, List.of(telemetry), gtx1070),
                        List.of(seedReport));
        assertTrue(nvJson.contains("\"passName\":\"SEED_VANILLA_SOLID\""));
        assertTrue(
                nvJson.contains(
                        "\"recommendedCounters\":[\"l1tex__t_sector_hit_rate\",\"lts__t_sector_hit_rate\""));

        HardwareSnapshot rdna3 =
                new HardwareSnapshot(
                        "AMD Radeon RX 7900 XTX",
                        0x1002,
                        "IMR_DISCRETE",
                        "1.3.280",
                        96,
                        32,
                        65_536,
                        24L << 30,
                        true,
                        true,
                        true,
                        true,
                        true,
                        16,
                        8,
                        256,
                        12,
                        4);
        String amdJson =
                GpuMicroarchAdvisor.toJson(
                        new WebInspectorServer.MetricsSnapshot(
                                telemetry, List.of(telemetry), rdna3),
                        List.of(seedReport));
        assertTrue(
                amdJson.contains(
                        "\"recommendedCounters\":[\"TCC_HIT_sum\",\"TCP_TOTAL_CACHE_ACCESSES_sum\""));
    }

    private static GpuMicroarchAdvisor.PmuRiskSignal findSignal(
            GpuMicroarchAdvisor.ProfileSnapshot snap, String id) {
        return snap.signals().stream().filter(s -> id.equals(s.id())).findFirst().orElseThrow();
    }
}
