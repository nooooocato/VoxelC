package dev.voxelc.agent;

import dev.voxelc.api.ProbeHooks;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.ThrowInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * JDK 25 Class-File API ({@code java.lang.classfile}) transformer injecting lightweight entry/exit
 * timing and counter probes into selected {@code dev.voxelc.core.*} and {@code
 * dev.voxelc.adapter.*} methods using symbolic {@link ClassDesc} and {@link MethodTypeDesc}
 * descriptors.
 */
public final class VoxelCBytecodeProbeTransformer implements ClassFileTransformer {

    private static final ClassDesc CD_ProbeHooks = ClassDesc.of("dev.voxelc.api", "ProbeHooks");
    private static final MethodTypeDesc MTD_OnMethodEnterSlot =
            MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_int);
    private static final MethodTypeDesc MTD_OnMethodExitSlot =
            MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int, ConstantDescs.CD_long);

    private static final Set<String> DEFAULT_TARGET_PREFIXES =
            Set.of(
                    "dev.voxelc.schema.meshing.",
                    "dev.voxelc.core.meshing.",
                    "dev.voxelc.core.arena.",
                    "dev.voxelc.core.rendergraph.",
                    "dev.voxelc.core.telemetry.",
                    "dev.voxelc.core.vulkan.",
                    "dev.voxelc.adapter.");

    private static final Set<String> DEFAULT_TARGET_METHODS =
            Set.of(
                    "mesh",
                    "meshSection",
                    "extract",
                    "flush",
                    "upload",
                    "uploadSection",
                    "recordFrame",
                    "execute",
                    "executeWorld",
                    "executeHand",
                    "readback",
                    "pollReadback");

    private final Predicate<String> classNameFilter;
    private final Predicate<String> methodNameFilter;

    /**
     * Creates a bytecode probe transformer with custom dot-separated class and method filters.
     *
     * @param classNameFilter predicate receiving dot-separated binary class names
     * @param methodNameFilter predicate receiving method names
     */
    public VoxelCBytecodeProbeTransformer(
            Predicate<String> classNameFilter, Predicate<String> methodNameFilter) {
        this.classNameFilter = Objects.requireNonNull(classNameFilter, "classNameFilter");
        this.methodNameFilter = Objects.requireNonNull(methodNameFilter, "methodNameFilter");
    }

    /**
     * Returns the default production transformer targeting key meshing, upload, command-recording,
     * and readback methods in {@code voxelc-core} and {@code voxelc-adapter}.
     *
     * @return default probe transformer
     */
    public static VoxelCBytecodeProbeTransformer defaultTransformer() {
        return new VoxelCBytecodeProbeTransformer(
                className -> {
                    for (String prefix : DEFAULT_TARGET_PREFIXES) {
                        if (className.startsWith(prefix)) {
                            return true;
                        }
                    }
                    return false;
                },
                DEFAULT_TARGET_METHODS::contains);
    }

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (className == null || classfileBuffer == null) {
            return null;
        }
        if (loader != null && loader.getResource("dev/voxelc/api/ProbeHooks.class") == null) {
            return null;
        }
        String binaryName = className.replace('/', '.');
        return transformClassBytes(binaryName, classfileBuffer);
    }

    /**
     * Transforms class bytes for {@code binaryClassName} if matched by the configured filters.
     *
     * @param binaryClassName dot-separated binary class name
     * @param classfileBuffer original class file bytes
     * @return transformed class bytes, or {@code null} if not targeted
     */
    public byte[] transformClassBytes(String binaryClassName, byte[] classfileBuffer) {
        Objects.requireNonNull(binaryClassName, "binaryClassName");
        Objects.requireNonNull(classfileBuffer, "classfileBuffer");
        if (!classNameFilter.test(binaryClassName)) {
            return null;
        }

        ClassFile classFile = ClassFile.of();
        ClassModel model = classFile.parse(classfileBuffer);
        ClassTransform classTransform =
                (classBuilder, classElement) -> {
                    if (classElement instanceof MethodModel methodModel
                            && shouldInstrument(methodModel)) {
                        String probeId =
                                binaryClassName + "#" + methodModel.methodName().stringValue();
                        int slotId = ProbeHooks.registerProbe(probeId);
                        classBuilder.transformMethod(
                                methodModel,
                                MethodTransform.transformingCode(probeCodeTransform(slotId)));
                    } else {
                        classBuilder.with(classElement);
                    }
                };
        return classFile.transformClass(model, classTransform);
    }

    private boolean shouldInstrument(MethodModel method) {
        String name = method.methodName().stringValue();
        if (ConstantDescs.INIT_NAME.equals(name) || ConstantDescs.CLASS_INIT_NAME.equals(name)) {
            return false;
        }
        int flags = method.flags().flagsMask();
        if ((flags
                        & (ClassFile.ACC_ABSTRACT
                                | ClassFile.ACC_NATIVE
                                | ClassFile.ACC_SYNTHETIC
                                | ClassFile.ACC_BRIDGE))
                != 0) {
            return false;
        }
        return methodNameFilter.test(name);
    }

    private static CodeTransform probeCodeTransform(int slotId) {
        return new CodeTransform() {
            private int startNanosSlot = -1;

            @Override
            public void atStart(CodeBuilder builder) {
                startNanosSlot = builder.allocateLocal(TypeKind.LONG);
                builder.loadConstant(slotId);
                builder.invokestatic(CD_ProbeHooks, "onMethodEnter", MTD_OnMethodEnterSlot);
                builder.lstore(startNanosSlot);
            }

            @Override
            public void accept(CodeBuilder builder, CodeElement element) {
                if (element instanceof ReturnInstruction || element instanceof ThrowInstruction) {
                    builder.loadConstant(slotId);
                    builder.lload(startNanosSlot);
                    builder.invokestatic(CD_ProbeHooks, "onMethodExit", MTD_OnMethodExitSlot);
                }
                builder.with(element);
            }
        };
    }
}
