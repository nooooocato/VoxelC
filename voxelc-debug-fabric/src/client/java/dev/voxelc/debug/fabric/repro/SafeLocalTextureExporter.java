package dev.voxelc.debug.fabric.repro;

import dev.voxelc.debug.core.repro.ProprietaryTextureScrubber;
import dev.voxelc.debug.core.repro.ReproBundle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import javax.imageio.ImageIO;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;

/**
 * Safe CPU-side texture exporter for {@code .voxelc-repro} bundles.
 *
 * <p>NEVER issues raw {@code vkCmdCopyImageToBuffer} against Renderpearl-owned textures (which lack
 * {@code VK_IMAGE_USAGE_TRANSFER_SRC_BIT}). For {@link ReproBundle.TextureMode#SCRUBBED_CI}, emits
 * a deterministic hash-colored procedural checkerboard preserving exact alpha; for {@link
 * ReproBundle.TextureMode#LOCAL_EXACT}, reads CPU-side resource/sprite RGBA8 bytes directly.
 */
public final class SafeLocalTextureExporter {

    /** Default procedural atlas edge length when no CPU sprite atlas is supplied. */
    public static final int DEFAULT_ATLAS_SIZE = 64;

    private SafeLocalTextureExporter() {}

    /** Exported RGBA8 texture payload with dimensions and provenance note. */
    public record ExportedAtlas(byte[] rgbaBytes, int width, int height, String source) {}

    /**
     * Pure-Java safe export helper (testable headless without Minecraft runtime): applies {@link
     * ProprietaryTextureScrubber} for {@code SCRUBBED_CI} or returns exact CPU RGBA8 bytes for
     * {@code LOCAL_EXACT}.
     */
    public static ExportedAtlas exportFromCpuBytes(
            ReproBundle.TextureMode mode, byte[] cpuRgba, int width, int height, String label) {
        Objects.requireNonNull(mode, "mode");
        int seed = label != null ? label.hashCode() : 0;
        if (cpuRgba != null && width > 0 && height > 0 && cpuRgba.length == width * height * 4) {
            if (mode == ReproBundle.TextureMode.SCRUBBED_CI) {
                byte[] scrubbed =
                        ProprietaryTextureScrubber.scrubRgba8(cpuRgba, width, height, seed);
                return new ExportedAtlas(scrubbed, width, height, "CPU_SCRUBBED_CHECKERBOARD");
            }
            return new ExportedAtlas(cpuRgba.clone(), width, height, "CPU_LOCAL_EXACT");
        }
        byte[] procedural =
                ProprietaryTextureScrubber.proceduralOpaqueAtlas(
                        DEFAULT_ATLAS_SIZE, DEFAULT_ATLAS_SIZE, seed);
        return new ExportedAtlas(
                procedural, DEFAULT_ATLAS_SIZE, DEFAULT_ATLAS_SIZE, "PROCEDURAL_FALLBACK");
    }

    /**
     * Exports a safe CPU-side atlas from the running Minecraft client's resource manager without
     * ever touching Renderpearl's Vulkan image handles.
     */
    public static ExportedAtlas exportLiveClientAtlas(ReproBundle.TextureMode mode, String label) {
        Objects.requireNonNull(mode, "mode");
        if (mode == ReproBundle.TextureMode.SCRUBBED_CI) {
            int seed = label != null ? label.hashCode() : 0;
            byte[] procedural =
                    ProprietaryTextureScrubber.proceduralOpaqueAtlas(
                            DEFAULT_ATLAS_SIZE, DEFAULT_ATLAS_SIZE, seed);
            return new ExportedAtlas(
                    procedural, DEFAULT_ATLAS_SIZE, DEFAULT_ATLAS_SIZE, "SCRUBBED_PROCEDURAL");
        }
        // LOCAL_EXACT: safely sample a representative block texture from CPU resource manager (zero
        // Vulkan transfer)
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getResourceManager() != null) {
                Identifier sampleTex = Identifier.withDefaultNamespace("textures/block/stone.png");
                Resource res = mc.getResourceManager().getResource(sampleTex).orElse(null);
                if (res != null) {
                    try (InputStream is = res.open()) {
                        BufferedImage img = ImageIO.read(is);
                        if (img != null && img.getWidth() > 0 && img.getHeight() > 0) {
                            byte[] rgba = toRgba8(img);
                            return exportFromCpuBytes(
                                    mode, rgba, img.getWidth(), img.getHeight(), label);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException _) {
            // Fall back safely to procedural checkerboard if resource read is unavailable
        }
        return exportFromCpuBytes(mode, null, DEFAULT_ATLAS_SIZE, DEFAULT_ATLAS_SIZE, label);
    }

    private static byte[] toRgba8(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        byte[] out = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int argb = img.getRGB(x, y);
                int idx = (y * w + x) * 4;
                out[idx] = (byte) ((argb >>> 16) & 0xFF);
                out[idx + 1] = (byte) ((argb >>> 8) & 0xFF);
                out[idx + 2] = (byte) (argb & 0xFF);
                out[idx + 3] = (byte) ((argb >>> 24) & 0xFF);
            }
        }
        return out;
    }
}
