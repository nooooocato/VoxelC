package dev.voxelc.agent;

import dev.voxelc.api.VoxelCApi;

import java.lang.instrument.Instrumentation;

/**
 * Standalone -javaagent entrypoint for VoxelC diagnostics and Web Inspector.
 */
public final class VoxelCAgent {

    private static volatile boolean attached;

    private VoxelCAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        attached = true;
    }

    public static boolean isAttached() {
        return attached;
    }

    public static String targetModId() {
        return VoxelCApi.MOD_ID;
    }
}
