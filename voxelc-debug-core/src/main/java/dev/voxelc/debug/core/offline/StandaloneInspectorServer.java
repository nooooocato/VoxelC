package dev.voxelc.debug.core.offline;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure-Java standalone HTTP Web Inspector server ({@code FR-5}) serving the identical Web Inspector
 * frontend bundle alongside {@code /api/offline/*} routes without any Minecraft or Vulkan runtime.
 */
public final class StandaloneInspectorServer implements AutoCloseable {

    /** Default loopback host. */
    public static final String BIND_HOST = "127.0.0.1";

    /** Default standalone inspector HTTP port. */
    public static final int DEFAULT_PORT = 26_310;

    private static final int MAX_BODY_BYTES = 262_144;
    private static final Map<String, String> STATIC_ASSETS =
            Map.of(
                    "/", "index.html;text/html; charset=utf-8",
                    "/index.html", "index.html;text/html; charset=utf-8",
                    "/styles.css", "styles.css;text/css; charset=utf-8",
                    "/app.js", "app.js;text/javascript; charset=utf-8",
                    "/charts.js", "charts.js;text/javascript; charset=utf-8",
                    "/gpu_profiler.js", "gpu_profiler.js;text/javascript; charset=utf-8",
                    "/debug_harness.js", "debug_harness.js;text/javascript; charset=utf-8",
                    "/lod_workbench.js", "lod_workbench.js;text/javascript; charset=utf-8");

    private final int requestedPort;
    private final Path defaultCacheDir;
    private final Path assetsDir;
    private HttpServer server;
    private ExecutorService executor;
    private volatile int boundPort = -1;

    public StandaloneInspectorServer(int requestedPort, Path defaultCacheDir, Path assetsDir) {
        this.requestedPort = requestedPort;
        this.defaultCacheDir =
                defaultCacheDir != null ? defaultCacheDir.toAbsolutePath().normalize() : null;
        this.assetsDir =
                Objects.requireNonNull(assetsDir, "assetsDir").toAbsolutePath().normalize();
    }

    /** Resolves the Web Inspector frontend directory relative to the repo workspace root. */
    public static Path resolveDefaultAssetDir() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 8 && cur != null; i++, cur = cur.getParent()) {
            Path candidate = cur.resolve("voxelc-agent/src/main/resources/assets/voxelc/inspector");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return Path.of("voxelc-agent/src/main/resources/assets/voxelc/inspector")
                .toAbsolutePath()
                .normalize();
    }

    /** Starts the standalone loopback HTTP server. */
    public void start() throws IOException {
        if (server != null) {
            return;
        }
        server = HttpServer.create(new InetSocketAddress(BIND_HOST, requestedPort), 0);
        boundPort = server.getAddress().getPort();
        server.createContext("/", this::handleRequest);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.start();
    }

    /**
     * @return actual bound loopback TCP port, or {@code -1} if stopped.
     */
    public int boundPort() {
        return boundPort;
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        boundPort = -1;
    }

    /**
     * CLI entry point for {@code java tools/VoxelCDebugCli.java inspector-server [--port P]
     * [--cache-dir DIR]}.
     */
    public static void main(String[] args) throws Exception {
        int port = DEFAULT_PORT;
        Path cacheDir = null;
        Path assetsDir = resolveDefaultAssetDir();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(requireArg(args, ++i, "--port"));
                case "--cache-dir" -> cacheDir = Path.of(requireArg(args, ++i, "--cache-dir"));
                case "--assets-dir" -> assetsDir = Path.of(requireArg(args, ++i, "--assets-dir"));
                case "--help", "-h" -> {
                    System.out.println(
                            "Usage: inspector-server [--port 26310] [--cache-dir PATH] [--assets-dir PATH]");
                    return;
                }
                default -> {
                    if (cacheDir == null && !args[i].startsWith("--")) {
                        cacheDir = Path.of(args[i]);
                    }
                }
            }
        }
        if (cacheDir == null) {
            Path fallback =
                    Path.of("voxelc-adapter/run/cache/voxelc/lod").toAbsolutePath().normalize();
            cacheDir =
                    Files.isDirectory(fallback)
                            ? fallback
                            : Path.of("").toAbsolutePath().normalize();
        }
        try (StandaloneInspectorServer srv =
                new StandaloneInspectorServer(port, cacheDir, assetsDir)) {
            srv.start();
            System.out.printf(
                    Locale.ROOT,
                    "VoxelC Standalone Offline LOD Workbench listening on http://%s:%d/ (cacheDir=%s)%n",
                    BIND_HOST,
                    srv.boundPort(),
                    cacheDir);
            System.out.flush();
            Thread.currentThread().join();
        }
    }

    private void handleRequest(HttpExchange ex) throws IOException {
        try {
            if (!isAllowedHostAndOrigin(ex)) {
                sendJson(
                        ex,
                        403,
                        "{\"error\":\"forbidden\",\"message\":\"Invalid Host or Origin header\"}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            String assetSpec = STATIC_ASSETS.get(path);
            if (assetSpec != null) {
                int semi = assetSpec.indexOf(';');
                serveAsset(ex, method, assetSpec.substring(0, semi), assetSpec.substring(semi + 1));
                return;
            }
            if ("/api/automation/status".equals(path)) {
                JsonObject s = new JsonObject();
                s.addProperty("available", false);
                s.addProperty("ready", false);
                s.addProperty("standaloneOffline", true);
                if (defaultCacheDir != null) {
                    s.addProperty("defaultCacheDir", defaultCacheDir.toString());
                }
                sendJson(ex, 200, s.toString());
                return;
            }
            if ("/api/metrics".equals(path) || "/api/config".equals(path)) {
                sendJson(ex, 200, "{\"ok\":true,\"standaloneOffline\":true,\"history\":[]}");
                return;
            }
            if (path.startsWith("/api/offline/")) {
                String op = path.substring("/api/offline/".length());
                JsonObject req = readQueryOrBodyJson(ex, method);
                if (req == null) {
                    return;
                }
                sendJson(
                        ex,
                        200,
                        VclodOfflineHttpRouter.handleOfflineRequest(op, req, defaultCacheDir));
                return;
            }
            sendJson(
                    ex,
                    404,
                    errorJson("not_found", "Unavailable in standalone offline mode: " + path));
        } finally {
            ex.close();
        }
    }

    private void serveAsset(HttpExchange ex, String method, String fileName, String contentType)
            throws IOException {
        if (!"GET".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Use GET"));
            return;
        }
        Path p = assetsDir.resolve(fileName);
        if (!Files.isRegularFile(p)) {
            sendJson(ex, 404, errorJson("asset_not_found", "Missing asset: " + fileName));
            return;
        }
        byte[] bytes = Files.readAllBytes(p);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private JsonObject readQueryOrBodyJson(HttpExchange ex, String method) throws IOException {
        if ("GET".equals(method)) {
            JsonObject obj = new JsonObject();
            String rawQuery = ex.getRequestURI() != null ? ex.getRequestURI().getRawQuery() : null;
            if (rawQuery != null && !rawQuery.isBlank()) {
                for (String pair : rawQuery.split("&")) {
                    int eq = pair.indexOf('=');
                    String k =
                            URLDecoder.decode(
                                    eq >= 0 ? pair.substring(0, eq) : pair, StandardCharsets.UTF_8);
                    String v =
                            URLDecoder.decode(
                                    eq >= 0 ? pair.substring(eq + 1) : "", StandardCharsets.UTF_8);
                    if (!k.isEmpty()) {
                        obj.addProperty(k, v);
                    }
                }
            }
            return obj;
        }
        if ("POST".equals(method)) {
            try (InputStream in = ex.getRequestBody()) {
                byte[] raw = in.readNBytes(MAX_BODY_BYTES + 1);
                if (raw.length > MAX_BODY_BYTES) {
                    sendJson(ex, 413, "{\"error\":\"payload_too_large\"}");
                    return null;
                }
                String body = new String(raw, StandardCharsets.UTF_8).trim();
                if (body.isEmpty()) {
                    return new JsonObject();
                }
                try {
                    JsonElement el = JsonParser.parseString(body);
                    if (!el.isJsonObject()) {
                        sendJson(
                                ex,
                                400,
                                errorJson("invalid_json", "Request body must be a JSON object"));
                        return null;
                    }
                    return el.getAsJsonObject();
                } catch (JsonParseException | IllegalStateException parseEx) {
                    sendJson(
                            ex,
                            400,
                            errorJson(
                                    "invalid_json",
                                    "Malformed JSON body: " + parseEx.getMessage()));
                    return null;
                }
            }
        }
        sendJson(ex, 405, errorJson("method_not_allowed", "Use GET or POST"));
        return null;
    }

    private static String errorJson(String code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("ok", false);
        err.addProperty("error", code);
        err.addProperty("message", message != null ? message : code);
        return err.toString();
    }

    private boolean isAllowedHostAndOrigin(HttpExchange ex) {
        String host = ex.getRequestHeaders().getFirst("Host");
        if (host == null) {
            return false;
        }
        String lowerHost = host.trim().toLowerCase(Locale.ROOT);
        String expectedIp = "127.0.0.1:" + boundPort;
        String expectedLocal = "localhost:" + boundPort;
        if (!lowerHost.equals(expectedIp) && !lowerHost.equals(expectedLocal)) {
            return false;
        }
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null) {
            String lowerOrigin = origin.trim().toLowerCase(Locale.ROOT);
            return lowerOrigin.equals("http://" + expectedIp)
                    || lowerOrigin.equals("http://" + expectedLocal);
        }
        return true;
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = Objects.requireNonNullElse(json, "{}").getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }
}
