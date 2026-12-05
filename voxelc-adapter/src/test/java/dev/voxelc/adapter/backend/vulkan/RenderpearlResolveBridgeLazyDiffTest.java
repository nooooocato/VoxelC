package dev.voxelc.adapter.backend.vulkan;

import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.vulkan.runtime.ComputeOutputTarget;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green tests verifying lazy {@code vanillaColorTex} allocation, zero-copy direct-write
 * routing, and HDR-safe fallback in {@link RenderpearlResolveBridge}.
 */
final class RenderpearlResolveBridgeLazyDiffTest {

    @Test
    void skipsVanillaDiffTextureWhenDiffCompareIsInactiveAndAllocatesLazilyWhenEnabled() {
        List<String> created = new ArrayList<>();
        List<String> closed = new ArrayList<>();

        RenderpearlResolveBridge.TargetAllocationOps ops = new RenderpearlResolveBridge.TargetAllocationOps() {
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
        assertEquals(List.of("overlay:1920x1080"), created,
                "vanillaColorTex must NOT be allocated when F10 Diff Compare is off");
        assertFalse(state.hasVanillaDiffTarget());

        // Resizing while diff is off only recreates overlay, still skips vanillaDiff.
        state.ensureTargets(1280, 720, false, 11L, ops);
        assertEquals(List.of("overlay:1920x1080", "overlay:1280x720"), created);
        assertTrue(closed.contains("retireOverlay@11"));

        // Turning F10 Diff Compare ON lazily allocates vanillaDiff for the current size!
        state.ensureTargets(1280, 720, true, 12L, ops);
        assertTrue(state.hasVanillaDiffTarget());
        assertEquals(List.of("overlay:1920x1080", "overlay:1280x720", "vanillaDiff:1280x720"), created);
    }

    @Test
    void fallsBackToInternalCopyWhenR32SfloatStorageImageUnsupportedOrHdrRequested() {
        int supportedUsage = RenderpearlResolveBridge.resolveOverlayDepthUsage(true);
        int fallbackUsage = RenderpearlResolveBridge.resolveOverlayDepthUsage(false);
        assertTrue((supportedUsage & HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT) != 0);
        assertEquals(0, fallbackUsage & HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT);
        assertTrue((fallbackUsage & GpuTexture.USAGE_COPY_DST) != 0);

        ComputeOutputTarget dummyDirect = ComputeOutputTarget.externalDirect(
                0x1L, 0x2L, 0x3L, 0x4L,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        assertTrue(RenderpearlResolveBridge.shouldUseDirectLdrWrite(false, true, dummyDirect));
        assertFalse(RenderpearlResolveBridge.shouldUseDirectLdrWrite(false, false, dummyDirect),
                "Unsupported R32_SFLOAT storage image must route away from direct write");
        assertFalse(RenderpearlResolveBridge.shouldUseDirectLdrWrite(true, true, dummyDirect),
                "HDR SCENE_COLOR must bypass LDR direct-write");

        try (RenderpearlResolveBridge bridge = new RenderpearlResolveBridge()) {
            bridge.setDirectDepthStorageSupported(false);
            assertFalse(bridge.hasDirectLdrTarget());
        }
    }

    @Test
    void directLdrTargetTransitionsToGeneralLayoutForRenderpearlResolveSamplers() {
        ComputeOutputTarget direct = RenderpearlResolveBridge.createDirectLdrTarget(
                0x11L, 0x22L, 0x33L, 0x44L);
        assertTrue(direct.directWrite());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, direct.initialColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, direct.initialDepthLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, direct.finalColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, direct.finalDepthLayout());
        assertEquals(ComputeOutputTarget.ColorPrecision.LDR_RGBA8, direct.colorPrecision());
    }
}
