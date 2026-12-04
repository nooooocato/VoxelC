package dev.voxelc.api;

import java.lang.reflect.Method;

/**
 * Cross-ClassLoader {@link TelemetrySink} adapter forwarding telemetry records, spans, and counters
 * to a foreign {@link ClassLoader}'s sink implementation.
 */
final class ForeignTelemetrySink implements TelemetrySink {

    private final Object delegate;
    private final Method isEnabledMethod;
    private final Method recordFrameMethod;
    private final Method recordSpanMethod;
    private final Method recordCounterMethod;

    ForeignTelemetrySink(Object delegate) {
        this.delegate = delegate;
        try {
            Class<?> cls = delegate.getClass();
            this.isEnabledMethod = DiagnosticsSpiBridge.findMethod(cls, "isEnabled", 0);
            this.recordFrameMethod = DiagnosticsSpiBridge.findMethod(cls, "recordFrame", 1);
            this.recordSpanMethod = DiagnosticsSpiBridge.findMethod(cls, "recordSpan", 2);
            this.recordCounterMethod = DiagnosticsSpiBridge.findMethod(cls, "recordCounter", 2);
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
            Object foreignRecord = DiagnosticsSpiBridge.convertRecordToForeignLoader(
                    record, delegate.getClass().getClassLoader());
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
