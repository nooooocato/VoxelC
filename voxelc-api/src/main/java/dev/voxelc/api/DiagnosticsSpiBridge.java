package dev.voxelc.api;

import java.lang.foreign.MemorySegment;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cross-ClassLoader bridge for {@link DiagnosticsSpi} using JVM-wide {@link System#getProperties()}
 * storage so bootstrap/app {@code voxelc-agent} and child-first {@code KnotClassLoader} mod code
 * share identical provider, telemetry, HUD, GPU reader, and control host state.
 */
final class DiagnosticsSpiBridge {

    private static final String REGISTRY_KEY = "dev.voxelc.api.DiagnosticsSpi.sharedState.v1";

    static final String KEY_PROVIDER = "provider";
    static final String KEY_PROVIDER_ID = "providerId";
    static final String KEY_TELEMETRY_SINK = "telemetrySink";
    static final String KEY_DETAILED_HUD = "detailedHudProvider";
    static final String KEY_GPU_READER = "gpuDiagnosticsReader";
    static final String KEY_SHADER_ISA_ENABLED = "shaderIsaInspectionEnabled";
    static final String KEY_SHADER_INSPECTION_SINK = "shaderInspectionSink";
    static final String KEY_CONTROL_HOST = "controlHostBridge";

    private static volatile Object cachedSinkSource;
    private static volatile TelemetrySink cachedSinkProxy;
    private static volatile Object cachedHudSource;
    private static volatile DetailedHudProvider cachedHudProxy;
    private static volatile Object cachedReaderSource;
    private static volatile GpuDiagnosticsReader cachedReaderProxy;
    private static volatile Object cachedHostSource;
    private static volatile ControlHostBridge cachedHostProxy;
    private static volatile Object cachedShaderSinkSource;
    private static volatile ShaderInspectionSink cachedShaderSinkProxy;

    private DiagnosticsSpiBridge() {
    }

    @SuppressWarnings("unchecked")
    static ConcurrentHashMap<String, Object> sharedState() {
        Properties props = System.getProperties();
        Object existing = props.get(REGISTRY_KEY);
        if (existing instanceof ConcurrentHashMap<?, ?> map) {
            return (ConcurrentHashMap<String, Object>) map;
        }
        synchronized (props) {
            existing = props.get(REGISTRY_KEY);
            if (existing instanceof ConcurrentHashMap<?, ?> map) {
                return (ConcurrentHashMap<String, Object>) map;
            }
            ConcurrentHashMap<String, Object> created = new ConcurrentHashMap<>();
            props.put(REGISTRY_KEY, created);
            return created;
        }
    }

    static TelemetrySink adaptTelemetrySink(Object raw) {
        if (raw == null) {
            return TelemetrySink.NO_OP;
        }
        if (raw instanceof TelemetrySink local) {
            return local;
        }
        if (raw == cachedSinkSource && cachedSinkProxy != null) {
            return cachedSinkProxy;
        }
        TelemetrySink proxy = new ForeignTelemetrySink(raw);
        cachedSinkSource = raw;
        cachedSinkProxy = proxy;
        return proxy;
    }

    static DetailedHudProvider adaptDetailedHud(Object raw) {
        if (raw == null) {
            return DetailedHudProvider.NO_OP;
        }
        if (raw instanceof DetailedHudProvider local) {
            return local;
        }
        if (raw == cachedHudSource && cachedHudProxy != null) {
            return cachedHudProxy;
        }
        DetailedHudProvider proxy = new ForeignDetailedHudProvider(raw);
        cachedHudSource = raw;
        cachedHudProxy = proxy;
        return proxy;
    }

    static GpuDiagnosticsReader adaptGpuReader(Object raw) {
        if (raw == null) {
            return GpuDiagnosticsReader.NO_OP;
        }
        if (raw instanceof GpuDiagnosticsReader local) {
            return local;
        }
        if (raw == cachedReaderSource && cachedReaderProxy != null) {
            return cachedReaderProxy;
        }
        GpuDiagnosticsReader proxy = new ForeignGpuReader(raw);
        cachedReaderSource = raw;
        cachedReaderProxy = proxy;
        return proxy;
    }

    static ControlHostBridge adaptControlHost(Object raw) {
        if (raw == null) {
            return ControlHostBridge.NO_OP;
        }
        if (raw instanceof ControlHostBridge local) {
            return local;
        }
        if (raw == cachedHostSource && cachedHostProxy != null) {
            return cachedHostProxy;
        }
        ControlHostBridge proxy = new ForeignControlHostBridge(raw);
        cachedHostSource = raw;
        cachedHostProxy = proxy;
        return proxy;
    }

    static ShaderInspectionSink adaptShaderInspectionSink(Object raw) {
        if (raw == null) {
            return ShaderInspectionSink.NO_OP;
        }
        if (raw instanceof ShaderInspectionSink local) {
            return local;
        }
        if (raw == cachedShaderSinkSource && cachedShaderSinkProxy != null) {
            return cachedShaderSinkProxy;
        }
        ShaderInspectionSink proxy = new ForeignShaderInspectionSink(raw);
        cachedShaderSinkSource = raw;
        cachedShaderSinkProxy = proxy;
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
            Class<?> targetHostIface = Class.forName(ControlHostBridge.class.getName(), false, targetLoader);
            Object adaptedHost = targetHostIface.isInstance(rawHost)
                    ? rawHost
                    : createForeignHostProxy(targetLoader, targetHostIface, rawHost);
            Method onAttach = rawProvider.getClass().getMethod("onAttach", targetHostIface);
            onAttach.setAccessible(true);
            onAttach.invoke(rawProvider, adaptedHost);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to invoke cross-ClassLoader DiagnosticsProvider.onAttach", e);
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
            throw new IllegalStateException("Failed to invoke cross-ClassLoader DiagnosticsProvider.onDetach", e);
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
        return Proxy.newProxyInstance(targetLoader, new Class<?>[]{targetHostIface}, (_, method, args) -> {
            String name = method.getName();
            if ("setViewMode".equals(name) && args != null && args.length == 1) {
                Object foreignMode = convertEnumByName(args[0], sourceHost.getClass().getClassLoader(), DebugViewMode.class.getName());
                Method target = findMethod(sourceHost.getClass(), "setViewMode", 1);
                return target.invoke(sourceHost, foreignMode);
            }
            Method target = findMethod(sourceHost.getClass(), name, args == null ? 0 : args.length);
            Object result = target.invoke(sourceHost, args);
            if ("viewMode".equals(name) && result != null) {
                return convertEnumByName(result, targetModeEnum);
            }
            return result;
        });
    }

    private static Object convertEnumByName(Object enumVal, ClassLoader targetLoader, String enumClassName)
            throws ClassNotFoundException {
        Class<?> targetEnum = Class.forName(enumClassName, false, targetLoader);
        return convertEnumByName(enumVal, targetEnum);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object convertEnumByName(Object enumVal, Class<?> targetEnum) {
        if (enumVal == null || targetEnum.isInstance(enumVal)) {
            return enumVal;
        }
        return Enum.valueOf((Class<Enum>) targetEnum, ((Enum<?>) enumVal).name());
    }

    private static Method findMethod(Class<?> type, String name, int paramCount) throws NoSuchMethodException {
        for (Method m : type.getMethods()) {
            if (name.equals(m.getName()) && m.getParameterCount() == paramCount) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name + "/" + paramCount);
    }

    private static Object convertRecordToForeignLoader(FrameTelemetryRecord rec, ClassLoader targetLoader)
            throws ReflectiveOperationException {
        Class<?> targetRecordClass = Class.forName(FrameTelemetryRecord.class.getName(), false, targetLoader);
        if (targetRecordClass.isInstance(rec)) {
            return rec;
        }
        Class<?> targetModeEnum = Class.forName(DebugViewMode.class.getName(), false, targetLoader);
        Class<?> targetHwClass = Class.forName(HardwareSnapshot.class.getName(), false, targetLoader);

        Object foreignMode = convertEnumByName(rec.viewMode(), targetModeEnum);
        HardwareSnapshot hw = rec.hardwareSnapshot();
        Object foreignHw = targetHwClass.getConstructors()[0].newInstance(
                hw.gpuName(), hw.vendorId(), hw.architectureTier(), hw.vulkanApiVersion(),
                hw.computeUnits(), hw.subgroupSize(), hw.maxSharedMemoryBytes(), hw.dedicatedVramBytes(),
                hw.shaderBufferInt64Atomics(), hw.shaderSharedInt64Atomics(), hw.bindlessTextures(),
                hw.subgroupSizeControl(), hw.microMaxPixels(), hw.microCutoutMaxPixels(),
                hw.heavyTileChunkQuads(), hw.rasterBatchSize(), hw.translucentBatchSize());

        return findRecordConstructor(targetRecordClass, 19).newInstance(
                rec.frameIndex(), foreignMode, rec.frameIntervalMs(), rec.cpuTotalMs(),
                rec.measuredPassesMask(), rec.passTimingsMs(), rec.diagnosticCounters(),
                rec.gpuTotalMs(), rec.gpuSpanMs(), rec.viewportWidth(), rec.viewportHeight(),
                rec.residentSections(), rec.activeSectionSlotBound(), rec.stagingUploadBytes(),
                rec.pcieCopyCount(), rec.pcieReadbackCopyCount(), rec.pcieReadbackBytes(),
                rec.rasterCountersAvailable(), foreignHw);
    }

    /**
     * Selects the canonical (non-shrinking) record constructor by component count.
     *
     * <p>A record may expose several public constructors once a backward-compatible overload is
     * added, so {@code getConstructors()[0]} is not a stable choice.
     *
     * @param recordClass target record class loaded by the foreign class loader
     * @param componentCount expected number of record components
     * @return matching constructor
     * @throws NoSuchMethodException if no public constructor has that arity
     */
    private static Constructor<?> findRecordConstructor(Class<?> recordClass, int componentCount)
            throws NoSuchMethodException {
        for (Constructor<?> constructor : recordClass.getConstructors()) {
            if (constructor.getParameterCount() == componentCount) {
                return constructor;
            }
        }
        throw new NoSuchMethodException(recordClass.getName() + " with " + componentCount + " components");
    }

    private static final class ForeignTelemetrySink implements TelemetrySink {
        private final Object delegate;
        private final Method isEnabledMethod;
        private final Method recordFrameMethod;
        private final Method recordSpanMethod;
        private final Method recordCounterMethod;

        private ForeignTelemetrySink(Object delegate) {
            this.delegate = delegate;
            try {
                Class<?> cls = delegate.getClass();
                this.isEnabledMethod = findMethod(cls, "isEnabled", 0);
                this.recordFrameMethod = findMethod(cls, "recordFrame", 1);
                this.recordSpanMethod = findMethod(cls, "recordSpan", 2);
                this.recordCounterMethod = findMethod(cls, "recordCounter", 2);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("Incompatible foreign TelemetrySink", e);
            }
        }

        @Override
        public boolean isEnabled() {
            try {
                return (boolean) isEnabledMethod.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void recordFrame(FrameTelemetryRecord record) {
            try {
                Object foreignRecord = convertRecordToForeignLoader(record, delegate.getClass().getClassLoader());
                recordFrameMethod.invoke(delegate, foreignRecord);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void recordSpan(String spanName, long durationNanos) {
            try {
                recordSpanMethod.invoke(delegate, spanName, durationNanos);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void recordCounter(String counterName, long delta) {
            try {
                recordCounterMethod.invoke(delegate, counterName, delta);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class ForeignDetailedHudProvider implements DetailedHudProvider {
        private final Object delegate;
        private final Method isAvailableMethod;
        private final Method buildLinesMethod;

        private ForeignDetailedHudProvider(Object delegate) {
            this.delegate = delegate;
            try {
                Class<?> cls = delegate.getClass();
                this.isAvailableMethod = findMethod(cls, "isAvailable", 0);
                this.buildLinesMethod = findMethod(cls, "buildDetailedLines", 0);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("Incompatible foreign DetailedHudProvider", e);
            }
        }

        @Override
        public boolean isAvailable() {
            try {
                return (boolean) isAvailableMethod.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<String> buildDetailedLines() {
            try {
                return (List<String>) buildLinesMethod.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class ForeignGpuReader implements GpuDiagnosticsReader {
        private final Object delegate;
        private final Method isAvailableMethod;
        private final Method readCounterMethod;
        private final Method readAllCountersMethod;
        private final Method readTimestampMethod;

        private ForeignGpuReader(Object delegate) {
            this.delegate = delegate;
            try {
                Class<?> cls = delegate.getClass();
                this.isAvailableMethod = findMethod(cls, "isAvailable", 0);
                this.readCounterMethod = findMethod(cls, "readCounter", 2);
                this.readAllCountersMethod = findMethod(cls, "readAllCounters", 2);
                this.readTimestampMethod = findMethod(cls, "readTimestamp", 2);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("Incompatible foreign GpuDiagnosticsReader", e);
            }
        }

        @Override
        public boolean isAvailable() {
            try {
                return (boolean) isAvailableMethod.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public int readCounter(MemorySegment segment, int counterIndex) {
            try {
                return (int) readCounterMethod.invoke(delegate, segment, counterIndex);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public int readAllCounters(MemorySegment segment, int[] destination) {
            try {
                return (int) readAllCountersMethod.invoke(delegate, segment, destination);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public long readTimestamp(MemorySegment segment, int queryIndex) {
            try {
                return (long) readTimestampMethod.invoke(delegate, segment, queryIndex);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class ForeignControlHostBridge implements ControlHostBridge {
        private final Object delegate;
        private final Method viewModeMethod;
        private final Method setViewModeMethod;
        private final Method suppressionMethod;
        private final Method rebuildMethod;
        private final Method reloadMethod;
        private final Method resetMethod;
        private final Method configValuesMethod;
        private final Method configDefaultsMethod;
        private final Method applyPatchMethod;
        private final Method inspectCrosshairMethod;

        private ForeignControlHostBridge(Object delegate) {
            this.delegate = delegate;
            try {
                Class<?> cls = delegate.getClass();
                this.viewModeMethod = findMethod(cls, "viewMode", 0);
                this.setViewModeMethod = findMethod(cls, "setViewMode", 1);
                this.suppressionMethod = findMethod(cls, "isVanillaSuppressionEffective", 0);
                this.rebuildMethod = findMethod(cls, "rebuildSections", 0);
                this.reloadMethod = findMethod(cls, "reloadShaders", 0);
                this.resetMethod = findMethod(cls, "resetDefaults", 0);
                this.configValuesMethod = findMethod(cls, "configValues", 0);
                this.configDefaultsMethod = findMethod(cls, "configDefaults", 0);
                this.applyPatchMethod = findMethod(cls, "applyConfigPatch", 1);
                Method inspectMethod;
                try {
                    inspectMethod = findMethod(cls, "inspectCrosshair", 0);
                } catch (NoSuchMethodException _) {
                    inspectMethod = null;
                }
                this.inspectCrosshairMethod = inspectMethod;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("Incompatible foreign ControlHostBridge", e);
            }
        }

        @Override
        public DebugViewMode viewMode() {
            try {
                Object val = viewModeMethod.invoke(delegate);
                return (DebugViewMode) convertEnumByName(val, DebugViewMode.class);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void setViewMode(DebugViewMode mode) {
            try {
                Object foreignMode = convertEnumByName(
                        mode, delegate.getClass().getClassLoader(), DebugViewMode.class.getName());
                setViewModeMethod.invoke(delegate, foreignMode);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean isVanillaSuppressionEffective() {
            return invokeBool(suppressionMethod);
        }

        @Override
        public boolean rebuildSections() {
            return invokeBool(rebuildMethod);
        }

        @Override
        public boolean reloadShaders() {
            return invokeBool(reloadMethod);
        }

        @Override
        public boolean resetDefaults() {
            return invokeBool(resetMethod);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Map<String, Object> configValues() {
            try {
                return (Map<String, Object>) configValuesMethod.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public Map<String, Object> configDefaults() {
            try {
                return (Map<String, Object>) configDefaultsMethod.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean applyConfigPatch(Map<String, Object> patch) {
            try {
                Map<String, Object> converted = new LinkedHashMap<>(patch.size());
                ClassLoader targetLoader = delegate.getClass().getClassLoader();
                for (Map.Entry<String, Object> entry : patch.entrySet()) {
                    Object val = entry.getValue();
                    if (val instanceof DebugViewMode mode) {
                        val = convertEnumByName(mode, targetLoader, DebugViewMode.class.getName());
                    }
                    converted.put(entry.getKey(), val);
                }
                return (boolean) applyPatchMethod.invoke(delegate, converted);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException(cause != null ? cause : e);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public String inspectCrosshair() {
            if (inspectCrosshairMethod == null) {
                return "";
            }
            try {
                Object result = inspectCrosshairMethod.invoke(delegate);
                return result instanceof String s ? s : "";
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException(cause != null ? cause : e);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        private boolean invokeBool(Method m) {
            try {
                return (boolean) m.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class ForeignShaderInspectionSink implements ShaderInspectionSink {
        private final Object delegate;
        private final Method publishReportMethod;
        private final Method clearReportsMethod;
        private final Constructor<?> foreignReportCtor;
        private final Constructor<?> foreignStatCtor;
        private final Constructor<?> foreignIrCtor;

        private ForeignShaderInspectionSink(Object delegate) {
            this.delegate = delegate;
            try {
                ClassLoader cl = delegate.getClass().getClassLoader();
                Class<?> reportCls = Class.forName(PipelineExecutableReport.class.getName(), false, cl);
                Class<?> statCls = Class.forName(ExecutableStatistic.class.getName(), false, cl);
                Class<?> irCls = Class.forName(InternalRepresentation.class.getName(), false, cl);
                this.publishReportMethod = delegate.getClass().getMethod("publishReport", reportCls);
                this.publishReportMethod.setAccessible(true);
                this.clearReportsMethod = delegate.getClass().getMethod("clearReports");
                this.clearReportsMethod.setAccessible(true);
                this.foreignStatCtor = statCls.getConstructor(
                        String.class, String.class, String.class, String.class);
                this.foreignIrCtor = irCls.getConstructor(
                        String.class, String.class, boolean.class, String.class, byte[].class);
                this.foreignReportCtor = reportCls.getConstructor(
                        String.class, String.class, String.class, int.class, List.class, List.class);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Incompatible foreign ShaderInspectionSink", e);
            }
        }

        @Override
        public void publishReport(PipelineExecutableReport report) {
            if (report == null) {
                return;
            }
            try {
                List<Object> stats = new java.util.ArrayList<>(report.statistics().size());
                for (ExecutableStatistic s : report.statistics()) {
                    stats.add(foreignStatCtor.newInstance(s.name(), s.description(), s.format(), s.value()));
                }
                List<Object> irs = new java.util.ArrayList<>(report.internalRepresentations().size());
                for (InternalRepresentation ir : report.internalRepresentations()) {
                    irs.add(foreignIrCtor.newInstance(
                            ir.name(), ir.description(), ir.isText(), ir.text(), ir.data()));
                }
                Object foreignReport = foreignReportCtor.newInstance(
                        report.passName(), report.executableName(), report.stages(),
                        report.subgroupSize(), stats, irs);
                publishReportMethod.invoke(delegate, foreignReport);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to forward PipelineExecutableReport across ClassLoaders", e);
            }
        }

        @Override
        public void clearReports() {
            try {
                clearReportsMethod.invoke(delegate);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to clear foreign ShaderInspectionSink", e);
            }
        }
    }
}
