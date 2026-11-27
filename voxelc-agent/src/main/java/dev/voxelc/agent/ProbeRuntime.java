package dev.voxelc.agent;

import dev.voxelc.api.ProbeHooks;

/**
 * Agent-side facade delegating to {@link ProbeHooks} in {@code voxelc-api}.
 */
public final class ProbeRuntime {

    private ProbeRuntime() {
    }

    public static long onMethodEnter(String probeId) {
        return ProbeHooks.onMethodEnter(probeId);
    }

    public static void onMethodExit(String probeId, long startNanos) {
        ProbeHooks.onMethodExit(probeId, startNanos);
    }

    public static long invocationCount(String probeId) {
        return ProbeHooks.invocationCount(probeId);
    }

    public static long totalNanos(String probeId) {
        return ProbeHooks.totalNanos(probeId);
    }

    public static void reset() {
        ProbeHooks.reset();
    }
}
