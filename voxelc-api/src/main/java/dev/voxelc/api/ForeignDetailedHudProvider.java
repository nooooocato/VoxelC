package dev.voxelc.api;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Cross-ClassLoader {@link DetailedHudProvider} adapter forwarding F7 HUD line queries to a
 * foreign {@link ClassLoader}'s provider implementation.
 */
final class ForeignDetailedHudProvider implements DetailedHudProvider {

    private final Object delegate;
    private final Method isAvailableMethod;
    private final Method buildLinesMethod;

    ForeignDetailedHudProvider(Object delegate) {
        this.delegate = delegate;
        try {
            Class<?> cls = delegate.getClass();
            this.isAvailableMethod = DiagnosticsSpiBridge.findMethod(cls, "isAvailable", 0);
            this.buildLinesMethod = DiagnosticsSpiBridge.findMethod(cls, "buildDetailedLines", 0);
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
