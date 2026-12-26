package dev.voxelc.api.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DiagnosticsSpi;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AutomationSpiBridgeTest {

    @BeforeEach
    void setUp() {
        DiagnosticsSpi.reset();
    }

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void defaultsToZeroAllocNoOpSingletonWhenUnregistered() throws Exception {
        AutomationHostBridge bridge = DiagnosticsSpi.automationHostBridge();
        assertSame(AutomationHostBridge.NO_OP, bridge);
        assertFalse(bridge.isAvailable());
        assertEquals(-1, DiagnosticsSpi.inspectorBoundPort());

        String status1 = bridge.statusJson();
        String status2 = bridge.statusJson();
        assertSame(
                status1,
                status2,
                "NO_OP statusJson must return a constant String without allocating");
        assertTrue(status1.contains("\"available\":false"));

        CompletableFuture<String> f1 =
                bridge.executeAsync(AutomationHostBridge.ACTION_RELOAD_SHADERS, "{}", 1_000L);
        CompletableFuture<String> f2 =
                bridge.executeAsync(AutomationHostBridge.ACTION_SHUTDOWN, "{}", 1_000L);
        assertSame(
                f1,
                f2,
                "NO_OP executeAsync must reuse pre-completed future without per-call allocation");
        assertTrue(f1.isDone());
        assertTrue(f1.get(1, TimeUnit.SECONDS).contains("\"ok\":false"));

        bridge.onInspectorPortChanged(26_300);
    }

    @Test
    void supportsLocalRegistrationInspectorPortHandshakeAndReset() throws Exception {
        assertThrows(NullPointerException.class, () -> DiagnosticsSpi.registerAutomationHost(null));

        DiagnosticsSpi.publishInspectorPort(26_399);
        assertEquals(26_399, DiagnosticsSpi.inspectorBoundPort());

        AtomicInteger observedPort = new AtomicInteger(-1);
        AutomationHostBridge local =
                new AutomationHostBridge() {
                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public String statusJson() {
                        return "{\"ready\":true,\"boundPort\":" + observedPort.get() + "}";
                    }

                    @Override
                    public CompletableFuture<String> executeAsync(
                            String action, String requestJson, long timeoutMs) {
                        return CompletableFuture.completedFuture(
                                "{\"ok\":true,\"action\":\""
                                        + action
                                        + "\",\"timeoutMs\":"
                                        + timeoutMs
                                        + "}");
                    }

                    @Override
                    public void onInspectorPortChanged(int boundPort) {
                        observedPort.set(boundPort);
                    }
                };

        DiagnosticsSpi.registerAutomationHost(local);
        assertSame(local, DiagnosticsSpi.automationHostBridge());
        assertEquals(
                26_399,
                observedPort.get(),
                "Registering host after port bind must immediately notify port");
        assertEquals(
                "{\"ready\":true,\"boundPort\":26399}",
                DiagnosticsSpi.automationHostBridge().statusJson());

        DiagnosticsSpi.publishInspectorPort(26_401);
        assertEquals(26_401, observedPort.get());

        String reply =
                DiagnosticsSpi.automationHostBridge()
                        .executeAsync(
                                AutomationHostBridge.ACTION_AWAIT_STEADY_FRAME,
                                "{\"minSteadyFrames\":4}",
                                5_000L)
                        .get(1, TimeUnit.SECONDS);
        assertEquals("{\"ok\":true,\"action\":\"awaitSteadyFrame\",\"timeoutMs\":5000}", reply);

        DiagnosticsSpi.reset();
        assertSame(AutomationHostBridge.NO_OP, DiagnosticsSpi.automationHostBridge());
        assertEquals(-1, DiagnosticsSpi.inspectorBoundPort());
    }

    @Test
    void bridgesJsonAndAsyncCallsAcrossIsolatedChildFirstUrlClassLoaderWithZeroDtoReflection()
            throws Exception {
        URL apiCodeLocation =
                DiagnosticsSpi.class.getProtectionDomain().getCodeSource().getLocation();
        try (ChildFirstApiClassLoader childCl =
                new ChildFirstApiClassLoader(
                        new URL[] {apiCodeLocation}, getClass().getClassLoader())) {

            Class<?> fSpi = Class.forName(DiagnosticsSpi.class.getName(), true, childCl);
            Class<?> fAutoIface =
                    Class.forName(AutomationHostBridge.class.getName(), true, childCl);
            assertNotEquals(DiagnosticsSpi.class, fSpi);
            assertNotEquals(AutomationHostBridge.class, fAutoIface);

            List<String> recordedCalls = new ArrayList<>();
            AtomicInteger foreignPort = new AtomicInteger(-1);

            Object fHost1 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fAutoIface},
                            (_, m, args) ->
                                    switch (m.getName()) {
                                        case "isAvailable" -> true;
                                        case "statusJson" ->
                                                "{\"ready\":true,\"port\":"
                                                        + foreignPort.get()
                                                        + "}";
                                        case "executeAsync" -> {
                                            String action = (String) args[0];
                                            String req = (String) args[1];
                                            long timeoutMs = (Long) args[2];
                                            recordedCalls.add(action + "|" + req + "|" + timeoutMs);
                                            if ("boom".equals(action)) {
                                                throw new IllegalArgumentException("bad-action");
                                            }
                                            yield CompletableFuture.supplyAsync(
                                                    () -> "{\"ok\":true,\"echo\":" + req + "}");
                                        }
                                        case "onInspectorPortChanged" -> {
                                            foreignPort.set((Integer) args[0]);
                                            yield null;
                                        }
                                        default -> null;
                                    });

            Object fHost2 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fAutoIface},
                            (_, m, _) ->
                                    switch (m.getName()) {
                                        case "isAvailable" -> true;
                                        case "statusJson" -> "{\"ready\":false,\"instance\":2}";
                                        case "executeAsync" ->
                                                CompletableFuture.completedFuture(
                                                        "{\"ok\":true,\"instance\":2}");
                                        default -> null;
                                    });

            Method regAuto = fSpi.getMethod("registerAutomationHost", fAutoIface);
            regAuto.invoke(null, fHost1);
            DiagnosticsSpi.publishInspectorPort(26_300);

            AutomationHostBridge adapted1 = DiagnosticsSpi.automationHostBridge();
            assertTrue(adapted1 instanceof ForeignAutomationHostBridge);
            assertSame(
                    adapted1,
                    DiagnosticsSpi.automationHostBridge(),
                    "Adapter proxy must be cached per source");
            assertTrue(adapted1.isAvailable());
            assertEquals(26_300, foreignPort.get());
            assertEquals("{\"ready\":true,\"port\":26300}", adapted1.statusJson());

            String asyncResp =
                    adapted1.executeAsync(
                                    AutomationHostBridge.ACTION_POSE,
                                    "{\"x\":0,\"y\":64,\"z\":0}",
                                    30_000L)
                            .get(2, TimeUnit.SECONDS);
            assertEquals("{\"ok\":true,\"echo\":{\"x\":0,\"y\":64,\"z\":0}}", asyncResp);
            assertEquals(List.of("pose|{\"x\":0,\"y\":64,\"z\":0}|30000"), recordedCalls);

            IllegalArgumentException ex =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> adapted1.executeAsync("boom", "{}", 1_000L));
            assertEquals("bad-action", ex.getMessage());

            // Swapping foreign host must invalidate cached adapter
            regAuto.invoke(null, fHost2);
            AutomationHostBridge adapted2 = DiagnosticsSpi.automationHostBridge();
            assertNotSame(adapted1, adapted2);
            assertEquals("{\"ready\":false,\"instance\":2}", adapted2.statusJson());
        }
    }

    @Test
    void interfaceMethodsExposeOnlyJavaBaseTypes() {
        for (Method method : AutomationHostBridge.class.getDeclaredMethods()) {
            assertJavaBaseOrPrimitive(method.getReturnType(), method.getName() + " return");
            for (Class<?> param : method.getParameterTypes()) {
                assertJavaBaseOrPrimitive(param, method.getName() + " param");
            }
        }
    }

    private static void assertJavaBaseOrPrimitive(Class<?> type, String context) {
        if (type.isPrimitive()) {
            return;
        }
        Module mod = type.getModule();
        assertEquals(
                "java.base",
                mod.getName(),
                context + " must belong to java.base, got " + type.getName());
    }

    private static final class ChildFirstApiClassLoader extends URLClassLoader {
        ChildFirstApiClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && name.startsWith("dev.voxelc.api.")) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException _) {
                        // Fallback to parent
                    }
                }
                if (loaded == null) {
                    loaded = super.loadClass(name, false);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }
}
