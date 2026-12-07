package dev.voxelc.agent.inspector.automation;

import com.sun.net.httpserver.HttpExchange;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.automation.AutomationHostBridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Modular async HTTP route handler for {@code /api/automation/*}, {@code /api/capture/*}, and
 * {@code /api/inspect/pixel} endpoints backed by {@link DiagnosticsSpi#automationHostBridge()}.
 *
 * <p>Executes on {@code WebInspectorServer}'s virtual-thread executor with route-scoped 256 KiB
 * body caps and 45–60s async timeouts without blocking the client render thread.
 */
public final class AutomationHttpRouter {

    /** Route-scoped body size cap for automation POST payloads (256 KiB). */
    public static final int MAX_AUTOMATION_BODY_BYTES = 262_144;
    /** Default async execution timeout for automation routes (45 seconds). */
    public static final long DEFAULT_AUTOMATION_TIMEOUT_MS = 45_000L;

    private AutomationHttpRouter() {
    }

    /** Attempts to handle an automation, capture, or pixel-inspect HTTP route. */
    public static boolean tryHandle(HttpExchange ex, String path, String method) throws Exception {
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
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_AWAIT_STEADY_FRAME, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/reload" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_RELOAD_SHADERS, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/pose" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_POSE, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/scenario" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_SCENARIO, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/command" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_COMMAND, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/world-action" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_WORLD_ACTION, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/bookmarks" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_BOOKMARKS, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/traces" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_TRACES, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/testbench" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_TESTBENCH, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/automation/rollback" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_ROLLBACK, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            case "/api/capture/run" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_CAPTURE_RUN, 60_000L);
                yield true;
            }
            case "/api/capture/repro" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_CAPTURE_REPRO, 60_000L);
                yield true;
            }
            case "/api/inspect/pixel" -> {
                handleAsyncPost(ex, method, AutomationHostBridge.ACTION_INSPECT_PIXEL, DEFAULT_AUTOMATION_TIMEOUT_MS);
                yield true;
            }
            default -> false;
        };
    }

    private static void handleStatus(HttpExchange ex, String method) throws IOException {
        if (!"GET".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"error\":\"method_not_allowed\",\"message\":\"Use GET\"}");
            return;
        }
        sendJson(ex, 200, DiagnosticsSpi.automationHostBridge().statusJson());
    }

    private static void handleAsyncPost(
            HttpExchange ex,
            String method,
            String action,
            long timeoutMs) throws Exception {
        if (!"POST".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"error\":\"method_not_allowed\",\"message\":\"Use POST\"}");
            return;
        }
        String body = readBoundedBody(ex);
        if (body == null) {
            return;
        }
        String response = DiagnosticsSpi.automationHostBridge()
                .executeAsync(action, body.isBlank() ? "{}" : body, timeoutMs)
                .get(timeoutMs, TimeUnit.MILLISECONDS);
        sendJson(ex, 200, response);
    }

    private static String readBoundedBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] raw = in.readNBytes(MAX_AUTOMATION_BODY_BYTES + 1);
            if (raw.length > MAX_AUTOMATION_BODY_BYTES) {
                sendJson(ex, 413, "{\"error\":\"payload_too_large\",\"message\":\"Request exceeds 256 KiB\"}");
                return null;
            }
            return new String(raw, StandardCharsets.UTF_8);
        }
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
