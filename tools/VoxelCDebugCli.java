import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Dependency-free single-file JDK 25 CLI for the VoxelC AI-Native Closed-Loop Rendering Debug
 * Harness. Invoke directly via {@code java tools/VoxelCDebugCli.java <subcommand> [options]} for
 * sub-second execution without Gradle overhead.
 *
 * <p>Features: automatic {@code instance.json} port discovery, {@code [STALE_JAVA_RUNTIME]} source
 * timestamp check, incremental VVL error non-zero exit enforcement, and full automation/capture/
 * X-ray/repro subcommand coverage.
 */
public final class VoxelCDebugCli {

    private static final int DEFAULT_PORT = 26_300;
    private static final List<String> JAVA_SOURCE_MODULES = List.of(
            "voxelc-api", "voxelc-texture", "voxelc-shader-compiler", "voxelc-core",
            "voxelc-adapter", "voxelc-agent", "voxelc-debug-core", "voxelc-debug-fabric");

    private VoxelCDebugCli() {
    }

    public static void main(String[] args) throws Exception {
        int rc = run(args, System.out, System.err);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    /** Programmatic entry point returning a POSIX exit code (0 = ok, non-zero = error/VVL failure). */
    public static int run(String[] args, PrintStream out, PrintStream err) throws Exception {
        if (args == null || args.length == 0) {
            printHelp(out);
            return 0;
        }
        int explicitPort = -1;
        Path explicitInstanceFile = null;
        Path explicitRepoRoot = null;
        List<String> rest = new ArrayList<>();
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
                    explicitPort = Integer.parseInt(args[++i]);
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
        if (rest.isEmpty()) {
            printHelp(out);
            return 0;
        }
        Path repoRoot = explicitRepoRoot != null ? explicitRepoRoot.toAbsolutePath().normalize() : findRepoRoot();
        Path instanceFile = explicitInstanceFile != null
                ? explicitInstanceFile.toAbsolutePath().normalize()
                : repoRoot.resolve("voxelc-adapter/run/voxelc-automation/instance.json");

        String sub = rest.getFirst().toLowerCase(Locale.ROOT);
        List<String> subArgs = rest.subList(1, rest.size());

        InstanceInfo inst = readInstanceInfo(instanceFile);
        if (inst != null && inst.javaBuildStamp() > 0L) {
            checkStaleJavaRuntime(repoRoot, inst.javaBuildStamp(), err);
        }

        int port = explicitPort > 0 ? explicitPort : (inst != null && inst.port() > 0 ? inst.port() : DEFAULT_PORT);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try {
            return switch (sub) {
                case "status" -> handleStatus(http, port, out, err);
                case "wait-ready" -> handleWaitReady(http, instanceFile, explicitPort, subArgs, out, err);
                case "shutdown" -> postAndCheck(http, port, "/api/automation/shutdown", "{}", 15, out, err);
                case "restart" -> handleRestart(http, port, instanceFile, repoRoot, subArgs, out, err);
                case "reload" -> postAndCheck(http, port, "/api/automation/reload", "{}", 50, out, err);
                case "goto" -> handleGoto(http, port, subArgs, out, err);
                case "scenario" -> handleScenario(http, port, subArgs, out, err);
                case "cmd" -> handleCmd(http, port, subArgs, out, err);
                case "testbench" -> handleTestbench(http, port, subArgs, out, err);
                case "compare" -> handleCompare(http, port, subArgs, out, err);
                case "capture" -> handleCapture(http, port, subArgs, out, err);
                case "profile-passes" -> handleProfilePasses(http, port, subArgs, out, err);
                case "xray" -> handleXRay(http, port, subArgs, out, err);
                case "trace" -> handleTrace(http, port, subArgs, out, err);
                case "export-repro" -> handleExportRepro(http, port, subArgs, out, err);
                case "rollback" -> postAndCheck(http, port, "/api/automation/rollback", "{}", 50, out, err);
                default -> {
                    err.println("Unknown subcommand: " + sub + " (run with --help for usage)");
                    yield 2;
                }
            };
        } catch (IOException ex) {
            err.println("Cannot reach VoxelC Web Inspector on 127.0.0.1:" + port + " (" + ex.getClass().getSimpleName() + ")");
            return 1;
        }
    }

    private static int handleStatus(HttpClient http, int port, PrintStream out, PrintStream err) throws Exception {
        HttpResponse<String> res = get(http, port, "/api/automation/status", 10);
        out.println(res.body());
        return res.statusCode() == 200 ? 0 : 1;
    }

    private static int handleWaitReady(
            HttpClient http, Path instanceFile, int explicitPort, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        int timeoutSec = parseIntOpt(args, "--timeout-sec", 120);
        long deadline = System.currentTimeMillis() + timeoutSec * 1_000L;
        int port = explicitPort;
        while (System.currentTimeMillis() < deadline) {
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
                if (st.statusCode() == 200 && (body.contains("\"windowIconified\":true")
                        || (body.contains("\"worldLoaded\":true") && body.contains("\"viewportWidth\":0")))) {
                    err.println("[WINDOW_ICONIFIED] Client window is minimized (viewport 0x0, Vulkan swapchain paused). "
                            + "Restore/unminimize the [VoxelC Automation] window or run 'restart' to resume rendering.");
                    return 4;
                }
                if (st.statusCode() == 200
                        && body.contains("\"worldLoaded\":true")
                        && body.contains("\"ready\":true")
                        && !body.contains("LevelLoadingScreen")
                        && !body.contains("ReceivingLevelScreen")) {
                    return postAndCheck(http, probePort, "/api/automation/await-steady",
                            "{\"minSteadyFrames\":3}", 50, out, err);
                }
            } catch (IOException ignored) {
                // Keep waiting until client HTTP server comes up
            }
            Thread.sleep(500L);
        }
        err.println("Timed out after " + timeoutSec + "s waiting for VoxelC client world readiness");
        return 1;
    }

    private static int handleRestart(
            HttpClient http, int port, Path instanceFile, Path repoRoot, List<String> args,
            PrintStream out, PrintStream err) throws Exception {
        boolean vvl = !args.contains("--no-vvl");
        try {
            post(http, port, "/api/automation/shutdown", "{}", 10);
            Thread.sleep(1_000L);
        } catch (IOException ignored) {
            // Client may already be stopped
        }
        String task = vvl ? ":voxelc-adapter:runClientVvl" : ":voxelc-adapter:runClientWithAgent";
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> cmd = isWin
                ? List.of("cmd.exe", "/c", "gradlew.bat", task, "-Dvoxelc.automation=true")
                : List.of("./gradlew", task, "-Dvoxelc.automation=true");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repoRoot.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.start();
        out.println("Launched background client via " + task + "; waiting for ready...");
        return handleWaitReady(http, instanceFile, -1, args, out, err);
    }

    private static int handleGoto(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        if (args.isEmpty()) {
            err.println("Usage: goto <bookmarkId> | goto <x> <y> <z> [yaw] [pitch] [--unlock]");
            return 2;
        }
        if (args.contains("--unlock")) {
            return postAndCheck(http, port, "/api/automation/pose", "{\"unlock\":true}", 45, out, err);
        }
        if (args.size() == 1) {
            String body = "{\"action\":\"goto\",\"id\":" + quote(args.get(0)) + "}";
            return postAndCheck(http, port, "/api/automation/bookmarks", body, 45, out, err);
        }
        if (args.size() < 3) {
            err.println("Usage: goto <x> <y> <z> [yaw] [pitch]");
            return 2;
        }
        double x = Double.parseDouble(args.get(0));
        double y = Double.parseDouble(args.get(1));
        double z = Double.parseDouble(args.get(2));
        double yaw = args.size() >= 4 ? Double.parseDouble(args.get(3)) : 0.0;
        double pitch = args.size() >= 5 ? Double.parseDouble(args.get(4)) : 0.0;
        String body = String.format(Locale.ROOT,
                "{\"x\":%s,\"y\":%s,\"z\":%s,\"yaw\":%s,\"pitch\":%s}", x, y, z, yaw, pitch);
        return postAndCheck(http, port, "/api/automation/pose", body, 45, out, err);
    }

    private static int handleScenario(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        if (args.isEmpty() || "list".equalsIgnoreCase(args.get(0))) {
            return postAndCheck(http, port, "/api/automation/scenario", "{\"action\":\"list\"}", 45, out, err);
        }
        String preset = args.get(0);
        String body = "{\"action\":\"apply\",\"preset\":" + quote(preset) + "}";
        return postAndCheck(http, port, "/api/automation/scenario", body, 45, out, err);
    }

    private static int handleCmd(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        if (args.isEmpty()) {
            err.println("Usage: cmd <minecraft server command...>");
            return 2;
        }
        String command = String.join(" ", args);
        return postAndCheck(http, port, "/api/automation/command",
                "{\"command\":" + quote(command) + "}", 45, out, err);
    }

    private static int handleTestbench(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String action = args.isEmpty() ? "build" : args.get(0).toLowerCase(Locale.ROOT);
        return postAndCheck(http, port, "/api/automation/testbench",
                "{\"action\":" + quote(action) + "}", 45, out, err);
    }

    private static int handleCompare(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String baseline = parseStrOpt(args, "--baseline", "vanilla");
        String label = parseStrOpt(args, "--label", "compare");
        String body = "{\"mode\":\"compare\",\"oracle\":" + quote(baseline)
                + ",\"label\":" + quote(label) + ",\"name\":" + quote(label) + "}";
        return postAndCheck(http, port, "/api/capture/run", body, 65, out, err);
    }

    private static int handleCapture(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String view = parseStrOpt(args, "--view", "");
        if (!view.isEmpty()) {
            String label = parseStrOpt(args, "--label", "debug_views");
            boolean includeHand = args.contains("--hand");
            String body = "{\"mode\":\"views\",\"view\":" + quote(view)
                    + ",\"label\":" + quote(label) + ",\"includeHand\":" + includeHand + "}";
            return postAndCheck(http, port, "/api/capture/run", body, 65, out, err);
        }
        String tier = parseStrOpt(args, "--tier", "stage_strip");
        String label = parseStrOpt(args, "--label", "cli_capture");
        boolean includeHand = args.contains("--hand");
        String body = "{\"tier\":" + quote(tier) + ",\"label\":" + quote(label)
                + ",\"includeHand\":" + includeHand + "}";
        return postAndCheck(http, port, "/api/capture/run", body, 65, out, err);
    }

    private static int handleProfilePasses(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err) throws Exception {
        boolean includeHand = !args.contains("--no-hand");
        String body = "{\"mode\":\"profile-passes\",\"includeHand\":" + includeHand + "}";
        return postAndCheck(http, port, "/api/capture/run", body, 50, out, err);
    }

    private static int handleXRay(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        List<String> pos = positionalArgs(args);
        if (pos.size() < 2) {
            err.println("Usage: xray <x> <y> [--viewport WxH] [--max-distance N]");
            return 2;
        }
        int x = Integer.parseInt(pos.get(0));
        int y = Integer.parseInt(pos.get(1));
        String vp = parseStrOpt(args, "--viewport", "");
        String maxDist = parseStrOpt(args, "--max-distance", "");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"x\":").append(x).append(",\"y\":").append(y);
        if (!vp.isEmpty()) {
            sb.append(",\"expectedViewport\":").append(quote(vp));
        }
        if (!maxDist.isEmpty()) {
            sb.append(",\"maxDistance\":").append(Double.parseDouble(maxDist));
        }
        sb.append('}');
        return postAndCheck(http, port, "/api/inspect/pixel", sb.toString(), 50, out, err);
    }

    private static int handleTrace(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String op = args.isEmpty() ? "list" : args.get(0).toLowerCase(Locale.ROOT);
        String name = args.size() >= 2 ? args.get(1) : "";
        String body = name.isEmpty()
                ? "{\"action\":" + quote(op) + "}"
                : "{\"action\":" + quote(op) + ",\"name\":" + quote(name) + "}";
        return postAndCheck(http, port, "/api/automation/traces", body, 45, out, err);
    }

    private static int handleExportRepro(HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        String label = parseStrOpt(args, "--label", "live_repro");
        String mode = parseStrOpt(args, "--mode", "SCRUBBED_CI");
        String hiZMode = parseStrOpt(args, "--hiz-mode", "SINGLE_FRAME_HIZ0");
        int maxSec = parseIntOpt(args, "--max-sections", 16);
        String outPath = parseStrOpt(args, "--output", "");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"label\":").append(quote(label))
                .append(",\"mode\":").append(quote(mode))
                .append(",\"hiZMode\":").append(quote(hiZMode))
                .append(",\"maxSections\":").append(maxSec);
        if (!outPath.isEmpty()) {
            sb.append(",\"outputPath\":").append(quote(outPath));
        }
        sb.append('}');
        return postAndCheck(http, port, "/api/capture/repro", sb.toString(), 65, out, err);
    }

    private static int postAndCheck(
            HttpClient http, int port, String path, String body, int timeoutSec, PrintStream out, PrintStream err)
            throws Exception {
        HttpResponse<String> res = post(http, port, path, body, timeoutSec);
        String resp = res.body() == null ? "" : res.body();
        out.println(resp);
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            err.println("HTTP " + res.statusCode() + " from " + path);
            return 1;
        }
        if (hasNewVvlErrors(resp)) {
            err.println("[VVL_ERROR] New Vulkan validation errors detected in response from " + path);
            return 3;
        }
        if (resp.contains("\"ok\":false")) {
            err.println("Automation command reported ok=false for " + path);
            return 1;
        }
        return 0;
    }

    private static boolean hasNewVvlErrors(String json) {
        Matcher m = Pattern.compile("\"newVvlErrors\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL).matcher(json);
        return m.find() && !m.group(1).trim().isEmpty();
    }

    private static HttpResponse<String> get(HttpClient http, int port, String path, int timeoutSec) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(timeoutSec))
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> post(
            HttpClient http, int port, String path, String body, int timeoutSec) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private record InstanceInfo(int port, long pid, long javaBuildStamp) {
    }

    private static InstanceInfo readInstanceInfo(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            int port = extractInt(json, "port", -1);
            long pid = extractLong(json, "pid", -1L);
            long stamp = Math.max(
                    extractLong(json, "javaBuildStamp", 0L),
                    extractLong(json, "startedAtEpochMs", 0L));
            if (pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return new InstanceInfo(port, pid, stamp);
            }
            if (pid <= 0 && port > 0) {
                return new InstanceInfo(port, pid, stamp);
            }
        } catch (IOException ignored) {
            return null;
        }
        return null;
    }

    private static void checkStaleJavaRuntime(Path repoRoot, long javaBuildStamp, PrintStream err) {
        long newest = 0L;
        Path newestFile = null;
        for (String mod : JAVA_SOURCE_MODULES) {
            Path srcDir = repoRoot.resolve(mod).resolve("src");
            if (!Files.isDirectory(srcDir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(srcDir)) {
                List<Path> javas = walk.filter(p -> p.getFileName().toString().endsWith(".java")).toList();
                for (Path p : javas) {
                    long m = Files.getLastModifiedTime(p).toMillis();
                    if (m > newest) {
                        newest = m;
                        newestFile = p;
                    }
                }
            } catch (IOException ignored) {
                // Best-effort source staleness check
            }
        }
        if (newest > javaBuildStamp && newestFile != null) {
            err.println("[STALE_JAVA_RUNTIME] Java source modified after client launch ("
                    + repoRoot.relativize(newestFile) + "). Run 'restart' to load compiled Java changes.");
        }
    }

    private static String parseStrOpt(List<String> args, String key, String def) {
        for (int i = 0; i < args.size() - 1; i++) {
            if (key.equals(args.get(i))) {
                return args.get(i + 1);
            }
        }
        return def;
    }

    private static int parseIntOpt(List<String> args, String key, int def) {
        String s = parseStrOpt(args, key, "");
        return s.isEmpty() ? def : Integer.parseInt(s);
    }

    private static List<String> positionalArgs(List<String> args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.startsWith("--")) {
                i++; // skip option value
            } else {
                out.add(a);
            }
        }
        return out;
    }

    private static int extractInt(String json, String key, int def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : def;
    }

    private static long extractLong(String json, String key, long def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : def;
    }

    private static String quote(String raw) {
        String esc = raw.replace("\\", "\\\\").replace("\"", "\\\"");
        return "\"" + esc + "\"";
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
        out.println("""
                VoxelC Closed-Loop Debug CLI (JDK 25 single-file)
                Usage: java tools/VoxelCDebugCli.java [--port P] [--instance-file FILE] <command> [options]

                Commands:
                  status                                 Print live automation & viewport status
                  wait-ready [--timeout-sec N]           Wait for world load + steady-frame convergence
                  reload                                 Hot-reload .slang shaders, await PSO swap + ISA refresh
                  goto <bookmark | x y z [yaw pitch]>    Lock pose to bookmark or coordinates (--unlock to release)
                  scenario [list | <presetId>]           List or apply multi-scenario preset (underwater/biome/dim/weather)
                  cmd <minecraft command...>             Execute server-authoritative command in singleplayer
                  testbench [build | teardown | status]  Build or teardown the 5-station deterministic render testbench
                  compare [--baseline vanilla|golden|save-golden] [--label L]
                                                         Run live Vanilla or Golden diff (2x2 + 8x crops) or save golden baseline
                  capture [--tier summary|stage_strip|raw_slice] [--view <mode|all|m1,m2>] [--label L] [--hand]
                                                         Run cold-path N+3 pass capture or export DebugView PNGs + grid
                  profile-passes [--no-hand]             Capture full World (~26) + Hand (10) per-pass GPU timings (ms)
                  xray <x> <y> [--viewport WxH]          Zero-intrusion pixel X-ray + CPU raycast + causal trace
                  trace <list|start|stop|play|step> [id] Record, replay, or single-step tick traces
                  export-repro [--label L] [--mode SCRUBBED_CI|LOCAL_EXACT] [--hiz-mode SINGLE_FRAME_HIZ0|TWO_FRAME_WARMUP]
                                                         Export compact .voxelc-repro headless replay bundle
                  rollback                               Losslessly rollback all world/player/scenario mutations
                  shutdown                               Gracefully close the automated Minecraft client
                  restart [--no-vvl]                     Shutdown, relaunch background client, and wait-ready
                  --help                                 Show this help message""");
    }
}
