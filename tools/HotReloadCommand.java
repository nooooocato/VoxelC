import java.io.IOException;
import java.io.PrintStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * JBR DCEVM class hot-reload command ({@code hot-reload}) for {@link VoxelCDebugCli}.
 *
 * <p>Compiles modified Java modules incrementally, discovers changed {@code .class} files
 * (including inner {@code $*} classes), runs a local {@code @Mixin} pre-flight check using JDK 25's
 * {@link ClassFile} API, pushes definitions to {@code POST /api/agent/hot-reload}, and returns exit
 * code {@code 3} ({@code NEEDS_RESTART}) whenever live redefinition cannot safely proceed.
 */
public final class HotReloadCommand {

    static final int EXIT_OK = 0;
    static final int EXIT_ERROR = 1;
    static final int EXIT_USAGE = 2;
    static final int EXIT_NEEDS_RESTART = 3;

    private static final String MIXIN_DESCRIPTOR = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String STAMP_REL_PATH = "build/.voxelc-hotreload.stamp";
    private static final List<String> DEFAULT_MODULES =
            List.of(
                    "voxelc-schema",
                    "voxelc-lod",
                    "voxelc-core",
                    "voxelc-adapter",
                    "voxelc-debug-core",
                    "voxelc-debug-fabric");
    private static final Set<String> KNOWN_MODULES =
            Set.of(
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

    private record ClassCandidate(String className, Path classFile) {}

    private record DiscoveryResult(List<ClassCandidate> candidates, long maxMtimeMs) {}

    private static final class CorruptClassFileException extends Exception {
        CorruptClassFileException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private record Options(
            List<String> modules,
            List<ClassCandidate> explicitClasses,
            boolean noCompile,
            Long sinceMs,
            boolean reloadShaders,
            boolean rebuildSections,
            boolean dryRun) {}

    private HotReloadCommand() {}

    static int handleHotReload(
            HttpClient http,
            int port,
            VoxelCDebugCli.InstanceInfo inst,
            Path repoRoot,
            List<String> args,
            PrintStream out,
            PrintStream err)
            throws Exception {
        Options opt = parseOptions(args);
        List<ClassCandidate> candidates;
        long nextStampMs = System.currentTimeMillis();

        if (!opt.explicitClasses().isEmpty()) {
            candidates = opt.explicitClasses();
        } else {
            long sinceMs = resolveSinceMs(opt.sinceMs(), inst, repoRoot);
            List<String> targetModules =
                    opt.modules().isEmpty() ? detectModifiedModules(repoRoot) : opt.modules();
            if (!opt.noCompile() && !targetModules.isEmpty()) {
                int compileRc = compileModules(repoRoot, targetModules, err);
                if (compileRc != 0) {
                    out.println(
                            jsonOf(
                                    "ok",
                                    false,
                                    "status",
                                    "compile_failed",
                                    "needsRestart",
                                    false,
                                    "error",
                                    "gradle compile failed with exit code " + compileRc));
                    return EXIT_ERROR;
                }
            }
            long scanStartMs = System.currentTimeMillis();
            DiscoveryResult discovered = discoverChangedClasses(repoRoot, targetModules, sinceMs);
            candidates = discovered.candidates();
            nextStampMs = Math.max(discovered.maxMtimeMs() + 1L, scanStartMs);
        }

        if (candidates.isEmpty()) {
            out.println(
                    jsonOf(
                            "ok",
                            true,
                            "status",
                            "no_changes",
                            "needsRestart",
                            false,
                            "redefinedCount",
                            0,
                            "candidates",
                            List.of()));
            return EXIT_OK;
        }

        List<String> restartReasons;
        try {
            restartReasons = detectLocalRestartBlockers(candidates);
        } catch (CorruptClassFileException ex) {
            err.println("[HOT_RELOAD] " + ex.getMessage());
            out.println(
                    jsonOf(
                            "ok",
                            false,
                            "status",
                            "invalid_classfile",
                            "needsRestart",
                            false,
                            "error",
                            ex.getMessage()));
            return EXIT_ERROR;
        }
        if (!restartReasons.isEmpty()) {
            out.println(buildLocalJson(false, "needs_restart", true, candidates, restartReasons));
            return EXIT_NEEDS_RESTART;
        }

        if (opt.dryRun()) {
            out.println(buildLocalJson(true, "dry_run", false, candidates, List.of()));
            return EXIT_OK;
        }

        String payload = buildPostPayload(candidates);
        HttpResponse<String> res =
                VoxelCDebugCli.post(http, port, "/api/agent/hot-reload", payload, 30);
        String body = res.body() == null ? "" : res.body();
        int code = res.statusCode();
        Map<String, Object> parsed = parseJsonObjectOrNull(body);
        boolean needsRestart = jsonBool(parsed, "needsRestart", false);
        boolean ok = jsonBool(parsed, "ok", code == 200 && parsed != null);

        if (code == 409 || code == 503 || needsRestart) {
            out.println(
                    body.isBlank()
                            ? jsonOf(
                                    "ok",
                                    false,
                                    "status",
                                    "needs_restart",
                                    "needsRestart",
                                    true,
                                    "httpStatus",
                                    code)
                            : body);
            return EXIT_NEEDS_RESTART;
        }
        if (code != 200 || !ok) {
            out.println(
                    body.isBlank()
                            ? jsonOf("ok", false, "status", "http_error", "httpStatus", code)
                            : body);
            return EXIT_ERROR;
        }

        if (opt.sinceMs() == null && opt.explicitClasses().isEmpty()) {
            writeHotReloadStamp(repoRoot, nextStampMs);
        }

        if (opt.reloadShaders()) {
            HttpResponse<String> shRes =
                    VoxelCDebugCli.post(http, port, "/api/automation/reload", "{}", 50);
            String shBody = shRes.body() == null ? "" : shRes.body();
            Map<String, Object> shParsed = parseJsonObjectOrNull(shBody);
            if (shRes.statusCode() != 200 || !jsonBool(shParsed, "ok", shParsed != null)) {
                err.println(
                        "[HOT_RELOAD] Shader reload failed (HTTP "
                                + shRes.statusCode()
                                + "): "
                                + shBody);
                out.println(
                        shBody.isBlank()
                                ? jsonOf("ok", false, "error", "shader_reload_failed")
                                : shBody);
                return EXIT_ERROR;
            }
        }
        if (opt.rebuildSections()) {
            HttpResponse<String> rbRes =
                    VoxelCDebugCli.post(
                            http, port, "/api/actions", "{\"action\":\"rebuildSections\"}", 30);
            String rbBody = rbRes.body() == null ? "" : rbRes.body();
            Map<String, Object> rbParsed = parseJsonObjectOrNull(rbBody);
            if (rbRes.statusCode() != 200 || !jsonBool(rbParsed, "ok", rbParsed != null)) {
                err.println(
                        "[HOT_RELOAD] Rebuild sections failed (HTTP "
                                + rbRes.statusCode()
                                + "): "
                                + rbBody);
                out.println(
                        rbBody.isBlank()
                                ? jsonOf("ok", false, "error", "rebuild_sections_failed")
                                : rbBody);
                return EXIT_ERROR;
            }
        }

        out.println(body);
        return EXIT_OK;
    }

    private static Options parseOptions(List<String> args) {
        Set<String> modules = new LinkedHashSet<>();
        List<ClassCandidate> explicitClasses = new ArrayList<>();
        Set<String> seenExplicitNames = new HashSet<>();
        boolean noCompile = false;
        Long sinceMs = null;
        boolean reloadShaders = false;
        boolean rebuildSections = false;
        boolean dryRun = false;

        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--modules" -> {
                    String val = requireValue(args, ++i, "--modules");
                    int added = 0;
                    for (String tok : val.split(",")) {
                        String m = tok.trim();
                        if (m.isEmpty()) {
                            continue;
                        }
                        if (!KNOWN_MODULES.contains(m)) {
                            throw new IllegalArgumentException(
                                    "Unknown module for --modules: " + m);
                        }
                        modules.add(m);
                        added++;
                    }
                    if (added == 0) {
                        throw new IllegalArgumentException(
                                "--modules requires at least one module name");
                    }
                }
                case "--class" -> {
                    String spec = requireValue(args, ++i, "--class");
                    int eq = spec.indexOf('=');
                    if (eq <= 0 || eq == spec.length() - 1) {
                        throw new IllegalArgumentException(
                                "--class requires <fqcn>=<path> (got " + spec + ")");
                    }
                    String fqcn = spec.substring(0, eq).trim();
                    String pathStr = spec.substring(eq + 1).trim();
                    if (fqcn.isEmpty() || pathStr.isEmpty()) {
                        throw new IllegalArgumentException(
                                "--class requires non-empty <fqcn>=<path>");
                    }
                    if (!seenExplicitNames.add(fqcn)) {
                        throw new IllegalArgumentException("Duplicate --class entry: " + fqcn);
                    }
                    Path path = Path.of(pathStr).toAbsolutePath().normalize();
                    Path fileName = path.getFileName();
                    if (fileName == null || !fileName.toString().endsWith(".class")) {
                        throw new IllegalArgumentException(
                                "--class file must end with .class: " + path);
                    }
                    if (!Files.isRegularFile(path)) {
                        throw new IllegalArgumentException("--class file does not exist: " + path);
                    }
                    explicitClasses.add(new ClassCandidate(fqcn, path));
                }
                case "--since-ms" -> {
                    String val = requireValue(args, ++i, "--since-ms");
                    try {
                        long parsed = Long.parseLong(val.trim());
                        if (parsed < 0L) {
                            throw new IllegalArgumentException(
                                    "--since-ms must be >= 0 (got " + val + ")");
                        }
                        sinceMs = parsed;
                    } catch (NumberFormatException ex) {
                        throw new IllegalArgumentException(
                                "Invalid --since-ms integer: " + val, ex);
                    }
                }
                case "--no-compile" -> noCompile = true;
                case "--reload-shaders" -> reloadShaders = true;
                case "--rebuild-sections" -> rebuildSections = true;
                case "--dry-run" -> dryRun = true;
                default ->
                        throw new IllegalArgumentException("Unknown option for hot-reload: " + a);
            }
        }
        return new Options(
                List.copyOf(modules),
                List.copyOf(explicitClasses),
                noCompile,
                sinceMs,
                reloadShaders,
                rebuildSections,
                dryRun);
    }

    private static String requireValue(List<String> args, int idx, String flag) {
        if (idx >= args.size()) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        String val = args.get(idx);
        if (val.isBlank() || val.startsWith("--")) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return val;
    }

    private static long resolveSinceMs(
            Long explicitSinceMs, VoxelCDebugCli.InstanceInfo inst, Path repoRoot) {
        if (explicitSinceMs != null) {
            return explicitSinceMs;
        }
        Path stampFile = repoRoot.resolve(STAMP_REL_PATH);
        if (Files.isRegularFile(stampFile)) {
            try {
                long parsed =
                        Long.parseLong(Files.readString(stampFile, StandardCharsets.UTF_8).trim());
                if (parsed > 0L) {
                    return parsed;
                }
            } catch (IOException | NumberFormatException _) {
                // Fall through to build stamp
            }
        }
        if (inst != null && inst.javaBuildStamp() > 0L) {
            return inst.javaBuildStamp();
        }
        return 0L;
    }

    private static List<String> detectModifiedModules(Path repoRoot) {
        Set<String> found = new LinkedHashSet<>();
        try {
            ProcessBuilder pb =
                    new ProcessBuilder("git", "--no-optional-locks", "status", "--porcelain");
            pb.directory(repoRoot.toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output =
                    new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (proc.waitFor(10, TimeUnit.SECONDS) && proc.exitValue() == 0) {
                for (String line : output.split("\\R")) {
                    if (line.length() < 4) {
                        continue;
                    }
                    String rel = line.substring(3).trim();
                    int arrow = rel.indexOf(" -> ");
                    if (arrow >= 0) {
                        rel = rel.substring(arrow + 4).trim();
                    }
                    if (!rel.endsWith(".java")) {
                        continue;
                    }
                    int slash = rel.indexOf('/');
                    if (slash > 0) {
                        String mod = rel.substring(0, slash);
                        if (KNOWN_MODULES.contains(mod)
                                && (rel.contains("/src/main/") || rel.contains("/src/client/"))) {
                            found.add(mod);
                        }
                    }
                }
            }
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        return found.isEmpty() ? DEFAULT_MODULES : List.copyOf(found);
    }

    private static int compileModules(Path repoRoot, List<String> modules, PrintStream err)
            throws IOException, InterruptedException {
        boolean isWindows =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path wrapper = repoRoot.resolve(isWindows ? "gradlew.bat" : "gradlew");
        List<String> cmd = new ArrayList<>();
        if (isWindows) {
            cmd.add("cmd.exe");
            cmd.add("/c");
            cmd.add(wrapper.toAbsolutePath().toString());
        } else {
            cmd.add(wrapper.toAbsolutePath().toString());
        }
        boolean hasTask = false;
        for (String mod : modules) {
            if (Files.isDirectory(repoRoot.resolve(mod).resolve("src/main"))) {
                cmd.add(":" + mod + ":compileJava");
                hasTask = true;
            }
            if (Files.isDirectory(repoRoot.resolve(mod).resolve("src/client"))) {
                cmd.add(":" + mod + ":compileClientJava");
                hasTask = true;
            }
        }
        if (!hasTask) {
            return 0;
        }
        cmd.add("--max-workers=2");
        cmd.add("--console=plain");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(repoRoot.toFile());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = proc.waitFor(120, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            err.println("[HOT_RELOAD] Gradle compile timed out after 120s");
            return 1;
        }
        if (proc.exitValue() != 0) {
            err.println("[HOT_RELOAD] Gradle compile failed:\n" + output);
        }
        return proc.exitValue();
    }

    private static DiscoveryResult discoverChangedClasses(
            Path repoRoot, List<String> modules, long sinceMs) throws IOException {
        Map<String, ClassCandidate> found = new LinkedHashMap<>();
        long maxMtimeMs = 0L;
        for (String mod : modules) {
            for (String sub : List.of("build/classes/java/main", "build/classes/java/client")) {
                Path classRoot = repoRoot.resolve(mod).resolve(sub);
                if (!Files.isDirectory(classRoot)) {
                    continue;
                }
                try (Stream<Path> walk = Files.walk(classRoot)) {
                    List<Path> files =
                            walk.filter(Files::isRegularFile)
                                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                                    .sorted(Comparator.comparing(Path::toString))
                                    .toList();
                    for (Path file : files) {
                        long mtime = Files.getLastModifiedTime(file).toMillis();
                        if (mtime >= sinceMs) {
                            String rel = classRoot.relativize(file).toString().replace('\\', '/');
                            String fqcn =
                                    rel.substring(0, rel.length() - ".class".length())
                                            .replace('/', '.');
                            if (!"module-info".equals(fqcn)
                                    && !"package-info".equals(fqcn)
                                    && !fqcn.endsWith(".package-info")) {
                                found.put(
                                        fqcn,
                                        new ClassCandidate(
                                                fqcn, file.toAbsolutePath().normalize()));
                                if (mtime > maxMtimeMs) {
                                    maxMtimeMs = mtime;
                                }
                            }
                        }
                    }
                }
            }
        }
        return new DiscoveryResult(List.copyOf(found.values()), maxMtimeMs);
    }

    private static List<String> detectLocalRestartBlockers(List<ClassCandidate> candidates)
            throws IOException, CorruptClassFileException {
        List<String> reasons = new ArrayList<>();
        for (ClassCandidate c : candidates) {
            if (c.className().contains(".mixin.") || c.className().startsWith("mixin.")) {
                reasons.add("mixin_class:" + c.className());
                continue;
            }
            byte[] bytes = Files.readAllBytes(c.classFile());
            if (hasMixinAnnotation(bytes, c)) {
                reasons.add("mixin_class:" + c.className());
            }
        }
        return reasons;
    }

    private static boolean hasMixinAnnotation(byte[] bytes, ClassCandidate candidate)
            throws CorruptClassFileException {
        if (bytes.length < 4
                || (bytes[0] & 0xFF) != 0xCA
                || (bytes[1] & 0xFF) != 0xFE
                || (bytes[2] & 0xFF) != 0xBA
                || (bytes[3] & 0xFF) != 0xBE) {
            throw new CorruptClassFileException(
                    "Invalid classfile magic header for "
                            + candidate.className()
                            + " ("
                            + candidate.classFile()
                            + ")",
                    null);
        }
        ClassModel model;
        try {
            model = ClassFile.of().parse(bytes);
        } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
            throw new CorruptClassFileException(
                    "Corrupt .class file for "
                            + candidate.className()
                            + " ("
                            + candidate.classFile()
                            + "): "
                            + ex.getMessage(),
                    ex);
        }
        RuntimeInvisibleAnnotationsAttribute inv =
                model.findAttribute(Attributes.runtimeInvisibleAnnotations()).orElse(null);
        if (inv != null && containsMixin(inv.annotations())) {
            return true;
        }
        RuntimeVisibleAnnotationsAttribute vis =
                model.findAttribute(Attributes.runtimeVisibleAnnotations()).orElse(null);
        return vis != null && containsMixin(vis.annotations());
    }

    private static boolean containsMixin(List<Annotation> annotations) {
        for (Annotation ann : annotations) {
            if (MIXIN_DESCRIPTOR.equals(ann.className().stringValue())) {
                return true;
            }
        }
        return false;
    }

    private static String buildPostPayload(List<ClassCandidate> candidates) {
        StringBuilder sb = new StringBuilder(128 * candidates.size());
        sb.append("{\"classes\":[");
        for (int i = 0; i < candidates.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ClassCandidate c = candidates.get(i);
            sb.append("{\"className\":")
                    .append(VoxelCDebugCli.quote(c.className()))
                    .append(",\"classFile\":")
                    .append(VoxelCDebugCli.quote(c.classFile().toString()))
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String jsonOf(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return CliSupport.MiniJson.stringify(out);
    }

    private static String buildLocalJson(
            boolean ok,
            String status,
            boolean needsRestart,
            List<ClassCandidate> candidates,
            List<String> restartReasons) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":")
                .append(ok)
                .append(",\"status\":")
                .append(VoxelCDebugCli.quote(status))
                .append(",\"needsRestart\":")
                .append(needsRestart)
                .append(",\"candidateCount\":")
                .append(candidates.size())
                .append(",\"candidates\":[");
        for (int i = 0; i < candidates.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(VoxelCDebugCli.quote(candidates.get(i).className()));
        }
        sb.append("],\"restartReasons\":[");
        for (int i = 0; i < restartReasons.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(VoxelCDebugCli.quote(restartReasons.get(i)));
        }
        sb.append("]}");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObjectOrNull(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            Object parsed = CliSupport.MiniJson.parse(body);
            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static boolean jsonBool(Map<String, Object> map, String key, boolean defaultVal) {
        if (map == null) {
            return defaultVal;
        }
        Object v = map.get(key);
        return v instanceof Boolean b ? b : defaultVal;
    }

    private static void writeHotReloadStamp(Path repoRoot, long stampMs) {
        Path stamp = repoRoot.resolve(STAMP_REL_PATH);
        try {
            Files.createDirectories(stamp.getParent());
            Files.writeString(stamp, String.valueOf(stampMs), StandardCharsets.UTF_8);
        } catch (IOException _) {
            // Best-effort stamp update
        }
    }
}
