package dev.voxelc.adapter.backend.vulkan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;

/**
 * Red/Green tests verifying lazy {@code vanillaColorTex} allocation, zero-copy direct-write
 * routing, and HDR-safe fallback in {@link RenderpearlResolveBridge}.
 */
final class RenderpearlResolveBridgeLazyDiffTest {

    @Test
    void skipsVanillaDiffTextureWhenDiffCompareIsInactiveAndAllocatesLazilyWhenEnabled() {
        List<String> created = new ArrayList<>();
        List<String> closed = new ArrayList<>();

        RenderpearlResolveBridge.TargetAllocationOps ops =
                new RenderpearlResolveBridge.TargetAllocationOps() {
                    @Override
                    public void createOverlayTargets(int width, int height) {
                        created.add("overlay:" + width + "x" + height);
                    }

                    @Override
                    public void createVanillaDiffTarget(int width, int height) {
                        created.add("vanillaDiff:" + width + "x" + height);
                    }

                    @Override
                    public void retireOverlayTargets(long frameIndex) {
                        closed.add("retireOverlay@" + frameIndex);
                    }

                    @Override
                    public void retireVanillaDiffTarget(long frameIndex) {
                        closed.add("retireVanillaDiff@" + frameIndex);
                    }

                    @Override
                    public void drainExpired(long frameIndex) {
                        closed.add("drain@" + frameIndex);
                    }
                };

        RenderpearlResolveBridge.TargetState state = new RenderpearlResolveBridge.TargetState();
        state.ensureTargets(1920, 1080, false, 10L, ops);
        assertEquals(
                List.of("overlay:1920x1080"),
                created,
                "vanillaColorTex must NOT be allocated when F10 Diff Compare is off");
        assertFalse(state.hasVanillaDiffTarget());

        // Resizing while diff is off only recreates overlay, still skips vanillaDiff.
        state.ensureTargets(1280, 720, false, 11L, ops);
        assertEquals(List.of("overlay:1920x1080", "overlay:1280x720"), created);
        assertTrue(closed.contains("retireOverlay@11"));

        // Turning F10 Diff Compare ON lazily allocates vanillaDiff for the current size!
        state.ensureTargets(1280, 720, true, 12L, ops);
        assertTrue(state.hasVanillaDiffTarget());
        assertEquals(
                List.of("overlay:1920x1080", "overlay:1280x720", "vanillaDiff:1280x720"), created);

        // Toggling debug copySrcEnabled must retire and recreate overlay targets even at the same
        // size!
        state.ensureTargets(1280, 720, true, true, 13L, ops);
        assertTrue(closed.contains("retireOverlay@13"));
        assertEquals(
                List.of(
                        "overlay:1920x1080",
                        "overlay:1280x720",
                        "vanillaDiff:1280x720",
                        "overlay:1280x720"),
                created);
    }

    @Test
    void fallsBackToInternalCopyWhenR32SfloatStorageImageUnsupportedOrHdrRequested() {
        int supportedUsage = RenderpearlResolveBridge.resolveOverlayTargetUsage(true, false);
        int fallbackUsage = RenderpearlResolveBridge.resolveOverlayTargetUsage(false, false);
        int debugSupportedUsage = RenderpearlResolveBridge.resolveOverlayTargetUsage(true, true);
        int debugFallbackUsage = RenderpearlResolveBridge.resolveOverlayTargetUsage(false, true);
        assertTrue((supportedUsage & HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT) != 0);
        assertEquals(0, fallbackUsage & HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT);
        assertTrue((fallbackUsage & GpuTexture.USAGE_COPY_DST) != 0);
        assertEquals(
                0,
                supportedUsage & GpuTexture.USAGE_COPY_SRC,
                "Release mode must not set USAGE_COPY_SRC when debug harness is inactive");
        assertEquals(
                0,
                fallbackUsage & GpuTexture.USAGE_COPY_SRC,
                "Release mode must not set USAGE_COPY_SRC when debug harness is inactive");
        assertTrue(
                (debugSupportedUsage & GpuTexture.USAGE_COPY_SRC) != 0,
                "Direct-write overlay targets must include USAGE_COPY_SRC when debug harness is active");
        assertTrue(
                (debugFallbackUsage & GpuTexture.USAGE_COPY_SRC) != 0,
                "Fallback overlay targets must include USAGE_COPY_SRC when debug harness is active");

        ComputeOutputTarget dummyDirect =
                ComputeOutputTarget.externalDirect(
                        0x1L,
                        0x2L,
                        0x3L,
                        0x4L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        assertTrue(RenderpearlResolveBridge.shouldUseDirectLdrWrite(false, true, dummyDirect));
        assertFalse(
                RenderpearlResolveBridge.shouldUseDirectLdrWrite(false, false, dummyDirect),
                "Unsupported R32_SFLOAT storage image must route away from direct write");
        assertFalse(
                RenderpearlResolveBridge.shouldUseDirectLdrWrite(true, true, dummyDirect),
                "HDR SCENE_COLOR must bypass LDR direct-write");

        try (RenderpearlResolveBridge bridge = new RenderpearlResolveBridge()) {
            bridge.setDirectDepthStorageSupported(false);
            assertFalse(bridge.hasDirectLdrTarget());
        }
    }

    @Test
    void directLdrTargetTransitionsToGeneralLayoutForRenderpearlResolveSamplers() {
        ComputeOutputTarget direct =
                RenderpearlResolveBridge.createDirectLdrTarget(0x11L, 0x22L, 0x33L, 0x44L);
        assertTrue(direct.directWrite());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, direct.initialColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, direct.initialDepthLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, direct.finalColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, direct.finalDepthLayout());
        assertEquals(ComputeOutputTarget.ColorPrecision.LDR_RGBA8, direct.colorPrecision());
    }

    @Test
    void vanillaSolidPrepassAndPostReadSync2BarriersPopulateExactStagesAccessAndAspects() {
        long mainColor = 0x1111L;
        long mainDepth = 0x2222L;
        int depthStencilAspect = VK10.VK_IMAGE_ASPECT_DEPTH_BIT | VK10.VK_IMAGE_ASPECT_STENCIL_BIT;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer pre = VkImageMemoryBarrier2.calloc(2, stack);
            RenderpearlResolveOverlayCopier.fillVanillaSolidToComputeBarriers(
                    pre, mainColor, mainDepth, depthStencilAspect);

            VkImageMemoryBarrier2 preColor = pre.get(0);
            assertEquals(mainColor, preColor.image());
            assertEquals(
                    VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, preColor.srcStageMask());
            assertEquals(VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, preColor.srcAccessMask());
            assertEquals(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, preColor.dstStageMask());
            assertEquals(VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, preColor.dstAccessMask());
            assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, preColor.oldLayout());
            assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, preColor.newLayout());
            assertEquals(VK10.VK_IMAGE_ASPECT_COLOR_BIT, preColor.subresourceRange().aspectMask());

            VkImageMemoryBarrier2 preDepth = pre.get(1);
            assertEquals(mainDepth, preDepth.image());
            assertEquals(
                    VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                            | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                    preDepth.srcStageMask());
            assertEquals(
                    VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, preDepth.srcAccessMask());
            assertEquals(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, preDepth.dstStageMask());
            assertEquals(VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, preDepth.dstAccessMask());
            assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, preDepth.oldLayout());
            assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, preDepth.newLayout());
            assertEquals(depthStencilAspect, preDepth.subresourceRange().aspectMask());

            VkImageMemoryBarrier2.Buffer post = VkImageMemoryBarrier2.calloc(2, stack);
            RenderpearlResolveOverlayCopier.fillComputeToMainTargetBarriers(
                    post, mainColor, mainDepth, VK10.VK_IMAGE_ASPECT_DEPTH_BIT);

            VkImageMemoryBarrier2 postColor = post.get(0);
            assertEquals(mainColor, postColor.image());
            assertEquals(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, postColor.srcStageMask());
            assertEquals(0L, postColor.srcAccessMask());
            assertEquals(
                    VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, postColor.dstStageMask());
            assertEquals(
                    VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT
                            | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
                    postColor.dstAccessMask());
            assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, postColor.oldLayout());
            assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, postColor.newLayout());
            assertEquals(VK10.VK_IMAGE_ASPECT_COLOR_BIT, postColor.subresourceRange().aspectMask());

            VkImageMemoryBarrier2 postDepth = post.get(1);
            assertEquals(mainDepth, postDepth.image());
            assertEquals(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, postDepth.srcStageMask());
            assertEquals(0L, postDepth.srcAccessMask());
            assertEquals(
                    VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                            | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                    postDepth.dstStageMask());
            assertEquals(
                    VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                            | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    postDepth.dstAccessMask());
            assertEquals(VK10.VK_IMAGE_ASPECT_DEPTH_BIT, postDepth.subresourceRange().aspectMask());
        }

        // Depth aspect mask helper handles depth-only, depth+stencil, and null cleanly.
        assertEquals(
                VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                RenderpearlResolveBridge.resolveDepthAspectMask(null));
        assertEquals(
                VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                RenderpearlResolveBridge.resolveDepthAspectMask(
                        dummyDepthTexture(GpuFormat.D32_FLOAT)));
        assertEquals(
                depthStencilAspect,
                RenderpearlResolveBridge.resolveDepthAspectMask(
                        dummyDepthTexture(GpuFormat.D24_UNORM_S8_UINT)));
        assertEquals(
                depthStencilAspect,
                RenderpearlResolveBridge.resolveDepthAspectMask(
                        dummyDepthTexture(GpuFormat.D32_FLOAT_S8_UINT)));

        // Null-safe no-op on emitPostVanillaSolidReadBarrier.
        try (RenderpearlResolveBridge bridge = new RenderpearlResolveBridge()) {
            bridge.emitPostVanillaSolidReadBarrier(null, null);
        }
    }

    private static GpuTexture dummyDepthTexture(GpuFormat format) {
        return (GpuTexture)
                Proxy.newProxyInstance(
                        GpuTexture.class.getClassLoader(),
                        new Class<?>[] {GpuTexture.class},
                        (_, method, _) ->
                                switch (method.getName()) {
                                    case "getFormat" -> format;
                                    case "isClosed" -> false;
                                    default -> null;
                                });
    }
}
