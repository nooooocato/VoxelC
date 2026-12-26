package dev.voxelc.api;

/**
 * Public SPI for explicit registration of mod and custom sprites into VoxelC's Tier A bindless
 * texture pools.
 *
 * <p>Unregistered sprites or models whose UVs escape single-sprite bounds automatically fall back
 * to Tier B {@code g_Tex2D[]} during meshing.
 */
public interface TextureRegistryApi {

    /** Zero-allocation no-op implementation used when the VoxelC texture pipeline is inactive. */
    TextureRegistryApi NO_OP =
            new TextureRegistryApi() {
                @Override
                public boolean isEnabled() {
                    return false;
                }

                @Override
                public boolean registerSprite(SpriteRegistration registration) {
                    return false;
                }

                @Override
                public boolean isRegistered(String key) {
                    return false;
                }
            };

    /**
     * Returns whether an active Tier A texture registry is attached and accepting registrations.
     *
     * @return {@code true} when registrations are processed
     */
    boolean isEnabled();

    /**
     * Registers an immutable {@link SpriteRegistration} payload for Tier A pooling and KTX2 baking.
     *
     * @param registration sprite registration descriptor
     * @return {@code true} if the sprite was accepted for registration
     */
    boolean registerSprite(SpriteRegistration registration);

    /**
     * Convenience helper that avoids constructing a {@link SpriteRegistration} when {@link
     * #isEnabled()} is {@code false}.
     *
     * @param key unique non-blank sprite identifier
     * @param width sprite width in pixels ({@code > 0})
     * @param height sprite height in pixels ({@code > 0})
     * @param rgba8Pixels tightly packed RGBA8 pixel data for all animation frames
     * @param profileHint optional semantic compression profile hint ({@code null} uses rules)
     * @param animFrames number of animation frames ({@code >= 1})
     * @return {@code true} if the sprite was accepted for registration
     */
    default boolean registerSprite(
            String key,
            int width,
            int height,
            byte[] rgba8Pixels,
            SpriteCompressionProfile profileHint,
            int animFrames) {
        if (!isEnabled()) {
            return false;
        }
        return registerSprite(
                new SpriteRegistration(key, width, height, rgba8Pixels, profileHint, animFrames));
    }

    /**
     * Returns whether a sprite with the given key has been explicitly registered.
     *
     * @param key sprite identifier
     * @return {@code true} if registered
     */
    boolean isRegistered(String key);
}
