package dev.voxelc.api;

/**
 * Hardware-agnostic semantic compression profile for Tier A textures.
 *
 * <p>Profiles express quality and encoding strategy rather than GPU-locked formats;
 * {@code voxelc-core} transcodes cached payloads to optimal native Vulkan formats
 * ({@code BC7/BC4} on desktop IMR, {@code ASTC/EAC} on mobile TBDR, or {@code RGBA8/R8} fallback).
 */
public enum SpriteCompressionProfile {
    /**
     * Direct uncompressed {@code RGBA8_SRGB} / {@code R8_UNORM} storage with zero lossy compression.
     * Recommended for crisp {@code <= 32x32} pixel-art sprites and UI/effect masks.
     */
    LOSSLESS,
    /**
     * High-quality Basis Universal UASTC mode with Zstd supercompression.
     * Recommended for {@code > 32x32} resource-pack color sprites and cutout alpha masks.
     */
    UASTC,
    /**
     * High-ratio Basis Universal ETC1S mode prioritizing compact VRAM and disk footprint.
     */
    ETC1S
}
