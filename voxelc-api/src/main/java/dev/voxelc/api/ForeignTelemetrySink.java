package dev.voxelc.api;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;

/**
 * Cross-ClassLoader {@link TelemetrySink} adapter forwarding telemetry records, spans, and counters
 * to a foreign {@link ClassLoader}'s sink implementation via cached {@link MethodHandle}s.
 */
final class ForeignTelemetrySink implements TelemetrySink {

    private static final MethodType IS_ENABLED_TYPE =
            MethodType.methodType(boolean.class, Object.class);
    private static final MethodType RECORD_FRAME_TYPE =
            MethodType.methodType(void.class, Object.class, Object.class);
    private static final MethodType RECORD_SPAN_TYPE =
            MethodType.methodType(void.class, Object.class, String.class, long.class);

    private final Object delegate;
    private final ClassLoader delegateLoader;
    private final Method isEnabledMethod;
    private final Method recordFrameMethod;
    private final Method recordSpanMethod;
    private final Method recordCounterMethod;
    private final MethodHandle isEnabledHandle;
    private final MethodHandle recordFrameHandle;
    private final MethodHandle recordSpanHandle;
    private final MethodHandle recordCounterHandle;

    ForeignTelemetrySink(Object delegate) {
        this.delegate = delegate;
        Class<?> cls = delegate.getClass();
        this.delegateLoader = cls.getClassLoader();
        try {
            this.isEnabledMethod = DiagnosticsSpiBridge.findMethod(cls, "isEnabled", 0);
            this.recordFrameMethod = DiagnosticsSpiBridge.findMethod(cls, "recordFrame", 1);
            this.recordSpanMethod = DiagnosticsSpiBridge.findMethod(cls, "recordSpan", 2);
            this.recordCounterMethod = DiagnosticsSpiBridge.findMethod(cls, "recordCounter", 2);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Incompatible foreign TelemetrySink", e);
        }
        this.isEnabledHandle = unreflectOrNull(isEnabledMethod, IS_ENABLED_TYPE);
        this.recordFrameHandle = unreflectOrNull(recordFrameMethod, RECORD_FRAME_TYPE);
        this.recordSpanHandle = unreflectOrNull(recordSpanMethod, RECORD_SPAN_TYPE);
        this.recordCounterHandle = unreflectOrNull(recordCounterMethod, RECORD_SPAN_TYPE);
    }

    private static MethodHandle unreflectOrNull(Method method, MethodType targetType) {
        try {
            return MethodHandles.lookup().unreflect(method).asType(targetType);
        } catch (IllegalAccessException | RuntimeException _) {
            return null;
        }
    }

    @Override
    public boolean isEnabled() {
        if (isEnabledHandle != null) {
            try {
                return (boolean) isEnabledHandle.invokeExact(delegate);
            } catch (Throwable t) {
                throw wrapInvokeFailure(t);
            }
        }
        try {
            return (boolean) isEnabledMethod.invoke(delegate);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void recordFrame(FrameTelemetryRecord record) {
        try {
            Object foreignRecord =
                    DiagnosticsSpiBridge.convertRecordToForeignLoader(record, delegateLoader);
            if (recordFrameHandle != null) {
                recordFrameHandle.invokeExact(delegate, foreignRecord);
            } else {
                recordFrameMethod.invoke(delegate, foreignRecord);
            }
        } catch (Throwable t) {
            throw wrapInvokeFailure(t);
        }
    }

    @Override
    public void recordSpan(String spanName, long durationNanos) {
        if (recordSpanHandle != null) {
            try {
                recordSpanHandle.invokeExact(delegate, spanName, durationNanos);
                return;
            } catch (Throwable t) {
                throw wrapInvokeFailure(t);
            }
        }
        try {
            recordSpanMethod.invoke(delegate, spanName, durationNanos);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void recordCounter(String counterName, long delta) {
        if (recordCounterHandle != null) {
            try {
                recordCounterHandle.invokeExact(delegate, counterName, delta);
                return;
            } catch (Throwable t) {
                throw wrapInvokeFailure(t);
            }
        }
        try {
            recordCounterMethod.invoke(delegate, counterName, delta);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RuntimeException wrapInvokeFailure(Throwable t) {
        if (t instanceof Error err) {
            throw err;
        }
        if (t instanceof RuntimeException re) {
            return re;
        }
        return new IllegalStateException(t);
    }
}
