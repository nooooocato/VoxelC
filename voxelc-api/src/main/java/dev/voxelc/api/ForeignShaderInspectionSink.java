package dev.voxelc.api;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Cross-ClassLoader {@link ShaderInspectionSink} adapter converting {@link PipelineExecutableReport},
 * {@link ExecutableStatistic}, and {@link InternalRepresentation} records across ClassLoader boundaries.
 */
final class ForeignShaderInspectionSink implements ShaderInspectionSink {

    private final Object delegate;
    private final Method publishReportMethod;
    private final Method clearReportsMethod;
    private final Constructor<?> foreignReportCtor;
    private final Constructor<?> foreignStatCtor;
    private final Constructor<?> foreignIrCtor;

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
            List<Object> stats = new ArrayList<>(report.statistics().size());
            for (ExecutableStatistic s : report.statistics()) {
                stats.add(foreignStatCtor.newInstance(s.name(), s.description(), s.format(), s.value()));
            }
            List<Object> irs = new ArrayList<>(report.internalRepresentations().size());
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
