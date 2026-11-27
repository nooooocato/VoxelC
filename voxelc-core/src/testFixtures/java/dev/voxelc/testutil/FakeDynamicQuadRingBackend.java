package dev.voxelc.testutil;

import dev.voxelc.core.arena.DynamicQuadRingBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Recording {@link DynamicQuadRingBuffer.DynamicQuadRingBackend} test double.
 */
public final class FakeDynamicQuadRingBackend implements DynamicQuadRingBuffer.DynamicQuadRingBackend {

    /** Recorded ring slot upload with a snapshot copy of the uploaded bytes. */
    public record UploadRecord(int ringSlot, int byteLength, ByteBuffer payload) {
    }

    private final List<UploadRecord> uploads = new ArrayList<>();

    @Override
    public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
        ByteBuffer copy = ByteBuffer.allocate(byteLength).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer slice = src.slice(0, byteLength);
        copy.put(slice);
        copy.flip();
        uploads.add(new UploadRecord(ringSlot, byteLength, copy));
    }

    public List<UploadRecord> uploads() {
        return List.copyOf(uploads);
    }

    public void clearUploads() {
        uploads.clear();
    }
}
