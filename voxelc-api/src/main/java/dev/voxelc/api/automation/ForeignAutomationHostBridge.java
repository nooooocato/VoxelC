package dev.voxelc.api.automation;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Compact cross-{@link ClassLoader} adapter for {@link AutomationHostBridge} requiring zero custom
 * DTO reflection because every signature exposes strictly {@code java.base} types.
 */
public final class ForeignAutomationHostBridge implements AutomationHostBridge {

    private final Object delegate;
    private final Method isAvailableMethod;
    private final Method statusJsonMethod;
    private final Method executeAsyncMethod;
    private final Method portChangedMethod;

    /** Wraps an {@link AutomationHostBridge} instance loaded by an isolated {@link ClassLoader}. */
    public ForeignAutomationHostBridge(Object delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        try {
            Class<?> iface = resolveForeignInterface(delegate.getClass());
            this.isAvailableMethod = iface.getMethod("isAvailable");
            this.statusJsonMethod = iface.getMethod("statusJson");
            this.executeAsyncMethod =
                    iface.getMethod("executeAsync", String.class, String.class, long.class);
            this.portChangedMethod = findOptionalMethod(iface, "onInspectorPortChanged", int.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Incompatible foreign AutomationHostBridge", e);
        }
    }

    private static Class<?> resolveForeignInterface(Class<?> implClass) {
        try {
            Class<?> fi =
                    Class.forName(
                            AutomationHostBridge.class.getName(),
                            false,
                            implClass.getClassLoader());
            return (fi.isInterface() && fi.isAssignableFrom(implClass)) ? fi : implClass;
        } catch (ClassNotFoundException _) {
            return implClass;
        }
    }

    private static Method findOptionalMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            return cls.getMethod(name, params);
        } catch (NoSuchMethodException _) {
            return null;
        }
    }

    @Override
    public boolean isAvailable() {
        return Boolean.TRUE.equals(invokeUnchecked(isAvailableMethod));
    }

    @Override
    public String statusJson() {
        Object result = invokeUnchecked(statusJsonMethod);
        return result instanceof String s ? s : NO_OP_STATUS_JSON;
    }

    @Override
    @SuppressWarnings("unchecked")
    public CompletableFuture<String> executeAsync(
            String action, String requestJson, long timeoutMs) {
        Object result = invokeUnchecked(executeAsyncMethod, action, requestJson, timeoutMs);
        return result instanceof CompletableFuture<?> future
                ? (CompletableFuture<String>) future
                : NO_OP_FUTURE;
    }

    @Override
    public void onInspectorPortChanged(int boundPort) {
        if (portChangedMethod != null) {
            invokeUnchecked(portChangedMethod, boundPort);
        }
    }

    private Object invokeUnchecked(Method method, Object... args) {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            switch (e.getCause()) {
                case RuntimeException re -> throw re;
                case Error err -> throw err;
                case Throwable cause -> throw new IllegalStateException(cause);
                case null -> throw new IllegalStateException(e);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
