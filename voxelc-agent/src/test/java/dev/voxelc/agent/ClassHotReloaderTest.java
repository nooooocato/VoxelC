package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.agent.inspector.ClassHotReloader;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-first unit test suite for {@link ClassHotReloader} and {@link AgentRuntime} hot-reload
 * wiring.
 */
final class ClassHotReloaderTest {

    static final class LoadedAlpha {
        int value() {
            return 1;
        }
    }

    static final class LoadedBeta {
        int value() {
            return 2;
        }
    }

    @BeforeEach
    void setUp() {
        AgentRuntime.detach();
    }

    @AfterEach
    void tearDown() {
        AgentRuntime.detach();
    }

    @Test
    void emptyBatchIsNoOpAndDoesNotTouchInstrumentation() {
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        ClassHotReloader.ReloadResult result = reloader.redefine(List.of());

        assertTrue(result.ok());
        assertFalse(result.needsRestart());
        assertEquals(0, result.redefinedCount());
        assertTrue(result.redefined().isEmpty());
        assertTrue(result.notLoaded().isEmpty());
        assertTrue(result.restartReasons().isEmpty());
        assertTrue(result.durationMs() >= 0L);
        assertTrue(result.enhancedRedefinitionFlag());
        assertEquals(0, stub.redefineCallCount.get());
        assertEquals(0L, reloader.capabilityStatus().reloadCount());
    }

    @Test
    void redefinesLoadedClassesAtomicallyInSingleBatchReportsNotLoadedAndIncrementsReloadCount(
            @TempDir Path tempDir) throws Exception {
        byte[] alphaBytes =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        byte[] betaBytes = buildMinimalClassBytes(LoadedBeta.class.getName(), AnnotationMode.NONE);
        byte[] unloadedBytes =
                buildMinimalClassBytes("dev.voxelc.agent.NeverLoadedTarget", AnnotationMode.NONE);

        Path betaFile = tempDir.resolve("LoadedBeta.class");
        Files.write(betaFile, betaBytes);

        // Include primitive & array classes to ensure getAllLoadedClasses() filtering ignores them
        // safely.
        StubInstrumentation stub =
                new StubInstrumentation(
                        true,
                        new Class<?>[] {
                            int.class,
                            String[].class,
                            byte[][].class,
                            LoadedAlpha.class,
                            LoadedBeta.class
                        });
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        ClassHotReloader.CapabilityStatus before = reloader.capabilityStatus();
        assertTrue(before.agentAttached());
        assertTrue(before.redefineSupported());
        assertTrue(before.enhancedRedefinitionFlag());
        assertEquals(0L, before.reloadCount());

        ClassHotReloader.ReloadResult result =
                reloader.redefine(
                        List.of(
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        LoadedAlpha.class.getName(), alphaBytes),
                                ClassHotReloader.RedefineEntry.fromFile(
                                        LoadedBeta.class.getName(), betaFile),
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        "dev.voxelc.agent.NeverLoadedTarget", unloadedBytes)));

        assertTrue(result.ok(), "Expected ok=true, error=" + result.error());
        assertFalse(result.needsRestart());
        assertEquals(2, result.redefinedCount());
        assertEquals(
                List.of(LoadedAlpha.class.getName(), LoadedBeta.class.getName()),
                result.redefined());
        assertEquals(List.of("dev.voxelc.agent.NeverLoadedTarget"), result.notLoaded());
        assertTrue(result.restartReasons().isEmpty());
        assertTrue(result.enhancedRedefinitionFlag());

        assertEquals(
                1,
                stub.redefineCallCount.get(),
                "All loaded classes must be redefined in a single batch call");
        ClassDefinition[] batch = stub.capturedBatches.getFirst();
        assertEquals(2, batch.length);
        assertEquals(LoadedAlpha.class, batch[0].getDefinitionClass());
        assertArrayEquals(alphaBytes, batch[0].getDefinitionClassFile());
        assertEquals(LoadedBeta.class, batch[1].getDefinitionClass());
        assertArrayEquals(betaBytes, batch[1].getDefinitionClassFile());

        assertEquals(1L, reloader.capabilityStatus().reloadCount());
    }

    @Test
    void allNotLoadedReturnsOkWithoutInvokingRedefineClassesOrIncrementingCount() {
        byte[] unloadedBytes =
                buildMinimalClassBytes("dev.voxelc.agent.NeverLoadedOnly", AnnotationMode.NONE);
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), false);

        ClassHotReloader.ReloadResult result =
                reloader.redefine(
                        List.of(
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        "dev.voxelc.agent.NeverLoadedOnly", unloadedBytes)));

        assertTrue(result.ok());
        assertFalse(result.needsRestart());
        assertEquals(0, result.redefinedCount());
        assertTrue(result.redefined().isEmpty());
        assertEquals(List.of("dev.voxelc.agent.NeverLoadedOnly"), result.notLoaded());
        assertTrue(result.restartReasons().isEmpty());
        assertEquals(0, stub.redefineCallCount.get());
        assertEquals(0L, reloader.capabilityStatus().reloadCount());
    }

    @Test
    void returnsNeedsRestartWhenInstrumentationNullOrUnsupported() {
        byte[] alphaBytes =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        ClassHotReloader.RedefineEntry entry =
                ClassHotReloader.RedefineEntry.fromBytes(LoadedAlpha.class.getName(), alphaBytes);

        ClassHotReloader nullReloader = new ClassHotReloader(null, false);
        ClassHotReloader.CapabilityStatus nullStatus = nullReloader.capabilityStatus();
        assertFalse(nullStatus.agentAttached());
        assertFalse(nullStatus.redefineSupported());
        assertFalse(nullStatus.enhancedRedefinitionFlag());
        assertEquals(0L, nullStatus.reloadCount());

        ClassHotReloader.ReloadResult nullResult = nullReloader.redefine(List.of(entry));
        assertFalse(nullResult.ok());
        assertTrue(nullResult.needsRestart());
        assertEquals(0, nullResult.redefinedCount());
        assertTrue(
                nullResult.restartReasons().contains("redefine_not_supported"),
                "Expected redefine_not_supported in " + nullResult.restartReasons());

        StubInstrumentation unsupported =
                new StubInstrumentation(false, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader unsupportedReloader = new ClassHotReloader(unsupported.asProxy(), false);
        assertTrue(unsupportedReloader.capabilityStatus().agentAttached());
        assertFalse(unsupportedReloader.capabilityStatus().redefineSupported());

        ClassHotReloader.ReloadResult unsupportedResult =
                unsupportedReloader.redefine(List.of(entry));
        assertFalse(unsupportedResult.ok());
        assertTrue(unsupportedResult.needsRestart());
        assertTrue(
                unsupportedResult.restartReasons().contains("redefine_not_supported"),
                "Expected redefine_not_supported in " + unsupportedResult.restartReasons());
        assertEquals(0, unsupported.redefineCallCount.get());
    }

    @Test
    void abortsBatchAtomicallyOnRuntimeInvisibleMixinAnnotationOutsideMixinPackage() {
        String sneakyClass = "dev.voxelc.agent.SneakyAnnotatedTarget";
        byte[] alphaBytes =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        byte[] mixinBytes = buildMinimalClassBytes(sneakyClass, AnnotationMode.INVISIBLE_MIXIN);

        assertFalse(ClassHotReloader.isMixinClass(LoadedAlpha.class.getName(), alphaBytes));
        assertTrue(
                ClassHotReloader.isMixinClass(sneakyClass, mixinBytes),
                "Must detect @org.spongepowered.asm.mixin.Mixin in RuntimeInvisibleAnnotations even outside .mixin. package");

        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        ClassHotReloader.ReloadResult result =
                reloader.redefine(
                        List.of(
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        LoadedAlpha.class.getName(), alphaBytes),
                                ClassHotReloader.RedefineEntry.fromBytes(sneakyClass, mixinBytes)));

        assertFalse(result.ok());
        assertTrue(result.needsRestart());
        assertEquals(0, result.redefinedCount());
        assertTrue(result.redefined().isEmpty());
        assertTrue(
                result.restartReasons().contains("mixin_class:" + sneakyClass),
                "Expected mixin_class reason, got " + result.restartReasons());
        assertEquals(
                0,
                stub.redefineCallCount.get(),
                "Mixin in batch must abort entire batch atomically");
        assertEquals(0L, reloader.capabilityStatus().reloadCount());
    }

    @Test
    void abortsBatchAtomicallyOnRuntimeVisibleMixinAnnotationOutsideMixinPackage() {
        String visibleMixinClass = "dev.voxelc.agent.VisibleMixinTarget";
        byte[] alphaBytes =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        byte[] mixinBytes = buildMinimalClassBytes(visibleMixinClass, AnnotationMode.VISIBLE_MIXIN);

        assertTrue(
                ClassHotReloader.isMixinClass(visibleMixinClass, mixinBytes),
                "Must detect @org.spongepowered.asm.mixin.Mixin in RuntimeVisibleAnnotations");

        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        ClassHotReloader.ReloadResult result =
                reloader.redefine(
                        List.of(
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        LoadedAlpha.class.getName(), alphaBytes),
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        visibleMixinClass, mixinBytes)));

        assertFalse(result.ok());
        assertTrue(result.needsRestart());
        assertEquals(0, result.redefinedCount());
        assertTrue(result.restartReasons().contains("mixin_class:" + visibleMixinClass));
        assertEquals(0, stub.redefineCallCount.get());
    }

    @Test
    void abortsBatchAtomicallyOnMixinPackageConvention() {
        String mixinPkgClass = "dev.voxelc.adapter.mixin.FakeCameraHook";
        byte[] alphaBytes =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        byte[] pkgMixinBytes = buildMinimalClassBytes(mixinPkgClass, AnnotationMode.NONE);

        assertTrue(
                ClassHotReloader.isMixinClass(mixinPkgClass, pkgMixinBytes),
                "Must detect .mixin. package segment even without annotation");

        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);

        ClassHotReloader.ReloadResult result =
                reloader.redefine(
                        List.of(
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        LoadedAlpha.class.getName(), alphaBytes),
                                ClassHotReloader.RedefineEntry.fromBytes(
                                        mixinPkgClass, pkgMixinBytes)));

        assertFalse(result.ok());
        assertTrue(result.needsRestart());
        assertEquals(0, result.redefinedCount());
        assertTrue(result.restartReasons().contains("mixin_class:" + mixinPkgClass));
        assertEquals(0, stub.redefineCallCount.get());
    }

    @Test
    void rejectsInvalidArgumentsAndMismatchedBytecodeWithIllegalArgumentException(
            @TempDir Path tempDir) throws Exception {
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);
        byte[] validAlpha =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);

        // Null / blank / path-traversal / slash class names
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                null, validAlpha))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                "   ", validAlpha))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                "dev/voxelc/agent/LoadedAlpha", validAlpha))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                "dev.voxelc..Evil", validAlpha))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                "dev\\voxelc\\Evil", validAlpha))));

        // Both bytecode and classFile null
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        new ClassHotReloader.RedefineEntry(
                                                LoadedAlpha.class.getName(), null, null))));

        // Non-.class file
        Path txtFile = tempDir.resolve("LoadedAlpha.txt");
        Files.write(txtFile, validAlpha);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromFile(
                                                LoadedAlpha.class.getName(), txtFile))));

        // Missing .class file
        Path missingClass = tempDir.resolve("DoesNotExist.class");
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromFile(
                                                LoadedAlpha.class.getName(), missingClass))));

        // Invalid bytecode
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                LoadedAlpha.class.getName(),
                                                new byte[] {1, 2, 3, 4}))));

        // Bytecode internal name != declared className
        byte[] betaBytes = buildMinimalClassBytes(LoadedBeta.class.getName(), AnnotationMode.NONE);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                LoadedAlpha.class.getName(), betaBytes))));

        // Duplicate className in single batch
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                LoadedAlpha.class.getName(), validAlpha),
                                        ClassHotReloader.RedefineEntry.fromBytes(
                                                LoadedAlpha.class.getName(), validAlpha))));

        // Null entries list vs null element inside entries list
        assertThrows(NullPointerException.class, () -> reloader.redefine(null));
        assertThrows(
                IllegalArgumentException.class,
                () -> reloader.redefine(Arrays.asList((ClassHotReloader.RedefineEntry) null)));

        // Both bytecode and classFile provided
        Path alphaFile = tempDir.resolve("LoadedAlpha.class");
        Files.write(alphaFile, validAlpha);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        reloader.redefine(
                                List.of(
                                        new ClassHotReloader.RedefineEntry(
                                                LoadedAlpha.class.getName(),
                                                validAlpha,
                                                alphaFile))));

        assertEquals(0, stub.redefineCallCount.get());
    }

    @Test
    void redefineEntryDefensivelyCopiesBytecodeArray() {
        byte[] source = buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        byte[] originalCopy = source.clone();
        ClassHotReloader.RedefineEntry entry =
                ClassHotReloader.RedefineEntry.fromBytes(LoadedAlpha.class.getName(), source);

        // Mutating caller array after construction must not affect entry
        source[0] = 0x00;
        assertArrayEquals(originalCopy, entry.bytecode());

        // Mutating returned array from accessor must not affect entry
        byte[] leaked = entry.bytecode();
        leaked[0] = 0x00;
        assertArrayEquals(originalCopy, entry.bytecode());
    }

    @Test
    void serializesConcurrentRedefineBatchesWithoutOverlappingInstrumentationCalls()
            throws Exception {
        byte[] alphaBytes =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        CountDownLatch enteredFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();

        stub.onRedefineHook =
                () -> {
                    int active = inFlight.incrementAndGet();
                    maxConcurrent.accumulateAndGet(active, Math::max);
                    try {
                        if (stub.redefineCallCount.get() == 1) {
                            enteredFirst.countDown();
                            releaseFirst.await(5, TimeUnit.SECONDS);
                        }
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                };

        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), true);
        ClassHotReloader.RedefineEntry entry =
                ClassHotReloader.RedefineEntry.fromBytes(LoadedAlpha.class.getName(), alphaBytes);

        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            Future<ClassHotReloader.ReloadResult> f1 =
                    exec.submit(() -> reloader.redefine(List.of(entry)));
            assertTrue(
                    enteredFirst.await(5, TimeUnit.SECONDS),
                    "First redefine call should enter instrumentation");
            Future<ClassHotReloader.ReloadResult> f2 =
                    exec.submit(() -> reloader.redefine(List.of(entry)));
            // Give second thread a brief window to contend on redefineLock while first is held
            Thread.sleep(60L);
            assertEquals(1, maxConcurrent.get(), "Second redefine must block until first finishes");
            releaseFirst.countDown();

            assertTrue(f1.get(5, TimeUnit.SECONDS).ok());
            assertTrue(f2.get(5, TimeUnit.SECONDS).ok());
            assertEquals(1, maxConcurrent.get(), "redefineClasses must never overlap concurrently");
            assertEquals(2L, reloader.capabilityStatus().reloadCount());
        }
    }

    @Test
    void catchesAllJvmRedefineRejectionExceptionsAndReturnsNeedsRestart() {
        byte[] alphaBytes =
                buildMinimalClassBytes(LoadedAlpha.class.getName(), AnnotationMode.NONE);
        ClassHotReloader.RedefineEntry entry =
                ClassHotReloader.RedefineEntry.fromBytes(LoadedAlpha.class.getName(), alphaBytes);

        List<Throwable> jvmFailures =
                List.of(
                        new UnsupportedOperationException(
                                "class redefinition failed: attempted to change schema"),
                        new VerifyError("bad stack map frame"),
                        new ClassFormatError("truncated constant pool"),
                        new NoClassDefFoundError("missing referenced type"),
                        new ClassNotFoundException("class unloaded during redefine"),
                        new UnmodifiableClassException("frozen class"));

        for (Throwable failure : jvmFailures) {
            StubInstrumentation stub =
                    new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
            stub.throwOnRedefine.set(failure);
            ClassHotReloader reloader = new ClassHotReloader(stub.asProxy(), false);

            ClassHotReloader.ReloadResult result = reloader.redefine(List.of(entry));

            assertFalse(result.ok(), "Expected ok=false for " + failure.getClass().getSimpleName());
            assertTrue(
                    result.needsRestart(),
                    "Expected needsRestart=true for " + failure.getClass().getSimpleName());
            assertEquals(0, result.redefinedCount());
            assertTrue(result.redefined().isEmpty());
            assertTrue(
                    result.restartReasons()
                            .contains(
                                    "jvm_redefine_rejected:" + failure.getClass().getSimpleName()),
                    "Expected jvm_redefine_rejected reason for "
                            + failure.getClass().getSimpleName()
                            + ", got "
                            + result.restartReasons());
            assertNotNull(result.error());
            assertFalse(result.error().isBlank());
            assertEquals(0L, reloader.capabilityStatus().reloadCount());
        }
    }

    @Test
    void agentRuntimeExposesActiveInstrumentationAndHotReloaderLifecycle() {
        assertNull(AgentRuntime.activeInstrumentation());
        assertNull(AgentRuntime.activeHotReloader());

        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        Instrumentation proxy = stub.asProxy();

        AgentRuntime.attach("noInspector", proxy);
        assertSame(proxy, AgentRuntime.activeInstrumentation());
        assertNotNull(AgentRuntime.activeHotReloader());
        assertTrue(AgentRuntime.activeHotReloader().capabilityStatus().agentAttached());
        assertTrue(AgentRuntime.activeHotReloader().capabilityStatus().redefineSupported());

        AgentRuntime.detach();
        assertNull(AgentRuntime.activeInstrumentation());
        assertNull(AgentRuntime.activeHotReloader());
    }

    @Test
    void singleArgConstructorUsesDetectedEnhancedFlag() {
        StubInstrumentation stub =
                new StubInstrumentation(true, new Class<?>[] {LoadedAlpha.class});
        ClassHotReloader reloader = new ClassHotReloader(stub.asProxy());
        assertEquals(
                ClassHotReloader.detectEnhancedRedefinitionFlag(),
                reloader.capabilityStatus().enhancedRedefinitionFlag());
    }

    private enum AnnotationMode {
        NONE,
        INVISIBLE_MIXIN,
        VISIBLE_MIXIN
    }

    private static byte[] buildMinimalClassBytes(String binaryName, AnnotationMode mode) {
        ClassDesc desc = ClassDesc.of(binaryName);
        return ClassFile.of()
                .build(
                        desc,
                        cb -> {
                            cb.withSuperclass(ConstantDescs.CD_Object);
                            if (mode == AnnotationMode.INVISIBLE_MIXIN) {
                                cb.with(
                                        RuntimeInvisibleAnnotationsAttribute.of(
                                                Annotation.of(
                                                        ClassDesc.of(
                                                                "org.spongepowered.asm.mixin.Mixin"))));
                            } else if (mode == AnnotationMode.VISIBLE_MIXIN) {
                                cb.with(
                                        RuntimeVisibleAnnotationsAttribute.of(
                                                Annotation.of(
                                                        ClassDesc.of(
                                                                "org.spongepowered.asm.mixin.Mixin"))));
                            }
                        });
    }

    private static final class StubInstrumentation {
        private final boolean redefineSupported;
        private final Class<?>[] loadedClasses;
        final AtomicInteger redefineCallCount = new AtomicInteger();
        final List<ClassDefinition[]> capturedBatches = new ArrayList<>();
        final AtomicReference<Throwable> throwOnRedefine = new AtomicReference<>();
        volatile Runnable onRedefineHook;

        StubInstrumentation(boolean redefineSupported, Class<?>[] loadedClasses) {
            this.redefineSupported = redefineSupported;
            this.loadedClasses = loadedClasses;
        }

        Instrumentation asProxy() {
            return (Instrumentation)
                    Proxy.newProxyInstance(
                            ClassHotReloaderTest.class.getClassLoader(),
                            new Class<?>[] {Instrumentation.class},
                            (proxy, method, args) ->
                                    switch (method.getName()) {
                                        case "isRedefineClassesSupported" -> redefineSupported;
                                        case "getAllLoadedClasses" -> loadedClasses.clone();
                                        case "redefineClasses" -> {
                                            redefineCallCount.incrementAndGet();
                                            Runnable hook = onRedefineHook;
                                            if (hook != null) {
                                                hook.run();
                                            }
                                            ClassDefinition[] defs = (ClassDefinition[]) args[0];
                                            capturedBatches.add(Arrays.copyOf(defs, defs.length));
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
}
