package dev.voxelc.agent;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.jar.JarFile;

/**
 * Standalone {@code -javaagent} entrypoint for VoxelC diagnostics, Class-File API instrumentation,
 * and embedded Web Inspector integration (Spec Section 3.1).
 *
 * <p>Intentionally avoids direct references to {@code dev.voxelc.api.*} so {@link #premain} can
 * append the embedded {@code voxelc-api.jar} to the Bootstrap ClassLoader before {@link AgentRuntime}
 * resolves {@code DiagnosticsSpi}. This guarantees Fabric's {@code KnotClassLoader} and the agent
 * share the exact same {@code DiagnosticsSpi} class.
 */
public final class VoxelCAgent {

    private static final String EMBEDDED_API_JAR_RESOURCE = "/META-INF/voxelc/voxelc-api.jar";
    private static final String DIAGNOSTICS_SPI_CLASS = "dev.voxelc.api.DiagnosticsSpi";
    private static final String PROBE_RUNTIME_CLASS = "dev.voxelc.agent.ProbeRuntime";

    private VoxelCAgent() {
    }

    /**
     * JVM {@code -javaagent} entrypoint invoked before application/mod initialization.
     *
     * @param agentArgs       optional comma-separated agent arguments (e.g. {@code port=26300})
     * @param instrumentation JVM instrumentation handle (may be {@code null} in unit tests)
     */
    public static void premain(String agentArgs, Instrumentation instrumentation) {
        try {
            System.out.println("[VoxelC-Agent] premain starting (args=" + (agentArgs == null ? "" : agentArgs) + ").");
            ensureApiOnBootstrapClassLoader(instrumentation);
            ensureAgentOnBootstrapClassLoader(instrumentation);
            AgentRuntime.attach(agentArgs, instrumentation);
            System.out.println("[VoxelC-Agent] Attached (Web Inspector port=" + AgentRuntime.inspectorPort() + ").");
        } catch (Throwable t) {
            System.err.println("[VoxelC-Agent] Failed to attach agent: " + t);
            t.printStackTrace(System.err);
        }
    }

    private static void ensureApiOnBootstrapClassLoader(Instrumentation instrumentation) {
        if (instrumentation == null || isClassOnBootstrap(DIAGNOSTICS_SPI_CLASS)) {
            return;
        }
        try (InputStream in = VoxelCAgent.class.getResourceAsStream(EMBEDDED_API_JAR_RESOURCE)) {
            if (in == null) {
                System.err.println("[VoxelC-Agent] Warning: embedded " + EMBEDDED_API_JAR_RESOURCE
                        + " not found; DiagnosticsSpi may not be visible to Fabric KnotClassLoader.");
                return;
            }
            Path tempJar = Files.createTempFile("voxelc-api-boot-", ".jar");
            tempJar.toFile().deleteOnExit();
            Files.copy(in, tempJar, StandardCopyOption.REPLACE_EXISTING);
            instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(tempJar.toFile()));
        } catch (IOException e) {
            System.err.println("[VoxelC-Agent] Failed to append voxelc-api to bootstrap classloader: " + e);
        }
    }

    private static void ensureAgentOnBootstrapClassLoader(Instrumentation instrumentation) {
        if (instrumentation == null || isClassOnBootstrap(PROBE_RUNTIME_CLASS)) {
            return;
        }
        try {
            var codeSource = VoxelCAgent.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                appendJarToBootstrap(instrumentation, Path.of(codeSource.getLocation().toURI()));
            }
        } catch (Exception e) {
            System.err.println("[VoxelC-Agent] Failed to append voxelc-agent to bootstrap classloader: " + e);
        }
    }

    static boolean appendJarToBootstrap(Instrumentation instrumentation, Path jarPath) throws IOException {
        if (instrumentation == null || jarPath == null || !Files.isRegularFile(jarPath)) {
            return false;
        }
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(jarPath.toFile()));
        return true;
    }

    private static boolean isClassOnBootstrap(String className) {
        try {
            Class.forName(className, false, null);
            return true;
        } catch (ClassNotFoundException _) {
            return false;
        }
    }

    /**
     * Detaches the agent, stops the embedded Web Inspector, and resets SPI/probe state.
     */
    public static void detach() {
        AgentRuntime.detach();
    }

    /**
     * Returns whether the agent has been attached via {@link #premain(String, Instrumentation)}.
     *
     * @return {@code true} if attached
     */
    public static boolean isAttached() {
        return AgentRuntime.isAttached();
    }

    /**
     * Returns the bound HTTP port of the active Web Inspector server, or {@code -1} if not running.
     *
     * @return bound loopback port, or {@code -1}
     */
    public static int inspectorPort() {
        return AgentRuntime.inspectorPort();
    }

    /**
     * Returns the installed {@link VoxelCBytecodeProbeTransformer}, or {@code null} when detached.
     *
     * @return active bytecode transformer
     */
    public static VoxelCBytecodeProbeTransformer activeTransformer() {
        return AgentRuntime.activeTransformer();
    }

    /**
     * Returns the canonical VoxelC mod identifier.
     *
     * @return {@code "voxelc"}
     */
    public static String targetModId() {
        return AgentRuntime.targetModId();
    }

    static int parseRequestedPort(String agentArgs) {
        return AgentRuntime.parseRequestedPort(agentArgs);
    }
}
