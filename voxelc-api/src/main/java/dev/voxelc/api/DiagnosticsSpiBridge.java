package dev.voxelc.api;

import dev.voxelc.api.automation.AutomationHostBridge;
import dev.voxelc.api.automation.ForeignAutomationHostBridge;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cross-ClassLoader bridge for {@link DiagnosticsSpi} using JVM-wide {@link System#getProperties()}
 * storage so bootstrap/app {@code voxelc-agent} and child-first {@code KnotClassLoader} mod code
 * share identical provider, telemetry, HUD, GPU reader, shader inspection, and control host state.
 */
final class DiagnosticsSpiBridge {

    private static final String REGISTRY_KEY = "dev.voxelc.api.DiagnosticsSpi.sharedState.v1";

    static final String KEY_PROVIDER = "provider";
    static final String KEY_PROVIDER_ID = "providerId";
    static final String KEY_TELEMETRY_SINK = "telemetrySink";
    static final String KEY_TELEMETRY_SINK_REF = "telemetrySinkRef";
    static final String KEY_DETAILED_HUD = "detailedHudProvider";
    static final String KEY_GPU_READER = "gpuDiagnosticsReader";
    static final String KEY_SHADER_ISA_ENABLED = "shaderIsaInspectionEnabled";
    static final String KEY_SHADER_INSPECTION_SINK = "shaderInspectionSink";
    static final String KEY_CONTROL_HOST = "controlHostBridge";
    static final String KEY_AUTOMATION_HOST = "automationHostBridge";
    static final String KEY_INSPECTOR_PORT = "inspectorBoundPort";

    private record CachedAdapter<T>(Object source, T proxy) {}

    private static volatile ConcurrentHashMap<String, Object> cachedSharedState;
    private static volatile AtomicReference<Object> cachedTelemetrySinkRef;
    private static volatile CachedAdapter<TelemetrySink> cachedSink;
    private static volatile CachedAdapter<DetailedHudProvider> cachedHud;
    private static volatile CachedAdapter<GpuDiagnosticsReader> cachedReader;
    private static volatile CachedAdapter<ControlHostBridge> cachedHost;
    private static volatile CachedAdapter<ShaderInspectionSink> cachedShaderSink;
    private static volatile CachedAdapter<AutomationHostBridge> cachedAutomationHost;
    private static volatile ForeignRecordConverter cachedRecordConverter;

    private static final MethodType RECORD_CTOR_TYPE =
            MethodType.methodType(
                    Object.class,
                    long.class,
                    Object.class,
                    double.class,
                    double.class,
                    int.class,
                    double[].class,
                    int[].class,
                    double.class,
                    double.class,
                    int.class,
                    int.class,
                    int.class,
                    int.class,
                    long.class,
                    int.class,
                    int.class,
                    long.class,
                    boolean.class,
                    Object.class,
                    int.class,
                    int.class);

    private static final class ForeignRecordConverter {
        final ClassLoader targetLoader;
        final Class<?> targetRecordClass;
        final Object[] foreignModes;
        final Constructor<?> hwCtor;
        final int hwParamCount;
        final Constructor<?> recordCtor;
        final MethodHandle recordCtorHandle;
        private volatile HardwareSnapshot lastLocalHw;
        private volatile Object lastForeignHw;

        ForeignRecordConverter(ClassLoader targetLoader) throws ReflectiveOperationException {
            this.targetLoader = targetLoader;
            this.targetRecordClass =
                    Class.forName(FrameTelemetryRecord.class.getName(), false, targetLoader);
            Class<?> targetModeEnum =
                    Class.forName(DebugViewMode.class.getName(), false, targetLoader);
            DebugViewMode[] localModes = DebugViewMode.values();
            this.foreignModes = new Object[localModes.length];
            for (int i = 0; i < localModes.length; i++) {
                this.foreignModes[i] = convertEnumByName(localModes[i], targetModeEnum);
            }
            Class<?> targetHwClass =
                    Class.forName(HardwareSnapshot.class.getName(), false, targetLoader);
            Constructor<?> resolvedHwCtor;
            int resolvedHwParams;
            try {
                resolvedHwCtor = findRecordConstructor(targetHwClass, 19);
                resolvedHwParams = 19;
            } catch (NoSuchMethodException _) {
                resolvedHwCtor = findRecordConstructor(targetHwClass, 18);
                resolvedHwParams = 18;
            }
            this.hwCtor = resolvedHwCtor;
            this.hwParamCount = resolvedHwParams;
            this.recordCtor = findRecordConstructor(targetRecordClass, 21);
            MethodHandle mh = null;
            try {
                mh =
                        MethodHandles.publicLookup()
                                .unreflectConstructor(this.recordCtor)
                                .asType(RECORD_CTOR_TYPE);
            } catch (IllegalAccessException | RuntimeException _) {
                mh = null;
            }
            this.recordCtorHandle = mh;
        }

        Object convert(FrameTelemetryRecord rec) throws ReflectiveOperationException {
            if (targetRecordClass.isInstance(rec)) {
                return rec;
            }
            DebugViewMode mode = rec.viewMode();
            Object foreignMode = mode != null ? foreignModes[mode.ordinal()] : null;
            Object foreignHw = convertHardwareSnapshot(rec.hardwareSnapshot());
            if (recordCtorHandle != null) {
                try {
                    return recordCtorHandle.invokeExact(
                            rec.frameIndex(),
                            foreignMode,
                            rec.frameIntervalMs(),
                            rec.cpuTotalMs(),
                            rec.measuredPassesMask(),
                            rec.passTimingsMs(),
                            rec.diagnosticCounters(),
                            rec.gpuTotalMs(),
                            rec.gpuSpanMs(),
                            rec.viewportWidth(),
                            rec.viewportHeight(),
                            rec.residentSections(),
                            rec.activeSectionSlotBound(),
                            rec.stagingUploadBytes(),
                            rec.pcieCopyCount(),
                            rec.pcieReadbackCopyCount(),
                            rec.pcieReadbackBytes(),
                            rec.rasterCountersAvailable(),
                            foreignHw,
                            rec.dynamicQuadCount(),
                            rec.handQuadCount());
                } catch (Throwable t) {
                    if (t instanceof Error err) {
                        throw err;
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    if (t instanceof ReflectiveOperationException roe) {
                        throw roe;
                    }
                    throw new IllegalStateException(
                            "Failed to invoke foreign FrameTelemetryRecord constructor", t);
                }
            }
            return recordCtor.newInstance(
                    rec.frameIndex(),
                    foreignMode,
                    rec.frameIntervalMs(),
                    rec.cpuTotalMs(),
                    rec.measuredPassesMask(),
                    rec.passTimingsMs(),
                    rec.diagnosticCounters(),
                    rec.gpuTotalMs(),
                    rec.gpuSpanMs(),
                    rec.viewportWidth(),
                    rec.viewportHeight(),
                    rec.residentSections(),
                    rec.activeSectionSlotBound(),
                    rec.stagingUploadBytes(),
                    rec.pcieCopyCount(),
                    rec.pcieReadbackCopyCount(),
                    rec.pcieReadbackBytes(),
                    rec.rasterCountersAvailable(),
                    foreignHw,
                    rec.dynamicQuadCount(),
                    rec.handQuadCount());
        }

        private Object convertHardwareSnapshot(HardwareSnapshot hw)
                throws ReflectiveOperationException {
            if (hw == null) {
                return null;
            }
            if (hw == lastLocalHw && lastForeignHw != null) {
                return lastForeignHw;
            }
            Object converted =
                    hwParamCount == 19
                            ? hwCtor.newInstance(
                                    hw.gpuName(),
                                    hw.vendorId(),
                                    hw.architectureTier(),
                                    hw.vulkanApiVersion(),
                                    hw.computeUnits(),
                                    hw.subgroupSize(),
                                    hw.maxSharedMemoryBytes(),
                                    hw.dedicatedVramBytes(),
                                    hw.shaderBufferInt64Atomics(),
                                    hw.shaderSharedInt64Atomics(),
                                    hw.bindlessTextures(),
                                    hw.subgroupSizeControl(),
                                    hw.samplerFilterMinmax(),
                                    hw.hasPackedDp4a(),
                                    hw.microMaxPixels(),
                                    hw.microCutoutMaxPixels(),
                                    hw.heavyTileChunkQuads(),
                                    hw.rasterBatchSize(),
                                    hw.translucentBatchSize())
                            : hwCtor.newInstance(
                                    hw.gpuName(),
                                    hw.vendorId(),
                                    hw.architectureTier(),
                                    hw.vulkanApiVersion(),
                                    hw.computeUnits(),
                                    hw.subgroupSize(),
                                    hw.maxSharedMemoryBytes(),
                                    hw.dedicatedVramBytes(),
                                    hw.shaderBufferInt64Atomics(),
                                    hw.shaderSharedInt64Atomics(),
                                    hw.bindlessTextures(),
                                    hw.subgroupSizeControl(),
                                    hw.samplerFilterMinmax(),
                                    hw.microMaxPixels(),
                                    hw.microCutoutMaxPixels(),
                                    hw.heavyTileChunkQuads(),
                                    hw.rasterBatchSize(),
                                    hw.translucentBatchSize());
            lastForeignHw = converted;
            lastLocalHw = hw;
            return converted;
        }
    }

    private DiagnosticsSpiBridge() {}

    static void clearCaches() {
        cachedSink = null;
        cachedHud = null;
        cachedReader = null;
        cachedHost = null;
        cachedShaderSink = null;
        cachedAutomationHost = null;
        cachedRecordConverter = null;
    }

    @SuppressWarnings("unchecked")
    static ConcurrentHashMap<String, Object> sharedState() {
        ConcurrentHashMap<String, Object> cached = cachedSharedState;
        if (cached != null) {
            return cached;
        }
        Properties props = System.getProperties();
        Object existing = props.get(REGISTRY_KEY);
        if (existing instanceof ConcurrentHashMap<?, ?> map) {
            ConcurrentHashMap<String, Object> typed = (ConcurrentHashMap<String, Object>) map;
            cachedSharedState = typed;
            return typed;
        }
        synchronized (props) {
            existing = props.get(REGISTRY_KEY);
            if (existing instanceof ConcurrentHashMap<?, ?> map) {
                ConcurrentHashMap<String, Object> typed = (ConcurrentHashMap<String, Object>) map;
                cachedSharedState = typed;
                return typed;
            }
            ConcurrentHashMap<String, Object> created = new ConcurrentHashMap<>();
            props.put(REGISTRY_KEY, created);
            cachedSharedState = created;
            return created;
        }
    }

    @SuppressWarnings("unchecked")
    static AtomicReference<Object> telemetrySinkRef(ConcurrentHashMap<String, Object> state) {
        AtomicReference<Object> ref = cachedTelemetrySinkRef;
        if (ref != null) {
            return ref;
        }
        AtomicReference<Object> resolved =
                (AtomicReference<Object>)
                        state.computeIfAbsent(
                                KEY_TELEMETRY_SINK_REF,
                                _ -> new AtomicReference<>(state.get(KEY_TELEMETRY_SINK)));
        cachedTelemetrySinkRef = resolved;
        return resolved;
    }

    static TelemetrySink fastTelemetrySink() {
        AtomicReference<Object> ref = cachedTelemetrySinkRef;
        if (ref == null) {
            ref = telemetrySinkRef(sharedState());
        }
        Object raw = ref.get();
        if (raw == null) {
            return TelemetrySink.NO_OP;
        }
        CachedAdapter<TelemetrySink> cached = cachedSink;
        if (cached != null && cached.source() == raw) {
            return cached.proxy();
        }
        return adaptTelemetrySink(raw);
    }

    static TelemetrySink adaptTelemetrySink(Object raw) {
        if (raw == null) {
            return TelemetrySink.NO_OP;
        }
        CachedAdapter<TelemetrySink> cached = cachedSink;
        if (cached != null && cached.source() == raw) {
            return cached.proxy();
        }
        TelemetrySink adapted =
                (raw instanceof TelemetrySink local) ? local : new ForeignTelemetrySink(raw);
        cachedSink = new CachedAdapter<>(raw, adapted);
        return adapted;
    }

    static DetailedHudProvider adaptDetailedHud(Object raw) {
        if (raw == null) {
            return DetailedHudProvider.NO_OP;
        }
        if (raw instanceof DetailedHudProvider local) {
            return local;
        }
        CachedAdapter<DetailedHudProvider> cached = cachedHud;
        if (cached != null && cached.source() == raw) {
            return cached.proxy();
        }
        DetailedHudProvider proxy = new ForeignDetailedHudProvider(raw);
        cachedHud = new CachedAdapter<>(raw, proxy);
        return proxy;
    }

    static GpuDiagnosticsReader adaptGpuReader(Object raw) {
        if (raw == null) {
            return GpuDiagnosticsReader.NO_OP;
        }
        if (raw instanceof GpuDiagnosticsReader local) {
            return local;
        }
        CachedAdapter<GpuDiagnosticsReader> cached = cachedReader;
        if (cached != null && cached.source() == raw) {
            return cached.proxy();
        }
        GpuDiagnosticsReader proxy = new ForeignGpuReader(raw);
        cachedReader = new CachedAdapter<>(raw, proxy);
        return proxy;
    }

    static ControlHostBridge adaptControlHost(Object raw) {
        if (raw == null) {
            return ControlHostBridge.NO_OP;
        }
        if (raw instanceof ControlHostBridge local) {
            return local;
        }
        CachedAdapter<ControlHostBridge> cached = cachedHost;
        if (cached != null && cached.source() == raw) {
            return cached.proxy();
        }
        ControlHostBridge proxy = new ForeignControlHostBridge(raw);
        cachedHost = new CachedAdapter<>(raw, proxy);
        return proxy;
    }

    static ShaderInspectionSink adaptShaderInspectionSink(Object raw) {
        if (raw == null) {
            return ShaderInspectionSink.NO_OP;
        }
        if (raw instanceof ShaderInspectionSink local) {
            return local;
        }
        CachedAdapter<ShaderInspectionSink> cached = cachedShaderSink;
        if (cached != null && cached.source() == raw) {
            return cached.proxy();
        }
        ShaderInspectionSink proxy = new ForeignShaderInspectionSink(raw);
        cachedShaderSink = new CachedAdapter<>(raw, proxy);
        return proxy;
    }

    static AutomationHostBridge adaptAutomationHost(Object raw) {
        if (raw == null) {
            return AutomationHostBridge.NO_OP;
        }
        if (raw instanceof AutomationHostBridge local) {
            return local;
        }
        CachedAdapter<AutomationHostBridge> cached = cachedAutomationHost;
        if (cached != null && cached.source() == raw) {
            return cached.proxy();
        }
        AutomationHostBridge proxy = new ForeignAutomationHostBridge(raw);
        cachedAutomationHost = new CachedAdapter<>(raw, proxy);
        return proxy;
    }

    static void invokeLifecycleAttach(Object rawProvider, Object rawHost) {
        if (rawProvider == null || rawHost == null || rawHost == ControlHostBridge.NO_OP) {
            return;
        }
        if (rawProvider instanceof DiagnosticsProvider localProvider) {
            localProvider.onAttach(adaptControlHost(rawHost));
            return;
        }
        try {
            ClassLoader targetLoader = rawProvider.getClass().getClassLoader();
            Class<?> targetHostIface =
                    Class.forName(ControlHostBridge.class.getName(), false, targetLoader);
            Object adaptedHost =
                    targetHostIface.isInstance(rawHost)
                            ? rawHost
                            : createForeignHostProxy(targetLoader, targetHostIface, rawHost);
            Method onAttach = rawProvider.getClass().getMethod("onAttach", targetHostIface);
            onAttach.setAccessible(true);
            onAttach.invoke(rawProvider, adaptedHost);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Failed to invoke cross-ClassLoader DiagnosticsProvider.onAttach", e);
        }
    }

    static void invokeLifecycleDetach(Object rawProvider) {
        if (rawProvider == null) {
            return;
        }
        if (rawProvider instanceof DiagnosticsProvider localProvider) {
            localProvider.onDetach();
            return;
        }
        try {
            Method onDetach = rawProvider.getClass().getMethod("onDetach");
            onDetach.setAccessible(true);
            onDetach.invoke(rawProvider);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Failed to invoke cross-ClassLoader DiagnosticsProvider.onDetach", e);
        }
    }

    private static Object createForeignHostProxy(
            ClassLoader targetLoader, Class<?> targetHostIface, Object sourceHost) {
        Class<?> targetModeEnum;
        try {
            targetModeEnum = Class.forName(DebugViewMode.class.getName(), false, targetLoader);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("DebugViewMode missing in target ClassLoader", e);
        }
        return Proxy.newProxyInstance(
                targetLoader,
                new Class<?>[] {targetHostIface},
                (_, method, args) -> {
                    String name = method.getName();
                    if ("setViewMode".equals(name) && args != null && args.length == 1) {
                        Object foreignMode =
                                convertEnumByName(
                                        args[0],
                                        sourceHost.getClass().getClassLoader(),
                                        DebugViewMode.class.getName());
                        Method target = findMethod(sourceHost.getClass(), "setViewMode", 1);
                        return target.invoke(sourceHost, foreignMode);
                    }
                    Method target =
                            findMethod(sourceHost.getClass(), name, args == null ? 0 : args.length);
                    Object result = target.invoke(sourceHost, args);
                    if ("viewMode".equals(name) && result != null) {
                        return convertEnumByName(result, targetModeEnum);
                    }
                    return result;
                });
    }

    static Object convertEnumByName(Object enumVal, ClassLoader targetLoader, String enumClassName)
            throws ClassNotFoundException {
        Class<?> targetEnum = Class.forName(enumClassName, false, targetLoader);
        return convertEnumByName(enumVal, targetEnum);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object convertEnumByName(Object enumVal, Class<?> targetEnum) {
        if (enumVal == null || targetEnum.isInstance(enumVal)) {
            return enumVal;
        }
        return Enum.valueOf((Class<Enum>) targetEnum, ((Enum<?>) enumVal).name());
    }

    static Method findMethod(Class<?> type, String name, int paramCount)
            throws NoSuchMethodException {
        for (Method m : type.getMethods()) {
            if (name.equals(m.getName()) && m.getParameterCount() == paramCount) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name + "/" + paramCount);
    }

    static Object convertRecordToForeignLoader(FrameTelemetryRecord rec, ClassLoader targetLoader)
            throws ReflectiveOperationException {
        if (targetLoader == FrameTelemetryRecord.class.getClassLoader()) {
            return rec;
        }
        ForeignRecordConverter converter = cachedRecordConverter;
        if (converter == null || converter.targetLoader != targetLoader) {
            converter = new ForeignRecordConverter(targetLoader);
            cachedRecordConverter = converter;
        }
        return converter.convert(rec);
    }

    /**
     * Selects the canonical record constructor by exact component count so constructor ordering
     * across JVM implementations or backward-compatible overloads never mis-selects a constructor.
     */
    static Constructor<?> findRecordConstructor(Class<?> recordClass, int componentCount)
            throws NoSuchMethodException {
        for (Constructor<?> constructor : recordClass.getConstructors()) {
            if (constructor.getParameterCount() == componentCount) {
                return constructor;
            }
        }
        throw new NoSuchMethodException(
                recordClass.getName() + " with " + componentCount + " components");
    }
}
