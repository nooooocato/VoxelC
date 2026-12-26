package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DiagnosticsSpi;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class VoxelCBytecodeProbeTransformerTest {

    private static final String SYNTHETIC_CLASS_NAME =
            "dev.voxelc.core.synthetic.ProbeTargetSample";

    @BeforeEach
    void setUp() {
        ProbeRuntime.reset();
        DiagnosticsSpi.reset();
    }

    @AfterEach
    void tearDown() {
        ProbeRuntime.reset();
        DiagnosticsSpi.reset();
    }

    @Test
    void transformsSyntheticClassAndRecordsNormalAndExceptionalExitSpans() throws Exception {
        byte[] original = buildSyntheticClassBytes();
        VoxelCBytecodeProbeTransformer transformer =
                new VoxelCBytecodeProbeTransformer(
                        name -> name.startsWith("dev.voxelc.core.synthetic."),
                        methodName ->
                                methodName.equals("computeSum") || methodName.equals("failAlways"));

        byte[] transformed = transformer.transformClassBytes(SYNTHETIC_CLASS_NAME, original);
        assertNotNull(transformed);

        Class<?> loaded =
                new ByteArrayClassLoader(getClass().getClassLoader())
                        .define(SYNTHETIC_CLASS_NAME, transformed);
        Object instance = loaded.getDeclaredConstructor().newInstance();

        Method computeSum = loaded.getMethod("computeSum", int.class, int.class);
        assertEquals(42, computeSum.invoke(instance, 19, 23));

        Method failAlways = loaded.getMethod("failAlways");
        InvocationTargetException ex =
                assertThrows(InvocationTargetException.class, () -> failAlways.invoke(instance));
        assertTrue(ex.getCause() instanceof IllegalStateException);

        String sumProbe = SYNTHETIC_CLASS_NAME + "#computeSum";
        String failProbe = SYNTHETIC_CLASS_NAME + "#failAlways";
        assertEquals(1L, ProbeRuntime.invocationCount(sumProbe));
        assertTrue(ProbeRuntime.totalNanos(sumProbe) >= 0L);
        assertEquals(1L, ProbeRuntime.invocationCount(failProbe));
    }

    @Test
    void skipsNonMatchingClassesWithoutModification() {
        byte[] original = buildSyntheticClassBytes();
        VoxelCBytecodeProbeTransformer transformer =
                VoxelCBytecodeProbeTransformer.defaultTransformer();
        byte[] result = transformer.transformClassBytes("com.example.Unrelated", original);
        assertNull(result);
    }

    @Test
    void transformChecksProbeHooksVisibilityOnClassLoader() {
        byte[] original = buildSyntheticClassBytes();
        String internalName = SYNTHETIC_CLASS_NAME.replace('.', '/');
        VoxelCBytecodeProbeTransformer transformer =
                new VoxelCBytecodeProbeTransformer(
                        name -> name.startsWith("dev.voxelc.core.synthetic."),
                        methodName -> methodName.equals("computeSum"));

        ClassLoader probeHooksOnlyLoader =
                new ClassLoader(getClass().getClassLoader()) {
                    @Override
                    public URL getResource(String name) {
                        if ("dev/voxelc/agent/ProbeRuntime.class".equals(name)) {
                            return null;
                        }
                        return super.getResource(name);
                    }
                };
        byte[] transformed =
                transformer.transform(probeHooksOnlyLoader, internalName, null, null, original);
        assertNotNull(
                transformed,
                "transform must instrument when dev/voxelc/api/ProbeHooks.class is visible");

        ClassLoader missingProbeHooksLoader =
                new ClassLoader(getClass().getClassLoader()) {
                    @Override
                    public URL getResource(String name) {
                        if ("dev/voxelc/api/ProbeHooks.class".equals(name)) {
                            return null;
                        }
                        return super.getResource(name);
                    }
                };
        byte[] skipped =
                transformer.transform(missingProbeHooksLoader, internalName, null, null, original);
        assertNull(
                skipped,
                "transform must skip instrumentation when dev/voxelc/api/ProbeHooks.class is absent");
    }

    @Test
    void defaultTransformerTargetsCurrentProductionPackagesAndMethodNames() {
        VoxelCBytecodeProbeTransformer transformer =
                VoxelCBytecodeProbeTransformer.defaultTransformer();
        assertNotNull(
                transformer.transformClassBytes(
                        "dev.voxelc.core.rendergraph.ProbeExecutor",
                        buildSingleVoidMethodClass(
                                "dev.voxelc.core.rendergraph", "ProbeExecutor", "executeWorld")));
        assertNotNull(
                transformer.transformClassBytes(
                        "dev.voxelc.core.rendergraph.ProbeExecutor",
                        buildSingleVoidMethodClass(
                                "dev.voxelc.core.rendergraph", "ProbeExecutor", "executeHand")));
        assertNotNull(
                transformer.transformClassBytes(
                        "dev.voxelc.core.arena.ProbeArena",
                        buildSingleVoidMethodClass(
                                "dev.voxelc.core.arena", "ProbeArena", "uploadSection")));
        assertNotNull(
                transformer.transformClassBytes(
                        "dev.voxelc.core.meshing.ProbeMesher",
                        buildSingleVoidMethodClass(
                                "dev.voxelc.core.meshing", "ProbeMesher", "mesh")));
        assertNotNull(
                transformer.transformClassBytes(
                        "dev.voxelc.core.telemetry.ProbeLedger",
                        buildSingleVoidMethodClass(
                                "dev.voxelc.core.telemetry", "ProbeLedger", "readback")));
        assertNotNull(
                transformer.transformClassBytes(
                        "dev.voxelc.adapter.world.ProbeExtractor",
                        buildSingleVoidMethodClass(
                                "dev.voxelc.adapter.world", "ProbeExtractor", "extract")));
    }

    private static byte[] buildSingleVoidMethodClass(
            String pkg, String simpleName, String methodName) {
        ClassDesc targetDesc = ClassDesc.of(pkg, simpleName);
        return ClassFile.of()
                .build(
                        targetDesc,
                        cb -> {
                            cb.withFlags(AccessFlag.PUBLIC, AccessFlag.FINAL);
                            cb.withSuperclass(ConstantDescs.CD_Object);
                            cb.withMethodBody(
                                    ConstantDescs.INIT_NAME,
                                    ConstantDescs.MTD_void,
                                    ClassFile.ACC_PUBLIC,
                                    code -> {
                                        code.aload(0);
                                        code.invokespecial(
                                                ConstantDescs.CD_Object,
                                                ConstantDescs.INIT_NAME,
                                                ConstantDescs.MTD_void);
                                        code.return_();
                                    });
                            cb.withMethodBody(
                                    methodName,
                                    ConstantDescs.MTD_void,
                                    ClassFile.ACC_PUBLIC,
                                    code -> code.return_());
                        });
    }

    private static byte[] buildSyntheticClassBytes() {
        ClassDesc targetDesc = ClassDesc.of("dev.voxelc.core.synthetic", "ProbeTargetSample");
        ClassDesc illegalStateDesc = ClassDesc.of("java.lang", "IllegalStateException");
        MethodTypeDesc sumDesc =
                MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int, ConstantDescs.CD_int);
        MethodTypeDesc illegalStateCtor =
                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String);

        return ClassFile.of()
                .build(
                        targetDesc,
                        cb -> {
                            cb.withFlags(AccessFlag.PUBLIC, AccessFlag.FINAL);
                            cb.withSuperclass(ConstantDescs.CD_Object);
                            cb.withMethodBody(
                                    ConstantDescs.INIT_NAME,
                                    ConstantDescs.MTD_void,
                                    ClassFile.ACC_PUBLIC,
                                    code -> {
                                        code.aload(0);
                                        code.invokespecial(
                                                ConstantDescs.CD_Object,
                                                ConstantDescs.INIT_NAME,
                                                ConstantDescs.MTD_void);
                                        code.return_();
                                    });
                            cb.withMethodBody(
                                    "computeSum",
                                    sumDesc,
                                    ClassFile.ACC_PUBLIC,
                                    code -> {
                                        code.iload(1);
                                        code.iload(2);
                                        code.iadd();
                                        code.ireturn();
                                    });
                            cb.withMethodBody(
                                    "failAlways",
                                    ConstantDescs.MTD_void,
                                    ClassFile.ACC_PUBLIC,
                                    code -> {
                                        code.new_(illegalStateDesc);
                                        code.dup();
                                        code.ldc("boom");
                                        code.invokespecial(
                                                illegalStateDesc,
                                                ConstantDescs.INIT_NAME,
                                                illegalStateCtor);
                                        code.athrow();
                                    });
                        });
    }

    private static final class ByteArrayClassLoader extends ClassLoader {
        private ByteArrayClassLoader(ClassLoader parent) {
            super(parent);
        }

        private Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
