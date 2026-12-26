package dev.voxelc.agent.inspector.automation;

import com.sun.net.httpserver.HttpExchange;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.automation.AutomationHostBridge;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Modular async HTTP route handler for {@code /api/automation/*}, {@code /api/capture/*}, and
 * {@code /api/inspect/pixel} endpoints backed by {@link DiagnosticsSpi#automationHostBridge()}.
 *
 * <p>Executes on {@code WebInspectorServer}'s virtual-thread executor with route-scoped 256 KiB
 * body caps and configurable 30–60s async timeouts without blocking the client render thread.
 */
public final class AutomationHttpRouter {

    /** Route-scoped body size cap for automation POST payloads (256 KiB). */
    public static final int MAX_AUTOMATION_BODY_BYTES = 262_144;

    /** Default async execution timeout for automation routes (45 seconds). */
    public static final long DEFAULT_AUTOMATION_TIMEOUT_MS = 45_000L;

    private static final long MIN_CONFIGURABLE_TIMEOUT_MS = 30_000L;
    private static final long MAX_CONFIGURABLE_TIMEOUT_MS = 60_000L;
    private static final Pattern STRICT_JSON_NUMBER =
            Pattern.compile("-?(?:0|[1-9]\\d*)(?:\\.\\d+)?");

    private AutomationHttpRouter() {}

    /** Attempts to handle an automation, capture, or pixel-inspect HTTP route. */
    public static boolean tryHandle(HttpExchange ex, String path, String method) throws Exception {
        long defaultTimeout = resolveConfiguredTimeoutMs(DEFAULT_AUTOMATION_TIMEOUT_MS);
        long captureTimeout = resolveConfiguredTimeoutMs(MAX_CONFIGURABLE_TIMEOUT_MS);
        return switch (path) {
            case "/api/automation/status" -> {
                handleStatus(ex, method);
                yield true;
            }
            case "/api/automation/shutdown" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_SHUTDOWN, 10_000L);
                yield true;
            }
            case "/api/automation/window" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_WINDOW, 10_000L);
                yield true;
            }
            case "/api/automation/await-steady" -> {
                handleAsyncPost(
                        ex, method, AutomationHostBridge.ACTION_AWAIT_STEADY_FRAME, defaultTimeout);
                yield true;
            }
            case "/api/automation/reload" -> {
                handleAsyncPost(
                        ex, method, AutomationHostBridge.ACTION_RELOAD_SHADERS, defaultTimeout);
                yield true;
            }
            case "/api/automation/pose" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_POSE, defaultTimeout);
                yield true;
            }
            case "/api/automation/scenario" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_SCENARIO, defaultTimeout);
                yield true;
            }
            case "/api/automation/command" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_COMMAND, defaultTimeout);
                yield true;
            }
            case "/api/automation/world-action" -> {
                handleAsyncPost(
                        ex, method, AutomationHostBridge.ACTION_WORLD_ACTION, defaultTimeout);
                yield true;
            }
            case "/api/automation/bookmarks" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_BOOKMARKS, defaultTimeout);
                yield true;
            }
            case "/api/capture/probe" -> {
                handleAsyncPost(
                        ex, method, AutomationHostBridge.ACTION_CAPTURE_PROBE, captureTimeout);
                yield true;
            }
            case "/api/automation/testbench" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_TESTBENCH, defaultTimeout);
                yield true;
            }
            case "/api/automation/rollback" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_ROLLBACK, defaultTimeout);
                yield true;
            }
            case "/api/capture/run" -> {
                handleAsyncPost(
                        ex, method, AutomationHostBridge.ACTION_CAPTURE_RUN, captureTimeout);
                yield true;
            }
            case "/api/capture/repro" -> {
                handleAsyncPost(
                        ex, method, AutomationHostBridge.ACTION_CAPTURE_REPRO, captureTimeout);
                yield true;
            }
            case "/api/inspect/pixel" -> {
                handleAsyncPost(
                        ex, method, AutomationHostBridge.ACTION_INSPECT_PIXEL, defaultTimeout);
                yield true;
            }
            case "/api/inspect/frame-audit" -> {
                handleAsyncPost(
                        ex,
                        method,
                        AutomationHostBridge.ACTION_INSPECT_FRAME_AUDIT,
                        captureTimeout);
                yield true;
            }
            case "/api/inspect/column" -> {
                handleAsyncGetOrPost(
                        ex, method, AutomationHostBridge.ACTION_INSPECT_COLUMN, defaultTimeout);
                yield true;
            }
            case "/api/inspect/lod-map" -> {
                handleAsyncGetOrPost(
                        ex, method, AutomationHostBridge.ACTION_INSPECT_LOD_MAP, defaultTimeout);
                yield true;
            }
            case "/api/inspect/xray-latest" -> {
                handleAsyncGetOrPost(
                        ex,
                        method,
                        AutomationHostBridge.ACTION_INSPECT_XRAY_LATEST,
                        defaultTimeout);
                yield true;
            }
            case "/api/control/freeze" -> {
                handleAsyncGetOrPost(
                        ex, method, AutomationHostBridge.ACTION_CONTROL_FREEZE, defaultTimeout);
                yield true;
            }
            case "/api/control/freecam" -> {
                handleAsyncGetOrPost(
                        ex, method, AutomationHostBridge.ACTION_CONTROL_FREECAM, defaultTimeout);
                yield true;
            }
            case "/api/control/render-filter" -> {
                handleAsyncGetOrPost(
                        ex,
                        method,
                        AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER,
                        defaultTimeout);
                yield true;
            }
            case "/api/offline/caches",
                    "/api/offline/summary",
                    "/api/offline/audit",
                    "/api/offline/column",
                    "/api/offline/page",
                    "/api/offline/map" -> {
                String op = path.substring("/api/offline/".length());
                handleOfflineRoute(ex, method, op, defaultTimeout);
                yield true;
            }
            default -> false;
        };
    }

    private static long resolveConfiguredTimeoutMs(long fallbackMs) {
        String raw = System.getProperty("voxelc.automation.httpTimeoutMs");
        if (raw == null || raw.isBlank()) {
            return fallbackMs;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return Math.clamp(parsed, MIN_CONFIGURABLE_TIMEOUT_MS, MAX_CONFIGURABLE_TIMEOUT_MS);
        } catch (NumberFormatException _) {
            return fallbackMs;
        }
    }

    private static void handleStatus(HttpExchange ex, String method) throws IOException {
        if (!"GET".equals(method)) {
            sendJson(ex, 405, "{\"error\":\"method_not_allowed\",\"message\":\"Use GET\"}");
            return;
        }
        String json = DiagnosticsSpi.automationHostBridge().statusJson();
        sendJson(ex, 200, json != null ? json : AutomationHostBridge.NO_OP_STATUS_JSON);
    }

    private static void handleAsyncGetOrPost(
            HttpExchange ex, String method, String action, long timeoutMs) throws Exception {
        if ("GET".equals(method)) {
            String rawQuery = ex.getRequestURI() != null ? ex.getRequestURI().getRawQuery() : null;
            dispatchBridgeAction(ex, action, queryToJson(rawQuery), timeoutMs);
            return;
        }
        if ("POST".equals(method)) {
            handleAsyncPost(ex, method, action, timeoutMs);
            return;
        }
        sendJson(ex, 405, "{\"error\":\"method_not_allowed\",\"message\":\"Use GET or POST\"}");
    }

    private static void handleAsyncPost(
            HttpExchange ex, String method, String action, long timeoutMs) throws Exception {
        if (!"POST".equals(method)) {
            sendJson(ex, 405, "{\"error\":\"method_not_allowed\",\"message\":\"Use POST\"}");
            return;
        }
        String body = readBoundedBody(ex);
        if (body == null) {
            return;
        }
        dispatchBridgeAction(ex, action, body.isBlank() ? "{}" : body, timeoutMs);
    }

    private static void dispatchBridgeAction(
            HttpExchange ex, String action, String requestJson, long timeoutMs) throws Exception {
        AutomationHostBridge bridge = DiagnosticsSpi.automationHostBridge();
        if (!bridge.isAvailable()) {
            sendJson(ex, 503, "{\"ok\":false,\"error\":\"AUTOMATION_HOST_UNAVAILABLE\"}");
            return;
        }
        CompletableFuture<String> future = bridge.executeAsync(action, requestJson, timeoutMs);
        if (future == null) {
            sendJson(ex, 503, "{\"ok\":false,\"error\":\"AUTOMATION_HOST_UNAVAILABLE\"}");
            return;
        }
        try {
            String response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            sendJson(
                    ex,
                    200,
                    response != null ? response : "{\"ok\":false,\"error\":\"EMPTY_RESPONSE\"}");
        } catch (TimeoutException _) {
            future.cancel(true);
            sendJson(
                    ex,
                    504,
                    "{\"ok\":false,\"error\":\"TIMEOUT\",\"message\":\"Automation action timed out\"}");
        } catch (InterruptedException ie) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw ie;
        }
    }

    private static void handleOfflineRoute(
            HttpExchange ex, String method, String op, long timeoutMs) throws Exception {
        String rawPayload;
        if ("GET".equals(method)) {
            String rawQuery = ex.getRequestURI() != null ? ex.getRequestURI().getRawQuery() : null;
            rawPayload = queryToJson(rawQuery);
        } else if ("POST".equals(method)) {
            String body = readBoundedBody(ex);
            if (body == null) {
                return;
            }
            rawPayload = body.isBlank() ? "{}" : body;
        } else {
            sendJson(ex, 405, "{\"error\":\"method_not_allowed\",\"message\":\"Use GET or POST\"}");
            return;
        }
        String trimmed = rawPayload.trim();
        String injected;
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            String inner = trimmed.substring(1, trimmed.length() - 1).trim();
            injected =
                    inner.isEmpty()
                            ? ("{\"op\":\"" + op + "\"}")
                            : ("{\"op\":\"" + op + "\"," + inner + "}");
        } else {
            injected = "{\"op\":\"" + op + "\"}";
        }
        dispatchBridgeAction(ex, AutomationHostBridge.ACTION_OFFLINE_INSPECT, injected, timeoutMs);
    }

    private static String queryToJson(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return "{}";
        }
        StringBuilder sb = new StringBuilder(64).append('{');
        boolean first = true;
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = decodeQueryComponent(eq >= 0 ? pair.substring(0, eq) : pair);
            String v = decodeQueryComponent(eq >= 0 ? pair.substring(eq + 1) : "");
            if (k.isEmpty()) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            appendJsonString(sb, k);
            sb.append(':');
            if (isNumericOrBoolLiteral(v)) {
                sb.append(v);
            } else {
                appendJsonString(sb, v);
            }
        }
        sb.append('}');
        return sb.toString();
    }

    private static String decodeQueryComponent(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private static boolean isNumericOrBoolLiteral(String v) {
        if ("true".equals(v) || "false".equals(v)) {
            return true;
        }
        return STRICT_JSON_NUMBER.matcher(v).matches();
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < ' ') {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static String readBoundedBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] raw = in.readNBytes(MAX_AUTOMATION_BODY_BYTES + 1);
            if (raw.length > MAX_AUTOMATION_BODY_BYTES) {
                sendJson(
                        ex,
                        413,
                        "{\"error\":\"payload_too_large\",\"message\":\"Request exceeds 256 KiB\"}");
                return null;
            }
            String body = new String(raw, StandardCharsets.UTF_8);
            if (!body.isBlank()) {
                String ct = ex.getRequestHeaders().getFirst("Content-Type");
                if (ct != null
                        && !ct.isBlank()
                        && !ct.toLowerCase(Locale.ROOT).startsWith("application/json")) {
                    sendJson(
                            ex,
                            415,
                            "{\"error\":\"unsupported_media_type\",\"message\":\"Content-Type must be application/json\"}");
                    return null;
                }
            }
            return body;
        }
    }

    /** Sends a UTF-8 JSON response with {@code Cache-Control: no-store}. */
    public static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        String safeJson = json != null ? json : "{}";
        byte[] bytes = safeJson.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
