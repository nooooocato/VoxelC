package dev.voxelc.adapter.texture;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.texture.cache.SpriteCompileInput;
import dev.voxelc.texture.rule.TextureRuleConfig;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.ComponentColorModel;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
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
import net.minecraft.server.packs.resources.ResourceMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stateless Minecraft resource-pack sprite decoder and 3-tier rule loader supporting {@link
 * TierATextureCoordinator} (PNG + {@code .mcmeta} strip decoding, {@link NativeImage} pixel
 * extraction, LabPBR sidecar filtering, and cutout-vs-translucent alpha classification).
 */
final class ResourcePackSpriteDecoder {

    private static final Logger LOGGER = LoggerFactory.getLogger("VoxelC-TextureTierA");
    private static final Identifier PACK_RULES_RESOURCE =
            Identifier.fromNamespaceAndPath("voxelc", "texture_rules.json");
    private static final Field ORIGINAL_IMAGE_FIELD = findOriginalImageField();

    private ResourcePackSpriteDecoder() {}

    private static Field findOriginalImageField() {
        try {
            Field f = SpriteContents.class.getDeclaredField("originalImage");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException _) {
            return null;
        }
    }

    /**
     * Returns {@code true} if {@code path} is a LabPBR/OptiFine sidecar map ({@code _n/_s/_e.png}).
     */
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
     * Lightweight metadata + compressed PNG stream parsed from PNG IHDR without {@code
     * ImageIO.read}.
     */
    record PreparedSpriteCandidate(
            String spriteKey,
            int frameWidth,
            int frameHeight,
            int animFrames,
            SpriteMcmetaAnimationSpec animSpec,
            byte[] pngBytes,
            byte[] mcmetaBytes) {}

    /**
     * Reads compressed PNG bytes, optional {@code .png.mcmeta}, and PNG IHDR dimensions without
     * invoking {@code ImageIO.read} so warm disk-cache hits avoid all pixel decoding.
     */
    static PreparedSpriteCandidate inspectResourceHeader(
            ResourceManager resourceManager, Identifier pngId, Resource pngResource) {
        try (InputStream in = pngResource.open()) {
            byte[] pngBytes = in.readAllBytes();
            int[] dims = parsePngIhdrDimensions(pngBytes);
            if (dims == null) {
                return null;
            }
            int imgW = dims[0];
            int imgH = dims[1];
            if (imgW <= 0 || imgH <= 0) {
                return null;
            }
            boolean mayHaveMcmeta =
                    pngResource.source() == null || imgH > imgW || hasNonEmptyMetadata(pngResource);
            byte[] mcmetaBytes = mayHaveMcmeta ? readOptionalMcmeta(resourceManager, pngId) : null;
            int rawAnimGuess =
                    (mcmetaBytes != null && imgH >= imgW && (imgH % imgW) == 0) ? (imgH / imgW) : 1;
            SpriteMcmetaAnimationSpec spec =
                    SpriteMcmetaAnimationSpec.parse(mcmetaBytes, rawAnimGuess);

            int frameW =
                    spec.isAnimated() && spec.frameWidthOverride() > 0
                            ? spec.frameWidthOverride()
                            : imgW;
            int frameH =
                    spec.isAnimated()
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
            return new PreparedSpriteCandidate(
                    spriteKey, frameW, frameH, animFrames, spec, pngBytes, mcmetaBytes);
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    /**
     * Decodes raw RGBA8 pixels for a cache-miss {@link PreparedSpriteCandidate} via {@code
     * ImageIO.read}.
     */
    static SpriteCompileInput decodeCandidateToCompileInput(
            PreparedSpriteCandidate candidate, Runnable decodeObserver) {
        if (candidate == null) {
            return null;
        }
        try {
            if (decodeObserver != null) {
                decodeObserver.run();
            }
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(candidate.pngBytes()));
            if (img == null) {
                return null;
            }
            int frameW = candidate.frameWidth();
            int totalH = candidate.animFrames() * candidate.frameHeight();
            if (img.getWidth() < frameW || img.getHeight() < totalH) {
                return null;
            }
            byte[] rgba = extractRawRgba8(img, frameW, totalH);
            boolean cutout = isCutoutAlphaProfile(rgba);
            return new SpriteCompileInput(
                    candidate.spriteKey(),
                    frameW,
                    candidate.frameHeight(),
                    candidate.animFrames(),
                    rgba,
                    candidate.mcmetaBytes(),
                    cutout,
                    null);
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    /**
     * Extracts verbatim 8-bit RGBA channel samples from {@code img} without Java AWT's {@code
     * ColorSpace.CS_GRAY -> CS_sRGB} gamma conversion ({@code x^(1/2.2)}) that {@link
     * BufferedImage#getRGB(int, int)} applies to PNG {@code colorType=0/4} grayscale sprites such
     * as Minecraft's {@code grass_block_top.png} and {@code stone.png}.
     */
    static byte[] extractRawRgba8(BufferedImage img, int width, int height) {
        ColorModel cm = img.getColorModel();
        Raster raster = img.getRaster();
        byte[] rgba = new byte[width * height * 4];
        int outIdx = 0;

        if (cm instanceof ComponentColorModel && !cm.isAlphaPremultiplied()) {
            int csType = cm.getColorSpace().getType();
            if (csType == ColorSpace.TYPE_GRAY) {
                boolean hasAlpha = cm.hasAlpha() && raster.getNumBands() >= 2;
                int grayBits = cm.getComponentSize(0);
                int alphaBits = hasAlpha ? cm.getComponentSize(1) : 8;
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        int g = normalizeSampleTo8Bit(raster.getSample(x, y, 0), grayBits);
                        int a =
                                hasAlpha
                                        ? normalizeSampleTo8Bit(
                                                raster.getSample(x, y, 1), alphaBits)
                                        : 255;
                        rgba[outIdx++] = (byte) g;
                        rgba[outIdx++] = (byte) g;
                        rgba[outIdx++] = (byte) g;
                        rgba[outIdx++] = (byte) a;
                    }
                }
                return rgba;
            }
            if (csType == ColorSpace.TYPE_RGB && raster.getNumBands() >= 3) {
                boolean hasAlpha = cm.hasAlpha() && raster.getNumBands() >= 4;
                int rBits = cm.getComponentSize(0);
                int gBits = cm.getComponentSize(1);
                int bBits = cm.getComponentSize(2);
                int aBits = hasAlpha ? cm.getComponentSize(3) : 8;
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        rgba[outIdx++] =
                                (byte) normalizeSampleTo8Bit(raster.getSample(x, y, 0), rBits);
                        rgba[outIdx++] =
                                (byte) normalizeSampleTo8Bit(raster.getSample(x, y, 1), gBits);
                        rgba[outIdx++] =
                                (byte) normalizeSampleTo8Bit(raster.getSample(x, y, 2), bBits);
                        rgba[outIdx++] =
                                (byte)
                                        (hasAlpha
                                                ? normalizeSampleTo8Bit(
                                                        raster.getSample(x, y, 3), aBits)
                                                : 255);
                    }
                }
                return rgba;
            }
        }

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int argb = img.getRGB(x, y);
                rgba[outIdx++] = (byte) ((argb >>> 16) & 0xFF);
                rgba[outIdx++] = (byte) ((argb >>> 8) & 0xFF);
                rgba[outIdx++] = (byte) (argb & 0xFF);
                rgba[outIdx++] = (byte) ((argb >>> 24) & 0xFF);
            }
        }
        return rgba;
    }

    private static int normalizeSampleTo8Bit(int sample, int bits) {
        if (bits == 8) {
            return sample & 0xFF;
        }
        if (bits == 16) {
            return (sample >>> 8) & 0xFF;
        }
        int max = (1 << Math.clamp(bits, 1, 16)) - 1;
        return Math.clamp((sample * 255 + (max / 2)) / max, 0, 255);
    }

    /**
     * Decodes a resource-pack PNG and optional {@code .png.mcmeta} into a {@link
     * SpriteCompileInput}, populating {@code animSpecsByKey} for animated sprite strips.
     */
    static SpriteCompileInput decodeResourceSprite(
            ResourceManager resourceManager,
            Identifier pngId,
            Resource pngResource,
            Map<String, SpriteMcmetaAnimationSpec> animSpecsByKey) {
        PreparedSpriteCandidate candidate =
                inspectResourceHeader(resourceManager, pngId, pngResource);
        if (candidate == null) {
            return null;
        }
        if (candidate.animSpec().isAnimated() && animSpecsByKey != null) {
            animSpecsByKey.put(candidate.spriteKey(), candidate.animSpec());
        }
        return decodeCandidateToCompileInput(candidate, null);
    }

    /**
     * Parses width and height from the 24-byte PNG signature + IHDR chunk without full image
     * decoding.
     */
    static int[] parsePngIhdrDimensions(byte[] pngBytes) {
        if (pngBytes == null || pngBytes.length < 24) {
            return null;
        }
        if ((pngBytes[0] & 0xFF) != 0x89
                || pngBytes[1] != 'P'
                || pngBytes[2] != 'N'
                || pngBytes[3] != 'G'
                || (pngBytes[4] & 0xFF) != 0x0D
                || (pngBytes[5] & 0xFF) != 0x0A
                || (pngBytes[6] & 0xFF) != 0x1A
                || (pngBytes[7] & 0xFF) != 0x0A) {
            return null;
        }
        if (pngBytes[12] != 'I'
                || pngBytes[13] != 'H'
                || pngBytes[14] != 'D'
                || pngBytes[15] != 'R') {
            return null;
        }
        int width =
                ((pngBytes[16] & 0xFF) << 24)
                        | ((pngBytes[17] & 0xFF) << 16)
                        | ((pngBytes[18] & 0xFF) << 8)
                        | (pngBytes[19] & 0xFF);
        int height =
                ((pngBytes[20] & 0xFF) << 24)
                        | ((pngBytes[21] & 0xFF) << 16)
                        | ((pngBytes[22] & 0xFF) << 8)
                        | (pngBytes[23] & 0xFF);
        return new int[] {width, height};
    }

    /**
     * Extracts tightly packed RGBA8 pixels across all animation frames from a live {@link
     * SpriteContents}.
     */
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

    /**
     * Loads 3-tier JSON texture rules from user config, active resource pack, or built-in defaults.
     */
    static TextureRuleConfig loadRulesConfig(ResourceManager resourceManager, Path userRulesPath) {
        if (userRulesPath != null && Files.isRegularFile(userRulesPath)) {
            try {
                return TextureRuleConfig.parseJsonOrDefault(
                        Files.readString(userRulesPath, StandardCharsets.UTF_8));
            } catch (IOException ex) {
                LOGGER.warn(
                        "Failed reading user texture rules {}: {}", userRulesPath, ex.getMessage());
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
                LOGGER.warn(
                        "Failed reading pack texture rules {}: {}",
                        PACK_RULES_RESOURCE,
                        ex.getMessage());
            }
        }
        return TextureRuleConfig.defaults();
    }

    private static boolean hasNonEmptyMetadata(Resource pngResource) {
        try {
            return pngResource.metadata() != ResourceMetadata.EMPTY;
        } catch (IOException | RuntimeException _) {
            // Malformed third-party .png.mcmeta JSON must not drop the sprite; fall back to lenient
            // parser.
            return true;
        }
    }

    private static byte[] readOptionalMcmeta(ResourceManager resourceManager, Identifier pngId) {
        Identifier mcmetaId =
                Identifier.fromNamespaceAndPath(pngId.getNamespace(), pngId.getPath() + ".mcmeta");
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
