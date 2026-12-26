package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.voxelc.debug.core.client.LiveDebugClient;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-first L0 TDD suite covering {@link LiveDebugClient} hot-reload APIs and the {@code
 * VoxelCDebugCli hot-reload} subcommand ({@code tools/HotReloadCommand.java}).
 */
final class HotReloadCommandTest {

    @TempDir static Path compiledDir;

    private static Path repoRoot;
    private static URLClassLoader toolLoader;
    private static Method cliRunMethod;
    private static Method miniJsonParse;

    @BeforeAll
    static void compileCliTools() throws Exception {
        repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Could not locate repository root");

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac compiler must be available");

        ByteArrayOutputStream diagOut = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        diagOut,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/CliSupport.java").toString(),
                        repoRoot.resolve("tools/HotEvalCommand.java").toString(),
                        repoRoot.resolve("tools/HotReloadCommand.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveCommand.java").toString(),
                        repoRoot.resolve("tools/E2aLiveEvaluator.java").toString(),
                        repoRoot.resolve("tools/ScenarioAssertions.java").toString(),
                        repoRoot.resolve("tools/ScenarioRunnerCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java including HotReloadCommand.java must compile cleanly:\n"
                        + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        HotReloadCommandTest.class.getClassLoader());
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        cliRunMethod =
                cliClass.getMethod("run", String[].class, PrintStream.class, PrintStream.class);

        Class<?> miniJsonClass = Class.forName("CliSupport$MiniJson", true, toolLoader);
        miniJsonParse = miniJsonClass.getDeclaredMethod("parse", String.class);
        miniJsonParse.setAccessible(true);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    // -------------------------------------------------------------------------
    // 1. LiveDebugClient hotReloadStatus & hotReloadClasses contract tests
    // -------------------------------------------------------------------------

    @Test
    void liveDebugClientHotReloadStatusAndClassesHandle200And409AndThrowOn503And400AndMalformed(
            @TempDir Path tempDir) throws Exception {
        byte[] sampleBytes = buildClassBytes("demo.ClientTarget", false);
        Path sampleFile = tempDir.resolve("ClientTarget.class");
        Files.write(sampleFile, sampleBytes);

        LiveDebugClient.ClassReloadEntry byFile =
                LiveDebugClient.ClassReloadEntry.fromFile("demo.ClientTarget", sampleFile);
        assertEquals("demo.ClientTarget", byFile.className());
        assertEquals(sampleFile, byFile.classFile());

        LiveDebugClient.ClassReloadEntry byBytes =
                LiveDebugClient.ClassReloadEntry.fromBytes("demo.ClientTarget", sampleBytes);
        assertEquals("demo.ClientTarget", byBytes.className());
        assertEquals(sampleBytes.length, byBytes.bytecode().length);

        try (MockHotReloadServer server = new MockHotReloadServer();
                LiveDebugClient client = LiveDebugClient.connect(server.port())) {

            // GET /api/agent/hot-reload -> 200
            Map<String, Object> status = client.hotReloadStatus();
            assertTrue(LiveDebugClient.bool(status, "ok", false));
            assertTrue(LiveDebugClient.bool(status, "agentAttached", false));
            assertTrue(LiveDebugClient.bool(status, "redefineSupported", false));
            assertTrue(LiveDebugClient.bool(status, "enhancedRedefinitionFlag", false));
            assertEquals(0, LiveDebugClient.intVal(status, "reloadCount", -1));

            // POST /api/agent/hot-reload -> 200 ok
            Map<String, Object> okRes = client.hotReloadClasses(List.of(byFile, byBytes));
            assertTrue(LiveDebugClient.bool(okRes, "ok", false));
            assertFalse(LiveDebugClient.bool(okRes, "needsRestart", true));
            assertEquals(1, LiveDebugClient.intVal(okRes, "redefinedCount", -1));
            RecordedRequest postReq =
                    server.requests.stream()
                            .filter(r ->
                                    "POST".equals(r.method())
                                            && "/api/agent/hot-reload".equals(r.path()))
                            .findFirst()
                            .orElseThrow();
            assertTrue(postReq.body().contains("\"classFile\""), postReq.body());
            assertTrue(postReq.body().contains("\"bytecodeBase64\""), postReq.body());

            // POST /api/agent/hot-reload -> 409 returns parsed Map WITHOUT throwing
            server.postStatus.set(409);
            server.postBody.set(
                    "{\"ok\":false,\"needsRestart\":true,\"redefinedCount\":0,"
                            + "\"restartReasons\":[\"mixin_class:demo.MixinTarget\"],\"error\":\"mixin_blocked\"}");
            Map<String, Object> conflictRes = client.hotReloadClasses(List.of(byFile));
            assertFalse(LiveDebugClient.bool(conflictRes, "ok", true));
            assertTrue(LiveDebugClient.bool(conflictRes, "needsRestart", false));

            // POST -> 503 throws DebugClientException
            server.postStatus.set(503);
            server.postBody.set(
                    "{\"ok\":false,\"needsRestart\":true,\"restartReasons\":[\"redefine_not_supported\"]}");
            LiveDebugClient.DebugClientException ex503 =
                    assertThrows(
                            LiveDebugClient.DebugClientException.class,
                            () -> client.hotReloadClasses(List.of(byFile)));
            assertEquals(503, ex503.statusCode());

            // POST -> 400 throws DebugClientException
            server.postStatus.set(400);
            server.postBody.set("{\"ok\":false,\"error\":\"bad_request\"}");
            LiveDebugClient.DebugClientException ex400 =
                    assertThrows(
                            LiveDebugClient.DebugClientException.class,
                            () -> client.hotReloadClasses(List.of(byFile)));
            assertEquals(400, ex400.statusCode());

            // POST -> 500 throws DebugClientException
            server.postStatus.set(500);
            server.postBody.set("{\"ok\":false,\"error\":\"boom\"}");
            LiveDebugClient.DebugClientException ex500 =
                    assertThrows(
                            LiveDebugClient.DebugClientException.class,
                            () -> client.hotReloadClasses(List.of(byFile)));
            assertEquals(500, ex500.statusCode());

            // Malformed JSON on 200 -> throws DebugClientException
            server.postStatus.set(200);
            server.postBody.set("{not-valid-json");
            assertThrows(
                    LiveDebugClient.DebugClientException.class,
                    () -> client.hotReloadClasses(List.of(byFile)));
        }
    }

    // -------------------------------------------------------------------------
    // 2. CLI hot-reload subcommand tests
    // -------------------------------------------------------------------------

    @Test
    void cliExplicitClassNoCompilePostsClassFileAndReturnsZero(@TempDir Path tempDir)
            throws Exception {
        Path cls = tempDir.resolve("Sample.class");
        Files.write(cls, buildClassBytes("demo.Sample", false));

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            CliResult res =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Sample=" + cls.toAbsolutePath(),
                            "--no-compile");
            assertEquals(0, res.rc(), "stderr=" + res.stderr() + "\nstdout=" + res.stdout());
            Map<String, Object> json = asMap(parseJson(res.stdout()));
            assertEquals(Boolean.TRUE, json.get("ok"));

            List<RecordedRequest> posts = server.posts("/api/agent/hot-reload");
            assertEquals(1, posts.size());
            assertTrue(posts.getFirst().body().contains("demo.Sample"), posts.getFirst().body());
            assertTrue(posts.getFirst().body().contains("\"classFile\""), posts.getFirst().body());
        }
    }

    @Test
    void cliReloadShadersAndRebuildSectionsExecuteInExactOrderAfterClassReload(
            @TempDir Path tempDir) throws Exception {
        Path cls = tempDir.resolve("ShaderDriver.class");
        Files.write(cls, buildClassBytes("demo.ShaderDriver", false));

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            CliResult res =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.ShaderDriver=" + cls.toAbsolutePath(),
                            "--no-compile",
                            "--reload-shaders",
                            "--rebuild-sections");
            assertEquals(0, res.rc(), "stderr=" + res.stderr() + "\nstdout=" + res.stdout());

            List<String> postPaths =
                    server.requests.stream()
                            .filter(r -> "POST".equals(r.method()))
                            .map(RecordedRequest::path)
                            .toList();
            assertEquals(
                    List.of("/api/agent/hot-reload", "/api/automation/reload", "/api/actions"),
                    postPaths,
                    "Expected exact POST order: hot-reload -> automation/reload -> actions");

            RecordedRequest actionReq = server.posts("/api/actions").getFirst();
            assertTrue(actionReq.body().contains("rebuildSections"), actionReq.body());
        }
    }

    @Test
    void cliModuleScanDiscoversOuterAndInnerClassesNewerThanSinceMsAndSkipsOlder(
            @TempDir Path tempDir) throws Exception {
        Path fakeRepo = tempDir.resolve("repo");
        Path classesRoot = fakeRepo.resolve("voxelc-core/build/classes/java/main/demo");
        Files.createDirectories(classesRoot);

        Path oldClass = classesRoot.resolve("OldClass.class");
        Path outerClass = classesRoot.resolve("Sample.class");
        Path innerClass = classesRoot.resolve("Sample$Helper.class");
        Files.write(oldClass, buildClassBytes("demo.OldClass", false));
        Files.write(outerClass, buildClassBytes("demo.Sample", false));
        Files.write(innerClass, buildClassBytes("demo.Sample$Helper", false));

        long nowMs = System.currentTimeMillis();
        long sinceMs = nowMs - 10_000L;
        Files.setLastModifiedTime(oldClass, FileTime.from(Instant.ofEpochMilli(sinceMs - 60_000L)));
        Files.setLastModifiedTime(outerClass, FileTime.from(Instant.ofEpochMilli(nowMs)));
        Files.setLastModifiedTime(innerClass, FileTime.from(Instant.ofEpochMilli(nowMs)));

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            CliResult res =
                    runCli(
                            fakeRepo,
                            server.port(),
                            "hot-reload",
                            "--no-compile",
                            "--modules",
                            "voxelc-core",
                            "--since-ms",
                            String.valueOf(sinceMs));
            assertEquals(0, res.rc(), "stderr=" + res.stderr() + "\nstdout=" + res.stdout());

            List<RecordedRequest> posts = server.posts("/api/agent/hot-reload");
            assertEquals(1, posts.size());
            String body = posts.getFirst().body();
            assertTrue(body.contains("demo.Sample"), body);
            assertTrue(body.contains("demo.Sample$Helper"), body);
            assertFalse(body.contains("demo.OldClass"), "Older class must be excluded: " + body);

            // Future --since-ms -> no changes, exit 0, status=no_changes, zero POSTs
            server.requests.clear();
            CliResult noChangeRes =
                    runCli(
                            fakeRepo,
                            server.port(),
                            "hot-reload",
                            "--no-compile",
                            "--modules",
                            "voxelc-core",
                            "--since-ms",
                            String.valueOf(nowMs + 120_000L));
            assertEquals(
                    0,
                    noChangeRes.rc(),
                    "stderr=" + noChangeRes.stderr() + "\nstdout=" + noChangeRes.stdout());
            Map<String, Object> noChangeJson = asMap(parseJson(noChangeRes.stdout()));
            assertEquals("no_changes", noChangeJson.get("status"));
            assertTrue(server.posts("/api/agent/hot-reload").isEmpty());
        }
    }

    @Test
    void cliDryRunReturnsZeroForNormalClassAndExit3ForLocalMixinWithoutPosting(
            @TempDir Path tempDir) throws Exception {
        Path normalCls = tempDir.resolve("NormalTarget.class");
        Files.write(normalCls, buildClassBytes("demo.NormalTarget", false));

        Path annotatedMixinCls = tempDir.resolve("AnnotatedMixin.class");
        Files.write(annotatedMixinCls, buildClassBytes("demo.AnnotatedMixin", true));

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            // Normal class --dry-run -> exit 0, status=dry_run, zero POSTs
            CliResult dryOk =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.NormalTarget=" + normalCls.toAbsolutePath(),
                            "--no-compile",
                            "--dry-run");
            assertEquals(0, dryOk.rc(), "stderr=" + dryOk.stderr() + "\nstdout=" + dryOk.stdout());
            Map<String, Object> okJson = asMap(parseJson(dryOk.stdout()));
            assertEquals("dry_run", okJson.get("status"));
            assertTrue(
                    server.posts("/api/agent/hot-reload").isEmpty(), "--dry-run must never POST");

            // @Mixin class --dry-run -> exit 3 (NEEDS_RESTART), zero POSTs
            CliResult dryMixin =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.AnnotatedMixin=" + annotatedMixinCls.toAbsolutePath(),
                            "--no-compile",
                            "--dry-run");
            assertEquals(
                    3,
                    dryMixin.rc(),
                    "Local @Mixin in --dry-run must exit 3; stdout=" + dryMixin.stdout());
            Map<String, Object> mixinJson = asMap(parseJson(dryMixin.stdout()));
            assertEquals(Boolean.TRUE, mixinJson.get("needsRestart"));
            assertTrue(
                    server.posts("/api/agent/hot-reload").isEmpty(), "--dry-run must never POST");
        }
    }

    @Test
    void cliReturnsExit3On409Or503AndSkipsFollowupShaderReloadAndRebuild(@TempDir Path tempDir)
            throws Exception {
        Path cls = tempDir.resolve("Target.class");
        Files.write(cls, buildClassBytes("demo.Target", false));

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            // Server returns 409 needsRestart:true
            server.postStatus.set(409);
            server.postBody.set(
                    "{\"ok\":false,\"needsRestart\":true,\"redefinedCount\":0,"
                            + "\"restartReasons\":[\"jvm_redefine_rejected:UnsupportedOperationException\"]}");
            CliResult res409 =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Target=" + cls.toAbsolutePath(),
                            "--no-compile",
                            "--reload-shaders",
                            "--rebuild-sections");
            assertEquals(3, res409.rc(), "Expected exit 3 on HTTP 409; stdout=" + res409.stdout());
            assertTrue(
                    server.posts("/api/automation/reload").isEmpty(),
                    "Must NOT call /api/automation/reload when hot-reload returns NEEDS_RESTART");
            assertTrue(
                    server.posts("/api/actions").isEmpty(),
                    "Must NOT call /api/actions when hot-reload returns NEEDS_RESTART");

            // Server returns 503 needsRestart:true
            server.requests.clear();
            server.postStatus.set(503);
            server.postBody.set(
                    "{\"ok\":false,\"needsRestart\":true,\"redefinedCount\":0,"
                            + "\"restartReasons\":[\"redefine_not_supported\"]}");
            CliResult res503 =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Target=" + cls.toAbsolutePath(),
                            "--no-compile",
                            "--reload-shaders",
                            "--rebuild-sections");
            assertEquals(
                    3,
                    res503.rc(),
                    "Expected exit 3 on HTTP 503 needsRestart; stdout=" + res503.stdout());
            assertTrue(server.posts("/api/automation/reload").isEmpty());
            assertTrue(server.posts("/api/actions").isEmpty());

            // Server returns 500 -> exit 1
            server.requests.clear();
            server.postStatus.set(500);
            server.postBody.set("{\"ok\":false,\"error\":\"internal_error\"}");
            CliResult res500 =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Target=" + cls.toAbsolutePath(),
                            "--no-compile");
            assertEquals(1, res500.rc(), "Expected exit 1 on HTTP 500; stdout=" + res500.stdout());

            // Pretty-printed JSON with spaces around ':' must be parsed structurally (not
            // substring-matched)
            server.requests.clear();
            server.postStatus.set(200);
            server.postBody.set(
                    "{ \"ok\" : false , \"needsRestart\" : true , \"restartReasons\" : [\"schema\"] }");
            CliResult resSpacedRestart =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Target=" + cls.toAbsolutePath(),
                            "--no-compile",
                            "--reload-shaders");
            assertEquals(
                    3,
                    resSpacedRestart.rc(),
                    "Pretty-printed needsRestart: true must exit 3; stdout="
                            + resSpacedRestart.stdout());
            assertTrue(server.posts("/api/automation/reload").isEmpty());

            server.requests.clear();
            server.postStatus.set(200);
            server.postBody.set("{ \"ok\" : false , \"error\" : \"failed\" }");
            CliResult resSpacedError =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Target=" + cls.toAbsolutePath(),
                            "--no-compile");
            assertEquals(
                    1,
                    resSpacedError.rc(),
                    "Pretty-printed ok: false on HTTP 200 must exit 1; stdout="
                            + resSpacedError.stdout());
        }
    }

    @Test
    void cliHandlesCorruptClassFilesSkipsPackageInfoAndScopesStampUpdates(@TempDir Path tempDir)
            throws Exception {
        // 1. Truncated CAFEBABE .class file must return exit 1 with clean JSON (no uncaught
        // ClassFile.parse trace)
        Path truncatedCls = tempDir.resolve("Truncated.class");
        Files.write(
                truncatedCls,
                new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 69, 0, 5});

        // 2. Non-CAFEBABE corrupt .class file must also return exit 1 cleanly
        Path garbageCls = tempDir.resolve("Garbage.class");
        Files.write(garbageCls, new byte[] {1, 2, 3, 4, 5, 6});

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            CliResult truncRes =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Truncated=" + truncatedCls.toAbsolutePath(),
                            "--no-compile");
            assertEquals(
                    1,
                    truncRes.rc(),
                    "Corrupt CAFEBABE .class must exit 1; stderr=" + truncRes.stderr());
            Map<String, Object> truncJson = asMap(parseJson(truncRes.stdout()));
            assertEquals(Boolean.FALSE, truncJson.get("ok"));
            assertEquals("invalid_classfile", truncJson.get("status"));
            assertTrue(
                    server.posts("/api/agent/hot-reload").isEmpty(),
                    "Corrupt .class must never POST");

            CliResult garbageRes =
                    runCli(
                            tempDir,
                            server.port(),
                            "hot-reload",
                            "--class",
                            "demo.Garbage=" + garbageCls.toAbsolutePath(),
                            "--no-compile");
            assertEquals(
                    1,
                    garbageRes.rc(),
                    "Non-CAFEBABE .class must exit 1; stderr=" + garbageRes.stderr());
            Map<String, Object> garbageJson = asMap(parseJson(garbageRes.stdout()));
            assertEquals("invalid_classfile", garbageJson.get("status"));
            assertTrue(server.posts("/api/agent/hot-reload").isEmpty());

            // 3. Packaged package-info.class must be excluded during module scan & stamp updates
            // scoped properly
            Path fakeRepo = tempDir.resolve("stamp-repo");
            Path pkgDir = fakeRepo.resolve("voxelc-core/build/classes/java/main/demo");
            Files.createDirectories(pkgDir);
            Path realCls = pkgDir.resolve("RealClass.class");
            Path pkgInfoCls = pkgDir.resolve("package-info.class");
            Files.write(realCls, buildClassBytes("demo.RealClass", false));
            Files.write(
                    pkgInfoCls, new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});

            Path stampFile = fakeRepo.resolve("build/.voxelc-hotreload.stamp");
            // Explicit --since-ms must NOT write/clobber the global stamp file
            CliResult explicitSinceRes =
                    runCli(
                            fakeRepo,
                            server.port(),
                            "hot-reload",
                            "--no-compile",
                            "--modules",
                            "voxelc-core",
                            "--since-ms",
                            "0");
            assertEquals(0, explicitSinceRes.rc(), "stderr=" + explicitSinceRes.stderr());
            assertFalse(
                    Files.exists(stampFile),
                    "--since-ms must not write build/.voxelc-hotreload.stamp");
            String body = server.posts("/api/agent/hot-reload").getFirst().body();
            assertTrue(body.contains("demo.RealClass"), body);
            assertFalse(
                    body.contains("package-info"), "package-info.class must be excluded: " + body);

            // Normal incremental run (no --since-ms, no --class) writes stamp so immediate re-run
            // finds no_changes
            server.requests.clear();
            CliResult firstNormal =
                    runCli(
                            fakeRepo,
                            server.port(),
                            "hot-reload",
                            "--no-compile",
                            "--modules",
                            "voxelc-core");
            assertEquals(0, firstNormal.rc(), "stderr=" + firstNormal.stderr());
            assertTrue(
                    Files.isRegularFile(stampFile),
                    "Normal incremental hot-reload must write stamp file");
            assertEquals(1, server.posts("/api/agent/hot-reload").size());

            server.requests.clear();
            CliResult secondNormal =
                    runCli(
                            fakeRepo,
                            server.port(),
                            "hot-reload",
                            "--no-compile",
                            "--modules",
                            "voxelc-core");
            assertEquals(0, secondNormal.rc(), "stderr=" + secondNormal.stderr());
            Map<String, Object> secondJson = asMap(parseJson(secondNormal.stdout()));
            assertEquals("no_changes", secondJson.get("status"));
            assertTrue(server.posts("/api/agent/hot-reload").isEmpty());
        }
    }

    @Test
    void cliRejectsInvalidArgumentsWithExit2AndHelpDocumentsHotReload(@TempDir Path tempDir)
            throws Exception {
        Path validCls = tempDir.resolve("Dup.class");
        Files.write(validCls, buildClassBytes("demo.Dup", false));
        Path nonClassFile = tempDir.resolve("NotAClass.txt");
        Files.writeString(nonClassFile, "hello", StandardCharsets.UTF_8);

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            assertEquals(
                    2, runCli(tempDir, server.port(), "hot-reload", "--class", "badformat").rc());
            assertEquals(
                    2,
                    runCli(
                                    tempDir,
                                    server.port(),
                                    "hot-reload",
                                    "--class",
                                    "demo.NotClass=" + nonClassFile.toAbsolutePath())
                            .rc());
            assertEquals(
                    2,
                    runCli(
                                    tempDir,
                                    server.port(),
                                    "hot-reload",
                                    "--class",
                                    "demo.Dup=" + validCls.toAbsolutePath(),
                                    "--class",
                                    "demo.Dup=" + validCls.toAbsolutePath())
                            .rc());
            assertEquals(2, runCli(tempDir, server.port(), "hot-reload", "--since-ms", "abc").rc());
            assertEquals(2, runCli(tempDir, server.port(), "hot-reload", "--class").rc());
            assertEquals(2, runCli(tempDir, server.port(), "hot-reload", "--modules").rc());
            assertEquals(2, runCli(tempDir, server.port(), "hot-reload", "--since-ms").rc());
            assertEquals(
                    2,
                    runCli(tempDir, server.port(), "hot-reload", "--modules", "voxelc-unknown")
                            .rc());
        }

        CliResult help = runCli(tempDir, -1, "--help");
        assertEquals(0, help.rc());
        assertTrue(
                help.stdout().contains("hot-reload"),
                "CLI --help must document hot-reload:\n" + help.stdout());
    }

    @Test
    void cliHotReloadAndStaleRuntimeCheckCoverSchemaAndLodModules(@TempDir Path tempDir)
            throws Exception {
        Path fakeRepo = tempDir.resolve("ten-mod-repo");
        Path schemaCls =
                fakeRepo.resolve("voxelc-schema/build/classes/java/main/demo/SchemaKey.class");
        Path lodCls = fakeRepo.resolve("voxelc-lod/build/classes/java/main/demo/LodSolver.class");
        Files.createDirectories(schemaCls.getParent());
        Files.createDirectories(lodCls.getParent());
        Files.write(schemaCls, buildClassBytes("demo.SchemaKey", false));
        Files.write(lodCls, buildClassBytes("demo.LodSolver", false));

        long nowMs = System.currentTimeMillis();
        long sinceMs = nowMs - 10_000L;
        Files.setLastModifiedTime(schemaCls, FileTime.from(Instant.ofEpochMilli(nowMs)));
        Files.setLastModifiedTime(lodCls, FileTime.from(Instant.ofEpochMilli(nowMs)));

        try (MockHotReloadServer server = new MockHotReloadServer()) {
            // Explicit --modules voxelc-schema,voxelc-lod must be recognized and scanned
            CliResult explicitRes =
                    runCli(
                            fakeRepo,
                            server.port(),
                            "hot-reload",
                            "--no-compile",
                            "--modules",
                            "voxelc-schema,voxelc-lod",
                            "--since-ms",
                            String.valueOf(sinceMs));
            assertEquals(
                    0,
                    explicitRes.rc(),
                    "stderr=" + explicitRes.stderr() + "\nstdout=" + explicitRes.stdout());
            String explicitBody = server.posts("/api/agent/hot-reload").getFirst().body();
            assertTrue(explicitBody.contains("demo.SchemaKey"), explicitBody);
            assertTrue(explicitBody.contains("demo.LodSolver"), explicitBody);

            // Default module fallback (no --modules, non-git repo) must also scan voxelc-schema and
            // voxelc-lod
            server.requests.clear();
            CliResult defaultRes =
                    runCli(
                            fakeRepo,
                            server.port(),
                            "hot-reload",
                            "--no-compile",
                            "--since-ms",
                            String.valueOf(sinceMs));
            assertEquals(
                    0,
                    defaultRes.rc(),
                    "stderr=" + defaultRes.stderr() + "\nstdout=" + defaultRes.stdout());
            String defaultBody = server.posts("/api/agent/hot-reload").getFirst().body();
            assertTrue(defaultBody.contains("demo.SchemaKey"), defaultBody);
            assertTrue(defaultBody.contains("demo.LodSolver"), defaultBody);
        }

        // [STALE_JAVA_RUNTIME] scan must cover voxelc-schema/src/main and voxelc-lod/src/main
        // (ignoring src/test)
        Class<?> cliClass = Class.forName("VoxelCDebugCli", true, toolLoader);
        Method staleCheck =
                cliClass.getDeclaredMethod(
                        "checkStaleJavaRuntime", Path.class, long.class, PrintStream.class);
        staleCheck.setAccessible(true);

        long buildStamp = nowMs - 60_000L;
        for (String mod : List.of("voxelc-schema", "voxelc-lod")) {
            Path isolatedRepo = tempDir.resolve("stale-" + mod);
            Path testSrc = isolatedRepo.resolve(mod + "/src/test/java/demo/IgnoredTest.java");
            Files.createDirectories(testSrc.getParent());
            Files.writeString(testSrc, "class IgnoredTest {}", StandardCharsets.UTF_8);
            Files.setLastModifiedTime(testSrc, FileTime.from(Instant.ofEpochMilli(nowMs)));

            ByteArrayOutputStream testOnlyErr = new ByteArrayOutputStream();
            staleCheck.invoke(
                    null,
                    isolatedRepo,
                    buildStamp,
                    new PrintStream(testOnlyErr, true, StandardCharsets.UTF_8));
            assertFalse(
                    testOnlyErr.toString(StandardCharsets.UTF_8).contains("[STALE_JAVA_RUNTIME]"),
                    "src/test must not trigger [STALE_JAVA_RUNTIME] for " + mod);

            Path mainSrc = isolatedRepo.resolve(mod + "/src/main/java/demo/RuntimeClass.java");
            Files.createDirectories(mainSrc.getParent());
            Files.writeString(mainSrc, "class RuntimeClass {}", StandardCharsets.UTF_8);
            Files.setLastModifiedTime(mainSrc, FileTime.from(Instant.ofEpochMilli(nowMs)));

            ByteArrayOutputStream mainErr = new ByteArrayOutputStream();
            staleCheck.invoke(
                    null,
                    isolatedRepo,
                    buildStamp,
                    new PrintStream(mainErr, true, StandardCharsets.UTF_8));
            String warning = mainErr.toString(StandardCharsets.UTF_8);
            assertTrue(
                    warning.contains("[STALE_JAVA_RUNTIME]") && warning.contains(mod),
                    "Expected [STALE_JAVA_RUNTIME] warning for " + mod + ", got: " + warning);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private record CliResult(int rc, String stdout, String stderr) {}

    private static CliResult runCli(Path workRepoRoot, int port, String... subArgs)
            throws Exception {
        List<String> argv = new ArrayList<>();
        if (workRepoRoot != null) {
            argv.add("--repo-root");
            argv.add(workRepoRoot.toAbsolutePath().toString());
        }
        if (port > 0) {
            argv.add("--port");
            argv.add(String.valueOf(port));
        }
        argv.addAll(List.of(subArgs));

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc =
                (int)
                        cliRunMethod.invoke(
                                null,
                                argv.toArray(String[]::new),
                                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                                new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        return new CliResult(
                rc,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private static Object parseJson(String raw) {
        try {
            return miniJsonParse.invoke(null, raw);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new AssertionError("Failed to parse JSON: " + raw, e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        assertInstanceOf(Map.class, o, "Expected JSON object, got: " + o);
        return (Map<String, Object>) o;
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

    private record RecordedRequest(String method, String path, String body) {}

    private static final class MockHotReloadServer implements AutoCloseable {
        private final HttpServer server;
        final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger postStatus = new AtomicInteger(200);
        final AtomicReference<String> postBody =
                new AtomicReference<>(
                        "{\"ok\":true,\"needsRestart\":false,\"redefinedCount\":1,"
                                + "\"redefined\":[\"demo.Sample\"],\"notLoaded\":[],\"restartReasons\":[],"
                                + "\"durationMs\":4,\"enhancedRedefinitionFlag\":true}");

        MockHotReloadServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/agent/hot-reload",
                    ex -> {
                        String body = drain(ex);
                        requests.add(
                                new RecordedRequest(
                                        ex.getRequestMethod(), ex.getRequestURI().getPath(), body));
                        if ("GET".equals(ex.getRequestMethod())) {
                            reply(
                                    ex,
                                    200,
                                    "{\"ok\":true,\"agentAttached\":true,\"redefineSupported\":true,"
                                            + "\"enhancedRedefinitionFlag\":true,\"reloadCount\":0}");
                        } else {
                            reply(ex, postStatus.get(), postBody.get());
                        }
                    });
            server.createContext(
                    "/api/automation/reload",
                    ex -> {
                        String body = drain(ex);
                        requests.add(
                                new RecordedRequest(
                                        ex.getRequestMethod(), ex.getRequestURI().getPath(), body));
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.createContext(
                    "/api/actions",
                    ex -> {
                        String body = drain(ex);
                        requests.add(
                                new RecordedRequest(
                                        ex.getRequestMethod(), ex.getRequestURI().getPath(), body));
                        reply(ex, 200, "{\"ok\":true}");
                    });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        List<RecordedRequest> posts(String path) {
            return requests.stream()
                    .filter(r -> "POST".equals(r.method()) && path.equals(r.path()))
                    .toList();
        }

        private static String drain(HttpExchange ex) throws IOException {
            return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        private static void reply(HttpExchange ex, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
