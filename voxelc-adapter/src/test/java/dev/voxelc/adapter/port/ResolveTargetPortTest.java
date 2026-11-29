package dev.voxelc.adapter.port;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.vulkan.runtime.ComputeOutputTarget;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link ResolveTargetPort} covering zero-copy direct-write LDR,
 * HDR-safe fallback routing, and cached target reuse without per-frame allocation.
 */
final class ResolveTargetPortTest {

    @Test
    void directWriteLdrCachesTargetAndSkipsCopyFallback() {
        FakeResolveTargetPort port = new FakeResolveTargetPort(true);
        port.ensureTargets(1920, 1080);

        ComputeOutputTarget first = port.acquireComputeOutputTarget(false, null, false);
        ComputeOutputTarget second = port.acquireComputeOutputTarget(false, null, false);

        assertSame(first, second, "ComputeOutputTarget must be cached per resize with zero per-frame allocation");
        assertTrue(first.directWrite());
        assertEquals(ComputeOutputTarget.ColorPrecision.LDR_RGBA8, first.colorPrecision());

        port.copyFromInternalOverlayIfNeeded(null, 0xAAAL, 0xBBBL, 1920, 1080, true);
        assertEquals(0, port.copyCalls, "Direct-write LDR path must skip vkCmdCopyImage");
    }

    @Test
    void hdrSceneColorBypassesLdrDirectWriteAndUsesCopyFallback() {
        FakeResolveTargetPort port = new FakeResolveTargetPort(true);
        port.ensureTargets(1920, 1080);

        ComputeOutputTarget hdrTarget = port.acquireComputeOutputTarget(true, null, false);
        assertFalse(hdrTarget.directWrite(),
                "HDR Shader Pack SCENE_COLOR must not silently clamp into RGBA8_UNORM direct-write target");
        assertEquals(ComputeOutputTarget.ColorPrecision.HDR_RGBA16F, hdrTarget.colorPrecision());

        port.copyFromInternalOverlayIfNeeded(null, 0xAAAL, 0xBBBL, 1920, 1080, true);
        assertEquals(1, port.copyCalls, "Fallback copy must run when directWrite is false");
    }

    private static final class FakeResolveTargetPort implements ResolveTargetPort {
        private final boolean hostSupportsDirectWrite;
        private ComputeOutputTarget cachedDirectLdr;
        private ComputeOutputTarget cachedFallbackHdr;
        private boolean lastWasDirectWrite;
        int copyCalls;

        FakeResolveTargetPort(boolean hostSupportsDirectWrite) {
            this.hostSupportsDirectWrite = hostSupportsDirectWrite;
        }

        @Override
        public void ensureTargets(int width, int height) {
            cachedDirectLdr = ComputeOutputTarget.externalDirect(
                    0x10L, 0x20L, 0x30L, 0x40L,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    ComputeOutputTarget.ColorPrecision.LDR_RGBA8
            );
            cachedFallbackHdr = ComputeOutputTarget.internalFallback(
                    0x110L, 0x120L, 0x130L, 0x140L,
                    false, ComputeOutputTarget.ColorPrecision.HDR_RGBA16F
            );
        }

        @Override
        public void ensurePipelines(String vertexGlsl, String overlayFragGlsl, String depthFragGlsl, String diffFragGlsl) {
        }

        @Override
        public ComputeOutputTarget acquireComputeOutputTarget(
                boolean requiresHdrSceneColor,
                VmaVulkanRuntime.ViewportResources fallbackResources,
                boolean internalImagesInitialized) {
            if (!requiresHdrSceneColor && hostSupportsDirectWrite) {
                lastWasDirectWrite = true;
                return cachedDirectLdr;
            }
            lastWasDirectWrite = false;
            return cachedFallbackHdr;
        }

        @Override
        public void copyFromInternalOverlayIfNeeded(
                VkCommandBuffer cmd, long internalColorImage, long internalDepthImage,
                int width, int height, boolean copyDepth) {
            if (!lastWasDirectWrite) {
                copyCalls++;
            }
        }

        @Override
        public void resolveToMainTarget(DebugViewMode mode, RenderTarget mainTarget) {
        }

        @Override
        public void resolveDiffToMainTarget(RenderTarget mainTarget) {
        }

        @Override
        public void close() {
        }
    }
}
