import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Dependency-free single-file JDK 25 CLI for the VoxelC AI-Native Closed-Loop Rendering Debug
 * Harness. Invoke directly via {@code java tools/VoxelCDebugCli.java <subcommand> [options]}.
 *
 * <p>Features: {@code instance.json} auto-discovery, runtime-only {@code [STALE_JAVA_RUNTIME]}
 * check ({@code src/main} + {@code src/client} only), automatic SDL3 window un-minimize in {@code
 * wait-ready}, multi-sample zero-copy {@code profile-passes}, LLM-friendly signed diff &amp;
 * auto-XRay {@code compare}, one-shot {@code diagnose}, offline {@code crop}, and VVL exit gates.
 */
public final class VoxelCDebugCli {

    private static final int DEFAULT_PORT = 26_300;
    private static final long TITLE_SCREEN_STUCK_MS = 15_000L;
    private static final List<String> JAVA_SOURCE_MODULES =
            List.of(
                    "voxelc-api",
                    "voxelc-schema",
                    "voxelc-lod",
                    "voxelc-texture",
                    "voxelc-shader-compiler",
                    "voxelc-core",
                    "voxelc-adapter",
                    "voxelc-agent",
                    "voxelc-debug-core",
                    "voxelc-debug-fabric");
    private static final List<String> RUNTIME_SOURCE_SUBDIRS = List.of("src/main", "src/client");

    private VoxelCDebugCli() {}

    public static void main(String[] args) throws Exception {
        int rc = run(args, System.out, System.err);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    /**
     * Programmatic entry point returning a POSIX exit code (0 = ok, non-zero = error/VVL failure).
     */
    public static int run(String[] args, PrintStream out, PrintStream err) throws Exception {
        if (args == null || args.length == 0) {
            printHelp(out);
            return 0;
        }
        int explicitPort = -1;
        Path explicitInstanceFile = null;
        Path explicitRepoRoot = null;
        List<String> rest = new ArrayList<>();
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "-h", "--help", "help" -> {
                        printHelp(out);
                        return 0;
                    }
                    case "--port" -> {
                        if (i + 1 >= args.length) {
                            err.println("Missing value for --port");
                            return 2;
                        }
                        explicitPort = parsePort(args[++i]);
                    }
                    case "--instance-file" -> {
                        if (i + 1 >= args.length) {
                            err.println("Missing value for --instance-file");
                            return 2;
                        }
                        explicitInstanceFile = Path.of(args[++i]);
                    }
                    case "--repo-root" -> {
                        if (i + 1 >= args.length) {
                            err.println("Missing value for --repo-root");
                            return 2;
                        }
                        explicitRepoRoot = Path.of(args[++i]);
                    }
                    default -> rest.add(a);
                }
            }
        } catch (IllegalArgumentException ex) {
            err.println("Invalid CLI argument: " + ex.getMessage());
            return 2;
        }
        if (rest.isEmpty()) {
            printHelp(out);
            return 0;
        }
        String sub = rest.getFirst().toLowerCase(Locale.ROOT);
        List<String> subArgs = rest.subList(1, rest.size());

        // Pure-offline local image ROI crop & ruler tool (zero client/GPU dependency)
        if ("crop".equals(sub)) {
            try {
                return OfflineImageCropper.handleOfflineCrop(subArgs, out, err);
            } catch (IllegalArgumentException ex) {
                err.println("Invalid crop argument: " + ex.getMessage());
                return 2;
            }
        }

        Path repoRoot =
                explicitRepoRoot != null
                        ? explicitRepoRoot.toAbsolutePath().normalize()
                        : findRepoRoot();
        if ("e2a-plan".equals(sub)) {
            try {
                return ProbeCommand.handleE2aPlan(repoRoot, subArgs, out, err);
            } catch (Exception ex) {
                err.println("e2a-plan failed: " + ex.getMessage());
                return 1;
            }
        }
        if ("verify-verdict".equals(sub)) {
            try {
                return E2aLiveCommand.handleVerifyVerdict(repoRoot, subArgs, out, err);
            } catch (Exception ex) {
                err.println("verify-verdict failed: " + ex.getMessage());
                return 1;
            }
        }
        if ("run-scenario".equals(sub) && subArgs.contains("--list")) {
            try {
                return ScenarioRunnerCommand.handleListOffline(repoRoot, subArgs, out, err);
            } catch (Exception ex) {
                err.println("run-scenario --list failed: " + ex.getMessage());
                return 1;
            }
        }
        if ("vclod-inspect".equals(sub)) {
            return runDebugCoreMain(
                    repoRoot,
                    "dev.voxelc.debug.core.offline.VclodInspectCli",
                    subArgs,
                    out,
                    err,
                    false);
        }
        if ("inspector-server".equals(sub)) {
            List<String> srvArgs = new ArrayList<>(subArgs);
            if (explicitPort > 0) {
                srvArgs.add("--port");
                srvArgs.add(Integer.toString(explicitPort));
            }
            srvArgs.add("--assets-dir");
            srvArgs.add(
                    repoRoot.resolve("voxelc-agent/src/main/resources/assets/voxelc/inspector")
                            .toString());
            return runDebugCoreMain(
                    repoRoot,
                    "dev.voxelc.debug.core.offline.StandaloneInspectorServer",
                    srvArgs,
                    out,
                    err,
                    true);
        }
        Path instanceFile =
                explicitInstanceFile != null
                        ? explicitInstanceFile.toAbsolutePath().normalize()
                        : repoRoot.resolve("voxelc-adapter/run/voxelc-automation/instance.json");

        InstanceInfo inst = readInstanceInfo(instanceFile);
        if (inst != null && inst.javaBuildStamp() > 0L) {
            checkStaleJavaRuntime(repoRoot, inst.javaBuildStamp(), err);
        }

        int port =
                explicitPort > 0
                        ? explicitPort
                        : (inst != null && inst.port() > 0 ? inst.port() : DEFAULT_PORT);
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            return switch (sub) {
                case "status" -> handleGet(http, port, "/api/automation/status", out, err);
                case "isa" -> handleIsa(http, port, subArgs, out, err);
                case "wait-ready" ->
                        handleWaitReady(
                                http, instanceFile, explicitPort, subArgs, null, null, out, err);
                case "restore-window" ->
                        postAndCheck(
                                http,
                                port,
                                "/api/automation/window",
                                "{\"action\":\"restore\"}",
                                15,
                                out,
                                err);
                case "shutdown" -> handleShutdown(http, port, inst, instanceFile, out, err);
                case "restart" ->
                        handleRestart(http, port, instanceFile, repoRoot, subArgs, out, err);
                case "reload" ->
                        postAndCheck(http, port, "/api/automation/reload", "{}", 50, out, err);
                case "hot-reload" ->
                        HotReloadCommand.handleHotReload(
                                http, port, inst, repoRoot, subArgs, out, err);
                case "hot-eval" -> HotEvalCommand.handleHotEval(http, port, subArgs, out, err);
                case "goto" -> handleGoto(http, port, subArgs, out, err);
                case "scenario" -> handleScenario(http, port, subArgs, out, err);
                case "world" -> handleWorld(http, port, subArgs, out, err);
                case "bookmark" -> handleBookmark(http, port, subArgs, out, err);
                case "cmd" -> handleCmd(http, port, subArgs, out, err);
                case "testbench" -> handleTestbench(http, port, subArgs, out, err);
                case "compare" -> handleCompare(http, port, subArgs, out, err);
                case "capture" -> handleCapture(http, port, subArgs, out, err);
                case "profile-passes" -> handleProfilePasses(http, port, subArgs, out, err);
                case "diagnose" -> handleDiagnose(http, port, subArgs, out, err);
                case "xray" -> handleXRay(http, port, subArgs, out, err);
                case "frame-audit" -> ProbeCommand.handleFrameAudit(http, port, subArgs, out, err);
                case "watch" -> WatchCommand.handleWatch(http, port, subArgs, out, err);
                case "probe" -> ProbeCommand.handleProbe(http, port, subArgs, out, err);
                case "semantic-probe" ->
                        ProbeCommand.handleSemanticProbe(http, port, subArgs, out, err);
                case "watertight-probe" ->
                        ProbeCommand.handleWatertightProbe(http, port, subArgs, out, err);
                case "p33-probe" -> ProbeCommand.handleP33Probe(http, port, subArgs, out, err);
                case "e2a-run" ->
                        ProbeCommand.handleE2aRun(
                                http, port, inst, instanceFile, repoRoot, subArgs, out, err);
                case "e2a-live" ->
                        E2aLiveCommand.handleE2aLive(
                                http, port, inst, instanceFile, repoRoot, subArgs, out, err);
                case "run-scenario" ->
                        ScenarioRunnerCommand.handleRunScenario(
                                http, port, inst, instanceFile, repoRoot, subArgs, out, err);
                case "freecam-explore" ->
                        FreeCamExplorerCommand.handleFreeCamExplore(http, port, subArgs, out, err);
                case "flight-replay" ->
                        ColdFrontierAndFlightCommand.handleFlightReplay(
                                http, port, repoRoot, subArgs, out, err);
                case "export-repro" -> handleExportRepro(http, port, subArgs, out, err);
                case "rollback" ->
                        postAndCheck(http, port, "/api/automation/rollback", "{}", 50, out, err);
                default -> {
                    err.println("Unknown subcommand: " + sub + " (run with --help for usage)");
                    yield 2;
                }
            };
        } catch (IllegalArgumentException ex) {
            err.println("Invalid argument for '" + sub + "': " + ex.getMessage());
            return 2;
        } catch (IOException ex) {
            err.println(
                    "Cannot reach VoxelC Web Inspector on 127.0.0.1:"
                            + port
                            + " ("
                            + ex.getClass().getSimpleName()
                            + ")");
            return 1;
        }
    }

    static int runDebugCoreMain(
            Path repoRoot,
            String mainClass,
            List<String> subArgs,
            PrintStream out,
            PrintStream err,
            boolean inheritIo)
            throws Exception {
        Path argfile = repoRoot.resolve("voxelc-debug-core/build/trace-classpath.argfile");
        if (!Files.isRegularFile(argfile)) {
            boolean isWin =
                    System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            List<String> gradleCmd =
                    List.of(
                            isWin
                                    ? repoRoot.resolve("gradlew.bat").toString()
                                    : repoRoot.resolve("gradlew").toString(),
                            "--max-workers=2",
                            ":voxelc-debug-core:writeTraceClasspath");
            Process buildProc = new ProcessBuilder(gradleCmd).directory(repoRoot.toFile()).start();
            if (buildProc.waitFor() != 0 || !Files.isRegularFile(argfile)) {
                err.println("Failed to generate " + argfile);
                return 1;
            }
        }
        String javaExe =
                Path.of(
                                System.getProperty("java.home"),
                                "bin",
                                System.getProperty("os.name", "")
                                                .toLowerCase(Locale.ROOT)
                                                .contains("win")
                                        ? "java.exe"
                                        : "java")
                        .toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.add("@" + argfile.toAbsolutePath());
        cmd.add("--add-modules=jdk.incubator.vector");
        cmd.add(mainClass);
        cmd.addAll(subArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repoRoot.toFile());
        if (inheritIo) {
            return pb.inheritIO().start().waitFor();
        }
        Process proc = pb.start();
        byte[] stdoutBytes = proc.getInputStream().readAllBytes();
        byte[] stderrBytes = proc.getErrorStream().readAllBytes();
        int rc = proc.waitFor();
        if (stdoutBytes.length > 0) {
            out.print(new String(stdoutBytes, StandardCharsets.UTF_8));
        }
        if (stderrBytes.length > 0) {
            err.print(new String(stderrBytes, StandardCharsets.UTF_8));
        }
        return rc;
    }

    private static int parsePort(String raw) {
        int port = Integer.parseInt(raw);
        if (port <= 0 || port > 65_535) {
            throw new IllegalArgumentException("--port must be in 1..65535 (got " + raw + ")");
        }
        return port;
    }

    private static int handleGet(
            HttpClient http, int port, String path, PrintStream out, PrintStream err)
            throws Exception {
        HttpResponse<String> res = get(http, port, path, 10);
        out.println(res.body());
        return res.statusCode() == 200 ? 0 : 1;
    }

    private static int handleIsa(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        HttpResponse<String> res = get(http, port, "/api/shader-isa", 15);
        if (res.statusCode() != 200) {
            err.println("HTTP " + res.statusCode() + " from /api/shader-isa");
            return 1;
        }
        String body = res.body() == null ? "" : res.body();
        String passFilter = parseStrOpt(args, "--pass", "").toLowerCase(Locale.ROOT);
        if (args.contains("--raw") || passFilter.isEmpty()) {
            out.println(body);
            return 0;
        }
        // Extract full balanced JSON objects matching {"passName":"...<filter>..."} (handles nested
        // "analysis":{...})
        List<String> matched = new ArrayList<>();
        String needle = "\"passName\":\"";
        int idx = 0;
        while ((idx = body.indexOf(needle, idx)) >= 0) {
            int objStart = body.lastIndexOf('{', idx);
            int nameStart = idx + needle.length();
            int nameEnd = body.indexOf('"', nameStart);
            if (objStart >= 0 && nameEnd > nameStart) {
                String pName = body.substring(nameStart, nameEnd).toLowerCase(Locale.ROOT);
                int objEnd = findBalancedObjectEnd(body, objStart);
                if (objEnd > objStart && pName.contains(passFilter)) {
                    matched.add(body.substring(objStart, objEnd + 1));
                }
                idx = Math.max(nameEnd + 1, objEnd + 1);
            } else {
                idx += needle.length();
            }
        }
        out.println("[" + String.join(",", matched) + "]");
        return 0;
    }

    private static int findBalancedObjectEnd(String json, int startBrace) {
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = startBrace; i < json.length(); i++) {
            char c = json.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\' && inStr) {
                esc = true;
                continue;
            }
            if (c == '"') {
                inStr = !inStr;
                continue;
            }
            if (!inStr) {
                if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    static int handleWaitReady(
            HttpClient http,
            Path instanceFile,
            int explicitPort,
            List<String> args,
            Process watchedProc,
            Path launchLogFile,
            PrintStream out,
            PrintStream err)
            throws Exception {
        int timeoutSec = parseIntOpt(args, "--timeout-sec", parseIntOpt(args, "--timeout", 120));
        boolean allowAutoRestore = !args.contains("--no-restore");
        boolean attemptedRestore = false;
        long restoreDeadline = 0L;
        long titleScreenFirstSeenMs = -1L;
        long deadline = System.currentTimeMillis() + timeoutSec * 1_000L;
        int port = explicitPort;
        while (System.currentTimeMillis() < deadline) {
            if (watchedProc != null && !watchedProc.isAlive()) {
                err.println(
                        "[CLIENT_EXITED_EARLY] Launched client process exited with code "
                                + watchedProc.exitValue()
                                + " before becoming ready.");
                dumpLogTail(launchLogFile, err);
                return 1;
            }
            if (port <= 0) {
                InstanceInfo info = readInstanceInfo(instanceFile);
                if (info != null && info.port() > 0) {
                    port = info.port();
                }
            }
            int probePort = port > 0 ? port : DEFAULT_PORT;
            try {
                HttpResponse<String> st = get(http, probePort, "/api/automation/status", 5);
                String body = st.body() == null ? "" : st.body();
                boolean iconified =
                        st.statusCode() == 200
                                && (body.contains("\"windowIconified\":true")
                                        || (body.contains("\"worldLoaded\":true")
                                                && body.contains("\"viewportWidth\":0")));
                if (iconified) {
                    if (allowAutoRestore && !attemptedRestore) {
                        attemptedRestore = true;
                        restoreDeadline = System.currentTimeMillis() + 4_000L;
                        try {
                            post(
                                    http,
                                    probePort,
                                    "/api/automation/window",
                                    "{\"action\":\"restore\"}",
                                    5);
                            err.println(
                                    "[WINDOW_ICONIFIED] Detected minimized window; requested SDL3 restore...");
                            Thread.sleep(600L);
                            continue;
                        } catch (IOException _) {
                            // Fall through to fast-fail below
                        }
                    }
                    if (!attemptedRestore || System.currentTimeMillis() >= restoreDeadline) {
                        err.println(
                                "[WINDOW_ICONIFIED] Client window is minimized (viewport 0x0, Vulkan swapchain paused). "
                                        + "Auto-restore did not recover the viewport (desktop may be locked/headless). "
                                        + "Unminimize [VoxelC Automation] or relaunch client.");
                        return 4;
                    }
                    Thread.sleep(400L);
                    continue;
                }
                if (st.statusCode() == 200) {
                    String fatalScreen = detectImmediateFatalScreen(body);
                    if (fatalScreen != null) {
                        err.println(
                                "[FATAL_SCREEN] Client is blocked on "
                                        + fatalScreen
                                        + " (cannot reach steady world rendering).");
                        dumpLogTail(resolveClientLog(instanceFile, launchLogFile), err);
                        return 5;
                    }
                    if (body.contains("\"worldLoaded\":false") && body.contains("TitleScreen")) {
                        long now = System.currentTimeMillis();
                        if (titleScreenFirstSeenMs < 0L) {
                            titleScreenFirstSeenMs = now;
                        } else if (now - titleScreenFirstSeenMs >= TITLE_SCREEN_STUCK_MS) {
                            err.println(
                                    "[FATAL_SCREEN] Client remained on TitleScreen for >15s without loading a world.");
                            dumpLogTail(resolveClientLog(instanceFile, launchLogFile), err);
                            return 5;
                        }
                    } else {
                        titleScreenFirstSeenMs = -1L;
                    }
                }
                if (st.statusCode() == 200
                        && body.contains("\"worldLoaded\":true")
                        && body.contains("\"ready\":true")
                        && !body.contains("LevelLoadingScreen")
                        && !body.contains("ReceivingLevelScreen")) {
                    HttpResponse<String> steadyRes =
                            post(
                                    http,
                                    probePort,
                                    "/api/automation/await-steady",
                                    "{\"minSteadyFrames\":3}",
                                    35);
                    String steadyBody = steadyRes.body() == null ? "" : steadyRes.body();
                    if (steadyRes.statusCode() == 200) {
                        out.println(steadyBody);
                        if (hasNewVvlErrors(steadyBody)) {
                            err.println(
                                    "[VVL_ERROR] New Vulkan validation errors detected during wait-ready");
                            return 3;
                        }
                        if (!steadyBody.contains("\"ok\":false")) {
                            return 0;
                        }
                    } else if (steadyRes.statusCode() != 504 && steadyRes.statusCode() != 500) {
                        out.println(steadyBody);
                        err.println(
                                "HTTP "
                                        + steadyRes.statusCode()
                                        + " from /api/automation/await-steady");
                        return 1;
                    }
                    // Transient 504/500 await-steady timeout while late chunks drain: retry cleanly
                    // until deadline
                }
            } catch (IOException _) {
                // Keep waiting until client HTTP server comes up
            }
            Thread.sleep(500L);
        }
        err.println(
                "Timed out after " + timeoutSec + "s waiting for VoxelC client world readiness");
        dumpLogTail(resolveClientLog(instanceFile, launchLogFile), err);
        return 1;
    }

    private static String detectImmediateFatalScreen(String statusBody) {
        if (statusBody.contains("BackupConfirmScreen")) {
            return "BackupConfirmScreen";
        }
        if (statusBody.contains("DeathScreen")) {
            return "DeathScreen";
        }
        if (statusBody.contains("OutOfMemoryScreen")) {
            return "OutOfMemoryScreen";
        }
        if (statusBody.contains("DisconnectedScreen")) {
            return "DisconnectedScreen";
        }
        return null;
    }

    private static Path resolveClientLog(Path instanceFile, Path launchLogFile) {
        if (launchLogFile != null && Files.isRegularFile(launchLogFile)) {
            return launchLogFile;
        }
        if (instanceFile != null
                && instanceFile.getParent() != null
                && instanceFile.getParent().getParent() != null) {
            Path latestLog =
                    instanceFile.getParent().getParent().resolve("logs").resolve("latest.log");
            if (Files.isRegularFile(latestLog)) {
                return latestLog;
            }
        }
        return null;
    }

    private static void dumpLogTail(Path logFile, PrintStream err) {
        if (logFile == null || !Files.isRegularFile(logFile)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - 30);
            err.println("--- Tail of " + logFile + " ---");
            for (int i = from; i < lines.size(); i++) {
                err.println(lines.get(i));
            }
        } catch (IOException _) {
            // Best-effort log tail output
        }
    }

    private static int handleRestart(
            HttpClient http,
            int port,
            Path instanceFile,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err)
            throws Exception {
        boolean vvl = !args.contains("--no-vvl");
        boolean keepAlive = args.contains("--keep-alive");
        InstanceInfo prevInst = readInstanceInfo(instanceFile);
        long oldPid = prevInst != null ? prevInst.pid() : -1L;
        try {
            post(http, port, "/api/automation/shutdown", "{}", 10);
        } catch (IOException _) {
            // Client may already be stopped
        }
        // Wait for old client PID exit & instance.json removal before launching the new client
        long stopDeadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < stopDeadline) {
            boolean pidAlive =
                    oldPid > 0L
                            && ProcessHandle.of(oldPid).map(ProcessHandle::isAlive).orElse(false);
            boolean instPresent = instanceFile != null && Files.exists(instanceFile);
            if (!pidAlive && !instPresent) {
                break;
            }
            Thread.sleep(250L);
        }
        String task = vvl ? ":voxelc-adapter:runClientVvl" : ":voxelc-adapter:runClientWithAgent";
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (isWin && !keepAlive) {
            err.println(
                    "[WINDOWS_JOB_OBJECT_HINT] Running 'restart' inside a short-lived Agent/CI shell on Windows "
                            + "may kill the launched client when this CLI exits. Prefer 'shutdown' + launching '"
                            + "./gradlew "
                            + task
                            + " \"-Dvoxelc.automation=true\"' in a daemon task, or pass '--keep-alive'.");
        }
        List<String> cmd =
                isWin
                        ? List.of("cmd.exe", "/c", "gradlew.bat", task, "-Dvoxelc.automation=true")
                        : List.of("./gradlew", task, "-Dvoxelc.automation=true");
        Path launchLog = repoRoot.resolve("build/reports/agent-captures/restart_launch.log");
        Files.createDirectories(launchLog.getParent());
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repoRoot.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(launchLog.toFile());
        Process proc = pb.start();
        out.println(
                "Launched client via " + task + " (log: " + launchLog + "); waiting for ready...");
        int rc = handleWaitReady(http, instanceFile, -1, args, proc, launchLog, out, err);
        if (rc == 0 && keepAlive) {
            out.println(
                    "Client ready (--keep-alive active; staying alive until client shuts down).");
            return proc.waitFor();
        }
        return rc;
    }

    private static int handleGoto(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        if (args.isEmpty()) {
            err.println(
                    "Usage: goto <bookmarkId> | goto <x> <y> <z> [yaw] [pitch] [--zoom N] [--unlock]");
            return 2;
        }
        if (args.contains("--unlock")) {
            return postAndCheck(
                    http, port, "/api/automation/pose", "{\"unlock\":true}", 45, out, err);
        }
        boolean hasZoomFlag = args.contains("--zoom") || args.contains("--zoom-factor");
        String zoomOpt = parseStrOpt(args, "--zoom", parseStrOpt(args, "--zoom-factor", ""));
        if (hasZoomFlag && (zoomOpt.isEmpty() || zoomOpt.startsWith("--"))) {
            throw new IllegalArgumentException("Missing value for --zoom");
        }
        List<String> pos = positionalArgs(args);
        if (pos.size() == 1 && !hasZoomFlag) {
            String body = "{\"action\":\"goto\",\"id\":" + quote(pos.getFirst()) + "}";
            return postAndCheck(http, port, "/api/automation/bookmarks", body, 45, out, err);
        }
        if (pos.size() < 3) {
            err.println("Usage: goto <x> <y> <z> [yaw] [pitch] [--zoom 1..20]");
            return 2;
        }
        double x = parseFiniteDouble(pos.get(0), "x");
        double y = parseFiniteDouble(pos.get(1), "y");
        double z = parseFiniteDouble(pos.get(2), "z");
        double yaw = pos.size() >= 4 ? parseFiniteDouble(pos.get(3), "yaw") : 0.0;
        double pitch = pos.size() >= 5 ? parseFiniteDouble(pos.get(4), "pitch") : 0.0;
        StringBuilder sb = new StringBuilder(128);
        sb.append(
                String.format(
                        Locale.ROOT,
                        "{\"x\":%s,\"y\":%s,\"z\":%s,\"yaw\":%s,\"pitch\":%s",
                        x,
                        y,
                        z,
                        yaw,
                        pitch));
        if (!zoomOpt.isEmpty()) {
            double zoomVal = parseFiniteDouble(zoomOpt, "--zoom");
            if (zoomVal <= 0.0) {
                throw new IllegalArgumentException("--zoom must be > 0 (got " + zoomOpt + ")");
            }
            sb.append(",\"zoomFactor\":").append(zoomVal);
        }
        sb.append('}');
        return postAndCheck(http, port, "/api/automation/pose", sb.toString(), 45, out, err);
    }

    private static int handleScenario(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        List<String> pos = positionalArgs(args);
        if (pos.isEmpty() || "list".equalsIgnoreCase(pos.getFirst())) {
            return postAndCheck(
                    http, port, "/api/automation/scenario", "{\"action\":\"list\"}", 45, out, err);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"action\":\"apply\",\"preset\":").append(quote(pos.getFirst()));
        appendOptionalNumber(sb, args, "--x", "x");
        appendOptionalNumber(sb, args, "--y", "y");
        appendOptionalNumber(sb, args, "--z", "z");
        appendOptionalNumber(sb, args, "--yaw", "yaw");
        appendOptionalNumber(sb, args, "--pitch", "pitch");
        sb.append('}');
        return postAndCheck(http, port, "/api/automation/scenario", sb.toString(), 45, out, err);
    }

    private static int handleWorld(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        if (args.isEmpty()) {
            err.println(
                    "Usage: world place <x> <y> <z> <block> | break <x> <y> <z> | equip <item> | spawn <entity> <x> <y> <z>");
            return 2;
        }
        String op = args.getFirst().toLowerCase(Locale.ROOT);
        String body =
                switch (op) {
                    case "place" -> {
                        if (args.size() < 5) {
                            err.println("Usage: world place <x> <y> <z> <block>");
                            yield null;
                        }
                        yield String.format(
                                Locale.ROOT,
                                "{\"type\":\"placeBlock\",\"x\":%d,\"y\":%d,\"z\":%d,\"block\":%s}",
                                Integer.parseInt(args.get(1)),
                                Integer.parseInt(args.get(2)),
                                Integer.parseInt(args.get(3)),
                                quote(args.get(4)));
                    }
                    case "break" -> {
                        if (args.size() < 4) {
                            err.println("Usage: world break <x> <y> <z>");
                            yield null;
                        }
                        yield String.format(
                                Locale.ROOT,
                                "{\"type\":\"breakBlock\",\"x\":%d,\"y\":%d,\"z\":%d}",
                                Integer.parseInt(args.get(1)),
                                Integer.parseInt(args.get(2)),
                                Integer.parseInt(args.get(3)));
                    }
                    case "equip" -> {
                        if (args.size() < 2) {
                            err.println("Usage: world equip <item>");
                            yield null;
                        }
                        yield "{\"type\":\"equipItem\",\"item\":" + quote(args.get(1)) + "}";
                    }
                    case "spawn" -> {
                        if (args.size() < 5) {
                            err.println("Usage: world spawn <entity> <x> <y> <z>");
                            yield null;
                        }
                        yield String.format(
                                Locale.ROOT,
                                "{\"type\":\"spawnTestEntity\",\"entity\":%s,\"x\":%s,\"y\":%s,\"z\":%s}",
                                quote(args.get(1)),
                                parseFiniteDouble(args.get(2), "x"),
                                parseFiniteDouble(args.get(3), "y"),
                                parseFiniteDouble(args.get(4), "z"));
                    }
                    default -> {
                        err.println("Unknown world action: " + op);
                        yield null;
                    }
                };
        if (body == null) {
            return 2;
        }
        return postAndCheck(http, port, "/api/automation/world-action", body, 45, out, err);
    }

    private static int handleBookmark(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String op = args.isEmpty() ? "list" : args.getFirst().toLowerCase(Locale.ROOT);
        String id = args.size() >= 2 ? args.get(1) : "";
        String body =
                id.isEmpty()
                        ? "{\"action\":" + quote(op) + "}"
                        : "{\"action\":" + quote(op) + ",\"id\":" + quote(id) + "}";
        return postAndCheck(http, port, "/api/automation/bookmarks", body, 45, out, err);
    }

    private static int handleCmd(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        if (args.isEmpty()) {
            err.println("Usage: cmd <minecraft server command...>");
            return 2;
        }
        String command = String.join(" ", args);
        return postAndCheck(
                http,
                port,
                "/api/automation/command",
                "{\"command\":" + quote(command) + "}",
                45,
                out,
                err);
    }

    private static int handleTestbench(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String action = args.isEmpty() ? "build" : args.getFirst().toLowerCase(Locale.ROOT);
        return postAndCheck(
                http,
                port,
                "/api/automation/testbench",
                "{\"action\":" + quote(action) + "}",
                45,
                out,
                err);
    }

    private static int handleCompare(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String baseline = parseStrOpt(args, "--baseline", parseStrOpt(args, "--oracle", "vanilla"));
        String label = parseStrOpt(args, "--label", "compare");
        String settle = parseStrOpt(args, "--settle", "steady");
        boolean autoXRay = !args.contains("--no-auto-xray");
        boolean failIfBusy = args.contains("--fail-if-busy");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"mode\":\"compare\",\"oracle\":")
                .append(quote(baseline))
                .append(",\"label\":")
                .append(quote(label))
                .append(",\"name\":")
                .append(quote(label))
                .append(",\"settle\":")
                .append(quote(settle))
                .append(",\"autoXRay\":")
                .append(autoXRay)
                .append(",\"failIfBusy\":")
                .append(failIfBusy);
        if (args.contains("--no-hand")) {
            sb.append(",\"includeHand\":false");
        }
        sb.append('}');
        return postAndCheck(http, port, "/api/capture/run", sb.toString(), 65, out, err);
    }

    private static int handleCapture(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String view = parseStrOpt(args, "--view", "");
        String roi = parseStrOpt(args, "--roi", "");
        int zoom = parseIntOpt(args, "--zoom", 0);
        boolean ruler = args.contains("--ruler");
        boolean failIfBusy = args.contains("--fail-if-busy");
        boolean includeHand = args.contains("--hand");
        StringBuilder sb = new StringBuilder("{");
        if (!view.isEmpty()) {
            String label = parseStrOpt(args, "--label", "debug_views");
            sb.append("\"mode\":\"views\",\"view\":")
                    .append(quote(view))
                    .append(",\"label\":")
                    .append(quote(label))
                    .append(",\"includeHand\":")
                    .append(includeHand);
        } else {
            String tier = parseStrOpt(args, "--tier", "stage_strip");
            String label = parseStrOpt(args, "--label", "cli_capture");
            sb.append("\"tier\":")
                    .append(quote(tier))
                    .append(",\"label\":")
                    .append(quote(label))
                    .append(",\"includeHand\":")
                    .append(includeHand);
        }
        if (!roi.isEmpty()) {
            sb.append(",\"roi\":").append(quote(roi));
        }
        if (zoom > 0) {
            sb.append(",\"zoom\":").append(zoom);
        }
        if (ruler) {
            sb.append(",\"ruler\":true");
        }
        if (failIfBusy) {
            sb.append(",\"failIfBusy\":true");
        }
        sb.append('}');
        return postAndCheck(http, port, "/api/capture/run", sb.toString(), 65, out, err);
    }

    private static int handleProfilePasses(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        boolean includeHand = !args.contains("--no-hand");
        int samples = parseIntOpt(args, "--samples", 5);
        String body =
                "{\"mode\":\"profile-passes\",\"includeHand\":"
                        + includeHand
                        + ",\"samples\":"
                        + samples
                        + "}";
        return postAndCheck(http, port, "/api/capture/run", body, 60, out, err);
    }

    private static int handleDiagnose(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String label = parseStrOpt(args, "--label", "diagnose");
        int samples = parseIntOpt(args, "--samples", 3);
        String body =
                "{\"mode\":\"diagnose\",\"label\":"
                        + quote(label)
                        + ",\"samples\":"
                        + samples
                        + "}";
        return postAndCheck(http, port, "/api/capture/run", body, 65, out, err);
    }

    private static int handleXRay(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        List<String> pos = positionalArgs(args);
        boolean patch = args.contains("--patch");
        boolean gpuOnly = args.contains("--gpu-only");
        String batchSpec = parseStrOpt(args, "--pixels", "");
        boolean center =
                args.contains("--center")
                        || (!pos.isEmpty() && "center".equalsIgnoreCase(pos.getFirst()));
        if (batchSpec.isEmpty() && !center && pos.size() < 2) {
            err.println(
                    "Usage: xray center [--patch] [--gpu-only] | xray <x> <y> [--viewport WxH] [--max-distance N] [--patch] [--gpu-only] | xray --pixels \"x1,y1;x2,y2\" (or x1,y1|x2,y2 or x1,y1:x2,y2) [--viewport WxH]");
            return 2;
        }
        String vp = parseStrOpt(args, "--viewport", "");
        String maxDist = parseStrOpt(args, "--max-distance", "");
        StringBuilder sb = new StringBuilder("{");
        if (!batchSpec.isEmpty()) {
            sb.append("\"pixels\":[");
            String[] pairs = batchSpec.split("[;|:]");
            int emitted = 0;
            for (String pair : pairs) {
                String trimmed = pair.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] xy = trimmed.split(",");
                if (xy.length != 2) {
                    err.println("Invalid --pixels coordinate pair (expected x,y): " + trimmed);
                    return 2;
                }
                if (emitted++ > 0) {
                    sb.append(',');
                }
                sb.append('[')
                        .append(Integer.parseInt(xy[0].trim()))
                        .append(',')
                        .append(Integer.parseInt(xy[1].trim()))
                        .append(']');
            }
            if (emitted == 0) {
                err.println("--pixels must specify at least one x,y coordinate pair");
                return 2;
            }
            sb.append(']');
        } else if (center) {
            sb.append("\"center\":true");
        } else {
            sb.append("\"x\":")
                    .append(Integer.parseInt(pos.getFirst()))
                    .append(",\"y\":")
                    .append(Integer.parseInt(pos.get(1)));
        }
        if (patch) {
            sb.append(",\"patch\":true");
        }
        if (gpuOnly) {
            sb.append(",\"gpuOnly\":true");
        }
        if (!vp.isEmpty()) {
            sb.append(",\"expectedViewport\":").append(quote(vp));
        }
        if (!maxDist.isEmpty()) {
            sb.append(",\"maxDistance\":").append(parseFiniteDouble(maxDist, "--max-distance"));
        }
        sb.append('}');
        return postAndCheck(http, port, "/api/inspect/pixel", sb.toString(), 50, out, err);
    }

    private static int handleExportRepro(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String label = parseStrOpt(args, "--label", "live_repro");
        String mode = parseStrOpt(args, "--mode", "SCRUBBED_CI");
        String hiZMode = parseStrOpt(args, "--hiz-mode", "SINGLE_FRAME_HIZ0");
        int maxSec = parseIntOpt(args, "--max-sections", 16);
        String outPath = parseStrOpt(args, "--output", "");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"label\":")
                .append(quote(label))
                .append(",\"mode\":")
                .append(quote(mode))
                .append(",\"hiZMode\":")
                .append(quote(hiZMode))
                .append(",\"maxSections\":")
                .append(maxSec);
        if (!outPath.isEmpty()) {
            sb.append(",\"outputPath\":").append(quote(outPath));
        }
        sb.append('}');
        return postAndCheck(http, port, "/api/capture/repro", sb.toString(), 65, out, err);
    }

    private static int postAndCheck(
            HttpClient http,
            int port,
            String path,
            String body,
            int timeoutSec,
            PrintStream out,
            PrintStream err)
            throws Exception {
        HttpResponse<String> res = post(http, port, path, body, timeoutSec);
        String resp = res.body() == null ? "" : res.body();
        out.println(resp);
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            err.println("HTTP " + res.statusCode() + " from " + path);
            return 1;
        }
        if (hasNewVvlErrors(resp)) {
            err.println(
                    "[VVL_ERROR] New Vulkan validation errors detected in response from " + path);
            return 3;
        }
        if (resp.contains("\"ok\":false")) {
            err.println("Automation command reported ok=false for " + path);
            return 1;
        }
        return 0;
    }

    private static boolean hasNewVvlErrors(String json) {
        Matcher m =
                Pattern.compile("\"newVvlErrors\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL)
                        .matcher(json);
        return m.find() && !m.group(1).trim().isEmpty();
    }

    static HttpResponse<String> get(HttpClient http, int port, String path, int timeoutSec)
            throws Exception {
        HttpRequest req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .GET()
                        .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    static HttpResponse<String> post(
            HttpClient http, int port, String path, String body, int timeoutSec) throws Exception {
        HttpRequest req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    record InstanceInfo(int port, long pid, long startedAtEpochMs, long javaBuildStamp) {}

    static InstanceInfo readInstanceInfo(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            int port = extractInt(json, "port", -1);
            long pid = extractLong(json, "pid", -1L);
            long startedAt = extractLong(json, "startedAtEpochMs", 0L);
            long stamp = Math.max(extractLong(json, "javaBuildStamp", 0L), startedAt);
            if (pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return new InstanceInfo(port, pid, startedAt, stamp);
            }
            if (pid <= 0 && port > 0) {
                return new InstanceInfo(port, pid, startedAt, stamp);
            }
        } catch (IOException _) {
            return null;
        }
        return null;
    }

    static int handleShutdown(
            HttpClient http,
            int port,
            InstanceInfo inst,
            Path instanceFile,
            PrintStream out,
            PrintStream err)
            throws Exception {
        long targetPid = inst != null ? inst.pid() : -1L;
        long targetStartedAt = inst != null ? inst.startedAtEpochMs() : 0L;
        int targetPort = inst != null && inst.port() > 0 ? inst.port() : port;
        try {
            String raw = post(http, targetPort, "/api/automation/shutdown", "{}", 15).body();
            String body = raw == null ? "" : raw;
            if (targetPid <= 0L) {
                targetPid = extractLong(body, "pid", -1L);
            }
            if (targetStartedAt <= 0L) {
                targetStartedAt = extractLong(body, "startedAtEpochMs", 0L);
            }
        } catch (IOException ex) {
            if (targetPid <= 0L) {
                throw ex;
            }
        }
        long selfPid = ProcessHandle.current().pid();
        if (targetPid == selfPid) {
            out.println(
                    "{\"ok\":true,\"shuttingDown\":true,\"pid\":"
                            + targetPid
                            + ",\"teardownVerified\":true}");
            return 0;
        }
        boolean forced = false;
        boolean pidExited = targetPid <= 0L || awaitPidExit(targetPid, targetStartedAt, 15_000L);
        if (!pidExited) {
            forced = forceTerminateMatchedProcess(targetPid, targetStartedAt);
            pidExited = awaitPidExit(targetPid, targetStartedAt, 5_000L);
        }
        Path lockFile =
                instanceFile != null && instanceFile.getParent() != null
                        ? instanceFile.getParent().resolve("automation.lock")
                        : null;
        boolean lockFree = isLockFree(lockFile);
        boolean portFree = isPortFree(targetPort);
        boolean verified = pidExited && lockFree && portFree;
        out.println(
                "{\"ok\":"
                        + verified
                        + ",\"shuttingDown\":true,\"pid\":"
                        + targetPid
                        + ",\"forced\":"
                        + forced
                        + ",\"lockFree\":"
                        + lockFree
                        + ",\"portFree\":"
                        + portFree
                        + ",\"teardownVerified\":"
                        + verified
                        + "}");
        if (!verified) {
            err.println(
                    "[TEARDOWN_FAILED] pidExited="
                            + pidExited
                            + " lockFree="
                            + lockFree
                            + " portFree="
                            + portFree);
            return 1;
        }
        return 0;
    }

    static boolean matchesProcessStartInstant(long expectedEpochMs, ProcessHandle ph) {
        return expectedEpochMs <= 0L
                || ph.info()
                        .startInstant()
                        .map(i -> Math.abs(i.toEpochMilli() - expectedEpochMs) <= 5_000L)
                        .orElse(false);
    }

    private static boolean isTargetExited(long pid, long expectedStartEpochMs) {
        var opt = ProcessHandle.of(pid);
        return opt.isEmpty()
                || !opt.get().isAlive()
                || !matchesProcessStartInstant(expectedStartEpochMs, opt.get());
    }

    private static boolean awaitPidExit(long pid, long expectedStartEpochMs, long timeoutMs)
            throws InterruptedException {
        for (long deadline = System.currentTimeMillis() + timeoutMs;
                System.currentTimeMillis() < deadline; ) {
            if (isTargetExited(pid, expectedStartEpochMs)) {
                return true;
            }
            Thread.sleep(200L);
        }
        return isTargetExited(pid, expectedStartEpochMs);
    }

    private static boolean forceTerminateMatchedProcess(long pid, long expectedStartEpochMs) {
        if (isTargetExited(pid, expectedStartEpochMs)) {
            return false;
        }
        ProcessHandle ph = ProcessHandle.of(pid).orElseThrow();
        ph.descendants().forEach(ProcessHandle::destroyForcibly);
        ph.destroyForcibly();
        return true;
    }

    private static boolean isLockFree(Path lockFile) {
        if (lockFile == null || !Files.exists(lockFile)) {
            return true;
        }
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.WRITE);
                FileLock lock = ch.tryLock()) {
            return lock != null;
        } catch (IOException _) {
            return false;
        }
    }

    private static boolean isPortFree(int port) {
        if (port <= 0) {
            return true;
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return false;
        } catch (IOException _) {
            return true;
        }
    }

    /**
     * Scans only runtime Java sources ({@code src/main} &amp; {@code src/client}), ignoring {@code
     * src/test}.
     */
    private static void checkStaleJavaRuntime(Path repoRoot, long javaBuildStamp, PrintStream err) {
        long newest = 0L;
        Path newestFile = null;
        for (String mod : JAVA_SOURCE_MODULES) {
            for (String subDir : RUNTIME_SOURCE_SUBDIRS) {
                Path srcDir = repoRoot.resolve(mod).resolve(subDir);
                if (!Files.isDirectory(srcDir)) {
                    continue;
                }
                try (Stream<Path> walk = Files.walk(srcDir)) {
                    List<Path> javas =
                            walk.filter(Files::isRegularFile)
                                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                                    .toList();
                    for (Path p : javas) {
                        long m = Files.getLastModifiedTime(p).toMillis();
                        if (m > newest) {
                            newest = m;
                            newestFile = p;
                        }
                    }
                } catch (IOException _) {
                    // Best-effort source staleness check
                }
            }
        }
        if (newest > javaBuildStamp && newestFile != null) {
            err.println(
                    "[STALE_JAVA_RUNTIME] Runtime Java source modified after client launch ("
                            + repoRoot.relativize(newestFile)
                            + "). Relaunch client to load compiled Java changes.");
        }
    }

    private static double parseFiniteDouble(String raw, String field) {
        double v = Double.parseDouble(raw);
        if (!Double.isFinite(v)) {
            throw new IllegalArgumentException(
                    field + " must be a finite number (got " + raw + ")");
        }
        return v;
    }

    private static void appendOptionalNumber(
            StringBuilder sb, List<String> args, String opt, String jsonKey) {
        String val = parseStrOpt(args, opt, "");
        if (!val.isEmpty()) {
            sb.append(',').append(quote(jsonKey)).append(':').append(parseFiniteDouble(val, opt));
        }
    }

    static String parseStrOpt(List<String> args, String key, String def) {
        for (int i = 0; i < args.size() - 1; i++) {
            if (key.equals(args.get(i))) {
                return args.get(i + 1);
            }
        }
        return def;
    }

    static int parseIntOpt(List<String> args, String key, int def) {
        String s = parseStrOpt(args, key, "");
        return s.isEmpty() ? def : Integer.parseInt(s);
    }

    static List<String> positionalArgs(List<String> args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.startsWith("--")) {
                if (!isBooleanFlag(a)) {
                    i++;
                }
            } else {
                out.add(a);
            }
        }
        return out;
    }

    private static boolean isBooleanFlag(String flag) {
        return switch (flag) {
            case "--hand",
                    "--no-hand",
                    "--ruler",
                    "--no-ruler",
                    "--no-grid",
                    "--patch",
                    "--center",
                    "--unlock",
                    "--vvl",
                    "--no-vvl",
                    "--keep-alive",
                    "--no-restore",
                    "--no-auto-xray",
                    "--fail-if-busy",
                    "--raw",
                    "--no-reload",
                    "--gpu-only",
                    "--strict",
                    "--strict360",
                    "--xray-first",
                    "--no-fail-fast",
                    "--list",
                    "--launch",
                    "--keep-running",
                    "--reuse-running",
                    "--warm-iter",
                    "--export-repro-on-fail",
                    "--strict-arena",
                    "--quick",
                    "--roundtrip",
                    "--perf-compat",
                    "--with-vvl",
                    "--with-semantic",
                    "--skip-semantic",
                    "--baseline-only",
                    "--compare-vanilla",
                    "--double-run-determinism",
                    "--no-flight",
                    "--syncval",
                    "--no-compile",
                    "--reload-shaders",
                    "--rebuild-sections",
                    "--dry-run",
                    "--skip-flight-audit",
                    "--skip-offline-audit",
                    "--report-only",
                    "--probe",
                    "--allow-dirty" ->
                    true;
            default -> false;
        };
    }

    static int extractInt(String json, String key, int def) {
        if (json == null) {
            return def;
        }
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : def;
    }

    static long extractLong(String json, String key, long def) {
        if (json == null) {
            return def;
        }
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : def;
    }

    static String quote(String raw) {
        if (raw == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 2);
        sb.append('"');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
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

    private static void printHelp(PrintStream out) {
        out.println(
                """
                VoxelC Closed-Loop Debug CLI (JDK 25 single-file)
                Usage: java tools/VoxelCDebugCli.java [--port P] [--instance-file FILE] <command> [options]

                Commands:
                  status                                 Print live automation, viewport, VVL & busy-mutex status
                  wait-ready [--timeout N] [--no-restore]Wait for readiness (auto-restores minimized SDL3 window)
                  restore-window                         Programmatically un-minimize & raise the client SDL3 window
                  reload                                 Hot-reload .slang shaders, await PSO swap + ISA refresh
                  hot-reload [--modules m1,m2] [--class fqcn=path] [--no-compile] [--since-ms T] [--reload-shaders] [--rebuild-sections] [--dry-run]
                                                         Incremental JBR DCEVM Java class hot-reload via /api/agent/hot-reload (exit 3 = NEEDS_RESTART)
                  hot-eval [--pass P] [--isa-pass I] [--bookmark B] [--samples 3] [--no-reload] [--no-hand] [--append-tsv FILE] [--label L]
                                                         Single-command ~3s warm shader loop (reload + pose + profile + ISA + VVL)
                  isa [--pass <name>] [--raw]            Inspect live driver Vulkan ISA (VGPR/SGPR/spills)
                  diagnose [--label L] [--samples 3]     One-shot Agent medical chart (agent_summary.json + ruled PNG)
                  goto <bookmark | x y z [yaw pitch] [--zoom 1..20]>
                                                         Lock pose to bookmark or coordinates with optional optical zoom (--unlock to release)
                  scenario [list | <presetId> --x ...]   List or apply multi-scenario preset (with optional pose overrides)
                  world place|break|equip|spawn ...      Semantic world/hand mutation (tracked for rollback)
                  bookmark list|save|goto|delete [id]    Manage persistent scene bookmarks
                  cmd <minecraft command...>             Execute server-authoritative command in singleplayer
                  testbench [build | teardown | status]  Build or teardown the 5-station deterministic render testbench
                  compare [--baseline vanilla|golden|save-golden] [--label L] [--settle steady|none] [--no-auto-xray]
                                                         Signed red/green diff, <=1280px ruled overview, triplet 8x crops & auto-XRay
                  capture [--tier summary|stage_strip|raw_slice] [--view <mode|all|m1,m2>] [--roi x,y,w,h] [--zoom N] [--ruler] [--hand]
                                                         Cold-path N+3 pass capture or DebugView PNG export with optional ROI/ruler
                  crop <png> --roi x,y,w,h [--zoom 8]    Offline zero-GPU PNG ROI crop with 1px grid & coordinate ruler
                  vclod-inspect summary|audit|column|page|map|delta-histogram <cacheDir> [flags]
                                                         Pure-Java offline .vclod5 / pyramid_v5 inspection & L-3 Go/No-Go histogram (zero client/GPU)
                  inspector-server [--port 26310] [--cache-dir DIR]
                                                         Start standalone offline LOD Workbench HTTP server (zero client/GPU)
                  profile-passes [--samples 5] [--no-hand] Zero-copy multi-sample min/median/p90 & % share GPU pass timings
                  xray center | <x> <y> [--patch] [--gpu-only] | --pixels "x1,y1;x2,y2" (or x1,y1|x2,y2 or x1,y1:x2,y2)
                                                         Zero-intrusion single or single-frame batch pixel X-ray
                  frame-audit [--label L] [--strict] [--strict360] [--xray-first]
                                                         Single-frame full-screen VIS_BUFFER, VRAM & R0_xz audit (--strict360 disables RD>=24 waiver)
                  probe [--spec F | --frames N --yaw-rate D ...] Zero-stall 720p single-slab temporal burst oscilloscope
                  watch arm|status|dump|wait|stop [--preset world_join|anomaly] [--triggers t1,t2] [--stride N] [--frames N] [--auto-freeze]
                                                         Always-on circular black-box flight recorder & oscilloscope trigger filmstrip exporter
                  e2a-plan [--base <sha> | --files f1,f2] [--full]
                                                         Deterministic fail-closed change-domain & 4-lane E2A classifier (OFFLINE/SHADER_OPTICS/STREAM1_ENTITY/LOD_STREAMING/SYNC_GRAPH/PERF_HOTPATH/FULL)
                  e2a-run [--profile full|shader_optics|stream1_entity|lod_streaming|sync_graph] [--full] [--auto-escalate] [--warm-iter] [--reuse-running] [--nonce U] [--rd N] [--scene a,b,...] [--no-fail-fast]
                                                         Orchestrated Lane-2 VVL E2A (domain-scoped or full; --auto-escalate expands in-place on scoped failure)
                  semantic-probe [--oracles B1,B2,B3,BACKWARD_FLIGHT,COLD_BACKWARD_FRONTIER,COLD_RANDOM_FLIGHT,RADIAL_LOAD] [--origin X,Y,Z] [--seed <N|random>] [--speed-mps N] [--duration-sec N] [--report-only]
                                                         Live Lane-2 semantic visual/material, unbaked moat, yaw-flash & radial-load oracles
                  flight-replay <name|path.json> [--probe] [--speed-scale 1.0]
                                                         Replay a recorded /voxelc flight track with optional temporal probe sweeps
                  watertight-probe [--scene s1,s2] [--no-fail-fast]
                                                         Live Lane-2 5-scene U1 watertightness & seam ΔE oracles (fail-fast default)
                  p33-probe [--oracles RD,MOAT,...]      Live Lane-2 P3.3 player-scenario oracles (RD boundary, moat, monotonicity, watertight, biome, lighting)
                  e2a-live [--mode warm|cold] [--quick] [--roundtrip] [--speed-mps 30] [--fast-speed-mps 90] [--fast-sec 5] [--skip-flight-audit] [--no-fail-fast] [--perf-compat] [--with-semantic] [--with-vvl]
                                                         Orchestrated Lane-4 VVL-free moving-world perf gate (pre-flight fail-fast; --quick = 10s flight)
                  run-scenario <file.json|preset> [--list] [--only id1,id2] [--launch] [--rd N] [--seed N] [--export-repro-on-fail] [--debug-view-on-fail VIEW]
                                                         JSON-driven on-demand test runner reusing bookmarks, scenarios, roundtrip flights, seeded fuzz-walk & failure repro/debug-view capture
                  freecam-explore [--seed <N|random>] [--stops N] [--speed-mps N] [--flight-sec N] [--bookmarks b1,b2] [--out-dir DIR]
                                                         Cold-flight + Freeze + Detached FreeCam multi-angle Visual QA capture & frame-audit explorer
                  verify-verdict [path] --nonce U [--base <sha>] [--allow-dirty]
                                                         Mechanically verify e2a_live_verdict.json (+ frames.csv/env.json recompute) or e2a_verdict.json (pass --base to verify scoped domain coverage)
                  export-repro [--label L] [--mode SCRUBBED_CI|LOCAL_EXACT] [--hiz-mode SINGLE_FRAME_HIZ0|TWO_FRAME_WARMUP]
                                                         Export compact .voxelc-repro headless replay bundle
                  rollback                               Losslessly rollback all world/player/scenario mutations
                  shutdown                               Gracefully close the automated Minecraft client
                  restart [--no-vvl] [--keep-alive]      Relaunch client (use --keep-alive inside daemon slots on Windows)
                  --help                                 Show this help message\
                """);
    }
}
