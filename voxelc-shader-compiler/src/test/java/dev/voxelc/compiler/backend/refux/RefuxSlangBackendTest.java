package dev.voxelc.compiler.backend.refux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilationException;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.ShaderTarget;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("contract")
class RefuxSlangBackendTest {

    @Test
    void compilesInlineShaderWithVirtualOverlayAndReusesSessionPool(@TempDir Path tempDir)
            throws Exception {
        VirtualShaderOverlay overlayA =
                VirtualShaderOverlay.of(
                        Map.of(
                                "virtual_const.slang",
                                """
                                module virtual_const;
                                public static const uint VALUE = 11u;
                                """));
        VirtualShaderOverlay overlayB =
                VirtualShaderOverlay.of(
                        Map.of(
                                "virtual_const.slang",
                                """
                                module virtual_const;
                                public static const uint VALUE = 22u;
                                """));

        String shader =
                """
                import virtual_const;
                RWStructuredBuffer<uint> g_Out;
                [shader("compute")]
                [numthreads(1, 1, 1)]
                void computeMain(uint3 tid : SV_DispatchThreadID) {
                    g_Out[tid.x] = VALUE;
                }
                """;

        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            CompiledArtifact a =
                    backend.compile(
                            CompileRequest.inline(
                                    "test_virtual_a",
                                    shader,
                                    "computeMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(Map.of(), overlayA)));
            CompiledArtifact b =
                    backend.compile(
                            CompileRequest.inline(
                                    "test_virtual_b",
                                    shader,
                                    "computeMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15(Map.of(), overlayB)));

            assertEquals(ShaderTarget.SPIRV, a.target());
            assertTrue(a.bytecode().length > 16);
            assertTrue(b.bytecode().length > 16);
            assertNotEquals(Arrays.hashCode(a.bytecode()), Arrays.hashCode(b.bytecode()));
        }
    }

    @Test
    void sessionPoolSeparatesBucketsByOverlayDigest() {
        VirtualShaderOverlay overlayA =
                VirtualShaderOverlay.of(Map.of("a.slang", "static const int X = 1;"));
        VirtualShaderOverlay overlayB =
                VirtualShaderOverlay.of(Map.of("a.slang", "static const int X = 2;"));
        ShaderCompileOptions optsA = ShaderCompileOptions.spirv15(Map.of(), overlayA);
        ShaderCompileOptions optsB = ShaderCompileOptions.spirv15(Map.of(), overlayB);

        assertNotEquals(SlangSessionPool.canonical(optsA), SlangSessionPool.canonical(optsB));
    }

    @Test
    void classpathFileSystemResolvesOverlayBeforeDisk() throws Exception {
        VirtualShaderOverlay overlay =
                VirtualShaderOverlay.of(Map.of("common/backend_config.slang", "// virtual"));
        ClasspathSlangFileSystem fs =
                new ClasspathSlangFileSystem(
                        RefuxSlangBackendTest.class.getClassLoader(),
                        ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                        overlay,
                        null);
        byte[] bytes = fs.loadFile("common/backend_config.slang");
        assertArrayEquals("// virtual".getBytes(StandardCharsets.UTF_8), bytes);
    }

    @Test
    void compilesInlineComputeShaderToPtxOrReportsMissingNvrtc() {
        String shader =
                """
                RWStructuredBuffer<uint> g_Out;
                [shader("compute")]
                [numthreads(8, 1, 1)]
                void computeMain(uint3 tid : SV_DispatchThreadID) {
                    g_Out[tid.x] = tid.x * 2u + 1u;
                }
                """;
        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            try {
                CompiledArtifact ptx =
                        backend.compile(
                                CompileRequest.inline(
                                        "test_ptx",
                                        shader,
                                        "computeMain",
                                        ShaderStage.COMPUTE,
                                        ShaderCompileOptions.ptx(
                                                Map.of(), VirtualShaderOverlay.empty())));
                assertEquals(ShaderTarget.PTX, ptx.target());
                String text = ptx.asUtf8Text();
                assertTrue(
                        text.contains(".version") || text.contains(".entry"),
                        "Expected PTX assembly text, got:\n" + text);
            } catch (ShaderCompilationException ex) {
                assertTrue(
                        ex.getMessage().contains("nvrtc"),
                        "Unexpected PTX compilation failure: " + ex.getMessage());
            }
        }
    }

    @Test
    void pooledCompileFailureCapturesDiagnosticsBeforeLeaseReleaseAndAllowsSubsequentCompiles() {
        VirtualShaderOverlay overlay =
                VirtualShaderOverlay.of(
                        Map.of(
                                "passes/broken_diag_probe.slang",
                                """
                                module broken_diag_probe;
                                [shader("compute")]
                                [numthreads(1, 1, 1)]
                                void computeMain(uint3 tid : SV_DispatchThreadID) {
                                    undefined_symbol_for_diag_test = tid.x;
                                }
                                """,
                                "passes/valid_diag_probe.slang",
                                """
                                module valid_diag_probe;
                                RWStructuredBuffer<uint> g_Out;
                                [shader("compute")]
                                [numthreads(1, 1, 1)]
                                void computeMain(uint3 tid : SV_DispatchThreadID) {
                                    g_Out[tid.x] = tid.x;
                                }
                                """));
        ShaderCompileOptions opts = ShaderCompileOptions.spirv15(Map.of(), overlay);

        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            ShaderCompilationException ex =
                    assertThrows(
                            ShaderCompilationException.class,
                            () ->
                                    backend.compile(
                                            CompileRequest.classpath(
                                                    "passes/broken_diag_probe",
                                                    "computeMain",
                                                    ShaderStage.COMPUTE,
                                                    opts)));
            assertEquals("passes/broken_diag_probe", ex.moduleName());
            String errorText = ex.getMessage() + "\n" + ex.diagnostics();
            assertFalse(
                    errorText.isBlank(),
                    "Expected error details to be captured on pooled compilation failure");
            assertTrue(
                    errorText.contains("undefined_symbol_for_diag_test"),
                    "Expected failing identifier in captured error details: " + errorText);

            CompiledArtifact ok =
                    backend.compile(
                            CompileRequest.classpath(
                                    "passes/valid_diag_probe",
                                    "computeMain",
                                    ShaderStage.COMPUTE,
                                    opts));
            assertEquals(ShaderTarget.SPIRV, ok.target());
            assertTrue(ok.bytecode().length > 16);
            assertEquals(
                    1,
                    backend.pooledSessionCount(),
                    "Failed compile must still release its pooled session cleanly for reuse");
        }
    }

    @Test
    void closeIsIdempotentAndRejectsSubsequentOperations() {
        RefuxSlangBackend backend = new RefuxSlangBackend();
        backend.close();
        backend.close();

        assertThrows(IllegalStateException.class, backend::compilerVersionTag);
        assertThrows(
                IllegalStateException.class,
                () ->
                        backend.compile(
                                CompileRequest.inline(
                                        "after_close",
                                        """
                                        [shader("compute")]
                                        [numthreads(1, 1, 1)]
                                        void computeMain() {}
                                        """,
                                        "computeMain",
                                        ShaderStage.COMPUTE,
                                        ShaderCompileOptions.spirv15())));
    }

    @Test
    void computeModuleSourceDigestTracksExportedAndPublicImports() {
        Map<String, byte[]> sourcesV1 =
                Map.of(
                        "passes/consumer.slang",
                        """
                        __exported import passes.dep_exported;
                        public import passes.dep_public;
                        """
                                .getBytes(StandardCharsets.UTF_8),
                        "passes/dep_exported.slang",
                        "static const int A = 1;".getBytes(StandardCharsets.UTF_8),
                        "passes/dep_public.slang",
                        "static const int B = 1;".getBytes(StandardCharsets.UTF_8),
                        "passes/unrelated.slang",
                        "static const int C = 1;".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> sourcesExportedChanged =
                Map.of(
                        "passes/consumer.slang", sourcesV1.get("passes/consumer.slang"),
                        "passes/dep_exported.slang",
                                "static const int A = 2;".getBytes(StandardCharsets.UTF_8),
                        "passes/dep_public.slang", sourcesV1.get("passes/dep_public.slang"),
                        "passes/unrelated.slang", sourcesV1.get("passes/unrelated.slang"));
        Map<String, byte[]> sourcesPublicChanged =
                Map.of(
                        "passes/consumer.slang", sourcesV1.get("passes/consumer.slang"),
                        "passes/dep_exported.slang", sourcesV1.get("passes/dep_exported.slang"),
                        "passes/dep_public.slang",
                                "static const int B = 2;".getBytes(StandardCharsets.UTF_8),
                        "passes/unrelated.slang", sourcesV1.get("passes/unrelated.slang"));
        Map<String, byte[]> sourcesUnrelatedChanged =
                Map.of(
                        "passes/consumer.slang", sourcesV1.get("passes/consumer.slang"),
                        "passes/dep_exported.slang", sourcesV1.get("passes/dep_exported.slang"),
                        "passes/dep_public.slang", sourcesV1.get("passes/dep_public.slang"),
                        "passes/unrelated.slang",
                                "static const int C = 2;".getBytes(StandardCharsets.UTF_8));

        String base = RefuxSlangBackend.computeModuleSourceDigest("passes/consumer", sourcesV1);
        assertNotEquals(
                base,
                RefuxSlangBackend.computeModuleSourceDigest(
                        "passes/consumer", sourcesExportedChanged));
        assertNotEquals(
                base,
                RefuxSlangBackend.computeModuleSourceDigest(
                        "passes/consumer", sourcesPublicChanged));
        assertEquals(
                base,
                RefuxSlangBackend.computeModuleSourceDigest(
                        "passes/consumer", sourcesUnrelatedChanged));
    }

    @Test
    void compileBatchCloseNeverInterruptsActiveZipFileSystemReadOrClosesSharedChannel(
            @TempDir Path tempDir) throws Exception {
        Path zipPath = tempDir.resolve("shader-pack.zip");
        byte[] moduleBytes =
                """
                module zip_dep;
                public static const uint ZIP_VAL = 42u;
                """
                        .getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("assets/voxelc/shaders/zip_dep.slang"));
            zos.write(moduleBytes);
            zos.closeEntry();
        }

        URI zipUri = URI.create("jar:" + zipPath.toUri());
        try (FileSystem zipFs = FileSystems.newFileSystem(zipUri, Map.of())) {
            CountDownLatch readingLatch = new CountDownLatch(1);
            CountDownLatch allowFinishLatch = new CountDownLatch(1);
            AtomicBoolean workerInterrupted = new AtomicBoolean(false);
            AtomicReference<Throwable> streamError = new AtomicReference<>();
            AtomicInteger queuedCompiles = new AtomicInteger(0);

            ClassLoader zipBackedLoader =
                    new ClassLoader(RefuxSlangBackendTest.class.getClassLoader()) {
                        @Override
                        public InputStream getResourceAsStream(String name) {
                            if ("assets/voxelc/shaders/zip_dep.slang".equals(name)) {
                                Path entry = zipFs.getPath("/" + name);
                                try (InputStream in = Files.newInputStream(entry)) {
                                    byte[] prefix = in.readNBytes(16);
                                    readingLatch.countDown();
                                    if (!allowFinishLatch.await(5, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "Timed out waiting in zip resource read");
                                    }
                                    if (Thread.currentThread().isInterrupted()) {
                                        workerInterrupted.set(true);
                                    }
                                    byte[] rest = in.readAllBytes();
                                    byte[] all = new byte[prefix.length + rest.length];
                                    System.arraycopy(prefix, 0, all, 0, prefix.length);
                                    System.arraycopy(rest, 0, all, prefix.length, rest.length);
                                    return new ByteArrayInputStream(all);
                                } catch (Throwable t) {
                                    streamError.set(t);
                                    if (t instanceof InterruptedException) {
                                        workerInterrupted.set(true);
                                        Thread.currentThread().interrupt();
                                    }
                                    return null;
                                }
                            }
                            return super.getResourceAsStream(name);
                        }
                    };

            String inlineConsumer =
                    """
                    import zip_dep;
                    RWStructuredBuffer<uint> g_Out;
                    [shader("compute")]
                    [numthreads(1, 1, 1)]
                    void computeMain(uint3 tid : SV_DispatchThreadID) {
                        g_Out[tid.x] = ZIP_VAL;
                    }
                    """;

            RefuxSlangBackend backend =
                    new RefuxSlangBackend(
                            zipBackedLoader,
                            ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                            null,
                            "zip-test");
            try {
                CompileRequest req1 =
                        CompileRequest.inline(
                                "zip_consumer_1",
                                inlineConsumer,
                                "computeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15());
                CompileRequest req2 =
                        CompileRequest.inline(
                                "zip_consumer_2",
                                inlineConsumer.replace("ZIP_VAL", "ZIP_VAL + 1u"),
                                "computeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15());

                CompletableFuture<List<CompiledArtifact>> batchFuture =
                        CompletableFuture.supplyAsync(
                                () -> backend.compileBatch(List.of(req1, req2)));

                assertTrue(
                        readingLatch.await(5, TimeUnit.SECONDS),
                        "Compile worker did not enter ZipFileSystem read in time");

                CompletableFuture<Void> closeFuture = CompletableFuture.runAsync(backend::close);
                Thread.sleep(50);
                allowFinishLatch.countDown();

                closeFuture.get(10, TimeUnit.SECONDS);
                try {
                    batchFuture.get(5, TimeUnit.SECONDS);
                } catch (Exception expectedAfterClose) {
                    queuedCompiles.incrementAndGet();
                }

                assertNull(
                        streamError.get(),
                        "ZipFileSystem resource read must not fail with ClosedByInterruptException: "
                                + streamError.get());
                assertFalse(
                        workerInterrupted.get(),
                        "RefuxSlangBackend.close() must NEVER interrupt VoxelC-Slang-Parallel");
                assertTrue(
                        zipFs.isOpen(),
                        "Shared ZipFileSystem must stay open after backend.close()");
                assertArrayEquals(
                        moduleBytes,
                        Files.readAllBytes(zipFs.getPath("/assets/voxelc/shaders/zip_dep.slang")));
                assertEquals(
                        1,
                        queuedCompiles.get(),
                        "Second queued request in compileBatch must abort cleanly after close()");
            } finally {
                backend.close();
            }
        }
    }
}
