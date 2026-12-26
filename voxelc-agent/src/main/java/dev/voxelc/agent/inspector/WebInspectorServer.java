package dev.voxelc.agent.inspector;

import static dev.voxelc.agent.inspector.automation.AutomationHttpRouter.sendJson;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.voxelc.agent.inspector.automation.AutomationHttpRouter;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Embedded HTTP Web Inspector bound to {@code 127.0.0.1:26300} (with ephemeral port fallback on
 * {@link BindException}) enforcing strict {@code Host}/{@code Origin} security and HTTP error
 * contracts per Spec Section 3.6.
 */
public final class WebInspectorServer implements AutoCloseable {

    /** Default loopback host. */
    public static final String BIND_HOST = "127.0.0.1";

    /** Default Web Inspector port. */
    public static final int DEFAULT_PORT = 26_300;

    /** Maximum allowed POST body size in bytes (4 KiB). */
    public static final int MAX_BODY_BYTES = 4_096;

    /** Default timeout for client-thread mutations/actions (10 seconds). */
    public static final Duration DEFAULT_CLIENT_TIMEOUT = Duration.ofSeconds(10);

    private static final String ASSET_PREFIX = "/assets/voxelc/inspector/";

    /**
     * Snapshot supplied to {@code GET /api/metrics}.
     *
     * @param latest latest frame telemetry record (may be {@code null})
     * @param history rolling frame history
     * @param hardware hardware snapshot
     */
    public record MetricsSnapshot(
            FrameTelemetryRecord latest,
            List<FrameTelemetryRecord> history,
            HardwareSnapshot hardware) {}

    private final int requestedPort;
    private final ControlHostBridge controlHost;
    private final Supplier<MetricsSnapshot> metricsSupplier;
    private final Executor clientThreadExecutor;
    private final Duration clientTimeout;
    private final ShaderIsaStore shaderIsaStore;
    private final ClassHotReloader hotReloader;
    private HttpServer server;
    private ExecutorService requestExecutor;
    private volatile int boundPort = -1;

    /**
     * Creates a Web Inspector server using the default port {@code 26300} and 10-second client
     * timeout.
     *
     * @param controlHost runtime control bridge
     * @param metricsSupplier metrics snapshot supplier
     * @param clientThreadExecutor executor marshalling mutations to the client thread
     */
    public WebInspectorServer(
            ControlHostBridge controlHost,
            Supplier<MetricsSnapshot> metricsSupplier,
            Executor clientThreadExecutor) {
        this(
                DEFAULT_PORT,
                controlHost,
                metricsSupplier,
                clientThreadExecutor,
                DEFAULT_CLIENT_TIMEOUT);
    }

    /**
     * Creates a Web Inspector server with explicit port and client-thread timeout (useful for
     * tests).
     *
     * @param requestedPort port to bind ({@code 0} for ephemeral)
     * @param controlHost runtime control bridge
     * @param metricsSupplier metrics snapshot supplier
     * @param clientThreadExecutor executor marshalling mutations to the client thread
     * @param clientTimeout timeout for client-thread tasks
     */
    public WebInspectorServer(
            int requestedPort,
            ControlHostBridge controlHost,
            Supplier<MetricsSnapshot> metricsSupplier,
            Executor clientThreadExecutor,
            Duration clientTimeout) {
        this(
                requestedPort,
                controlHost,
                metricsSupplier,
                clientThreadExecutor,
                clientTimeout,
                new ShaderIsaStore());
    }

    /**
     * Creates a Web Inspector server with explicit port, client-thread timeout, and shader ISA
     * store.
     *
     * @param requestedPort port to bind ({@code 0} for ephemeral)
     * @param controlHost runtime control bridge
     * @param metricsSupplier metrics snapshot supplier
     * @param clientThreadExecutor executor marshalling mutations to the client thread
     * @param clientTimeout timeout for client-thread tasks
     * @param shaderIsaStore store for captured pipeline executable ISA/statistics reports
     */
    public WebInspectorServer(
            int requestedPort,
            ControlHostBridge controlHost,
            Supplier<MetricsSnapshot> metricsSupplier,
            Executor clientThreadExecutor,
            Duration clientTimeout,
            ShaderIsaStore shaderIsaStore) {
        this(
                requestedPort,
                controlHost,
                metricsSupplier,
                clientThreadExecutor,
                clientTimeout,
                shaderIsaStore,
                null);
    }

    /**
     * Creates a Web Inspector server with explicit shader ISA store and runtime {@link
     * ClassHotReloader}.
     */
    public WebInspectorServer(
            int requestedPort,
            ControlHostBridge controlHost,
            Supplier<MetricsSnapshot> metricsSupplier,
            Executor clientThreadExecutor,
            Duration clientTimeout,
            ShaderIsaStore shaderIsaStore,
            ClassHotReloader hotReloader) {
        this.requestedPort = requestedPort;
        this.controlHost = Objects.requireNonNull(controlHost, "controlHost");
        this.metricsSupplier = Objects.requireNonNull(metricsSupplier, "metricsSupplier");
        this.clientThreadExecutor =
                clientThreadExecutor != null ? clientThreadExecutor : Runnable::run;
        this.clientTimeout = Objects.requireNonNull(clientTimeout, "clientTimeout");
        this.shaderIsaStore = shaderIsaStore != null ? shaderIsaStore : new ShaderIsaStore();
        this.hotReloader = hotReloader;
    }

    /**
     * Starts the HTTP server on {@code 127.0.0.1:<requestedPort>}, falling back to ephemeral port
     * {@code 0} if {@link BindException} occurs.
     *
     * @throws IOException if binding fails even on an ephemeral port
     */
    public void start() throws IOException {
        if (server != null) {
            return;
        }
        try {
            server = HttpServer.create(new InetSocketAddress(BIND_HOST, requestedPort), 0);
        } catch (BindException _) {
            server = HttpServer.create(new InetSocketAddress(BIND_HOST, 0), 0);
        }
        boundPort = server.getAddress().getPort();
        server.createContext("/", this::handleRequest);
        requestExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(requestExecutor);
        server.start();
        DiagnosticsSpi.publishInspectorPort(boundPort);
    }

    /**
     * @return actual bound loopback port, or {@code -1} if not started.
     */
    public int boundPort() {
        return boundPort;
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
            switch (path) {
                case "/", "/index.html" ->
                        serveAsset(ex, method, "index.html", "text/html; charset=utf-8");
                case "/styles.css" ->
                        serveAsset(ex, method, "styles.css", "text/css; charset=utf-8");
                case "/app.js" ->
                        serveAsset(ex, method, "app.js", "text/javascript; charset=utf-8");
                case "/charts.js" ->
                        serveAsset(ex, method, "charts.js", "text/javascript; charset=utf-8");
                case "/gpu_profiler.js" ->
                        serveAsset(ex, method, "gpu_profiler.js", "text/javascript; charset=utf-8");
                case "/debug_harness.js" ->
                        serveAsset(
                                ex, method, "debug_harness.js", "text/javascript; charset=utf-8");
                case "/lod_workbench.js" ->
                        serveAsset(
                                ex, method, "lod_workbench.js", "text/javascript; charset=utf-8");
                case "/api/metrics" -> handleMetrics(ex, method);
                case "/api/config" -> handleConfig(ex, method);
                case "/api/actions" -> handleActions(ex, method);
                case "/api/inspect/crosshair" -> handleCrosshairInspect(ex, method);
                case "/api/shader-isa" -> handleShaderIsa(ex, method);
                case "/api/gpu-profile" -> handleGpuProfile(ex, method);
                case "/api/agent/hot-reload" ->
                        HotReloadHttpHandler.handle(ex, method, hotReloader);
                default -> {
                    if (!AutomationHttpRouter.tryHandle(ex, path, method)) {
                        sendJson(
                                ex, 404, "{\"error\":\"not_found\",\"message\":\"Unknown route\"}");
                    }
                }
            }
        } catch (RuntimeConfigSchema.ValidationException ve) {
            sendErrorIfUncommitted(ex, 400, "bad_request", ve.getMessage());
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            if (cause instanceof IllegalArgumentException) {
                sendErrorIfUncommitted(ex, 400, "bad_request", cause.getMessage());
            } else {
                sendErrorIfUncommitted(ex, 500, "internal_error", cause.getMessage());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            sendErrorIfUncommitted(ex, 503, "service_unavailable", ie.getMessage());
        } catch (TimeoutException | RejectedExecutionException te) {
            sendErrorIfUncommitted(ex, 503, "service_unavailable", te.getMessage());
        } catch (Throwable t) {
            sendErrorIfUncommitted(ex, 500, "internal_error", t.getMessage());
        } finally {
            ex.close();
        }
    }

    private static void sendErrorIfUncommitted(
            HttpExchange ex, int status, String code, String message) throws IOException {
        if (ex.getResponseCode() == -1) {
            sendJson(ex, status, errorJson(code, message));
        }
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
            if (!lowerOrigin.equals("http://" + expectedIp)
                    && !lowerOrigin.equals("http://" + expectedLocal)) {
                return false;
            }
        }
        return true;
    }

    private void serveAsset(HttpExchange ex, String method, String name, String contentType)
            throws IOException {
        if (!"GET".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected GET"));
            return;
        }
        try (InputStream in = WebInspectorServer.class.getResourceAsStream(ASSET_PREFIX + name)) {
            if (in == null) {
                sendJson(ex, 404, errorJson("not_found", "Missing asset " + name));
                return;
            }
            byte[] bytes = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private void handleMetrics(HttpExchange ex, String method) throws IOException {
        if (!"GET".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected GET"));
            return;
        }
        MetricsSnapshot snap = metricsSupplier.get();
        String json =
                MetricsJsonSerializer.serializeMetricsPayload(
                        snap == null ? null : snap.latest(),
                        snap == null ? List.of() : snap.history(),
                        snap == null ? HardwareSnapshot.UNKNOWN : snap.hardware());
        sendJson(ex, 200, json);
    }

    private void handleConfig(HttpExchange ex, String method)
            throws IOException, TimeoutException, ExecutionException, InterruptedException {
        if ("GET".equals(method)) {
            sendJson(ex, 200, RuntimeConfigSchema.serializeConfigResponse(controlHost));
            return;
        }
        if (!"POST".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected GET or POST"));
            return;
        }
        String body = readJsonBody(ex);
        if (body == null) {
            return;
        }
        ConfigTable patch = RuntimeConfigSchema.validateConfigPatch(body);
        String responseJson =
                runOnClientThread(() -> {
                    controlHost.applyConfigRawPatch(patch.snapshotRawBits(), patch.presentMask());
                    return RuntimeConfigSchema.serializeConfigResponse(controlHost);
                });
        sendJson(ex, 200, responseJson);
    }

    private void handleActions(HttpExchange ex, String method)
            throws IOException, TimeoutException, ExecutionException, InterruptedException {
        if (!"POST".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected POST"));
            return;
        }
        String body = readJsonBody(ex);
        if (body == null) {
            return;
        }
        String action = RuntimeConfigSchema.validateActionRequest(body);
        boolean ok =
                runOnClientThread(() ->
                        switch (action) {
                            case "reloadShaders" -> controlHost.reloadShaders();
                            case "rebuildSections" -> controlHost.rebuildSections();
                            case "resetDefaults" -> controlHost.resetDefaults();
                            default -> false;
                        });
        String msg = ok ? "ok" : "action_rejected";
        String json =
                "{\"action\":\"" + action + "\",\"ok\":" + ok + ",\"message\":\"" + msg + "\"}";
        sendJson(ex, ok ? 200 : 409, json);
    }

    private void handleCrosshairInspect(HttpExchange ex, String method)
            throws IOException, TimeoutException, ExecutionException, InterruptedException {
        if (!"GET".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected GET"));
            return;
        }
        String report =
                runOnClientThread(() -> {
                    String r = controlHost.inspectCrosshair();
                    return r != null ? r : "";
                });
        sendJson(ex, 200, "{\"report\":\"" + MetricsJsonSerializer.escapeJson(report) + "\"}");
    }

    private String readJsonBody(HttpExchange ex) throws IOException {
        String ct = ex.getRequestHeaders().getFirst("Content-Type");
        if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            sendJson(
                    ex,
                    415,
                    errorJson("unsupported_media_type", "Content-Type must be application/json"));
            return null;
        }
        byte[] buf = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (buf.length > MAX_BODY_BYTES) {
            sendJson(ex, 413, errorJson("payload_too_large", "Body exceeds 4096 bytes"));
            return null;
        }
        return new String(buf, StandardCharsets.UTF_8);
    }

    private <T> T runOnClientThread(Callable<T> task)
            throws TimeoutException, ExecutionException, InterruptedException {
        CompletableFuture<T> future = new CompletableFuture<>();
        clientThreadExecutor.execute(() -> {
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future.get(clientTimeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void handleShaderIsa(HttpExchange ex, String method) throws IOException {
        if (!"GET".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected GET"));
            return;
        }
        String query = ex.getRequestURI().getRawQuery();
        if (query != null && query.contains("format=text")) {
            byte[] bytes = shaderIsaStore.toTextDump().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            ex.getResponseHeaders()
                    .set("Content-Disposition", "attachment; filename=\"voxelc-shader-isa.txt\"");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
            return;
        }
        MetricsSnapshot snap = metricsSupplier.get();
        HardwareSnapshot hw =
                snap == null || snap.hardware() == null
                        ? HardwareSnapshot.UNKNOWN
                        : snap.hardware();
        sendJson(ex, 200, shaderIsaStore.toJson(hw));
    }

    private void handleGpuProfile(HttpExchange ex, String method) throws IOException {
        if (!"GET".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected GET"));
            return;
        }
        MetricsSnapshot snap = metricsSupplier.get();
        String query = ex.getRequestURI().getRawQuery();
        if (query != null && query.contains("format=markdown")) {
            byte[] bytes =
                    GpuMicroarchAdvisor.toMarkdownReport(
                                    snap, shaderIsaStore.snapshot(), shaderIsaStore.compileConfig())
                            .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/markdown; charset=utf-8");
            ex.getResponseHeaders()
                    .set("Content-Disposition", "attachment; filename=\"voxelc-gpu-triage.md\"");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
            return;
        }
        sendJson(
                ex,
                200,
                GpuMicroarchAdvisor.toJson(
                        snap, shaderIsaStore.snapshot(), shaderIsaStore.compileConfig()));
    }

    private static String errorJson(String code, String message) {
        return "{\"error\":\""
                + MetricsJsonSerializer.escapeJson(code)
                + "\",\"message\":\""
                + MetricsJsonSerializer.escapeJson(message == null ? "" : message)
                + "\"}";
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop(0);
            server = null;
            boundPort = -1;
            DiagnosticsSpi.publishInspectorPort(-1);
        }
        if (requestExecutor != null) {
            requestExecutor.shutdownNow();
            requestExecutor = null;
        }
    }
}
