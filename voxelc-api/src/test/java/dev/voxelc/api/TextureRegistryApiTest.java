package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TextureRegistryApiTest {

    @Test
    void spriteCompressionProfileDefinesExactSemanticModes() {
        assertEquals(
                List.of(
                        SpriteCompressionProfile.LOSSLESS,
                        SpriteCompressionProfile.UASTC,
                        SpriteCompressionProfile.ETC1S),
                List.of(SpriteCompressionProfile.values()));
    }

    @Test
    void spriteRegistrationValidatesBoundsAndDefensivelyClonesPixels() {
        byte[] pixels = new byte[16 * 16 * 4 * 2];
        pixels[0] = (byte) 0xAB;
        pixels[pixels.length - 1] = (byte) 0xCD;

        SpriteRegistration reg =
                new SpriteRegistration(
                        "mymod:block/animated_core",
                        16,
                        16,
                        pixels,
                        SpriteCompressionProfile.LOSSLESS,
                        2);

        pixels[0] = 0;
        byte[] exported = reg.rgba8Pixels();
        assertEquals((byte) 0xAB, exported[0]);
        assertEquals((byte) 0xCD, exported[exported.length - 1]);
        exported[0] = 0;
        assertEquals((byte) 0xAB, reg.rgba8Pixels()[0]);
        assertEquals(16 * 16 * 4, reg.frameByteCount());
        assertEquals(SpriteCompressionProfile.LOSSLESS, reg.profileHint());
        assertEquals(2, reg.animFrames());

        SpriteRegistration minimal =
                new SpriteRegistration("mymod:block/static_panel", 8, 8, new byte[8 * 8 * 4]);
        assertNull(minimal.profileHint());
        assertEquals(1, minimal.animFrames());

        assertThrows(
                IllegalArgumentException.class,
                () -> new SpriteRegistration(" ", 16, 16, new byte[16 * 16 * 4], null, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SpriteRegistration("a:b", 0, 16, new byte[0], null, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SpriteRegistration("a:b", 16, -1, new byte[0], null, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SpriteRegistration("a:b", 16, 16, new byte[16 * 16 * 4], null, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SpriteRegistration("a:b", 16, 16, new byte[128], null, 1));
        assertThrows(
                NullPointerException.class,
                () -> new SpriteRegistration(null, 16, 16, new byte[16 * 16 * 4], null, 1));
        assertThrows(
                NullPointerException.class,
                () -> new SpriteRegistration("a:b", 16, 16, null, null, 1));
    }

    @Test
    void noOpTextureRegistryReturnsFalseWithoutAllocatingOrThrowing() {
        TextureRegistryApi api = TextureRegistryApi.NO_OP;
        assertFalse(api.isEnabled());
        assertFalse(api.isRegistered("minecraft:block/stone"));

        byte[] pixels = new byte[4 * 4 * 4];
        assertFalse(
                api.registerSprite(
                        "mymod:block/test", 4, 4, pixels, SpriteCompressionProfile.UASTC, 1));
        assertFalse(api.registerSprite(new SpriteRegistration("mymod:block/test", 4, 4, pixels)));
    }

    @Test
    void activeTextureRegistryStoresAndQueriesRegistrations() {
        Map<String, SpriteRegistration> registered = new HashMap<>();
        TextureRegistryApi api =
                new TextureRegistryApi() {
                    @Override
                    public boolean isEnabled() {
                        return true;
                    }

                    @Override
                    public boolean registerSprite(SpriteRegistration registration) {
                        registered.put(registration.key(), registration);
                        return true;
                    }

                    @Override
                    public boolean isRegistered(String key) {
                        return registered.containsKey(key);
                    }
                };

        byte[] pixels = new byte[32 * 32 * 4];
        pixels[3] = (byte) 0xFF;
        assertTrue(
                api.registerSprite(
                        "mymod:block/copper_lamp",
                        32,
                        32,
                        pixels,
                        SpriteCompressionProfile.ETC1S,
                        1));
        assertTrue(api.isRegistered("mymod:block/copper_lamp"));
        SpriteRegistration stored = registered.get("mymod:block/copper_lamp");
        assertArrayEquals(pixels, stored.rgba8Pixels());
        assertEquals(SpriteCompressionProfile.ETC1S, stored.profileHint());
    }
}
