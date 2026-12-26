package dev.voxelc.texture.codec;

import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.texture.mip.MipChain;
import dev.voxelc.texture.mip.MipLevel;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.libc.LibCStdlib;
import org.lwjgl.util.ktx.KTX;
import org.lwjgl.util.ktx.ktxBasisParams;
import org.lwjgl.util.ktx.ktxTexture;
import org.lwjgl.util.ktx.ktxTexture2;
import org.lwjgl.util.ktx.ktxTextureCreateInfo;

/**
 * Khronos {@code libktx} ({@code org.lwjgl:lwjgl-ktx}) encoder and multi-target transcoder for
 * GPU-agnostic KTX2 textures with Basis Universal ({@code UASTC + Zstd} / {@code ETC1S}) and
 * bit-exact {@code LOSSLESS} ({@code RGBA8_SRGB} / {@code R8_UNORM}) storage.
 */
public final class Ktx2TextureCodec {

    /** Canonical encoder version token embedded into GPU-agnostic SHA-256 disk cache keys. */
    public static final String ENCODER_VERSION = "ktx2-basisu-v2";

    /** Official 12-byte KTX2 file identifier magic sequence. */
    private static final byte[] KTX2_MAGIC = {
        (byte) 0xAB, 0x4B, 0x54, 0x58, 0x20, 0x32, 0x30, (byte) 0xBB, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private static final int ZSTD_COMPRESSION_LEVEL = 5;
    private static final int ETC1S_QUALITY_LEVEL = 128;
    private static final int ETC1S_COMPRESSION_LEVEL = 2;

    private Ktx2TextureCodec() {}

    /**
     * Checks whether {@code bytes} begins with the 12-byte KTX2 file identifier magic.
     *
     * @param bytes raw container bytes (nullable)
     * @return {@code true} if the KTX2 magic prefix matches
     */
    public static boolean hasValidKtx2Magic(byte[] bytes) {
        if (bytes == null || bytes.length < KTX2_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < KTX2_MAGIC.length; i++) {
            if (bytes[i] != KTX2_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    /** Encodes a single-frame RGBA8 color mip chain into a KTX2 container. */
    public static byte[] encodeColor(MipChain mipChain, SpriteCompressionProfile profile) {
        return encodeColorFrames(List.of(Objects.requireNonNull(mipChain, "mipChain")), profile);
    }

    /** Encodes one or more RGBA8 color animation frames into a KTX2 container. */
    public static byte[] encodeColorFrames(
            List<MipChain> frames, SpriteCompressionProfile profile) {
        return encodeFrames(frames, 4, TextureTranscodeTarget.RGBA8_SRGB.vkFormat(), profile);
    }

    /** Encodes a single-frame R8 cutout alpha mip chain into a KTX2 container. */
    public static byte[] encodeAlpha(MipChain alphaMipChain, SpriteCompressionProfile profile) {
        return encodeAlphaFrames(
                List.of(Objects.requireNonNull(alphaMipChain, "alphaMipChain")), profile);
    }

    /** Encodes one or more R8 cutout alpha animation frames into a KTX2 container. */
    public static byte[] encodeAlphaFrames(
            List<MipChain> alphaFrames, SpriteCompressionProfile profile) {
        return encodeFrames(alphaFrames, 1, TextureTranscodeTarget.R8_UNORM.vkFormat(), profile);
    }

    /**
     * Validates and inspects KTX2 header metadata without performing Basis transcoding.
     *
     * @param ktx2Bytes raw KTX2 bytes
     * @return inspected {@link Ktx2HeaderInfo}
     * @throws IllegalArgumentException if {@code ktx2Bytes} is truncated, corrupt, or invalid
     */
    public static Ktx2HeaderInfo inspectHeader(byte[] ktx2Bytes) {
        if (!hasValidKtx2Magic(ktx2Bytes)) {
            throw new IllegalArgumentException("Invalid KTX2 magic header");
        }
        ktxTexture2 tex2 = loadFromMemory(ktx2Bytes, KTX.KTX_TEXTURE_CREATE_NO_FLAGS);
        try {
            return new Ktx2HeaderInfo(
                    tex2.baseWidth(),
                    tex2.baseHeight(),
                    Math.max(1, tex2.numLayers()),
                    tex2.numLevels(),
                    tex2.vkFormat(),
                    tex2.supercompressionScheme(),
                    KTX.ktxTexture2_NeedsTranscoding(tex2));
        } finally {
            KTX.ktxTexture2_Destroy(tex2);
        }
    }

    /**
     * Transcodes a cached KTX2 container into GPU-ready mip buffers for {@code target}.
     *
     * @param ktx2Bytes raw KTX2 container bytes
     * @param target target GPU upload format negotiated for the active Vulkan device
     * @return transcoded subresources across all layers and mip levels
     */
    public static TranscodedTexture transcode(byte[] ktx2Bytes, TextureTranscodeTarget target) {
        Objects.requireNonNull(target, "target");
        if (!hasValidKtx2Magic(ktx2Bytes)) {
            throw new IllegalArgumentException("Invalid KTX2 magic header");
        }
        ktxTexture2 tex2 = loadFromMemory(ktx2Bytes, KTX.KTX_TEXTURE_CREATE_LOAD_IMAGE_DATA_BIT);
        try {
            boolean needsTranscode = KTX.ktxTexture2_NeedsTranscoding(tex2);
            boolean extractRedFromRgba = false;
            boolean extractAlphaFromRgba = false;

            if (needsTranscode) {
                int err = KTX.ktxTexture2_TranscodeBasis(tex2, target.ktxTranscodeFormat(), 0);
                checkKtxSuccess(err, "ktxTexture2_TranscodeBasis(" + target + ")");
                extractRedFromRgba = (target == TextureTranscodeTarget.R8_UNORM);
            } else if (tex2.vkFormat() != target.vkFormat()) {
                if (tex2.vkFormat() == TextureTranscodeTarget.RGBA8_SRGB.vkFormat()
                        && target == TextureTranscodeTarget.R8_UNORM) {
                    extractAlphaFromRgba = true;
                } else {
                    throw new IllegalArgumentException(
                            "Lossless KTX2 vkFormat="
                                    + tex2.vkFormat()
                                    + " cannot be transcoded to "
                                    + target
                                    + " (vkFormat="
                                    + target.vkFormat()
                                    + ")");
                }
            }

            int baseW = tex2.baseWidth();
            int baseH = tex2.baseHeight();
            int layers = Math.max(1, tex2.numLayers());
            int levels = tex2.numLevels();
            ByteBuffer fullData = tex2.pData();
            if (fullData == null) {
                throw new IllegalStateException(
                        "KTX2 image data pointer is null after load/transcode");
            }

            List<TranscodedMip> mips = new ArrayList<>(layers * levels);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                PointerBuffer pOffset = stack.mallocPointer(1);
                for (int layer = 0; layer < layers; layer++) {
                    for (int level = 0; level < levels; level++) {
                        int mw = Math.max(1, baseW >>> level);
                        int mh = Math.max(1, baseH >>> level);
                        int err = KTX.ktxTexture2_GetImageOffset(tex2, level, layer, 0, pOffset);
                        checkKtxSuccess(err, "ktxTexture2_GetImageOffset");
                        int offset = Math.toIntExact(pOffset.get(0));
                        int size = Math.toIntExact(KTX.ktxTexture2_GetImageSize(tex2, level));

                        byte[] raw = new byte[size];
                        fullData.slice(offset, size).get(raw);

                        byte[] payload;
                        if (extractRedFromRgba) {
                            payload = extractChannel(raw, mw * mh, 0);
                        } else if (extractAlphaFromRgba) {
                            payload = extractChannel(raw, mw * mh, 3);
                        } else {
                            payload = raw;
                        }
                        mips.add(new TranscodedMip(layer, level, mw, mh, payload));
                    }
                }
            }
            return new TranscodedTexture(baseW, baseH, layers, levels, target, mips);
        } finally {
            KTX.ktxTexture2_Destroy(tex2);
        }
    }

    private static byte[] encodeFrames(
            List<MipChain> frames,
            int expectedChannels,
            int vkFormat,
            SpriteCompressionProfile profile) {
        Objects.requireNonNull(frames, "frames");
        Objects.requireNonNull(profile, "profile");
        if (frames.isEmpty()) {
            throw new IllegalArgumentException("At least one frame MipChain is required");
        }
        MipChain first = frames.getFirst();
        int baseW = first.baseWidth();
        int baseH = first.baseHeight();
        int mipLevels = first.levelCount();
        for (int i = 0; i < frames.size(); i++) {
            MipChain frame = Objects.requireNonNull(frames.get(i), "frames[" + i + "]");
            if (frame.channels() != expectedChannels) {
                throw new IllegalArgumentException(
                        "Expected " + expectedChannels + " channels, got " + frame.channels());
            }
            if (frame.baseWidth() != baseW
                    || frame.baseHeight() != baseH
                    || frame.levelCount() != mipLevels) {
                throw new IllegalArgumentException(
                        "All animation frames must share identical base dimensions and mip count");
            }
        }

        int layerCount = frames.size();
        ktxTexture2 tex2;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ktxTextureCreateInfo createInfo =
                    ktxTextureCreateInfo
                            .calloc(stack)
                            .vkFormat(vkFormat)
                            .baseWidth(baseW)
                            .baseHeight(baseH)
                            .baseDepth(1)
                            .numDimensions(2)
                            .numLevels(mipLevels)
                            .numLayers(layerCount)
                            .numFaces(1)
                            .isArray(layerCount > 1)
                            .generateMipmaps(false);

            PointerBuffer pTex = stack.mallocPointer(1);
            int err =
                    KTX.ktxTexture2_Create(createInfo, KTX.KTX_TEXTURE_CREATE_ALLOC_STORAGE, pTex);
            checkKtxSuccess(err, "ktxTexture2_Create");
            tex2 = ktxTexture2.create(pTex.get(0));
        }

        try {
            populateSubresources(tex2, frames, baseW, baseH, expectedChannels);
            compressIfRequested(tex2, profile);
            return writeToByteArray(tex2);
        } finally {
            KTX.ktxTexture2_Destroy(tex2);
        }
    }

    private static void populateSubresources(
            ktxTexture2 tex2, List<MipChain> frames, int baseW, int baseH, int channels) {
        int maxMipBytes = Math.multiplyExact(Math.multiplyExact(baseW, baseH), channels);
        ByteBuffer staging = MemoryUtil.memAlloc(maxMipBytes);
        try {
            ktxTexture baseTex = ktxTexture.create(tex2.address());
            for (int layer = 0; layer < frames.size(); layer++) {
                MipChain chain = frames.get(layer);
                for (int level = 0; level < chain.levelCount(); level++) {
                    MipLevel mip = chain.level(level);
                    byte[] bytes = mip.data();
                    staging.clear();
                    staging.put(bytes);
                    staging.flip();
                    int err = KTX.ktxTexture_SetImageFromMemory(baseTex, level, layer, 0, staging);
                    checkKtxSuccess(
                            err,
                            "ktxTexture_SetImageFromMemory(layer="
                                    + layer
                                    + ", level="
                                    + level
                                    + ")");
                }
            }
        } finally {
            MemoryUtil.memFree(staging);
        }
    }

    private static void compressIfRequested(ktxTexture2 tex2, SpriteCompressionProfile profile) {
        if (profile == SpriteCompressionProfile.LOSSLESS) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ktxBasisParams params =
                    ktxBasisParams.calloc(stack).structSize(ktxBasisParams.SIZEOF).threadCount(1);
            if (profile == SpriteCompressionProfile.UASTC) {
                params.codec(KTX.KTX_BASIS_CODEC_UASTC_LDR_4x4)
                        .uastcFlags(KTX.KTX_PACK_UASTC_LEVEL_DEFAULT)
                        .uastcRDO(true)
                        .uastcRDOQualityScalar(1.0f);
                checkKtxSuccess(
                        KTX.ktxTexture2_CompressBasisEx(tex2, params),
                        "ktxTexture2_CompressBasisEx(UASTC)");
                checkKtxSuccess(
                        KTX.ktxTexture2_DeflateZstd(tex2, ZSTD_COMPRESSION_LEVEL),
                        "ktxTexture2_DeflateZstd");
            } else {
                params.codec(KTX.KTX_BASIS_CODEC_ETC1S)
                        .qualityLevel(ETC1S_QUALITY_LEVEL)
                        .etc1sCompressionLevel(ETC1S_COMPRESSION_LEVEL);
                checkKtxSuccess(
                        KTX.ktxTexture2_CompressBasisEx(tex2, params),
                        "ktxTexture2_CompressBasisEx(ETC1S)");
            }
        }
    }

    private static byte[] writeToByteArray(ktxTexture2 tex2) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pDst = stack.mallocPointer(1);
            PointerBuffer pSize = stack.mallocPointer(1);
            int err = KTX.ktxTexture2_WriteToMemory(tex2, pDst, pSize);
            checkKtxSuccess(err, "ktxTexture2_WriteToMemory");
            long nativePtr = pDst.get(0);
            try {
                int length = Math.toIntExact(pSize.get(0));
                byte[] out = new byte[length];
                MemoryUtil.memByteBuffer(nativePtr, length).get(out);
                return out;
            } finally {
                if (nativePtr != 0L) {
                    LibCStdlib.nfree(nativePtr);
                }
            }
        }
    }

    private static ktxTexture2 loadFromMemory(byte[] ktx2Bytes, int createFlags) {
        ByteBuffer nativeBuf = MemoryUtil.memAlloc(ktx2Bytes.length);
        try {
            nativeBuf.put(ktx2Bytes);
            nativeBuf.flip();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                PointerBuffer pTex = stack.mallocPointer(1);
                int err = KTX.ktxTexture2_CreateFromMemory(nativeBuf, createFlags, pTex);
                if (err != KTX.KTX_SUCCESS) {
                    throw new IllegalArgumentException(
                            "Failed to decode KTX2 container: "
                                    + KTX.ktxErrorString(err)
                                    + " ("
                                    + err
                                    + ")");
                }
                return ktxTexture2.create(pTex.get(0));
            }
        } finally {
            MemoryUtil.memFree(nativeBuf);
        }
    }

    private static byte[] extractChannel(byte[] rgba, int pixelCount, int channelOffset) {
        byte[] out = new byte[pixelCount];
        for (int i = 0; i < pixelCount; i++) {
            out[i] = rgba[i * 4 + channelOffset];
        }
        return out;
    }

    private static void checkKtxSuccess(int err, String op) {
        if (err != KTX.KTX_SUCCESS) {
            throw new IllegalStateException(
                    op + " failed: " + KTX.ktxErrorString(err) + " (" + err + ")");
        }
    }
}
