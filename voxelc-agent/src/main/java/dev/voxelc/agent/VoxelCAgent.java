package dev.voxelc.agent;

import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.VoxelCApi;

import java.lang.instrument.Instrumentation;

/**
 * Standalone {@code -javaagent} entrypoint for VoxelC diagnostics, Class-File API instrumentation,
 * and Web Inspector integration (Spec Section 3.1).
 */
public final class VoxelCAgent {

    private static final Object LOCK = new Object();
    private static volatile boolean attached;
    private static volatile AgentDiagnosticsProvider activeProvider;
    private static volatile VoxelCBytecodeProbeTransformer activeTransformer;

    private VoxelCAgent() {
    }

    /**
     * JVM {@code -javaagent} entrypoint invoked before application/mod initialization.
     * Registers the real {@link AgentDiagnosticsProvider} into {@link DiagnosticsSpi} and installs
     * the JDK 25 Class-File API {@link VoxelCBytecodeProbeTransformer}.
     *
     * @param agentArgs       optional agent argument string
     * @param instrumentation JVM instrumentation handle (may be {@code null} in unit tests)
     */
    public static void premain(String agentArgs, Instrumentation instrumentation) {
        synchronized (LOCK) {
            FrameTelemetryRing ring = new FrameTelemetryRing();
            AgentDiagnosticsProvider provider = new AgentDiagnosticsProvider(ring);
            DiagnosticsSpi.registerProvider(provider);

            VoxelCBytecodeProbeTransformer transformer = VoxelCBytecodeProbeTransformer.defaultTransformer();
            if (instrumentation != null) {
                instrumentation.addTransformer(transformer, false);
            }

            activeProvider = provider;
            activeTransformer = transformer;
            attached = true;
        }
    }

    /**
     * Detaches the agent and resets {@link DiagnosticsSpi} and {@link ProbeRuntime} state.
     */
    public static void detach() {
        synchronized (LOCK) {
            attached = false;
            activeProvider = null;
            activeTransformer = null;
            DiagnosticsSpi.reset();
            ProbeRuntime.reset();
        }
    }

    /**
     * Returns whether the agent has been attached via {@link #premain(String, Instrumentation)}.
     *
     * @return {@code true} if attached
     */
    public static boolean isAttached() {
        return attached;
    }

    /**
     * Returns the active {@link AgentDiagnosticsProvider}, or {@code null} when detached.
     *
     * @return active diagnostics provider
     */
    public static AgentDiagnosticsProvider activeProvider() {
        return activeProvider;
    }

    /**
     * Returns the installed {@link VoxelCBytecodeProbeTransformer}, or {@code null} when detached.
     *
     * @return active bytecode transformer
     */
    public static VoxelCBytecodeProbeTransformer activeTransformer() {
        return activeTransformer;
    }

    /**
     * Returns the canonical VoxelC mod identifier.
     *
     * @return {@code "voxelc"}
     */
    public static String targetModId() {
        return VoxelCApi.MOD_ID;
    }
}
