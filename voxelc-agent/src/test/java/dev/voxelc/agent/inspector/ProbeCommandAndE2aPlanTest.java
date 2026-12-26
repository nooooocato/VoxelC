package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.automation.AutomationHostBridge;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests JEP 458 sibling {@code tools/ProbeCommand.java} ({@code probe}, {@code e2a-plan}, {@code
 * e2a-run} nonce-signed {@code e2a_verdict.json} validation, and production SLOC cap).
 */
final class ProbeCommandAndE2aPlanTest {

    @TempDir Path tempDir;

    @Test
    void e2aPlanClassifiesLanesProbeDispatchesAndVerdictValidationBlocksForgery() throws Exception {
        Path repoRoot = findRepoRoot();
        Path cliSrc = repoRoot.resolve("tools/VoxelCDebugCli.java");
        Path probeSrc = repoRoot.resolve("tools/ProbeCommand.java");
        assertTrue(Files.isRegularFile(probeSrc), "tools/ProbeCommand.java must exist");

        Path classesDir = tempDir.resolve("cli-classes");
        Files.createDirectories(classesDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertEquals(
                0,
                compiler.run(
                        null,
                        null,
                        null,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        classesDir.toString(),
                        cliSrc.toAbsolutePath().toString(),
                        probeSrc.toAbsolutePath().toString()),
                "VoxelCDebugCli + tools siblings must compile together");

        try (URLClassLoader loader =
                new URLClassLoader(
                        new URL[] {classesDir.toUri().toURL()},
                        ProbeCommandAndE2aPlanTest.class.getClassLoader())) {
            Class<?> probeClass = Class.forName("ProbeCommand", true, loader);
            Class<?> cliClass = Class.forName("VoxelCDebugCli", true, loader);
            Method classify = probeClass.getDeclaredMethod("classifyChangedPaths", List.class);
            Method validate =
                    probeClass.getDeclaredMethod("validateVerdictJson", String.class, String.class);
            Method runMethod =
                    cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

            // 1. e2a-plan path-glob classification (no self-downgrade, fail-closed on unknown dirs)
            String docPlan =
                    (String)
                            classify.invoke(
                                    null,
                                    List.of(
                                            "kratos/tracks.md",
                                            "voxelc-core/src/test/java/A.java"));
            assertTrue(
                    docPlan.contains("\"T-A\":false")
                            && docPlan.contains("\"T-B\":false")
                            && docPlan.contains("\"T-C\":false")
                            && docPlan.contains("\"unknownAreaTriggered\":false"),
                    docPlan);

            String shaderPlan =
                    (String)
                            classify.invoke(
                                    null,
                                    List.of(
                                            "voxelc-core/src/main/resources/shaders/pass/blit_voxel.slang"));
            assertTrue(
                    shaderPlan.contains("\"T-A\":true")
                            && shaderPlan.contains("\"T-B\":true")
                            && shaderPlan.contains("\"T-C\":false"),
                    shaderPlan);

            String syncPlan =
                    (String)
                            classify.invoke(
                                    null,
                                    List.of(
                                            "voxelc-core/src/main/java/dev/voxelc/core/rendergraph/RuntimeResourceStateTracker.java",
                                            "kratos/tracks.md"));
            assertTrue(
                    syncPlan.contains("\"T-A\":true")
                            && syncPlan.contains("\"T-B\":true")
                            && syncPlan.contains("\"T-C\":true"),
                    syncPlan);

            String ringPlan =
                    (String)
                            classify.invoke(
                                    null,
                                    List.of(
                                            "voxelc-core/src/main/java/dev/voxelc/core/vulkan/runtime/RingStagingBelt.java"));
            assertTrue(
                    ringPlan.contains("\"T-C\":true") && ringPlan.contains("\"T-P\":true"),
                    ringPlan);

            String streamingPlan =
                    (String)
                            classify.invoke(
                                    null,
                                    List.of(
                                            "voxelc-adapter/src/client/java/dev/voxelc/adapter/world/VclodRegionDiskCache.java"));
            assertTrue(streamingPlan.contains("\"T-P\":true"), streamingPlan);

            // 2. Nonce-signed e2a_verdict.json anti-forgery validation
            String validVerdict =
                    """
                    {"ok":true,"passed":true,"nonce":"uuid-abc-123","pid":4242,"startedAtEpochMs":1700000000000,
                     "vvlVoxelCErrorCount":0,"teardownVerified":true,"gitHead":"deadbeef","dirtyDiffSha":"0123"}\
                    """;
            assertTrue((Boolean) validate.invoke(null, "uuid-abc-123", validVerdict));
            assertFalse(
                    (Boolean)
                            validate.invoke(
                                    null,
                                    "uuid-abc-123",
                                    validVerdict.replace("uuid-abc-123", "forged")));
            assertFalse(
                    (Boolean)
                            validate.invoke(
                                    null,
                                    "uuid-abc-123",
                                    validVerdict.replace("\"nonce\":\"uuid-abc-123\",", "")));
            assertFalse(
                    (Boolean)
                            validate.invoke(
                                    null,
                                    "uuid-abc-123",
                                    validVerdict.replace(
                                            "\"teardownVerified\":true",
                                            "\"teardownVerified\":false")));
            assertFalse(
                    (Boolean)
                            validate.invoke(
                                    null,
                                    "uuid-abc-123",
                                    validVerdict.replace(
                                            "\"vvlVoxelCErrorCount\":0",
                                            "\"vvlVoxelCErrorCount\":1")));

            // 3. Live mock HTTP probe + e2a-run verdict generation
            Map<String, String> seen = new ConcurrentHashMap<>();
            boolean[] probePass = {true};
            double[] lastYaw = {0.0};
            String testNonce = "e2a-nonce-unit-99";
            AutomationHostBridge prev = DiagnosticsSpi.automationHostBridge();
            DiagnosticsSpi.registerAutomationHost(
                    new AutomationHostBridge() {
                        @Override
                        public boolean isAvailable() {
                            return true;
                        }

                        @Override
                        public String statusJson() {
                            return "{\"available\":true,\"ready\":true,\"worldLoaded\":true,\"playerReady\":true,"
                                    + "\"viewportWidth\":1280,\"viewportHeight\":720,\"renderDistance\":12,"
                                    + "\"terrainPendingCount\":0,\"vanillaChunksCompiling\":0,\"vvlErrorCount\":0,"
                                    + "\"vvlVoxelCErrorCount\":0,\"externalHostWarningCount\":0,\"debugUtilsNamingActive\":true,"
                                    + "\"activeWorldName\":\"voxelc_autotest_terrain\",\"worldSeed\":20260326,"
                                    + "\"autotestPreset\":\"terrain\",\"syncValEnabled\":false,"
                                    + "\"pid\":"
                                    + ProcessHandle.current().pid()
                                    + ",\"startedAtEpochMs\":1700000000000,"
                                    + "\"e2aNonce\":\""
                                    + testNonce
                                    + "\"}";
                        }

                        @Override
                        public CompletableFuture<String> executeAsync(
                                String action, String body, long timeoutMs) {
                            seen.put(action, body);
                            if (ACTION_POSE.equals(action)) {
                                var m =
                                        Pattern.compile("\"yaw\"\\s*:\\s*(-?[0-9.]+)")
                                                .matcher(body);
                                if (m.find()) {
                                    lastYaw[0] = Double.parseDouble(m.group(1));
                                }
                            }
                            if (ACTION_CAPTURE_PROBE.equals(action)) {
                                return CompletableFuture.completedFuture(
                                        "{\"ok\":"
                                                + probePass[0]
                                                + ",\"passed\":"
                                                + probePass[0]
                                                + ",\"nonce\":\""
                                                + testNonce
                                                + "\",\"pid\":"
                                                + ProcessHandle.current().pid()
                                                + ",\"startedAtEpochMs\":1700000000000,\"worldSeed\":20260326,\"preset\":\"terrain\""
                                                + ",\"syncValEnabled\":false,\"vvlVoxelCErrorCount\":0,\"externalHostWarningCount\":0"
                                                + ",\"firstFrameIndex\":10,\"lastFrameIndex\":41,\"frameCount\":32"
                                                + ",\"abaFlickerCount\":0,\"rotationalHoleCount\":0,\"flashCount\":0"
                                                + ",\"statsHash\":\"0123456789abcdef\",\"outputDir\":\"out\"}");
                            }
                            if (ACTION_INSPECT_FRAME_AUDIT.equals(action)) {
                                return CompletableFuture.completedFuture(
                                        "{\"ok\":true,\"passed\":true,"
                                                + "\"terrainPixelCount\":120000,\"interiorSkyHolePixelCount\":0,"
                                                + "\"seamMoatSkyPixelCount\":0,\"insideRdMacroPixelCount\":0,"
                                                + "\"blackSectionCount\":0,\"zeroLightSurfaceSections\":0,\"missingColumns\":0,"
                                                + "\"lodIntegrity\":{\"maxAllowedLod\":1,\"disallowedLodSlotCount\":0,"
                                                + "\"disallowedLodPixelCount\":0,\"outsideRdStaleLod0SlotCount\":0,"
                                                + "\"outsideRdStaleLod0PixelCount\":0,\"mixedLodColumnCount\":0,"
                                                + "\"lodRingMismatchSlotCount\":0,\"insideRdEvictedSectionCount\":0}}");
                            }
                            if (ACTION_INSPECT_PIXEL.equals(action)) {
                                int py = 400;
                                var m = Pattern.compile("\"y\"\\s*:\\s*(\\d+)").matcher(body);
                                if (m.find()) {
                                    py = Integer.parseInt(m.group(1));
                                }
                                int lod = py > 420 ? 0 : 1;
                                boolean oceanPose = Math.abs(lastYaw[0] - 145.0) < 1.0;
                                String rgb = oceanPose ? "[0.18,0.57,0.64]" : "[0.22,0.58,0.18]";
                                String blockId =
                                        oceanPose ? "minecraft:water" : "minecraft:grass_block";
                                return CompletableFuture.completedFuture(
                                        "{\"ok\":true,\"isSky\":false,"
                                                + "\"blockId\":\""
                                                + blockId
                                                + "\","
                                                + "\"clipmapLod\":"
                                                + lod
                                                + ",\"streamType\":0,\"tintType\":4,"
                                                + "\"worldY\":62.888,\"skyLight\":15,\"biomeTintArgbHex\":\"0xFF4F8F32\","
                                                + "\"4_after_translucent\":"
                                                + rgb
                                                + "}");
                            }
                            return CompletableFuture.completedFuture(
                                    "{\"ok\":true,\"newVvlErrors\":[]}");
                        }
                    });
            try (WebInspectorServer server =
                    new WebInspectorServer(
                            0,
                            ControlHostBridge.NO_OP,
                            () ->
                                    new WebInspectorServer.MetricsSnapshot(
                                            null, List.of(), HardwareSnapshot.UNKNOWN),
                            Runnable::run,
                            Duration.ofSeconds(5))) {
                server.start();
                Path instFile = tempDir.resolve("instance.json");
                Files.writeString(
                        instFile,
                        "{\"port\":"
                                + server.boundPort()
                                + ",\"pid\":"
                                + ProcessHandle.current().pid()
                                + ",\"startedAtEpochMs\":1700000000000}");

                // probe pass -> exit 0
                RunOut pOk =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file",
                                    instFile.toString(),
                                    "probe",
                                    "--frames",
                                    "16",
                                    "--yaw-rate",
                                    "6",
                                    "--oracles",
                                    "abaFlicker,rotationalHole,flash",
                                    "--label",
                                    "sw"
                                });
                assertEquals(0, pOk.exitCode(), pOk.stderr());
                assertTrue(
                        seen.get(AutomationHostBridge.ACTION_CAPTURE_PROBE)
                                .contains("\"yawDegPerFrame\":6.0"));

                // probe fail -> exit != 0
                probePass[0] = false;
                RunOut pFail =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file", instFile.toString(), "probe", "--frames", "8"
                                });
                assertNotEquals(
                        0, pFail.exitCode(), "Failed temporal probe must return non-zero exit");

                // e2a-run against warm mock client -> executes sweep + fixed flight + seeded random
                // flight and writes signed e2a_verdict.json
                probePass[0] = true;
                Path verdictPath = tempDir.resolve("e2a_verdict.json");
                RunOut e2a =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file", instFile.toString(), "--repo-root",
                                            repoRoot.toString(),
                                    "e2a-run", "--reuse-running", "--nonce", testNonce,
                                    "--flight-seed", "20260326", "--out", verdictPath.toString()
                                });
                assertEquals(
                        0,
                        e2a.exitCode(),
                        "e2a-run stderr=" + e2a.stderr() + " stdout=" + e2a.stdout());
                assertTrue(Files.isRegularFile(verdictPath));
                String verdictContent = Files.readString(verdictPath, StandardCharsets.UTF_8);
                assertTrue(
                        (Boolean) validate.invoke(null, testNonce, verdictContent), verdictContent);
                assertTrue(
                        verdictContent.contains("\"gitHead\":")
                                && verdictContent.contains("\"dirtyDiffSha\":"));
                assertTrue(verdictContent.contains("\"flightSeed\":20260326"), verdictContent);
                assertTrue(verdictContent.contains("\"fixedFlightPassed\":true"), verdictContent);
                assertTrue(verdictContent.contains("\"randomFlightPassed\":true"), verdictContent);
                assertTrue(verdictContent.contains("\"randomFlightYawDeg\":"), verdictContent);
                assertTrue(verdictContent.contains("\"semanticOraclesRun\":true"), verdictContent);
                assertTrue(
                        verdictContent.contains("\"semanticOraclesPassed\":true"), verdictContent);
                assertTrue(verdictContent.contains("\"fullMatrix\":true"), verdictContent);

                // Targeted --scene + --fail-fast debug run executes only selected scene and marks
                // fullMatrix:false
                Path filteredVerdictPath = tempDir.resolve("e2a_verdict_filtered.json");
                RunOut filteredRun =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file",
                                    instFile.toString(),
                                    "--repo-root",
                                    repoRoot.toString(),
                                    "e2a-run",
                                    "--reuse-running",
                                    "--nonce",
                                    testNonce,
                                    "--scene",
                                    "frontier",
                                    "--fail-fast",
                                    "--out",
                                    filteredVerdictPath.toString()
                                });
                assertEquals(
                        0,
                        filteredRun.exitCode(),
                        "filtered e2a-run stderr=" + filteredRun.stderr());
                String filteredVerdict =
                        Files.readString(filteredVerdictPath, StandardCharsets.UTF_8);
                assertTrue(filteredVerdict.contains("\"fullMatrix\":false"), filteredVerdict);
                assertTrue(
                        filteredVerdict.contains("\"executedScenes\":[\"unloadedFrontier\"]"),
                        filteredVerdict);
                assertTrue(filteredVerdict.contains("\"failFast\":true"), filteredVerdict);

                // parseSceneFilter normalizes aliases and rejects unknown scene tokens
                Method parseScene = probeClass.getDeclaredMethod("parseSceneFilter", String.class);
                assertEquals(
                        Set.of("submergedSeafloor", "unloadedFrontier"),
                        parseScene.invoke(null, "a,frontier"));
                assertTrue(((Set<?>) parseScene.invoke(null, "")).isEmpty());

                // --keep-running must NOT falsely mark teardownVerified: true
                Path keepVerdictPath = tempDir.resolve("e2a_verdict_keep.json");
                RunOut keepRun =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file",
                                    instFile.toString(),
                                    "--repo-root",
                                    repoRoot.toString(),
                                    "e2a-run",
                                    "--reuse-running",
                                    "--keep-running",
                                    "--nonce",
                                    testNonce,
                                    "--no-flight",
                                    "--skip-semantic",
                                    "--out",
                                    keepVerdictPath.toString()
                                });
                assertNotEquals(
                        0,
                        keepRun.exitCode(),
                        "--keep-running must not pass formal teardownVerified check");
                String keepVerdict = Files.readString(keepVerdictPath, StandardCharsets.UTF_8);
                assertTrue(keepVerdict.contains("\"teardownVerified\":false"), keepVerdict);
                assertTrue(keepVerdict.contains("\"fullMatrix\":false"), keepVerdict);

                // --warm-iter exits 0 on warm client when checks pass while still marking
                // teardownVerified:false & fullMatrix:false
                Path warmVerdictPath = tempDir.resolve("e2a_verdict_warm.json");
                RunOut warmRun =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file", instFile.toString(), "--repo-root",
                                            repoRoot.toString(),
                                    "e2a-run", "--warm-iter", "--nonce", testNonce,
                                    "--no-flight", "--skip-semantic", "--out",
                                            warmVerdictPath.toString()
                                });
                assertEquals(
                        0,
                        warmRun.exitCode(),
                        "--warm-iter should exit 0 on warm client: " + warmRun.stderr());
                String warmVerdict = Files.readString(warmVerdictPath, StandardCharsets.UTF_8);
                assertTrue(warmVerdict.contains("\"teardownVerified\":false"), warmVerdict);
                assertTrue(warmVerdict.contains("\"fullMatrix\":false"), warmVerdict);

                // Batch xray CLI flag + ProbeCommand.extractBatchResultObjects single-frame parser
                RunOut batchXray =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file",
                                    instFile.toString(),
                                    "xray",
                                    "--gpu-only",
                                    "--pixels",
                                    "640,360;640,420"
                                });
                assertEquals(0, batchXray.exitCode(), batchXray.stderr());
                String batchSent = seen.get(AutomationHostBridge.ACTION_INSPECT_PIXEL);
                assertTrue(
                        batchSent.contains("\"pixels\":[[640,360],[640,420]]")
                                && batchSent.contains("\"gpuOnly\":true"),
                        batchSent);

                Method extractBatch =
                        probeClass.getDeclaredMethod("extractBatchResultObjects", String.class);
                @SuppressWarnings("unchecked")
                List<String> batchItems =
                        (List<String>)
                                extractBatch.invoke(
                                        null,
                                        "{\"ok\":true,\"batch\":true,\"results\":[{\"pixelX\":640,\"note\":\"a}b\"},{\"pixelX\":320,\"gpu\":{\"clipmapLod\":2}}]}");
                assertEquals(2, batchItems.size());
                assertTrue(batchItems.get(0).contains("\"pixelX\":640"));
                assertTrue(batchItems.get(1).contains("\"clipmapLod\":2"));

                // JSON-driven run-scenario: offline --list on preset, live execution reusing
                // bookmarks/probe/audit, and exportReproOnFail
                RunOut listRun =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--repo-root",
                                    repoRoot.toString(),
                                    "run-scenario",
                                    "forest_roundtrip_rd16",
                                    "--list"
                                });
                assertEquals(0, listRun.exitCode(), listRun.stderr());
                assertTrue(
                        listRun.stdout().contains("\"bookmark\":\"terrain_canopy\""),
                        listRun.stdout());
                assertTrue(listRun.stdout().contains("\"action\":\"flight\""), listRun.stdout());

                RunOut quickScenario =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file",
                                    instFile.toString(),
                                    "--repo-root",
                                    repoRoot.toString(),
                                    "run-scenario",
                                    "quick_smoke"
                                });
                assertEquals(
                        0,
                        quickScenario.exitCode(),
                        "quick_smoke stderr="
                                + quickScenario.stderr()
                                + " out="
                                + quickScenario.stdout());
                assertTrue(
                        seen.get(AutomationHostBridge.ACTION_BOOKMARKS)
                                .contains("terrain_overlook"),
                        "run-scenario must reuse /api/automation/bookmarks");

                // Custom failing scenario (e.g., maxActiveLod / zeroArenaPause breach) triggers
                // exportReproOnFail
                Path failScenarioFile = tempDir.resolve("fail_scenario.json");
                Files.writeString(
                        failScenarioFile,
                        """
                        {
                          "name": "fail_repro_test",
                          "defaults": { "exportReproOnFail": true },
                          "steps": [
                            { "id": "bad_probe", "action": "probe", "frames": 8, "settle": "none" }
                          ]
                        }
                        """,
                        StandardCharsets.UTF_8);
                probePass[0] = false;
                seen.remove(AutomationHostBridge.ACTION_CAPTURE_REPRO);
                RunOut failScenario =
                        invoke(
                                runMethod,
                                new String[] {
                                    "--instance-file",
                                    instFile.toString(),
                                    "--repo-root",
                                    repoRoot.toString(),
                                    "run-scenario",
                                    failScenarioFile.toString()
                                });
                assertNotEquals(
                        0, failScenario.exitCode(), "Failing JSON scenario must exit non-zero");
                assertTrue(
                        seen.containsKey(AutomationHostBridge.ACTION_CAPTURE_REPRO),
                        "exportReproOnFail must invoke /api/capture/repro automatically on step failure");

                // Verify exact Minecraft heading -> horizontal flight vector math
                Method flightVec =
                        probeClass.getDeclaredMethod(
                                "computeFlightVector", double.class, double.class);
                double[] south = (double[]) flightVec.invoke(null, 0.0, 0.75);
                assertEquals(0.0, south[0], 1e-6);
                assertEquals(0.75, south[1], 1e-6);
                double[] west = (double[]) flightVec.invoke(null, 90.0, 0.75);
                assertEquals(-0.75, west[0], 1e-6);
                assertEquals(0.0, west[1], 1e-6);

                // Verify B1-B3 semantic color/saturation/luma helpers inside ProbeCommand
                Method deltaE =
                        probeClass.getDeclaredMethod("deltaE76", float[].class, float[].class);
                Method sat = probeClass.getDeclaredMethod("hsvSaturation", float[].class);
                Method luma = probeClass.getDeclaredMethod("relativeLuma", float[].class);
                assertEquals(
                        0.0,
                        (Double)
                                deltaE.invoke(
                                        null,
                                        new float[] {0.2f, 0.6f, 0.7f},
                                        new float[] {0.2f, 0.6f, 0.7f}),
                        1e-6);
                assertTrue(
                        (Double)
                                        deltaE.invoke(
                                                null,
                                                new float[] {0.35f, 0.08f, 0.08f},
                                                new float[] {0.68f, 0.32f, 0.35f})
                                > 15.0);
                assertEquals(
                        0.0,
                        (Double) sat.invoke(null, (Object) new float[] {0.525f, 0.525f, 0.525f}),
                        1e-6);
                assertTrue(
                        (Double) sat.invoke(null, (Object) new float[] {0.18f, 0.52f, 0.11f})
                                > 0.70);
                assertTrue(
                        (Double) luma.invoke(null, (Object) new float[] {1.0f, 1.0f, 1.0f}) > 0.99);
            } finally {
                DiagnosticsSpi.registerAutomationHost(prev);
            }
        }
    }

    private record RunOut(int exitCode, String stdout, String stderr) {}

    private static RunOut invoke(Method runMethod, String[] args) throws Exception {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int code =
                (Integer)
                        runMethod.invoke(
                                null,
                                args,
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        return new RunOut(
                code,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 8 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) return dir;
        }
        throw new IllegalStateException("Repo root not found");
    }
}
