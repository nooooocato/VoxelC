package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.render.GpuFrameLifecycleHook;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Unit tests for {@link VvlErrorTracker} {@code VoxelC::*} fail-closed scoping, {@code
 * externalHostWarnings} bucketing, {@code SYNC-*} log detection, and pre-Frame-0 hook order.
 */
class VvlErrorTrackerTest {

    @Test
    void failsClosedWhenDebugUtilsNamingIsUnavailable(@TempDir Path tempDir) throws Exception {
        Path logFile = tempDir.resolve("latest.log");
        Files.writeString(
                logFile,
                "[12:00:00] [Render thread/ERROR]: SYNC-HAZARD-WRITE-AFTER-READ on unnamed Renderpearl buffer\n",
                StandardCharsets.UTF_8);

        VvlErrorTracker tracker = new VvlErrorTracker(logFile);
        assertFalse(tracker.isDebugUtilsNamingAvailable());

        tracker.pollLogFile();
        tracker.recordCallbackMessage(
                "SYNC-HAZARD-READ-AFTER-WRITE",
                "Host swapchain hazard without VoxelC naming",
                List.of("Renderpearl::Swapchain"),
                List.of("Minecraft::Gui"),
                List.of());

        assertEquals(
                2,
                tracker.voxelCErrorCount(),
                "Must fail closed when debug-utils naming is unavailable");
        assertEquals(2, tracker.totalErrorCount());
        assertEquals(0, tracker.externalHostWarningCount());
        assertTrue(tracker.recentExternalHostWarnings().isEmpty());
    }

    @Test
    void isolatesVoxelCErrorsFromExternalHostWarningsWhenDebugUtilsNamingIsActive(
            @TempDir Path tempDir) throws Exception {
        Path logFile = tempDir.resolve("latest.log");
        Files.writeString(
                logFile,
                "[12:00:00] [Render thread/ERROR]: SYNC-HAZARD-WRITE-AFTER-WRITE [VoxelC::vis_buffer[1]]\n"
                        + "[12:00:01] [Render thread/ERROR]: SYNC-HAZARD-READ-AFTER-WRITE [Renderpearl::GuiQuadBuf]\n",
                StandardCharsets.UTF_8);

        VvlErrorTracker tracker = new VvlErrorTracker(logFile);
        tracker.setDebugUtilsNamingAvailableForTest(true);
        assertTrue(tracker.isDebugUtilsNamingAvailable());

        tracker.pollLogFile();
        assertEquals(1, tracker.voxelCErrorCount());
        assertEquals(1, tracker.externalHostWarningCount());
        assertTrue(tracker.recentErrors().getFirst().contains("VoxelC::vis_buffer[1]"));
        assertTrue(
                tracker.recentExternalHostWarnings()
                        .getFirst()
                        .contains("Renderpearl::GuiQuadBuf"));

        int checkpoint = tracker.totalErrorCount();

        // Structured object name match -> hard VoxelC failure
        tracker.recordCallbackMessage(
                "SYNC-HAZARD-WRITE-AFTER-READ",
                "Hazard in buffer write",
                List.of("VoxelC::uFrame_world[0]"),
                List.of(),
                List.of());
        // Structured command buffer label match -> hard VoxelC failure
        tracker.recordCallbackMessage(
                "VUID-vkCmdDispatch-None-08600",
                "Descriptor mismatch during compute dispatch",
                List.of("unnamed_desc"),
                List.of("VoxelC::World", "VoxelC::pass/world_clear"),
                List.of());
        // Pure host message (no VoxelC:: object/label/text) -> externalHostWarnings only
        tracker.recordCallbackMessage(
                "SYNC-HAZARD-WRITE-AFTER-READ",
                "Host UI staging write conflict",
                List.of("Renderpearl::Swapchain"),
                List.of("Minecraft::Hud"),
                List.of());
        // Device lost ALWAYS counts as hard VoxelC failure even without VoxelC:: names
        tracker.recordCallbackMessage(
                "VK_ERROR_DEVICE_LOST",
                "VK_ERROR_DEVICE_LOST during queue submit",
                List.of(),
                List.of(),
                List.of());

        assertEquals(4, tracker.voxelCErrorCount());
        assertEquals(4, tracker.totalErrorCount());
        assertEquals(3, tracker.errorsSince(checkpoint).size());
        assertEquals(2, tracker.externalHostWarningCount());
        assertEquals(2, tracker.recentExternalHostWarnings().size());
    }

    @Test
    void preFrame0HookAttachesBeforeFirstWorldFrame() {
        AtomicInteger attachCallOrder = new AtomicInteger(-1);
        AtomicInteger worldFrameCallOrder = new AtomicInteger(-1);
        AtomicInteger seq = new AtomicInteger(0);

        GpuFrameLifecycleHook hook =
                new GpuFrameLifecycleHook() {
                    @Override
                    public void onGpuInitialized(VmaVulkanRuntime runtime) {
                        attachCallOrder.set(seq.incrementAndGet());
                    }

                    @Override
                    public void onBeforeWorldFrame(
                            long frameIndex,
                            VkCommandBuffer cmd,
                            VmaVulkanRuntime runtime,
                            ViewportSizing sizing,
                            ComputeOutputTarget target) {
                        worldFrameCallOrder.set(seq.incrementAndGet());
                    }
                };

        hook.onGpuInitialized(null);
        hook.onBeforeWorldFrame(0L, null, null, null, null);

        assertEquals(1, attachCallOrder.get(), "onGpuInitialized must run before Frame 0");
        assertEquals(2, worldFrameCallOrder.get(), "Frame 0 must run after onGpuInitialized");
    }
}
