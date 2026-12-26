package dev.voxelc.core.rendergraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/** Contract tests for {@link ComputeOutputTarget} factories, layouts, and precision flags. */
final class ComputeOutputTargetTest {

    @Test
    void externalDirectStoresProvidedHandlesLayoutsAndPrecision() {
        ComputeOutputTarget ldr =
                ComputeOutputTarget.externalDirect(
                        0x11L,
                        0x22L,
                        0x33L,
                        0x44L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        assertEquals(0x11L, ldr.colorImage());
        assertEquals(0x22L, ldr.colorView());
        assertEquals(0x33L, ldr.depthImage());
        assertEquals(0x44L, ldr.depthView());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, ldr.initialColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, ldr.initialDepthLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, ldr.finalColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, ldr.finalDepthLayout());
        assertTrue(ldr.directWrite());
        assertEquals(ComputeOutputTarget.ColorPrecision.LDR_RGBA8, ldr.colorPrecision());

        ComputeOutputTarget hdr =
                ComputeOutputTarget.externalDirect(
                        0x55L,
                        0x66L,
                        0x77L,
                        0x88L,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.HDR_RGBA16F);
        assertTrue(hdr.directWrite());
        assertEquals(ComputeOutputTarget.ColorPrecision.HDR_RGBA16F, hdr.colorPrecision());
    }

    @Test
    void rejectsZeroHandlesOrNullPrecision() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ComputeOutputTarget.externalDirect(
                                0L,
                                0x22L,
                                0x33L,
                                0x44L,
                                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                ComputeOutputTarget.ColorPrecision.LDR_RGBA8));
        assertThrows(
                NullPointerException.class,
                () ->
                        ComputeOutputTarget.externalDirect(
                                0x11L,
                                0x22L,
                                0x33L,
                                0x44L,
                                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                null));
    }

    @Test
    void internalFallbackTargetsHaveDirectWriteFalseAndRespectImagesInitialized() {
        ComputeOutputTarget uninit =
                ComputeOutputTarget.internalFallback(
                        0x101L,
                        0x102L,
                        0x103L,
                        0x104L,
                        false,
                        ComputeOutputTarget.ColorPrecision.HDR_RGBA16F);
        assertFalse(uninit.directWrite());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, uninit.initialColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, uninit.initialDepthLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, uninit.finalColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, uninit.finalDepthLayout());
        assertEquals(ComputeOutputTarget.ColorPrecision.HDR_RGBA16F, uninit.colorPrecision());

        ComputeOutputTarget init =
                ComputeOutputTarget.internalFallback(
                        0x101L,
                        0x102L,
                        0x103L,
                        0x104L,
                        true,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        assertFalse(init.directWrite());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, init.initialColorLayout());
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, init.initialDepthLayout());
        assertEquals(ComputeOutputTarget.ColorPrecision.LDR_RGBA8, init.colorPrecision());
    }
}
