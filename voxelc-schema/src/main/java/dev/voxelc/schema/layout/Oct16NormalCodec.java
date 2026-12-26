package dev.voxelc.schema.layout;

/**
 * Shared octahedral 16-bit ({@code 8+8} unorm) normal encoder matching {@code
 * common/packing.slang#encodeOct16Normal} for Stream 1 static general quads and Stream 2 dynamic
 * quads.
 */
public final class Oct16NormalCodec {

    /** Neutral center quantized coordinate ({@code 128} maps to {@code ~0.0}). */
    public static final int CENTER_BYTE = 128;

    /** Packed neutral oct16 value ({@code (128, 128)}). */
    public static final int CENTER_OCT16 = CENTER_BYTE | (CENTER_BYTE << 8);

    private static final float DEGENERATE_L1_EPS = 1e-6f;

    private Oct16NormalCodec() {}

    /**
     * Encodes a 3D normal vector (need not be unit length) into packed 16-bit octahedral form
     * ({@code [7:0] = octX}, {@code [15:8] = octY}). Degenerate near-zero vectors return {@link
     * #CENTER_OCT16}.
     *
     * @param nx normal X component
     * @param ny normal Y component
     * @param nz normal Z component
     * @return packed 16-bit unsigned value in {@code [0, 0xFFFF]}
     */
    public static int encodeOct16(float nx, float ny, float nz) {
        float l1 = Math.abs(nx) + Math.abs(ny) + Math.abs(nz);
        if (l1 < DEGENERATE_L1_EPS) {
            return CENTER_OCT16;
        }
        float ox = nx / l1;
        float oy = ny / l1;
        if (nz < 0.0f) {
            float wrappedX = (1.0f - Math.abs(oy)) * (ox >= 0.0f ? 1.0f : -1.0f);
            float wrappedY = (1.0f - Math.abs(ox)) * (oy >= 0.0f ? 1.0f : -1.0f);
            ox = wrappedX;
            oy = wrappedY;
        }
        int qx = encodeByte(ox);
        int qy = encodeByte(oy);
        return qx | (qy << 8);
    }

    /**
     * Computes the geometric cross product {@code edgeU x edgeV} and encodes it via {@link
     * #encodeOct16(float, float, float)}.
     *
     * @param euX edge U X
     * @param euY edge U Y
     * @param euZ edge U Z
     * @param evX edge V X
     * @param evY edge V Y
     * @param evZ edge V Z
     * @return packed 16-bit octahedral normal
     */
    public static int encodeOct16FromEdges(
            float euX, float euY, float euZ, float evX, float evY, float evZ) {
        float rx = euY * evZ - euZ * evY;
        float ry = euZ * evX - euX * evZ;
        float rz = euX * evY - euY * evX;
        return encodeOct16(rx, ry, rz);
    }

    /**
     * @param oct16 packed 16-bit octahedral normal @return quantized X byte in {@code [0, 255]}.
     */
    public static int octX(int oct16) {
        return oct16 & 0xFF;
    }

    /**
     * @param oct16 packed 16-bit octahedral normal @return quantized Y byte in {@code [0, 255]}.
     */
    public static int octY(int oct16) {
        return (oct16 >>> 8) & 0xFF;
    }

    private static int encodeByte(float val) {
        return Math.clamp(Math.round((val * 0.5f + 0.5f) * 255.0f), 0, 255);
    }
}
