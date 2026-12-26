package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.automation.AutomationHostBridge;
import java.awt.image.BufferedImage;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import javax.imageio.ImageIO;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Integration tests compiling and executing {@code tools/VoxelCDebugCli.java} in-process against a
 * mock {@link WebInspectorServer}: verifies {@code instance.json} auto-discovery, {@code
 * [STALE_JAVA_RUNTIME]} detection, incremental VVL failure non-zero exit, and all CLI subcommands.
 */
final class VoxelCDebugCliScriptTest {

    @TempDir Path tempDir;

    @Test
    void debugCliAutoDiscoversInstanceDetectsStaleJavaFailsOnVvlAndCoversAllSubcommands()
            throws Exception {
        Path repoRoot = findRepoRoot();
        Path script = repoRoot.resolve("tools/VoxelCDebugCli.java");
        Path probeScript = repoRoot.resolve("tools/ProbeCommand.java");
        assertTrue(Files.isRegularFile(script), "tools/VoxelCDebugCli.java must exist");
        assertTrue(Files.isRegularFile(probeScript), "tools/ProbeCommand.java must exist");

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
                        script.toAbsolutePath().toString(),
                        probeScript.toAbsolutePath().toString()),
                "VoxelCDebugCli + tools siblings must compile cleanly");

        Map<String, String> recordedActions = new ConcurrentHashMap<>();
        boolean[] injectVvlError = {false};
        boolean[] iconified = {false};
        String[] blockingScreen = {null};

        AutomationHostBridge prev = DiagnosticsSpi.automationHostBridge();
        DiagnosticsSpi.registerAutomationHost(
                new AutomationHostBridge() {
                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public String statusJson() {
                        if (blockingScreen[0] != null) {
                            return "{\"ok\":true,\"ready\":false,\"worldLoaded\":true,\"windowIconified\":false,"
                                    + "\"currentScreenClass\":\""
                                    + blockingScreen[0]
                                    + "\","
                                    + "\"viewportWidth\":1280,\"viewportHeight\":720,\"vvlErrorCount\":0}";
                        }
                        if (iconified[0]) {
                            return "{\"ok\":true,\"ready\":false,\"worldLoaded\":true,\"windowIconified\":true,"
                                    + "\"viewportWidth\":0,\"viewportHeight\":0,\"vvlErrorCount\":0}";
                        }
                        return "{\"ok\":true,\"ready\":true,\"worldLoaded\":true,\"windowIconified\":false,"
                                + "\"viewportWidth\":1280,\"viewportHeight\":720,"
                                + "\"vvlErrorCount\":"
                                + (injectVvlError[0] ? 1 : 0)
                                + "}";
                    }

                    @Override
                    public CompletableFuture<String> executeAsync(
                            String action, String requestJson, long timeoutMs) {
                        recordedActions.put(action, requestJson);
                        if (injectVvlError[0]) {
                            return CompletableFuture.completedFuture(
                                    "{\"ok\":false,\"error\":\"VVL error\",\"newVvlErrors\":[\"VUID-Test-0001\"]}");
                        }
                        return CompletableFuture.completedFuture(
                                "{\"ok\":true,\"action\":\"" + action + "\",\"newVvlErrors\":[]}");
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
                                Duration.ofSeconds(5));
                URLClassLoader loader =
                        new URLClassLoader(
                                new URL[] {classesDir.toUri().toURL()},
                                VoxelCDebugCliScriptTest.class.getClassLoader())) {
            server.start();
            int port = server.boundPort();

            // Write instance.json with live current PID and old javaBuildStamp (1000ms) -> triggers
            // [STALE_JAVA_RUNTIME]
            Path autoDir = tempDir.resolve("run/voxelc-automation");
            Files.createDirectories(autoDir);
            Path instanceFile = autoDir.resolve("instance.json");
            long pid = ProcessHandle.current().pid();
            Files.writeString(
                    instanceFile,
                    "{\"port\":"
                            + port
                            + ",\"pid\":"
                            + pid
                            + ",\"javaBuildStamp\":1000,\"automationEnabled\":true}\n");
            // Create a fake newer .java source inside fake repo root
            Path fakeSrc = tempDir.resolve("voxelc-core/src/main/java/Dummy.java");
            Files.createDirectories(fakeSrc.getParent());
            Files.writeString(fakeSrc, "class Dummy {}\n");

            Class<?> cliClass = Class.forName("VoxelCDebugCli", true, loader);
            Method runMethod =
                    cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

            // --help
            RunOut help = invoke(runMethod, new String[] {"--help"});
            assertEquals(0, help.exitCode());
            assertTrue(help.stdout().contains("wait-ready"));
            assertTrue(help.stdout().contains("export-repro"));
            assertTrue(help.stdout().contains("scenario"));
            assertTrue(help.stdout().contains("restart"));

            // Test-only source under src/test must NOT trigger [STALE_JAVA_RUNTIME]
            Path testOnlyRepo = tempDir.resolve("test-only-repo");
            Path testSrc = testOnlyRepo.resolve("voxelc-core/src/test/java/OnlyTest.java");
            Files.createDirectories(testSrc.getParent());
            Files.writeString(testSrc, "class OnlyTest {}\n");
            RunOut stNoStale =
                    invoke(
                            runMethod,
                            new String[] {
                                "--instance-file", instanceFile.toString(),
                                "--repo-root", testOnlyRepo.toString(),
                                "status"
                            });
            assertEquals(0, stNoStale.exitCode());
            assertTrue(
                    !stNoStale.stderr().contains("[STALE_JAVA_RUNTIME]"),
                    "src/test edits must NOT trigger [STALE_JAVA_RUNTIME], got: "
                            + stNoStale.stderr());

            // status with instance.json auto-discovery & [STALE_JAVA_RUNTIME] warning for src/main
            RunOut st =
                    invoke(
                            runMethod,
                            new String[] {
                                "--instance-file", instanceFile.toString(),
                                "--repo-root", tempDir.toString(),
                                "status"
                            });
            assertEquals(0, st.exitCode(), "status stderr=" + st.stderr());
            assertTrue(
                    st.stderr().contains("[STALE_JAVA_RUNTIME]"),
                    "Expected [STALE_JAVA_RUNTIME] warning, got stderr: " + st.stderr());

            // Exercise offline crop tool (zero HTTP dependency)
            Path samplePng = tempDir.resolve("sample.png");
            BufferedImage sampleImg = new BufferedImage(64, 48, BufferedImage.TYPE_INT_ARGB);
            ImageIO.write(sampleImg, "png", samplePng.toFile());
            Path croppedOut = tempDir.resolve("sample_cropped.png");
            RunOut cropRes =
                    invoke(
                            runMethod,
                            new String[] {
                                "crop",
                                samplePng.toString(),
                                "--roi",
                                "8,8,16,16",
                                "--zoom",
                                "4",
                                "--out",
                                croppedOut.toString()
                            });
            assertEquals(0, cropRes.exitCode(), "offline crop failed: " + cropRes.stderr());
            assertTrue(Files.isRegularFile(croppedOut), "offline crop output PNG must exist");

            // Corrupt image must return clean exit code 2 (no NPE)
            Path corruptPng = tempDir.resolve("corrupt.png");
            Files.writeString(corruptPng, "not a png");
            RunOut corruptRes =
                    invoke(
                            runMethod,
                            new String[] {"crop", corruptPng.toString(), "--roi", "0,0,8,8"});
            assertEquals(2, corruptRes.exitCode());

            // Oversized zoom exceeding 4096px edge cap must return exit code 2 (no OOM)
            Path bigPng = tempDir.resolve("big.png");
            ImageIO.write(
                    new BufferedImage(600, 600, BufferedImage.TYPE_INT_ARGB),
                    "png",
                    bigPng.toFile());
            RunOut oomRes =
                    invoke(
                            runMethod,
                            new String[] {
                                "crop", bigPng.toString(), "--roi", "0,0,500,500", "--zoom", "16"
                            });
            assertEquals(2, oomRes.exitCode());

            // Non-finite goto coordinates and malformed numbers must return exit code 2
            RunOut nanGoto =
                    invoke(
                            runMethod,
                            new String[] {
                                "--instance-file", instanceFile.toString(), "goto", "NaN", "64", "0"
                            });
            assertEquals(2, nanGoto.exitCode());

            // compare --oracle alias & --settle none must map cleanly, and quote() must escape
            // control chars
            RunOut oracleAlias =
                    invoke(
                            runMethod,
                            new String[] {
                                "--instance-file",
                                instanceFile.toString(),
                                "compare",
                                "--oracle",
                                "golden",
                                "--settle",
                                "none",
                                "--label",
                                "a\tb\nc"
                            });
            assertEquals(0, oracleAlias.exitCode(), oracleAlias.stderr());
            String compareBody = recordedActions.get(AutomationHostBridge.ACTION_CAPTURE_RUN);
            assertTrue(
                    compareBody.contains("\"oracle\":\"golden\""),
                    "Expected --oracle alias in " + compareBody);
            assertTrue(
                    compareBody.contains("\"settle\":\"none\""),
                    "Expected --settle none in " + compareBody);
            assertTrue(
                    compareBody.contains("a\\tb\\nc"),
                    "Expected RFC 8259 control escapes in " + compareBody);

            // Exercise all subcommands against auto-discovered port
            String[][] cmds = {
                {"--instance-file", instanceFile.toString(), "wait-ready", "--timeout", "5"},
                {"--instance-file", instanceFile.toString(), "restore-window"},
                {"--instance-file", instanceFile.toString(), "isa"},
                {"--instance-file", instanceFile.toString(), "reload"},
                {"--instance-file", instanceFile.toString(), "goto", "10", "64", "-5", "90", "0"},
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "scenario",
                    "underwater_ocean",
                    "--x",
                    "1",
                    "--y",
                    "64"
                },
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "world",
                    "equip",
                    "minecraft:diamond_block"
                },
                {"--instance-file", instanceFile.toString(), "bookmark", "list"},
                {"--instance-file", instanceFile.toString(), "cmd", "time set noon"},
                {"--instance-file", instanceFile.toString(), "testbench", "build"},
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "compare",
                    "--baseline",
                    "vanilla",
                    "--label",
                    "t1",
                    "--settle",
                    "none"
                },
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "capture",
                    "--tier",
                    "stage_strip",
                    "--label",
                    "c1",
                    "--roi",
                    "0,0,16,16",
                    "--ruler"
                },
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "capture",
                    "--view",
                    "wireframe",
                    "--label",
                    "v1",
                    "--ruler"
                },
                {"--instance-file", instanceFile.toString(), "profile-passes", "--samples", "5"},
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "diagnose",
                    "--label",
                    "d1",
                    "--samples",
                    "3"
                },
                {"--instance-file", instanceFile.toString(), "xray", "center", "--patch"},
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "xray",
                    "427",
                    "240",
                    "--viewport",
                    "1280x720"
                },
                {
                    "--instance-file",
                    instanceFile.toString(),
                    "export-repro",
                    "--label",
                    "r1",
                    "--mode",
                    "SCRUBBED_CI"
                },
                {"--instance-file", instanceFile.toString(), "rollback"},
                {"--instance-file", instanceFile.toString(), "shutdown"}
            };
            for (String[] cmd : cmds) {
                RunOut out = invoke(runMethod, cmd);
                assertEquals(
                        0,
                        out.exitCode(),
                        "Command " + String.join(" ", cmd) + " failed: " + out.stderr());
            }
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_AWAIT_STEADY_FRAME));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_WINDOW));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_WORLD_ACTION));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_BOOKMARKS));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_RELOAD_SHADERS));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_POSE));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_SCENARIO));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_COMMAND));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_TESTBENCH));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_CAPTURE_RUN));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_INSPECT_PIXEL));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_CAPTURE_REPRO));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_ROLLBACK));
            assertTrue(recordedActions.containsKey(AutomationHostBridge.ACTION_SHUTDOWN));

            // Incremental VVL error must return non-zero exit code!
            injectVvlError[0] = true;
            RunOut vvlFail =
                    invoke(
                            runMethod,
                            new String[] {"--instance-file", instanceFile.toString(), "reload"});
            assertNotEquals(
                    0, vvlFail.exitCode(), "CLI must fail non-zero when newVvlErrors is non-empty");

            // Minimized / iconified window must fail fast with --no-restore, and attempt SDL3
            // restore by default
            injectVvlError[0] = false;
            iconified[0] = true;
            long t0 = System.nanoTime();
            RunOut iconFail =
                    invoke(
                            runMethod,
                            new String[] {
                                "--instance-file",
                                instanceFile.toString(),
                                "wait-ready",
                                "--timeout-sec",
                                "30",
                                "--no-restore"
                            });
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertEquals(
                    4, iconFail.exitCode(), "Iconified wait-ready must fail fast with exit code 4");
            assertTrue(
                    iconFail.stderr().contains("[WINDOW_ICONIFIED]"),
                    "Expected [WINDOW_ICONIFIED] hint: " + iconFail.stderr());
            assertTrue(
                    elapsedMs < 5_000L,
                    "Iconified wait-ready must fail fast, took " + elapsedMs + "ms");

            // Fatal DeathScreen must fast-fail wait-ready with exit code 5
            iconified[0] = false;
            blockingScreen[0] = "net.minecraft.client.gui.screens.DeathScreen";
            RunOut deathFail =
                    invoke(
                            runMethod,
                            new String[] {
                                "--instance-file",
                                instanceFile.toString(),
                                "wait-ready",
                                "--timeout-sec",
                                "30"
                            });
            assertEquals(5, deathFail.exitCode(), "DeathScreen must fail fast with exit code 5");
            assertTrue(deathFail.stderr().contains("[FATAL_SCREEN]"), deathFail.stderr());
        } finally {
            DiagnosticsSpi.registerAutomationHost(prev);
        }
    }

    private record RunOut(int exitCode, String stdout, String stderr) {}

    private static RunOut invoke(Method m, String[] args) throws Exception {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int rc =
                (int)
                        m.invoke(
                                null,
                                args,
                                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        return new RunOut(
                rc,
                outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 8 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        return Path.of("").toAbsolutePath().normalize();
    }
}
