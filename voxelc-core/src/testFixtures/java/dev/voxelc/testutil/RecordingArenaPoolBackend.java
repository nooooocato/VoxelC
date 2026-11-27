package dev.voxelc.testutil;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory {@link ArenaPoolBackend} test double that records allocations and stores written bytes.
 */
public final class RecordingArenaPoolBackend implements ArenaPoolBackend {

    /** Recorded write operation against a pool. */
    public record WriteRecord(ArenaPoolId pool, long dstByteOffset, int byteLength) {
    }

    private final Map<ArenaPoolId, ByteBuffer> poolBuffers = new EnumMap<>(ArenaPoolId.class);
    private final Map<ArenaPoolId, Long> allocatedSizes = new EnumMap<>(ArenaPoolId.class);
    private final List<WriteRecord> writes = new ArrayList<>();
    private boolean destroyed;

    @Override
    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
        allocatedSizes.put(pool, byteSize);
        int allocSize = (int) Math.min(byteSize, 16L * 1024L * 1024L);
        poolBuffers.put(pool, ByteBuffer.allocate(allocSize).order(ByteOrder.LITTLE_ENDIAN));
    }

    @Override
    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
        int len = src.remaining();
        writes.add(new WriteRecord(pool, dstByteOffset, len));
        ByteBuffer dst = poolBuffers.get(pool);
        if (dst != null && dstByteOffset + len <= dst.capacity()) {
            ByteBuffer dup = src.slice();
            dst.position((int) dstByteOffset);
            dst.put(dup);
            dst.clear();
        }
    }

    @Override
    public void destroyAll() {
        destroyed = true;
        poolBuffers.clear();
    }

    public Map<ArenaPoolId, Long> allocatedSizes() {
        return Map.copyOf(allocatedSizes);
    }

    public ByteBuffer poolBuffer(ArenaPoolId pool) {
        return poolBuffers.get(pool);
    }

    public List<WriteRecord> writes() {
        return List.copyOf(writes);
    }

    public boolean destroyed() {
        return destroyed;
    }
}
