package dev.voxelc.lod;

/**
 * Pure-JDK functional sink accepting raw 80-byte Stream-2 {@code GeneralQuad} parameters,
 * decoupling {@code :voxelc-lod} from {@code :voxelc-core}'s {@code DynamicQuadRingBuffer}.
 */
@FunctionalInterface
public interface DynamicQuadSink {

    /**
     * Appends one raw 80-byte general quad and returns its assigned slot index, or a negative value
     * when the backing ring buffer is full.
     */
    int appendQuadRaw(
            float ox,
            float oy,
            float oz,
            int packedMeta,
            float ux,
            float uy,
            float uz,
            int packedColor,
            float vx,
            float vy,
            float vz,
            int packedLight,
            float uvOriginU,
            float uvOriginV,
            float uvAxisUu,
            float uvAxisUv,
            float uvAxisVu,
            float uvAxisVv,
            int bakedShadeOrAux,
            int auxFlags);
}
