package dev.voxelc.api;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Cross-ClassLoader {@link ShaderInspectionSink} adapter converting {@link
 * PipelineExecutableReport}, {@link ExecutableStatistic}, {@link InternalRepresentation}, and
 * {@link PipelineCompileConfig} records across ClassLoader boundaries.
 */
final class ForeignShaderInspectionSink implements ShaderInspectionSink {

    private final Object delegate;
    private final Method publishReportMethod;
    private final Method clearReportsMethod;
    private final Method publishCompileConfigMethod;
    private final Constructor<?> foreignReportCtor;
    private final Constructor<?> foreignStatCtor;
    private final Constructor<?> foreignIrCtor;
    private final Constructor<?> foreignCompileConfigCtor;

    ForeignShaderInspectionSink(Object delegate) {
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
            this.foreignStatCtor =
                    statCls.getConstructor(String.class, String.class, String.class, String.class);
            this.foreignIrCtor =
                    irCls.getConstructor(
                            String.class, String.class, boolean.class, String.class, byte[].class);
            this.foreignReportCtor =
                    reportCls.getConstructor(
                            String.class,
                            String.class,
                            String.class,
                            int.class,
                            List.class,
                            List.class);
            Method resolvedConfigMethod = null;
            Constructor<?> resolvedConfigCtor = null;
            try {
                Class<?> cfgCls = Class.forName(PipelineCompileConfig.class.getName(), false, cl);
                resolvedConfigMethod =
                        delegate.getClass().getMethod("publishCompileConfig", cfgCls);
                resolvedConfigMethod.setAccessible(true);
                resolvedConfigCtor = cfgCls.getConstructor(String.class, Map.class, Map.class);
            } catch (ClassNotFoundException | NoSuchMethodException _) {
                // Foreign ShaderInspectionSink predates publishCompileConfig; treat as no-op.
            }
            this.publishCompileConfigMethod = resolvedConfigMethod;
            this.foreignCompileConfigCtor = resolvedConfigCtor;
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
            List<Object> stats = new ArrayList<>(report.statistics().size());
            for (ExecutableStatistic s : report.statistics()) {
                stats.add(
                        foreignStatCtor.newInstance(
                                s.name(), s.description(), s.format(), s.value()));
            }
            List<Object> irs = new ArrayList<>(report.internalRepresentations().size());
            for (InternalRepresentation ir : report.internalRepresentations()) {
                irs.add(
                        foreignIrCtor.newInstance(
                                ir.name(), ir.description(), ir.isText(), ir.text(), ir.data()));
            }
            Object foreignReport =
                    foreignReportCtor.newInstance(
                            report.passName(),
                            report.executableName(),
                            report.stages(),
                            report.subgroupSize(),
                            stats,
                            irs);
            publishReportMethod.invoke(delegate, foreignReport);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Failed to forward PipelineExecutableReport across ClassLoaders", e);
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

    @Override
    public void publishCompileConfig(PipelineCompileConfig config) {
        if (config == null
                || publishCompileConfigMethod == null
                || foreignCompileConfigCtor == null) {
            return;
        }
        try {
            Object foreignConfig =
                    foreignCompileConfigCtor.newInstance(
                            config.backendProfile(),
                            config.compileMacros(),
                            config.specConstants());
            publishCompileConfigMethod.invoke(delegate, foreignConfig);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Failed to forward PipelineCompileConfig across ClassLoaders", e);
        }
    }
}
