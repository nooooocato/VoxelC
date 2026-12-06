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

    /**
     * Wraps an {@link AutomationHostBridge} instance loaded by an isolated {@link ClassLoader}.
     *
     * @param delegate non-null foreign bridge instance
     */
    public ForeignAutomationHostBridge(Object delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        try {
            Class<?> cls = delegate.getClass();
            this.isAvailableMethod = cls.getMethod("isAvailable");
            this.statusJsonMethod = cls.getMethod("statusJson");
            this.executeAsyncMethod = cls.getMethod("executeAsync", String.class, String.class, long.class);
            this.isAvailableMethod.setAccessible(true);
            this.statusJsonMethod.setAccessible(true);
            this.executeAsyncMethod.setAccessible(true);
            Method portMethod;
            try {
                portMethod = cls.getMethod("onInspectorPortChanged", int.class);
                portMethod.setAccessible(true);
            } catch (NoSuchMethodException _) {
                portMethod = null;
            }
            this.portChangedMethod = portMethod;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Incompatible foreign AutomationHostBridge", e);
        }
    }

    @Override
    public boolean isAvailable() {
        return (boolean) invokeUnchecked(isAvailableMethod);
    }

    @Override
    public String statusJson() {
        Object result = invokeUnchecked(statusJsonMethod);
        return result instanceof String s ? s : NO_OP_STATUS_JSON;
    }

    @Override
    @SuppressWarnings("unchecked")
    public CompletableFuture<String> executeAsync(String action, String requestJson, long timeoutMs) {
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
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(cause != null ? cause : e);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
