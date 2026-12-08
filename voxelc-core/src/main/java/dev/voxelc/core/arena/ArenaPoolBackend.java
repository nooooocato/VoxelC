package dev.voxelc.core.arena;

import java.nio.ByteBuffer;

/**
 * Backend port for allocating and uploading to the 9 VMA Arena GPU pools.
 */
public interface ArenaPoolBackend {

    /**
     * Allocates a device-local buffer for the specified pool.
     *
     * @param pool       target arena pool
     * @param byteSize   exact byte size
     * @param usageFlags Vulkan {@code VkBufferUsageFlags}
     */
    void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags);

    /**
     * Writes {@code src} bytes into {@code pool} starting at {@code dstByteOffset}.
     *
     * @param pool          target arena pool
     * @param dstByteOffset destination byte offset
     * @param src           source little-endian bytes
     */
    void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src);

    /**
     * Returns the backend's monotonic {@code uint16} {@code worldFrame16} stamp in {@code [0, 65535]}
     * for {@code SectionMeta.+28 packedModifyStamps}, or {@code -1} when unmanaged by the backend.
     */
    default int currentWorldFrame16() {
        return -1;
    }

    /**
     * Destroys all allocated pool buffers.
     */
    void destroyAll();
}
