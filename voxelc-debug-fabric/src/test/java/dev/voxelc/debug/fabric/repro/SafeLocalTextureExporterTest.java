package dev.voxelc.debug.fabric.repro;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.debug.core.repro.ProprietaryTextureScrubber;
import dev.voxelc.debug.core.repro.ReproBundle;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link SafeLocalTextureExporter} scrubs 100% of proprietary RGB under {@code
 * SCRUBBED_CI} while preserving exact alpha, and preserves exact CPU bytes under {@code
 * LOCAL_EXACT}.
 */
final class SafeLocalTextureExporterTest {

    @Test
    void scrubbedCiErasesRgbPreservingAlphaAndLocalExactPreservesCpuBytes() {
        byte[] cpu = new byte[16 * 16 * 4];
        for (int i = 0; i < 256; i++) {
            cpu[i * 4] = (byte) ((i * 5 + 17) & 0xFF);
            cpu[i * 4 + 1] = (byte) ((i * 11 + 41) & 0xFF);
            cpu[i * 4 + 2] = (byte) ((i * 19 + 83) & 0xFF);
            cpu[i * 4 + 3] = (byte) (i % 3 == 0 ? 0 : (i % 3 == 1 ? 255 : 128));
        }

        SafeLocalTextureExporter.ExportedAtlas scrubbed =
                SafeLocalTextureExporter.exportFromCpuBytes(
                        ReproBundle.TextureMode.SCRUBBED_CI, cpu, 16, 16, "repro_test");
        assertEquals(16, scrubbed.width());
        assertEquals(16, scrubbed.height());
        assertTrue(ProprietaryTextureScrubber.verifyExactAlphaPreserved(cpu, scrubbed.rgbaBytes()));
        assertFalse(
                Arrays.equals(cpu, scrubbed.rgbaBytes()), "SCRUBBED_CI must erase proprietary RGB");

        SafeLocalTextureExporter.ExportedAtlas local =
                SafeLocalTextureExporter.exportFromCpuBytes(
                        ReproBundle.TextureMode.LOCAL_EXACT, cpu, 16, 16, "repro_test");
        assertArrayEquals(
                cpu, local.rgbaBytes(), "LOCAL_EXACT must preserve exact CPU RGBA8 bytes");
    }
}
