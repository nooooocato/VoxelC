package dev.voxelc.api;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Cross-ClassLoader {@link ControlHostBridge} adapter translating {@link DebugViewMode} enums and
 * primitive {@code int[]}/{@code long} configuration payloads between the agent and child-first mod
 * {@link ClassLoader}s.
 */
final class ForeignControlHostBridge implements ControlHostBridge {

    private final Object delegate;
    private final Method viewModeMethod;
    private final Method setViewModeMethod;
    private final Method suppressionMethod;
    private final Method rebuildMethod;
    private final Method reloadMethod;
    private final Method resetMethod;
    private final Method configRawBitsMethod;
    private final Method configDefaultBitsMethod;
    private final Method configClampedMaskMethod;
    private final Method applyRawPatchMethod;
    private final Method inspectCrosshairMethod;

    ForeignControlHostBridge(Object delegate) {
        this.delegate = delegate;
        try {
            Class<?> cls = delegate.getClass();
            this.viewModeMethod = DiagnosticsSpiBridge.findMethod(cls, "viewMode", 0);
            this.setViewModeMethod = DiagnosticsSpiBridge.findMethod(cls, "setViewMode", 1);
            this.suppressionMethod =
                    DiagnosticsSpiBridge.findMethod(cls, "isVanillaSuppressionEffective", 0);
            this.rebuildMethod = DiagnosticsSpiBridge.findMethod(cls, "rebuildSections", 0);
            this.reloadMethod = DiagnosticsSpiBridge.findMethod(cls, "reloadShaders", 0);
            this.resetMethod = DiagnosticsSpiBridge.findMethod(cls, "resetDefaults", 0);
            this.configRawBitsMethod = DiagnosticsSpiBridge.findMethod(cls, "configRawBits", 0);
            this.configDefaultBitsMethod =
                    DiagnosticsSpiBridge.findMethod(cls, "configDefaultBits", 0);
            this.configClampedMaskMethod = findOptional(cls, "configClampedMask", 0);
            this.applyRawPatchMethod =
                    DiagnosticsSpiBridge.findMethod(cls, "applyConfigRawPatch", 2);
            this.inspectCrosshairMethod = findOptional(cls, "inspectCrosshair", 0);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Incompatible foreign ControlHostBridge", e);
        }
    }

    private static Method findOptional(Class<?> cls, String name, int paramCount) {
        try {
            return DiagnosticsSpiBridge.findMethod(cls, name, paramCount);
        } catch (NoSuchMethodException _) {
            return null;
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
            Object foreignMode =
                    DiagnosticsSpiBridge.convertEnumByName(
                            mode,
                            delegate.getClass().getClassLoader(),
                            DebugViewMode.class.getName());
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
    public int[] configRawBits() {
        try {
            return (int[]) configRawBitsMethod.invoke(delegate);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int[] configDefaultBits() {
        try {
            return (int[]) configDefaultBitsMethod.invoke(delegate);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public long configClampedMask() {
        if (configClampedMaskMethod == null) {
            return 0L;
        }
        try {
            return (long) configClampedMaskMethod.invoke(delegate);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
        try {
            return (boolean) applyRawPatchMethod.invoke(delegate, rawBits, presentMask);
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
