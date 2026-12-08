package dev.voxelc.adapter.texture;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.texture.cache.SpriteCompileInput;
import dev.voxelc.texture.rule.TextureRuleConfig;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.imageio.ImageIO;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stateless Minecraft resource-pack sprite decoder and 3-tier rule loader supporting
 * {@link TierATextureCoordinator} (PNG + {@code .mcmeta} strip decoding, {@link NativeImage}
 * pixel extraction, LabPBR sidecar filtering, and cutout-vs-translucent alpha classification).
 */
final class ResourcePackSpriteDecoder {

    private static final Logger LOGGER = LoggerFactory.getLogger("VoxelC-TextureTierA");
    private static final Identifier PACK_RULES_RESOURCE =
            Identifier.fromNamespaceAndPath("voxelc", "texture_rules.json");
    private static final Field ORIGINAL_IMAGE_FIELD = findOriginalImageField();

    private ResourcePackSpriteDecoder() {
    }

    private static Field findOriginalImageField() {
        try {
            Field f = SpriteContents.class.getDeclaredField("originalImage");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException _) {
            return null;
        }
    }

    /** Returns {@code true} if {@code path} is a LabPBR/OptiFine sidecar map ({@code _n/_s/_e.png}). */
    static boolean isLabPbrSidecarPath(String path) {
        if (path == null) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith("_n.png") || lower.endsWith("_s.png") || lower.endsWith("_e.png");
    }

    /**
     * Classifies whether an RGBA8 sprite represents a binary cutout texture (foliage, grass, glass
     * frame, bars, rails) rather than an opaque texture or a smooth translucent texture (stained
     * glass, ice, water, slime, honey).
     *
     * <p>Prevents translucent sprites from undergoing binary alpha-test coverage rescaling in
     * {@code CoveragePreservingMipGenerator}, which would otherwise zero out or distort smooth
     * translucency on mip levels {@code >= 1}.
     */
    static boolean isCutoutAlphaProfile(byte[] rgba8) {
        if (rgba8 == null || rgba8.length < 4) {
            return false;
        }
        int holes = 0;
        int translucent = 0;
        for (int i = 3; i < rgba8.length; i += 4) {
            int a = rgba8[i] & 0xFF;
            if (a <= 15) {
                holes++;
            } else if (a < 240) {
                translucent++;
            }
        }
        return holes > 0 && translucent <= holes;
    }

    /**
     * Decodes a resource-pack PNG and optional {@code .png.mcmeta} into a {@link SpriteCompileInput},
     * populating {@code animSpecsByKey} for animated sprite strips.
     */
    static SpriteCompileInput decodeResourceSprite(
            ResourceManager resourceManager,
            Identifier pngId,
            Resource pngResource,
            Map<String, SpriteMcmetaAnimationSpec> animSpecsByKey) {
        try (InputStream in = pngResource.open()) {
            BufferedImage img = ImageIO.read(in);
            if (img == null) {
                return null;
            }
            int imgW = img.getWidth();
            int imgH = img.getHeight();
            if (imgW <= 0 || imgH <= 0) {
                return null;
            }
            byte[] mcmetaBytes = readOptionalMcmeta(resourceManager, pngId);
            int rawAnimGuess = (mcmetaBytes != null && imgH >= imgW && (imgH % imgW) == 0) ? (imgH / imgW) : 1;
            SpriteMcmetaAnimationSpec spec = SpriteMcmetaAnimationSpec.parse(mcmetaBytes, rawAnimGuess);

            int frameW = spec.isAnimated() && spec.frameWidthOverride() > 0 ? spec.frameWidthOverride() : imgW;
            int frameH = spec.isAnimated()
                    ? (spec.frameHeightOverride() > 0 ? spec.frameHeightOverride() : frameW)
                    : imgH;
            if (!TierATextureCoordinator.isTierAEligibleDimensions(frameW, frameH)
                    || imgW < frameW
                    || imgH < frameH) {
                return null;
            }
            int animFrames = spec.isAnimated() ? Math.max(1, imgH / frameH) : 1;
            if (spec.isAnimated()) {
                spec = SpriteMcmetaAnimationSpec.parse(mcmetaBytes, animFrames);
            }
            String spriteKey = toSpriteKey(pngId);
            if (spec.isAnimated() && animSpecsByKey != null) {
                animSpecsByKey.put(spriteKey, spec);
            }

            int totalH = animFrames * frameH;
            byte[] rgba = new byte[frameW * totalH * 4];
            int outIdx = 0;
            for (int y = 0; y < totalH; y++) {
                for (int x = 0; x < frameW; x++) {
                    int argb = img.getRGB(x, y);
                    rgba[outIdx++] = (byte) ((argb >>> 16) & 0xFF);
                    rgba[outIdx++] = (byte) ((argb >>> 8) & 0xFF);
                    rgba[outIdx++] = (byte) (argb & 0xFF);
                    rgba[outIdx++] = (byte) ((argb >>> 24) & 0xFF);
                }
            }
            boolean cutout = isCutoutAlphaProfile(rgba);
            return new SpriteCompileInput(spriteKey, frameW, frameH, animFrames, rgba, mcmetaBytes, cutout, null);
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    /** Extracts tightly packed RGBA8 pixels across all animation frames from a live {@link SpriteContents}. */
    static byte[] extractSpriteRgba8(SpriteContents contents, int frameW, int frameH) {
        if (ORIGINAL_IMAGE_FIELD == null || contents == null) {
            return null;
        }
        try {
            if (!(ORIGINAL_IMAGE_FIELD.get(contents) instanceof NativeImage img)) {
                return null;
            }
            int imgW = img.getWidth();
            int imgH = img.getHeight();
            if (imgW < frameW || imgH < frameH) {
                return null;
            }
            int animFrames = Math.max(1, imgH / frameH);
            int totalHeight = animFrames * frameH;
            byte[] rgba = new byte[frameW * totalHeight * 4];
            int outIdx = 0;
            for (int y = 0; y < totalHeight; y++) {
                for (int x = 0; x < frameW; x++) {
                    int argb = img.getPixel(x, y);
                    rgba[outIdx++] = (byte) ((argb >>> 16) & 0xFF);
                    rgba[outIdx++] = (byte) ((argb >>> 8) & 0xFF);
                    rgba[outIdx++] = (byte) (argb & 0xFF);
                    rgba[outIdx++] = (byte) ((argb >>> 24) & 0xFF);
                }
            }
            return rgba;
        } catch (ReflectiveOperationException | RuntimeException _) {
            return null;
        }
    }

    /** Loads 3-tier JSON texture rules from user config, active resource pack, or built-in defaults. */
    static TextureRuleConfig loadRulesConfig(ResourceManager resourceManager, Path userRulesPath) {
        if (userRulesPath != null && Files.isRegularFile(userRulesPath)) {
            try {
                return TextureRuleConfig.parseJsonOrDefault(Files.readString(userRulesPath, StandardCharsets.UTF_8));
            } catch (IOException ex) {
                LOGGER.warn("Failed reading user texture rules {}: {}", userRulesPath, ex.getMessage());
            }
        }
        if (resourceManager != null) {
            try {
                Optional<Resource> res = resourceManager.getResource(PACK_RULES_RESOURCE);
                if (res.isPresent()) {
                    try (InputStream in = res.get().open()) {
                        return TextureRuleConfig.parseJsonOrDefault(
                                new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException ex) {
                LOGGER.warn("Failed reading pack texture rules {}: {}", PACK_RULES_RESOURCE, ex.getMessage());
            }
        }
        return TextureRuleConfig.defaults();
    }

    private static byte[] readOptionalMcmeta(ResourceManager resourceManager, Identifier pngId) {
        Identifier mcmetaId = Identifier.fromNamespaceAndPath(pngId.getNamespace(), pngId.getPath() + ".mcmeta");
        try {
            Optional<Resource> res = resourceManager.getResource(mcmetaId);
            if (res.isEmpty()) {
                return null;
            }
            try (InputStream in = res.get().open()) {
                return in.readAllBytes();
            }
        } catch (IOException _) {
            return null;
        }
    }

    private static String toSpriteKey(Identifier pngId) {
        String p = pngId.getPath();
        if (p.startsWith("textures/")) {
            p = p.substring("textures/".length());
        }
        if (p.endsWith(".png")) {
            p = p.substring(0, p.length() - 4);
        }
        return pngId.getNamespace() + ":" + p;
    }
}
