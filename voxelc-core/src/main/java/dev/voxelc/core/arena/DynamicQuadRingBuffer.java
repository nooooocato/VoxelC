package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Triple-buffered Stream 2 dynamic quad ring buffer ({@code 3 x capacityQuads x 80B}, Spec Sections
 * 2.8, 4.3, and 5.3).
 *
 * <p>Skips GPU transfer completely when {@code quadCount == 0} and supports {@link
 * #rollbackLastQuad()} so degenerate quads never leave 3-frame-old stale slot data visible.
 */
public final class DynamicQuadRingBuffer {

    /** Triple-buffered frame ring depth. */
    public static final int FRAMES_IN_FLIGHT = 3;

    /** Default per-slot quad capacity ({@code 131,072} quads, ~10 MiB). */
    public static final int DEFAULT_CAPACITY_QUADS = 131_072;

    /** Maximum per-slot quad capacity ({@code 262,144} quads). */
    public static final int MAX_CAPACITY_QUADS = 262_144;

    /** Backend upload port for Stream 2 staging -> device-local SSBO copy. */
    public interface DynamicQuadRingBackend {
        /**
         * Notifies the backend that dynamic collection is beginning for {@code frameIndex} so
         * native rings can advance their active slot and clear stale pending copy regions.
         *
         * @param frameIndex monotonic frame index
         */
        default void beginFrame(long frameIndex) {}

        /**
         * Optionally returns a persistent natively-mapped {@link ByteBuffer} for {@code ringSlot}
         * so quads are written directly without a Java heap staging copy (FR-3).
         *
         * @param ringSlot ring slot index {@code 0..2}
         * @param capacityBytes slot byte capacity ({@code capacityQuads * 80})
         * @return little-endian mapped buffer, or {@code null} to use lazy heap staging
         */
        default ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
            return null;
        }

        /**
         * Copies {@code byteLength} bytes from {@code src} into the device-local SSBO for {@code
         * ringSlot}.
         *
         * @param ringSlot ring slot index {@code 0..2}
         * @param src little-endian staging buffer
         * @param byteLength exact byte count ({@code quadCount * 80})
         */
        void uploadSlot(int ringSlot, ByteBuffer src, int byteLength);

        /**
         * Copies a contiguous sub-range ({@code byteOffset .. byteOffset + byteLength}) of an
         * already-started ring slot into the device-local SSBO (used to append first-person hand
         * quads after world flush).
         *
         * @param ringSlot ring slot index {@code 0..2}
         * @param src little-endian staging slice for the sub-range
         * @param byteOffset byte offset within {@code ringSlot}
         * @param byteLength byte length of the sub-range
         */
        default void uploadSlotRange(int ringSlot, ByteBuffer src, int byteOffset, int byteLength) {
            if (byteOffset == 0) {
                uploadSlot(ringSlot, src, byteLength);
                return;
            }
            throw new UnsupportedOperationException(
                    "uploadSlotRange with non-zero byteOffset requires override");
        }
    }

    private final DynamicQuadRingBackend backend;
    private final int capacityQuads;
    private final int slotBytes;
    private final ByteBuffer[] stagingSlots = new ByteBuffer[FRAMES_IN_FLIGHT];
    private int currentSlot;
    private int quadCount;
    private boolean trackingSubBounds;
    private boolean hasSubBounds;
    private float subMinX = Float.POSITIVE_INFINITY;
    private float subMinY = Float.POSITIVE_INFINITY;
    private float subMinZ = Float.POSITIVE_INFINITY;
    private float subMaxX = Float.NEGATIVE_INFINITY;
    private float subMaxY = Float.NEGATIVE_INFINITY;
    private float subMaxZ = Float.NEGATIVE_INFINITY;

    /**
     * Creates a triple-buffered dynamic quad ring.
     *
     * @param backend upload backend
     * @param capacityQuads quads per ring slot in {@code [1, 262_144]}
     */
    public DynamicQuadRingBuffer(DynamicQuadRingBackend backend, int capacityQuads) {
        this.backend = Objects.requireNonNull(backend, "backend");
        if (capacityQuads < 1 || capacityQuads > MAX_CAPACITY_QUADS) {
            throw new IllegalArgumentException(
                    "capacityQuads must be in [1, "
                            + MAX_CAPACITY_QUADS
                            + "], got "
                            + capacityQuads);
        }
        this.capacityQuads = capacityQuads;
        this.slotBytes = capacityQuads * GeneralQuadLayout.BYTE_SIZE;
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            ByteBuffer mapped = backend.mapSlot(i, slotBytes);
            if (mapped != null) {
                stagingSlots[i] = mapped.order(ByteOrder.LITTLE_ENDIAN);
            }
        }
    }

    /**
     * Re-queries {@link DynamicQuadRingBackend#mapSlot(int, int)} for all ring slots after a live
     * backend is attached post-construction, upgrading heap fallback buffers to zero-copy mapped
     * slots.
     */
    public void rebindBackend() {
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            ByteBuffer mapped = backend.mapSlot(i, slotBytes);
            if (mapped != null) {
                stagingSlots[i] = mapped.order(ByteOrder.LITTLE_ENDIAN);
            }
        }
    }

    private ByteBuffer ensureSlotBuffer(int slot) {
        ByteBuffer buf = stagingSlots[slot];
        if (buf == null) {
            buf = ByteBuffer.allocate(slotBytes).order(ByteOrder.LITTLE_ENDIAN);
            stagingSlots[slot] = buf;
        }
        return buf;
    }

    /**
     * Begins dynamic collection for {@code frameIndex}.
     *
     * @param frameIndex monotonic frame index
     */
    public void beginFrame(long frameIndex) {
        currentSlot = Math.floorMod(frameIndex, FRAMES_IN_FLIGHT);
        quadCount = 0;
        clearSubRangeBounds();
        backend.beginFrame(frameIndex);
    }

    /** Resets the recorded quad count for the active slot without uploading stale quads. */
    public void reset() {
        quadCount = 0;
        clearSubRangeBounds();
    }

    /**
     * Starts zero-allocation 3D AABB tracking for subsequent appended quads (e.g. First-Person
     * Hand).
     */
    public void beginSubRangeBounds() {
        clearSubRangeBounds();
        trackingSubBounds = true;
    }

    /**
     * Stops 3D AABB tracking while retaining the accumulated sub-range bounds for {@code
     * HandTileRoi}.
     */
    public void endSubRangeBounds() {
        trackingSubBounds = false;
    }

    private void clearSubRangeBounds() {
        trackingSubBounds = false;
        hasSubBounds = false;
        subMinX = Float.POSITIVE_INFINITY;
        subMinY = Float.POSITIVE_INFINITY;
        subMinZ = Float.POSITIVE_INFINITY;
        subMaxX = Float.NEGATIVE_INFINITY;
        subMaxY = Float.NEGATIVE_INFINITY;
        subMaxZ = Float.NEGATIVE_INFINITY;
    }

    private void accumSubRangeQuadBounds(
            float ox,
            float oy,
            float oz,
            float ux,
            float uy,
            float uz,
            float vx,
            float vy,
            float vz) {
        float x0 = ox, x1 = ox + ux, x2 = ox + vx, x3 = ox + ux + vx;
        float y0 = oy, y1 = oy + uy, y2 = oy + vy, y3 = oy + uy + vy;
        float z0 = oz, z1 = oz + uz, z2 = oz + vz, z3 = oz + uz + vz;
        float qMinX = Math.min(Math.min(x0, x1), Math.min(x2, x3));
        float qMaxX = Math.max(Math.max(x0, x1), Math.max(x2, x3));
        float qMinY = Math.min(Math.min(y0, y1), Math.min(y2, y3));
        float qMaxY = Math.max(Math.max(y0, y1), Math.max(y2, y3));
        float qMinZ = Math.min(Math.min(z0, z1), Math.min(z2, z3));
        float qMaxZ = Math.max(Math.max(z0, z1), Math.max(z2, z3));
        if (qMinX < subMinX) {
            subMinX = qMinX;
        }
        if (qMinY < subMinY) {
            subMinY = qMinY;
        }
        if (qMinZ < subMinZ) {
            subMinZ = qMinZ;
        }
        if (qMaxX > subMaxX) {
            subMaxX = qMaxX;
        }
        if (qMaxY > subMaxY) {
            subMaxY = qMaxY;
        }
        if (qMaxZ > subMaxZ) {
            subMaxZ = qMaxZ;
        }
        hasSubBounds = true;
    }

    /**
     * @return {@code true} if at least one quad was recorded since {@link #beginSubRangeBounds()}.
     */
    public boolean hasSubRangeBounds() {
        return hasSubBounds;
    }

    public float subRangeMinX() {
        return subMinX;
    }

    public float subRangeMinY() {
        return subMinY;
    }

    public float subRangeMinZ() {
        return subMinZ;
    }

    public float subRangeMaxX() {
        return subMaxX;
    }

    public float subRangeMaxY() {
        return subMaxY;
    }

    public float subRangeMaxZ() {
        return subMaxZ;
    }

    /**
     * Appends one 80B {@link GeneralQuadLayout.GeneralQuad} to the active staging slot.
     *
     * @param quad quad to append
     * @return assigned dynamic quad index, or {@code -1} if the ring slot is full
     */
    public int appendQuad(GeneralQuadLayout.GeneralQuad quad) {
        Objects.requireNonNull(quad, "quad");
        if (quadCount >= capacityQuads) {
            return -1;
        }
        int idx = quadCount;
        GeneralQuadLayout.writeTo(
                quad, ensureSlotBuffer(currentSlot), idx * GeneralQuadLayout.BYTE_SIZE);
        if (trackingSubBounds) {
            accumSubRangeQuadBounds(
                    quad.originX(),
                    quad.originY(),
                    quad.originZ(),
                    quad.edgeUX(),
                    quad.edgeUY(),
                    quad.edgeUZ(),
                    quad.edgeVX(),
                    quad.edgeVY(),
                    quad.edgeVZ());
        }
        quadCount++;
        return idx;
    }

    /**
     * Zero-allocation fast path writing 80B quad fields directly into the mapped slot cursor
     * (FR-4), avoiding per-quad {@link GeneralQuadLayout.GeneralQuad} record allocations.
     */
    public int appendQuadRaw(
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
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV,
            int bakedShadeOrAux,
            int auxFlags) {
        if (quadCount >= capacityQuads) {
            return -1;
        }
        int idx = quadCount;
        int off = idx * GeneralQuadLayout.BYTE_SIZE;
        ByteBuffer dst = ensureSlotBuffer(currentSlot);
        dst.putFloat(off, ox);
        dst.putFloat(off + 4, oy);
        dst.putFloat(off + 8, oz);
        dst.putInt(off + 12, packedMeta);
        dst.putFloat(off + 16, ux);
        dst.putFloat(off + 20, uy);
        dst.putFloat(off + 24, uz);
        dst.putInt(off + 28, packedColor);
        dst.putFloat(off + 32, vx);
        dst.putFloat(off + 36, vy);
        dst.putFloat(off + 40, vz);
        dst.putInt(off + 44, packedLight);
        dst.putFloat(off + 48, u0);
        dst.putFloat(off + 52, v0);
        dst.putFloat(off + 56, duU);
        dst.putFloat(off + 60, dvU);
        dst.putFloat(off + 64, duV);
        dst.putFloat(off + 68, dvV);
        dst.putInt(off + 72, bakedShadeOrAux);
        dst.putInt(off + 76, auxFlags);
        if (trackingSubBounds) {
            accumSubRangeQuadBounds(ox, oy, oz, ux, uy, uz, vx, vy, vz);
        }
        quadCount++;
        return idx;
    }

    /** Rolls back the most recently appended quad (called when geometric normal is degenerate). */
    public void rollbackLastQuad() {
        if (quadCount > 0) {
            quadCount--;
        }
    }

    /**
     * Uploads {@code quadCount * 80} bytes to the active ring slot, skipping the copy when {@code
     * quadCount == 0}.
     *
     * @return number of bytes uploaded ({@code 0} when skipped)
     */
    public int flushAndUpload() {
        if (quadCount == 0) {
            return 0;
        }
        int bytes = quadCount * GeneralQuadLayout.BYTE_SIZE;
        backend.uploadSlot(
                currentSlot,
                ensureSlotBuffer(currentSlot).slice(0, bytes).order(ByteOrder.LITTLE_ENDIAN),
                bytes);
        return bytes;
    }

    /**
     * Uploads only the appended quad range {@code [startQuadIndex, quadCount)} without disturbing
     * earlier quads already staged/dispatched earlier in the same frame.
     *
     * @param startQuadIndex starting quad index {@code >= 0}
     * @return number of bytes uploaded ({@code 0} when empty)
     */
    public int flushSubRangeAndUpload(int startQuadIndex) {
        if (startQuadIndex < 0 || startQuadIndex > quadCount) {
            throw new IllegalArgumentException(
                    "startQuadIndex must be in [0, " + quadCount + "], got " + startQuadIndex);
        }
        int subCount = quadCount - startQuadIndex;
        if (subCount <= 0) {
            return 0;
        }
        int byteOffset = startQuadIndex * GeneralQuadLayout.BYTE_SIZE;
        int bytes = subCount * GeneralQuadLayout.BYTE_SIZE;
        backend.uploadSlotRange(
                currentSlot,
                ensureSlotBuffer(currentSlot)
                        .slice(byteOffset, bytes)
                        .order(ByteOrder.LITTLE_ENDIAN),
                byteOffset,
                bytes);
        return bytes;
    }

    /**
     * @return number of quads recorded in the active frame.
     */
    public int quadCount() {
        return quadCount;
    }

    /**
     * @return active ring slot index {@code 0..2}.
     */
    public int currentSlot() {
        return currentSlot;
    }

    /**
     * @return per-slot quad capacity.
     */
    public int capacityQuads() {
        return capacityQuads;
    }
}
