package dev.voxelc.core.telemetry;

/**
 * Per-frame PCIe transfer accounting for the render thread: upload bytes, host readback bytes, and
 * the number of {@code vkCmdCopyBuffer}/{@code vkCmdUpdateBuffer} submissions recorded.
 *
 * <p>The ledger is deliberately allocation-free after construction so it can be updated from the
 * zero-allocation frame hot path (Spec FR-5, Product Guidelines "Zero-Allocation Hot Paths").
 */
public final class TransferStatsLedger {

    private long uploadBytes;
    private long readbackBytes;
    private int uploadCopyCount;
    private int readbackCopyCount;

    /** Resets every per-frame counter. Call once at frame start before recording transfers. */
    public void beginFrame() {
        uploadBytes = 0L;
        readbackBytes = 0L;
        uploadCopyCount = 0;
        readbackCopyCount = 0;
    }

    /**
     * Records a host-to-device transfer.
     *
     * <p>A non-positive {@code byteLength} means no transfer took place, so neither bytes nor
     * submissions are counted regardless of {@code copyCount}.
     *
     * @param byteLength bytes uploaded ({@code <= 0} is ignored entirely)
     * @param copyCount copy/update submissions used ({@code <= 0} is ignored)
     */
    public void recordUpload(long byteLength, int copyCount) {
        if (byteLength <= 0L) {
            return;
        }
        uploadBytes += byteLength;
        if (copyCount > 0) {
            uploadCopyCount += copyCount;
        }
    }

    /**
     * Records a device-to-host readback.
     *
     * <p>A non-positive {@code byteLength} means no transfer took place, so neither bytes nor
     * submissions are counted regardless of {@code copyCount}.
     *
     * @param byteLength bytes read back ({@code <= 0} is ignored entirely)
     * @param copyCount copy submissions used ({@code <= 0} is ignored)
     */
    public void recordReadback(long byteLength, int copyCount) {
        if (byteLength <= 0L) {
            return;
        }
        readbackBytes += byteLength;
        if (copyCount > 0) {
            readbackCopyCount += copyCount;
        }
    }

    /**
     * @return bytes uploaded host-to-device this frame.
     */
    public long uploadBytes() {
        return uploadBytes;
    }

    /**
     * @return bytes read back device-to-host this frame.
     */
    public long readbackBytes() {
        return readbackBytes;
    }

    /**
     * @return number of host-to-device copy/update submissions recorded this frame.
     */
    public int uploadCopyCount() {
        return uploadCopyCount;
    }

    /**
     * @return number of device-to-host readback copy submissions recorded this frame.
     */
    public int readbackCopyCount() {
        return readbackCopyCount;
    }

    /**
     * Returns all copy submissions recorded this frame, uploads plus readbacks.
     *
     * <p>Use {@link #uploadCopyCount()} when reporting upload pressure; this total is the raw
     * number of {@code vkCmdCopyBuffer}/{@code vkCmdUpdateBuffer} submissions.
     *
     * @return total copy/update submissions
     */
    public int copyCommandCount() {
        return uploadCopyCount + readbackCopyCount;
    }

    /**
     * @return {@link #uploadBytes()} plus {@link #readbackBytes()}.
     */
    public long totalBytes() {
        return uploadBytes + readbackBytes;
    }
}
