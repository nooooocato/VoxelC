package dev.voxelc.agent.inspector;

import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JBR DCEVM-aware runtime class hot-reloader backed by {@link Instrumentation#redefineClasses}.
 *
 * <p>Validates every class file with JDK 25's built-in {@link ClassFile} API, atomically aborts
 * batches containing {@code @Mixin} classes with an explicit {@code needsRestart} report, and
 * catches JVM redefinition rejections cleanly instead of crashing the live client.
 */
public final class ClassHotReloader {

    /** Maximum permitted {@code .class} file size (4 MiB). */
    public static final long MAX_CLASS_FILE_BYTES = 4L * 1024L * 1024L;

    private static final String ENHANCED_REDEF_FLAG = "-XX:+AllowEnhancedClassRedefinition";
    private static final String MIXIN_DESCRIPTOR = "Lorg/spongepowered/asm/mixin/Mixin;";

    /**
     * Single class hot-reload input backed either by in-memory bytecode or a local {@code .class}
     * file.
     *
     * @param className binary Java class name (e.g. {@code dev.voxelc.core.Foo} or {@code
     *     Foo$Inner})
     * @param bytecode raw JVM classfile bytes (may be {@code null} if {@code classFile} is
     *     supplied)
     * @param classFile path to compiled {@code .class} file (may be {@code null} if {@code
     *     bytecode} is supplied)
     */
    public record RedefineEntry(String className, byte[] bytecode, Path classFile) {
        public RedefineEntry {
            bytecode = bytecode == null ? null : bytecode.clone();
        }

        @Override
        public byte[] bytecode() {
            return bytecode == null ? null : bytecode.clone();
        }

        public static RedefineEntry fromBytes(String className, byte[] bytecode) {
            return new RedefineEntry(className, bytecode, null);
        }

        public static RedefineEntry fromFile(String className, Path classFile) {
            return new RedefineEntry(className, null, classFile);
        }
    }

    /** Structured outcome of an atomic {@link #redefine(List)} batch. */
    public record ReloadResult(
            boolean ok,
            boolean needsRestart,
            int redefinedCount,
            List<String> redefined,
            List<String> notLoaded,
            List<String> restartReasons,
            String error,
            long durationMs,
            boolean enhancedRedefinitionFlag) {
        public ReloadResult {
            redefined = redefined == null ? List.of() : List.copyOf(redefined);
            notLoaded = notLoaded == null ? List.of() : List.copyOf(notLoaded);
            restartReasons = restartReasons == null ? List.of() : List.copyOf(restartReasons);
        }
    }

    /** Live JVM hot-reload capability snapshot returned by {@code GET /api/agent/hot-reload}. */
    public record CapabilityStatus(
            boolean agentAttached,
            boolean redefineSupported,
            boolean enhancedRedefinitionFlag,
            long reloadCount) {}

    private record ValidatedEntry(String className, byte[] bytes, boolean mixin) {}

    private final Instrumentation instrumentation;
    private final boolean enhancedRedefinitionFlag;
    private final AtomicLong reloadCount = new AtomicLong();
    private final Object redefineLock = new Object();

    public ClassHotReloader(Instrumentation instrumentation) {
        this(instrumentation, detectEnhancedRedefinitionFlag());
    }

    public ClassHotReloader(Instrumentation instrumentation, boolean enhancedRedefinitionFlag) {
        this.instrumentation = instrumentation;
        this.enhancedRedefinitionFlag = enhancedRedefinitionFlag;
    }

    /**
     * @return whether the active JVM was started with {@code -XX:+AllowEnhancedClassRedefinition}.
     */
    public static boolean detectEnhancedRedefinitionFlag() {
        List<String> vmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
        for (String arg : vmArgs) {
            if (ENHANCED_REDEF_FLAG.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Detects whether a class is a Sponge/Fabric Mixin either by {@code .mixin.} package convention
     * or by inspecting class-level {@code @org.spongepowered.asm.mixin.Mixin} annotations via JDK
     * 25 {@link ClassFile}.
     */
    public static boolean isMixinClass(String className, byte[] bytecode) {
        if (hasMixinPackageSegment(className)) {
            return true;
        }
        if (bytecode == null || bytecode.length == 0) {
            return false;
        }
        ClassModel model = parseClassModel(bytecode, className);
        return hasMixinAnnotation(model);
    }

    /**
     * @return current hot-reload capability and cumulative successful batch count.
     */
    public CapabilityStatus capabilityStatus() {
        boolean attached = instrumentation != null;
        boolean supported = attached && instrumentation.isRedefineClassesSupported();
        return new CapabilityStatus(
                attached, supported, enhancedRedefinitionFlag, reloadCount.get());
    }

    /**
     * Validates and atomically redefines all loaded classes in {@code entries}.
     *
     * @throws IllegalArgumentException if any entry has an invalid class name, missing/unreadable
     *     {@code .class} file, corrupt bytecode, or mismatched internal name
     */
    public ReloadResult redefine(List<RedefineEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        long startNanos = System.nanoTime();
        if (entries.isEmpty()) {
            return new ReloadResult(
                    true,
                    false,
                    0,
                    List.of(),
                    List.of(),
                    List.of(),
                    null,
                    elapsedMs(startNanos),
                    enhancedRedefinitionFlag);
        }

        List<ValidatedEntry> validated = new ArrayList<>(entries.size());
        Set<String> seenNames = new HashSet<>(entries.size());
        for (RedefineEntry entry : entries) {
            ValidatedEntry item = validateEntry(entry);
            if (!seenNames.add(item.className())) {
                throw new IllegalArgumentException(
                        "Duplicate className in hot-reload batch: " + item.className());
            }
            validated.add(item);
        }

        synchronized (redefineLock) {
            if (instrumentation == null || !instrumentation.isRedefineClassesSupported()) {
                return new ReloadResult(
                        false,
                        true,
                        0,
                        List.of(),
                        List.of(),
                        List.of("redefine_not_supported"),
                        "JVM Instrumentation is unavailable or does not support class redefinition",
                        elapsedMs(startNanos),
                        enhancedRedefinitionFlag);
            }

            List<String> mixinReasons = new ArrayList<>();
            for (ValidatedEntry item : validated) {
                if (item.mixin()) {
                    mixinReasons.add("mixin_class:" + item.className());
                }
            }
            if (!mixinReasons.isEmpty()) {
                return new ReloadResult(
                        false,
                        true,
                        0,
                        List.of(),
                        List.of(),
                        mixinReasons,
                        "Mixin classes cannot be safely hot-redefined after weave; restart client",
                        elapsedMs(startNanos),
                        enhancedRedefinitionFlag);
            }

            Map<String, List<Class<?>>> loadedByName =
                    indexLoadedClasses(instrumentation.getAllLoadedClasses());
            List<ClassDefinition> definitions = new ArrayList<>();
            List<String> redefinedNames = new ArrayList<>();
            List<String> notLoadedNames = new ArrayList<>();
            for (ValidatedEntry item : validated) {
                List<Class<?>> matches = loadedByName.get(item.className());
                if (matches == null || matches.isEmpty()) {
                    notLoadedNames.add(item.className());
                    continue;
                }
                for (Class<?> cls : matches) {
                    definitions.add(new ClassDefinition(cls, item.bytes()));
                }
                redefinedNames.add(item.className());
            }

            if (definitions.isEmpty()) {
                return new ReloadResult(
                        true,
                        false,
                        0,
                        List.of(),
                        notLoadedNames,
                        List.of(),
                        null,
                        elapsedMs(startNanos),
                        enhancedRedefinitionFlag);
            }

            try {
                instrumentation.redefineClasses(definitions.toArray(ClassDefinition[]::new));
            } catch (UnsupportedOperationException
                    | LinkageError
                    | ClassNotFoundException
                    | UnmodifiableClassException ex) {
                String reason = "jvm_redefine_rejected:" + ex.getClass().getSimpleName();
                String msg =
                        ex.getMessage() == null || ex.getMessage().isBlank()
                                ? ex.getClass().getName()
                                : ex.getClass().getSimpleName() + ": " + ex.getMessage();
                return new ReloadResult(
                        false,
                        true,
                        0,
                        List.of(),
                        notLoadedNames,
                        List.of(reason),
                        msg,
                        elapsedMs(startNanos),
                        enhancedRedefinitionFlag);
            }

            reloadCount.incrementAndGet();
            return new ReloadResult(
                    true,
                    false,
                    redefinedNames.size(),
                    redefinedNames,
                    notLoadedNames,
                    List.of(),
                    null,
                    elapsedMs(startNanos),
                    enhancedRedefinitionFlag);
        }
    }

    private static ValidatedEntry validateEntry(RedefineEntry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("RedefineEntry must not be null");
        }
        String className = validateClassName(entry.className());
        byte[] bytes = resolveBytes(entry, className);
        ClassModel model = parseClassModel(bytes, className);
        String actualBinaryName = model.thisClass().asInternalName().replace('/', '.');
        if (!className.equals(actualBinaryName)) {
            throw new IllegalArgumentException(
                    "Class name mismatch: declared '"
                            + className
                            + "' but bytecode defines '"
                            + actualBinaryName
                            + "'");
        }
        boolean mixin = hasMixinPackageSegment(className) || hasMixinAnnotation(model);
        return new ValidatedEntry(className, bytes, mixin);
    }

    private static String validateClassName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("className must not be null or blank");
        }
        String trimmed = raw.trim();
        if (!trimmed.equals(raw)
                || trimmed.contains("/")
                || trimmed.contains("\\")
                || trimmed.contains("..")
                || trimmed.startsWith(".")
                || trimmed.endsWith(".")) {
            throw new IllegalArgumentException("Invalid binary className: " + raw);
        }
        String[] parts = trimmed.split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty() || !Character.isJavaIdentifierStart(part.charAt(0))) {
                throw new IllegalArgumentException(
                        "Invalid identifier segment in className: " + raw);
            }
            for (int i = 1; i < part.length(); i++) {
                if (!Character.isJavaIdentifierPart(part.charAt(i))) {
                    throw new IllegalArgumentException("Invalid character in className: " + raw);
                }
            }
        }
        return trimmed;
    }

    private static byte[] resolveBytes(RedefineEntry entry, String className) {
        byte[] inlineBytes = entry.bytecode();
        Path file = entry.classFile();
        if (inlineBytes != null && file != null) {
            throw new IllegalArgumentException(
                    "Entry for " + className + " must not provide both bytecode and classFile");
        }
        if (inlineBytes != null) {
            if (inlineBytes.length == 0 || inlineBytes.length > MAX_CLASS_FILE_BYTES) {
                throw new IllegalArgumentException("Invalid bytecode length for " + className);
            }
            return inlineBytes;
        }
        if (file == null) {
            throw new IllegalArgumentException(
                    "Entry for " + className + " must provide bytecode or classFile");
        }
        Path fileName = file.getFileName();
        if (fileName == null || !fileName.toString().endsWith(".class")) {
            throw new IllegalArgumentException("classFile must end with .class: " + file);
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException(
                    "classFile does not exist or is not a regular file: " + file);
        }
        try {
            long size = Files.size(file);
            if (size <= 0L || size > MAX_CLASS_FILE_BYTES) {
                throw new IllegalArgumentException(
                        "classFile size out of bounds (" + size + " bytes): " + file);
            }
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length == 0 || bytes.length > MAX_CLASS_FILE_BYTES) {
                throw new IllegalArgumentException(
                        "classFile size out of bounds (" + bytes.length + " bytes): " + file);
            }
            return bytes;
        } catch (IOException ex) {
            throw new IllegalArgumentException(
                    "Failed to read classFile " + file + ": " + ex.getMessage(), ex);
        }
    }

    private static ClassModel parseClassModel(byte[] bytecode, String className) {
        if (bytecode.length < 4
                || (bytecode[0] & 0xFF) != 0xCA
                || (bytecode[1] & 0xFF) != 0xFE
                || (bytecode[2] & 0xFF) != 0xBA
                || (bytecode[3] & 0xFF) != 0xBE) {
            throw new IllegalArgumentException("Invalid classfile magic header for " + className);
        }
        try {
            return ClassFile.of().parse(bytecode);
        } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
            throw new IllegalArgumentException(
                    "Corrupt bytecode for " + className + ": " + ex.getMessage(), ex);
        }
    }

    private static boolean hasMixinPackageSegment(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        return className.contains(".mixin.") || className.startsWith("mixin.");
    }

    private static boolean hasMixinAnnotation(ClassModel model) {
        RuntimeInvisibleAnnotationsAttribute invisible =
                model.findAttribute(Attributes.runtimeInvisibleAnnotations()).orElse(null);
        if (invisible != null && containsMixinDescriptor(invisible.annotations())) {
            return true;
        }
        RuntimeVisibleAnnotationsAttribute visible =
                model.findAttribute(Attributes.runtimeVisibleAnnotations()).orElse(null);
        return visible != null && containsMixinDescriptor(visible.annotations());
    }

    private static boolean containsMixinDescriptor(List<Annotation> annotations) {
        for (Annotation ann : annotations) {
            if (MIXIN_DESCRIPTOR.equals(ann.className().stringValue())) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, List<Class<?>>> indexLoadedClasses(Class<?>[] loaded) {
        Map<String, List<Class<?>>> map = new HashMap<>();
        if (loaded == null) {
            return map;
        }
        for (Class<?> cls : loaded) {
            if (cls == null || cls.isPrimitive() || cls.isArray()) {
                continue;
            }
            map.computeIfAbsent(cls.getName(), _ -> new ArrayList<>(1)).add(cls);
        }
        return map;
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
