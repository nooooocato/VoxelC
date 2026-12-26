package dev.voxelc.core.material;

import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Cross-platform hardware texture compression format negotiator mapping semantic {@link
 * SpriteCompressionProfile}s to optimal native Vulkan {@code VkFormat} targets across desktop IMR
 * ({@code BC7/BC4}), mobile TBDR ({@code ASTC_4x4/EAC_R11}), and uncompressed ({@code
 * RGBA8_SRGB/R8_UNORM}) GPUs.
 */
public final class GpuTextureFormatNegotiator {

    /** Hardware compression feature flags probed from {@code VkPhysicalDeviceFeatures}. */
    public record CompressionCapabilities(
            boolean textureCompressionBC,
            boolean textureCompressionASTC_LDR,
            boolean textureCompressionETC2,
            boolean preferMobileTbdr) {
        /** Uncompressed baseline capabilities. */
        public static final CompressionCapabilities UNCOMPRESSED =
                new CompressionCapabilities(false, false, false, false);
    }

    private final CompressionCapabilities capabilities;

    /** Creates a format negotiator for the given hardware compression capabilities. */
    public GpuTextureFormatNegotiator(CompressionCapabilities capabilities) {
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
    }

    /**
     * Creates a format negotiator directly from a probed {@link VulkanPhysicalDeviceInfo} and tier.
     */
    public static GpuTextureFormatNegotiator fromDevice(
            VulkanPhysicalDeviceInfo info, GpuArchitectureTier archTier) {
        Objects.requireNonNull(info, "info");
        boolean isMobile = archTier == GpuArchitectureTier.TBDR;
        return new GpuTextureFormatNegotiator(
                new CompressionCapabilities(
                        info.textureCompressionBC(),
                        info.textureCompressionASTC_LDR(),
                        info.textureCompressionETC2(),
                        isMobile));
    }

    /** Returns the negotiated capabilities snapshot. */
    public CompressionCapabilities capabilities() {
        return capabilities;
    }

    /**
     * Negotiates the optimal native Vulkan color {@code VkFormat} for {@code profile}.
     *
     * @param profile semantic sprite compression profile
     * @return native Vulkan {@code VkFormat} constant
     */
    public int negotiateColorFormat(SpriteCompressionProfile profile) {
        Objects.requireNonNull(profile, "profile");
        if (profile == SpriteCompressionProfile.LOSSLESS) {
            return VK10.VK_FORMAT_R8G8B8A8_SRGB;
        }
        if (capabilities.preferMobileTbdr()) {
            if (capabilities.textureCompressionASTC_LDR()) {
                return VK10.VK_FORMAT_ASTC_4x4_SRGB_BLOCK;
            }
            if (capabilities.textureCompressionETC2()) {
                return VK10.VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK;
            }
            if (capabilities.textureCompressionBC()) {
                return VK10.VK_FORMAT_BC7_SRGB_BLOCK;
            }
            return VK10.VK_FORMAT_R8G8B8A8_SRGB;
        }
        if (capabilities.textureCompressionBC()) {
            return VK10.VK_FORMAT_BC7_SRGB_BLOCK;
        }
        if (capabilities.textureCompressionASTC_LDR()) {
            return VK10.VK_FORMAT_ASTC_4x4_SRGB_BLOCK;
        }
        if (capabilities.textureCompressionETC2()) {
            return VK10.VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK;
        }
        return VK10.VK_FORMAT_R8G8B8A8_SRGB;
    }

    /**
     * Negotiates the optimal native Vulkan color {@code VkFormat} for VoxelC's vanilla-parity
     * sRGB-encoded LDR pipeline ({@code UNORM}, avoiding hardware sRGB-to-linear darkening on
     * {@code uOutColor} UNORM targets while preserving bit-identical compressed block payloads).
     */
    public int negotiateLdrColorFormat(SpriteCompressionProfile profile) {
        return toUnormColorFormat(negotiateColorFormat(profile));
    }

    /**
     * Converts an {@code *_SRGB} color {@code VkFormat} to its bit-identical {@code *_UNORM}
     * counterpart so GPU sampling matches Minecraft's sRGB-encoded {@code uBlockAtlas} UNORM
     * pipeline without unintended hardware {@code sRGB -> linear} darkening.
     */
    public static int toUnormColorFormat(int vkFormat) {
        return switch (vkFormat) {
            case VK10.VK_FORMAT_BC7_SRGB_BLOCK -> VK10.VK_FORMAT_BC7_UNORM_BLOCK;
            case VK10.VK_FORMAT_ASTC_4x4_SRGB_BLOCK -> VK10.VK_FORMAT_ASTC_4x4_UNORM_BLOCK;
            case VK10.VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK ->
                    VK10.VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK;
            case VK10.VK_FORMAT_R8G8B8A8_SRGB -> VK10.VK_FORMAT_R8G8B8A8_UNORM;
            default -> vkFormat;
        };
    }

    /**
     * Negotiates the optimal native Vulkan single-channel cutout alpha {@code VkFormat} for {@code
     * profile}.
     *
     * @param profile semantic sprite compression profile
     * @return native Vulkan {@code VkFormat} constant
     */
    public int negotiateAlphaFormat(SpriteCompressionProfile profile) {
        Objects.requireNonNull(profile, "profile");
        if (profile == SpriteCompressionProfile.LOSSLESS) {
            return VK10.VK_FORMAT_R8_UNORM;
        }
        if (capabilities.preferMobileTbdr()) {
            if (capabilities.textureCompressionETC2()) {
                return VK10.VK_FORMAT_EAC_R11_UNORM_BLOCK;
            }
            if (capabilities.textureCompressionASTC_LDR()) {
                return VK10.VK_FORMAT_ASTC_4x4_UNORM_BLOCK;
            }
            if (capabilities.textureCompressionBC()) {
                return VK10.VK_FORMAT_BC4_UNORM_BLOCK;
            }
            return VK10.VK_FORMAT_R8_UNORM;
        }
        if (capabilities.textureCompressionBC()) {
            return VK10.VK_FORMAT_BC4_UNORM_BLOCK;
        }
        if (capabilities.textureCompressionETC2()) {
            return VK10.VK_FORMAT_EAC_R11_UNORM_BLOCK;
        }
        if (capabilities.textureCompressionASTC_LDR()) {
            return VK10.VK_FORMAT_ASTC_4x4_UNORM_BLOCK;
        }
        return VK10.VK_FORMAT_R8_UNORM;
    }

    /**
     * Returns the full mip-chain count down to {@code 1x1} for a {@code width x height} texture.
     */
    public static int mipLevelsFor(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Texture dimensions must be positive: " + width + "x" + height);
        }
        int maxDim = Math.max(width, height);
        return 32 - Integer.numberOfLeadingZeros(maxDim);
    }

    /**
     * Returns the texel block dimension ({@code 4} for 4x4 block-compressed formats, {@code 1} for
     * uncompressed).
     */
    public static int blockDim(int vkFormat) {
        return switch (vkFormat) {
            case VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                    VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                    VK10.VK_FORMAT_BC4_UNORM_BLOCK,
                    VK10.VK_FORMAT_ASTC_4x4_SRGB_BLOCK,
                    VK10.VK_FORMAT_ASTC_4x4_UNORM_BLOCK,
                    VK10.VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK,
                    VK10.VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK,
                    VK10.VK_FORMAT_EAC_R11_UNORM_BLOCK ->
                    4;
            default -> 1;
        };
    }

    /** Returns bytes per texel block (or per pixel for uncompressed formats). */
    public static int bytesPerBlock(int vkFormat) {
        return switch (vkFormat) {
            case VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                    VK10.VK_FORMAT_BC7_UNORM_BLOCK,
                    VK10.VK_FORMAT_ASTC_4x4_SRGB_BLOCK,
                    VK10.VK_FORMAT_ASTC_4x4_UNORM_BLOCK,
                    VK10.VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK,
                    VK10.VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK ->
                    16;
            case VK10.VK_FORMAT_BC4_UNORM_BLOCK, VK10.VK_FORMAT_EAC_R11_UNORM_BLOCK -> 8;
            case VK10.VK_FORMAT_R8G8B8A8_SRGB, VK10.VK_FORMAT_R8G8B8A8_UNORM -> 4;
            case VK10.VK_FORMAT_R8_UNORM -> 1;
            default ->
                    throw new IllegalArgumentException("Unsupported Tier A VkFormat: " + vkFormat);
        };
    }

    /**
     * Computes exact byte length of a single {@code width x height} mip level in {@code vkFormat}.
     */
    public static int mipByteSize(int vkFormat, int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Mip dimensions must be positive: " + width + "x" + height);
        }
        int blk = blockDim(vkFormat);
        int blocksX = (width + blk - 1) / blk;
        int blocksY = (height + blk - 1) / blk;
        return Math.multiplyExact(Math.multiplyExact(blocksX, blocksY), bytesPerBlock(vkFormat));
    }
}
