package dev.voxelc.api;

import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;

/**
 * Cross-ClassLoader {@link GpuDiagnosticsReader} adapter forwarding FFM counter and timestamp
 * readbacks to a foreign {@link ClassLoader}'s reader implementation.
 */
final class ForeignGpuReader implements GpuDiagnosticsReader {

    private final Object delegate;
    private final Method isAvailableMethod;
    private final Method readCounterMethod;
    private final Method readAllCountersMethod;
    private final Method readTimestampMethod;

    ForeignGpuReader(Object delegate) {
        this.delegate = delegate;
        try {
            Class<?> cls = delegate.getClass();
            this.isAvailableMethod = DiagnosticsSpiBridge.findMethod(cls, "isAvailable", 0);
            this.readCounterMethod = DiagnosticsSpiBridge.findMethod(cls, "readCounter", 2);
            this.readAllCountersMethod = DiagnosticsSpiBridge.findMethod(cls, "readAllCounters", 2);
            this.readTimestampMethod = DiagnosticsSpiBridge.findMethod(cls, "readTimestamp", 2);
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
