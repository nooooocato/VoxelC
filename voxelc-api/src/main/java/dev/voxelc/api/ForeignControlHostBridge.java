package dev.voxelc.api;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cross-ClassLoader {@link ControlHostBridge} adapter translating {@link DebugViewMode} enums and
 * runtime control actions between the agent and child-first mod {@link ClassLoader}s.
 */
final class ForeignControlHostBridge implements ControlHostBridge {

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

    ForeignControlHostBridge(Object delegate) {
        this.delegate = delegate;
        try {
            Class<?> cls = delegate.getClass();
            this.viewModeMethod = DiagnosticsSpiBridge.findMethod(cls, "viewMode", 0);
            this.setViewModeMethod = DiagnosticsSpiBridge.findMethod(cls, "setViewMode", 1);
            this.suppressionMethod = DiagnosticsSpiBridge.findMethod(cls, "isVanillaSuppressionEffective", 0);
            this.rebuildMethod = DiagnosticsSpiBridge.findMethod(cls, "rebuildSections", 0);
            this.reloadMethod = DiagnosticsSpiBridge.findMethod(cls, "reloadShaders", 0);
            this.resetMethod = DiagnosticsSpiBridge.findMethod(cls, "resetDefaults", 0);
            this.configValuesMethod = DiagnosticsSpiBridge.findMethod(cls, "configValues", 0);
            this.configDefaultsMethod = DiagnosticsSpiBridge.findMethod(cls, "configDefaults", 0);
            this.applyPatchMethod = DiagnosticsSpiBridge.findMethod(cls, "applyConfigPatch", 1);
            Method inspectMethod;
            try {
                inspectMethod = DiagnosticsSpiBridge.findMethod(cls, "inspectCrosshair", 0);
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
            return (DebugViewMode) DiagnosticsSpiBridge.convertEnumByName(val, DebugViewMode.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void setViewMode(DebugViewMode mode) {
        try {
            Object foreignMode = DiagnosticsSpiBridge.convertEnumByName(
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
                    val = DiagnosticsSpiBridge.convertEnumByName(mode, targetLoader, DebugViewMode.class.getName());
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
