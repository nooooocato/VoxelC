package dev.voxelc.agent.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.HardwareSnapshot;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-first HTTP contract tests for {@code GET/POST /api/agent/hot-reload} on {@link
 * WebInspectorServer}.
 */
final class HotReloadHttpHandlerTest {

    static final class HttpReloadTarget {
        int code() {
            return 7;
        }
    }

    @Test
    void getStatusAndPostBytecodeBase64AndClassFileUpdateReloadCount(@TempDir Path tempDir)
            throws Exception {
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {HttpReloadTarget.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        byte[] targetBytes = buildClassBytes(HttpReloadTarget.class.getName(), false);
        String b64 = Base64.getEncoder().encodeToString(targetBytes);
        Path classFile = tempDir.resolve("HttpReloadTarget.class");
        Files.write(classFile, targetBytes);

        try (WebInspectorServer server = newServer(reloader)) {
            server.start();
            int port = server.boundPort();
            String validHost = "127.0.0.1:" + port;

            // GET initial status
            RawResponse status0 =
                    sendRaw(port, "GET", "/api/agent/hot-reload", validHost, null, null, "");
            assertEquals(200, status0.status());
            assertTrue(
                    status0.headers()
                            .getOrDefault("content-type", "")
                            .contains("application/json"));
            assertTrue(status0.body().contains("\"ok\":true"), status0.body());
            assertTrue(status0.body().contains("\"agentAttached\":true"), status0.body());
            assertTrue(status0.body().contains("\"redefineSupported\":true"), status0.body());
            assertTrue(
                    status0.body().contains("\"enhancedRedefinitionFlag\":true"), status0.body());
            assertTrue(status0.body().contains("\"reloadCount\":0"), status0.body());

            // POST via bytecodeBase64
            String b64Body =
                    "{\"classes\":[{\"className\":\""
                            + HttpReloadTarget.class.getName()
                            + "\",\"bytecodeBase64\":\""
                            + b64
                            + "\"}]}";
            RawResponse res1 =
                    sendRaw(
                            port,
                            "POST",
                            "/api/agent/hot-reload",
                            validHost,
                            null,
                            "application/json",
                            b64Body);
            assertEquals(200, res1.status(), res1.body());
            assertTrue(res1.body().contains("\"ok\":true"), res1.body());
            assertTrue(res1.body().contains("\"needsRestart\":false"), res1.body());
            assertTrue(res1.body().contains("\"redefinedCount\":1"), res1.body());
            assertTrue(res1.body().contains(HttpReloadTarget.class.getName()), res1.body());
            assertTrue(res1.body().contains("\"notLoaded\":[]"), res1.body());
            assertTrue(res1.body().contains("\"restartReasons\":[]"), res1.body());
            assertTrue(res1.body().contains("\"durationMs\":"), res1.body());
            assertTrue(res1.body().contains("\"enhancedRedefinitionFlag\":true"), res1.body());
            assertEquals(1, stub.redefineCalls.get());

            // POST via classFile
            String fileBody =
                    "{\"classes\":[{\"className\":\""
                            + HttpReloadTarget.class.getName()
                            + "\",\"classFile\":\""
                            + escapeJson(classFile.toAbsolutePath().toString())
                            + "\"}]}";
            RawResponse res2 =
                    sendRaw(
                            port,
                            "POST",
                            "/api/agent/hot-reload",
                            validHost,
                            null,
                            "application/json",
                            fileBody);
            assertEquals(200, res2.status(), res2.body());
            assertTrue(res2.body().contains("\"ok\":true"), res2.body());
            assertTrue(res2.body().contains("\"redefinedCount\":1"), res2.body());
            assertEquals(2, stub.redefineCalls.get());

            // GET updated reloadCount
            RawResponse status2 =
                    sendRaw(port, "GET", "/api/agent/hot-reload", validHost, null, null, "");
            assertEquals(200, status2.status());
            assertTrue(status2.body().contains("\"reloadCount\":2"), status2.body());
        }
    }

    @Test
    void returns409OnMixinClassAndJvmRedefineRejection() throws Exception {
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {HttpReloadTarget.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        String annotatedMixinName = "dev.voxelc.agent.AnnotatedMixinHttp";
        byte[] mixinBytes = buildClassBytes(annotatedMixinName, true);
        byte[] targetBytes = buildClassBytes(HttpReloadTarget.class.getName(), false);

        try (WebInspectorServer server = newServer(reloader)) {
            server.start();
            int port = server.boundPort();
            String validHost = "127.0.0.1:" + port;

            // Mixin class -> 409 Conflict with needsRestart:true
            String mixinReq =
                    "{\"classes\":[{\"className\":\""
                            + annotatedMixinName
                            + "\",\"bytecodeBase64\":\""
                            + Base64.getEncoder().encodeToString(mixinBytes)
                            + "\"}]}";
            RawResponse mixinRes =
                    sendRaw(
                            port,
                            "POST",
                            "/api/agent/hot-reload",
                            validHost,
                            null,
                            "application/json",
                            mixinReq);
            assertEquals(409, mixinRes.status(), mixinRes.body());
            assertTrue(mixinRes.body().contains("\"ok\":false"), mixinRes.body());
            assertTrue(mixinRes.body().contains("\"needsRestart\":true"), mixinRes.body());
            assertTrue(
                    mixinRes.body().contains("mixin_class:" + annotatedMixinName), mixinRes.body());
            assertEquals(0, stub.redefineCalls.get());

            // JVM UnsupportedOperationException -> 409 Conflict with needsRestart:true
            stub.throwOnRedefine.set(
                    new UnsupportedOperationException("schema change unsupported"));
            String jvmFailReq =
                    "{\"classes\":[{\"className\":\""
                            + HttpReloadTarget.class.getName()
                            + "\",\"bytecodeBase64\":\""
                            + Base64.getEncoder().encodeToString(targetBytes)
                            + "\"}]}";
            RawResponse jvmFailRes =
                    sendRaw(
                            port,
                            "POST",
                            "/api/agent/hot-reload",
                            validHost,
                            null,
                            "application/json",
                            jvmFailReq);
            assertEquals(409, jvmFailRes.status(), jvmFailRes.body());
            assertTrue(jvmFailRes.body().contains("\"ok\":false"), jvmFailRes.body());
            assertTrue(jvmFailRes.body().contains("\"needsRestart\":true"), jvmFailRes.body());
            assertTrue(
                    jvmFailRes
                            .body()
                            .contains("jvm_redefine_rejected:UnsupportedOperationException"),
                    jvmFailRes.body());
        }
    }

    @Test
    void returns503WhenHotReloaderIsNullOrRedefineUnsupported() throws Exception {
        byte[] targetBytes = buildClassBytes(HttpReloadTarget.class.getName(), false);
        String validReq =
                "{\"classes\":[{\"className\":\""
                        + HttpReloadTarget.class.getName()
                        + "\",\"bytecodeBase64\":\""
                        + Base64.getEncoder().encodeToString(targetBytes)
                        + "\"}]}";

        // Case 1: hotReloader == null
        try (WebInspectorServer server = newServer(null)) {
            server.start();
            int port = server.boundPort();
            String validHost = "127.0.0.1:" + port;

            RawResponse getRes =
                    sendRaw(port, "GET", "/api/agent/hot-reload", validHost, null, null, "");
            assertEquals(200, getRes.status());
            assertTrue(getRes.body().contains("\"agentAttached\":false"), getRes.body());
            assertTrue(getRes.body().contains("\"redefineSupported\":false"), getRes.body());

            RawResponse postRes =
                    sendRaw(
                            port,
                            "POST",
                            "/api/agent/hot-reload",
                            validHost,
                            null,
                            "application/json",
                            validReq);
            assertEquals(503, postRes.status(), postRes.body());
            assertTrue(postRes.body().contains("\"ok\":false"), postRes.body());
            assertTrue(postRes.body().contains("\"needsRestart\":true"), postRes.body());
            assertTrue(postRes.body().contains("redefine_not_supported"), postRes.body());
        }

        // Case 2: redefineSupported == false
        StubInstrumentation unsupported =
                new StubInstrumentation(false, new Class<?>[] {HttpReloadTarget.class});
        try (WebInspectorServer server =
                newServer(new ClassHotReloader(unsupported.asProxy(), false))) {
            server.start();
            int port = server.boundPort();
            String validHost = "127.0.0.1:" + port;

            RawResponse postRes =
                    sendRaw(
                            port,
                            "POST",
                            "/api/agent/hot-reload",
                            validHost,
                            null,
                            "application/json",
                            validReq);
            assertEquals(503, postRes.status(), postRes.body());
            assertTrue(postRes.body().contains("\"ok\":false"), postRes.body());
            assertTrue(postRes.body().contains("\"needsRestart\":true"), postRes.body());
            assertTrue(postRes.body().contains("redefine_not_supported"), postRes.body());
        }
    }

    @Test
    void returns400OnMalformedJsonInvalidBase64MismatchAndInvalidFiles(@TempDir Path tempDir)
            throws Exception {
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {HttpReloadTarget.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        byte[] targetBytes = buildClassBytes(HttpReloadTarget.class.getName(), false);
        Path txtFile = tempDir.resolve("bad.txt");
        Files.write(txtFile, targetBytes);
        Path missingClassFile = tempDir.resolve("Missing.class");

        try (WebInspectorServer server = newServer(reloader)) {
            server.start();
            int port = server.boundPort();
            String validHost = "127.0.0.1:" + port;

            // Malformed JSON
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{not-json")
                            .status());

            // Missing 'classes' field
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{}")
                            .status());

            // Non-array 'classes'
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":\"nope\"}")
                            .status());

            // Invalid base64
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\"dev.voxelc.Foo\",\"bytecodeBase64\":\"!!!not-base64!!!\"}]}")
                            .status());

            // className mismatch vs bytecode internal name
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\"dev.voxelc.WrongName\",\"bytecodeBase64\":\""
                                            + Base64.getEncoder().encodeToString(targetBytes)
                                            + "\"}]}")
                            .status());

            // Non-.class file
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"classFile\":\""
                                            + escapeJson(txtFile.toAbsolutePath().toString())
                                            + "\"}]}")
                            .status());

            // Missing .class file
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"classFile\":\""
                                            + escapeJson(
                                                    missingClassFile.toAbsolutePath().toString())
                                            + "\"}]}")
                            .status());

            // Invalid OS path characters -> InvalidPathException must map to 400 (NOT 500)
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"classFile\":\"bad\\u0000path/Target.class\"}]}")
                            .status());

            // Duplicate JSON keys inside object -> 400
            String validB64 = Base64.getEncoder().encodeToString(targetBytes);
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"bytecodeBase64\":\""
                                            + validB64
                                            + "\"}]}")
                            .status());

            // Duplicate className across batch entries -> 400
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"bytecodeBase64\":\""
                                            + validB64
                                            + "\"},"
                                            + "{\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"bytecodeBase64\":\""
                                            + validB64
                                            + "\"}]}")
                            .status());

            // Null className and empty/blank bytecodeBase64 -> 400
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":null,\"bytecodeBase64\":\""
                                            + validB64
                                            + "\"}]}")
                            .status());
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{\"classes\":[{\"className\":\""
                                            + HttpReloadTarget.class.getName()
                                            + "\",\"bytecodeBase64\":\"\"}]}")
                            .status());

            // Deeply nested JSON (depth guard) & control char whitespace outside string -> 400
            // (never 500)
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "[".repeat(64) + "]".repeat(64))
                            .status());
            assertEquals(
                    400,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "\f{\"classes\":[]}")
                            .status());
        }
    }

    @Test
    void enforcesHttpMethodContentTypePayloadLimitAndHostOriginSecurity() throws Exception {
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {HttpReloadTarget.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        try (WebInspectorServer server = newServer(reloader)) {
            server.start();
            int port = server.boundPort();
            String validHost = "127.0.0.1:" + port;

            // 405 Method Not Allowed on PUT and DELETE
            assertEquals(
                    405,
                    sendRaw(
                                    port,
                                    "PUT",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    "{}")
                            .status());
            assertEquals(
                    405,
                    sendRaw(port, "DELETE", "/api/agent/hot-reload", validHost, null, null, "")
                            .status());

            // 415 Unsupported Media Type
            assertEquals(
                    415,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "text/plain",
                                    "{\"classes\":[]}")
                            .status());

            // 413 Payload Too Large (> 256 KiB = 262_144 bytes)
            String oversized =
                    "{\"classes\":[{\"className\":\"dev.voxelc.Big\",\"bytecodeBase64\":\""
                            + "A".repeat(262_144 + 512)
                            + "\"}]}";
            assertEquals(
                    413,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    null,
                                    "application/json",
                                    oversized)
                            .status());

            // 403 Forbidden on invalid Host or Origin
            assertEquals(
                    403,
                    sendRaw(
                                    port,
                                    "GET",
                                    "/api/agent/hot-reload",
                                    "evil.example:" + port,
                                    null,
                                    null,
                                    "")
                            .status());
            assertEquals(
                    403,
                    sendRaw(
                                    port,
                                    "POST",
                                    "/api/agent/hot-reload",
                                    validHost,
                                    "http://evil.example",
                                    "application/json",
                                    "{\"classes\":[]}")
                            .status());
        }
    }

    private static WebInspectorServer newServer(ClassHotReloader reloader) {
        WebInspectorServer.MetricsSnapshot empty =
                new WebInspectorServer.MetricsSnapshot(null, List.of(), HardwareSnapshot.UNKNOWN);
        return new WebInspectorServer(
                0,
                new StubControlHost(),
                () -> empty,
                Runnable::run,
                Duration.ofSeconds(10),
                new ShaderIsaStore(),
                reloader);
    }

    private static byte[] buildClassBytes(String binaryName, boolean withMixinAnnotation) {
        return ClassFile.of()
                .build(
                        ClassDesc.of(binaryName),
                        cb -> {
                            cb.withSuperclass(ConstantDescs.CD_Object);
                            if (withMixinAnnotation) {
                                cb.with(
                                        RuntimeInvisibleAnnotationsAttribute.of(
                                                Annotation.of(
                                                        ClassDesc.of(
                                                                "org.spongepowered.asm.mixin.Mixin"))));
                            }
                        });
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private record RawResponse(int status, Map<String, String> headers, String body) {}

    private static RawResponse sendRaw(
            int port,
            String method,
            String path,
            String hostHeader,
            String originHeader,
            String contentType,
            String body)
            throws Exception {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder req = new StringBuilder();
        req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        if (originHeader != null) {
            req.append("Origin: ").append(originHeader).append("\r\n");
        }
        if (contentType != null) {
            req.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (bodyBytes.length > 0 || "POST".equals(method) || "PUT".equals(method)) {
            req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        }
        req.append("Connection: close\r\n\r\n");

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            if (bodyBytes.length > 0) {
                out.write(bodyBytes);
            }
            out.flush();

            BufferedReader in =
                    new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String statusLine = in.readLine();
            int status = Integer.parseInt(statusLine.split(" ")[1]);
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(
                            line.substring(0, idx).trim().toLowerCase(),
                            line.substring(idx + 1).trim());
                }
            }
            StringBuilder bodyOut = new StringBuilder();
            int ch;
            while ((ch = in.read()) != -1) {
                bodyOut.append((char) ch);
            }
            return new RawResponse(status, headers, bodyOut.toString());
        }
    }

    private static final class StubInstrumentation {
        private final boolean redefineSupported;
        private final Class<?>[] loadedClasses;
        final AtomicInteger redefineCalls = new AtomicInteger();
        final AtomicReference<Throwable> throwOnRedefine = new AtomicReference<>();

        StubInstrumentation(boolean redefineSupported, Class<?>[] loadedClasses) {
            this.redefineSupported = redefineSupported;
            this.loadedClasses = loadedClasses;
        }

        Instrumentation asProxy() {
            return (Instrumentation)
                    Proxy.newProxyInstance(
                            HotReloadHttpHandlerTest.class.getClassLoader(),
                            new Class<?>[] {Instrumentation.class},
                            (proxy, method, args) ->
                                    switch (method.getName()) {
                                        case "isRedefineClassesSupported" -> redefineSupported;
                                        case "getAllLoadedClasses" -> loadedClasses.clone();
                                        case "redefineClasses" -> {
                                            redefineCalls.incrementAndGet();
                                            Throwable t = throwOnRedefine.get();
                                            if (t != null) {
                                                throw t;
                                            }
                                            yield null;
                                        }
                                        case "addTransformer", "removeTransformer" -> false;
                                        case "equals" -> proxy == args[0];
                                        case "hashCode" -> System.identityHashCode(proxy);
                                        case "toString" -> "StubInstrumentation";
                                        default -> null;
                                    });
        }
    }

    private static final class StubControlHost implements ControlHostBridge {
        private final ConfigTable table = ConfigTable.defaults();

        StubControlHost() {
            table.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        }

        @Override
        public DebugViewMode viewMode() {
            return table.getViewMode();
        }

        @Override
        public void setViewMode(DebugViewMode mode) {
            table.setViewMode(mode, ConfigKey.LAYER_SESSION);
        }

        @Override
        public boolean isVanillaSuppressionEffective() {
            return false;
        }

        @Override
        public boolean rebuildSections() {
            return true;
        }

        @Override
        public boolean reloadShaders() {
            return true;
        }

        @Override
        public boolean resetDefaults() {
            return true;
        }

        @Override
        public int[] configRawBits() {
            return table.snapshotRawBits();
        }

        @Override
        public int[] configDefaultBits() {
            return ConfigTable.defaults().snapshotRawBits();
        }

        @Override
        public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
            table.applyRawPatch(rawBits, presentMask, ConfigKey.LAYER_SESSION);
            return true;
        }
    }
}
