package dev.voxelc.core.arena;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;

/**
 * Content-addressed refcounted deduplication index for immutable {@code LOD >= 1} {@code
 * BIOME_PALETTE} slots in {@link VmaRegionArena}.
 *
 * <p>All sections decoded from the same {@code 256 m} {@code pyramid_v5} page share one identical
 * biome palette; deduplicating them shrinks 128-chunk horizon {@code BIOME_PALETTE} usage from
 * {@code 65,536+} slots ({@code 100%} pool exhaustion) down to {@code < 500} slots ({@code < 1%})
 * while leaving {@code LOD 0} dedicated per-section palettes untouched.
 */
final class BiomePaletteDedupIndex {

    private static final class PaletteKey {
        final byte[] bytes;
        final int hash;

        PaletteKey(byte[] bytes, int hash) {
            this.bytes = bytes;
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof PaletteKey other) {
                return this.hash == other.hash && Arrays.equals(this.bytes, other.bytes);
            }
            if (obj instanceof BufferProbe probe) {
                return probe.matches(this);
            }
            return false;
        }
    }

    /**
     * Zero-allocation lookup probe matching {@link PaletteKey} directly against a {@link
     * ByteBuffer}.
     */
    private static final class BufferProbe {
        private ByteBuffer buf;
        private byte[] arr;
        private int pos;
        private int len;
        private int hash;

        void reset(ByteBuffer buffer) {
            this.buf = buffer;
            this.len = buffer.remaining();
            int h = 1;
            if (buffer.hasArray()) {
                byte[] a = buffer.array();
                int base = buffer.arrayOffset() + buffer.position();
                this.arr = a;
                this.pos = base;
                for (int i = base, end = base + this.len; i < end; i++) {
                    h = 31 * h + a[i];
                }
            } else {
                this.arr = null;
                int p = buffer.position();
                this.pos = p;
                for (int i = 0; i < this.len; i++) {
                    h = 31 * h + buffer.get(p + i);
                }
            }
            this.hash = h;
        }

        boolean matches(PaletteKey key) {
            if (this.hash != key.hash || this.len != key.bytes.length) {
                return false;
            }
            byte[] keyBytes = key.bytes;
            if (this.arr != null) {
                return Arrays.equals(
                        this.arr, this.pos, this.pos + this.len, keyBytes, 0, keyBytes.length);
            }
            for (int i = 0; i < this.len; i++) {
                if (this.buf.get(this.pos + i) != keyBytes[i]) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj instanceof PaletteKey key) {
                return matches(key);
            }
            return this == obj;
        }
    }

    private final int[] refCounts;
    private final PaletteKey[] keyBySlot;
    private final HashMap<Object, Integer> slotByKey = new HashMap<>(512);
    private final BufferProbe probe = new BufferProbe();

    BiomePaletteDedupIndex(int maxBiomeSlots) {
        int cap = Math.max(0, maxBiomeSlots);
        this.refCounts = new int[cap];
        this.keyBySlot = new PaletteKey[cap];
    }

    /** Returns {@code true} if an active deduplicated slot already stores {@code paletteBuf}. */
    boolean contains(ByteBuffer paletteBuf) {
        if (paletteBuf == null || paletteBuf.remaining() <= 0 || slotByKey.isEmpty()) {
            return false;
        }
        probe.reset(paletteBuf);
        return slotByKey.containsKey(probe);
    }

    /** Increments refcount and returns the shared slot on hit, or {@code -1} on miss (0 B heap). */
    int tryAcquireExisting(ByteBuffer paletteBuf) {
        if (paletteBuf == null || paletteBuf.remaining() <= 0 || slotByKey.isEmpty()) {
            return -1;
        }
        probe.reset(paletteBuf);
        Integer existing = slotByKey.get(probe);
        if (existing == null) {
            return -1;
        }
        int slot = existing;
        if (slot < 0 || slot >= refCounts.length || refCounts[slot] <= 0) {
            slotByKey.remove(probe);
            return -1;
        }
        refCounts[slot]++;
        return slot;
    }

    /** Registers a freshly allocated {@code BIOME_PALETTE} slot with {@code refCount = 1}. */
    void registerNewSlot(int slot, ByteBuffer paletteBuf) {
        if (slot < 0
                || slot >= refCounts.length
                || paletteBuf == null
                || paletteBuf.remaining() <= 0) {
            return;
        }
        int pos = paletteBuf.position();
        int len = paletteBuf.remaining();
        byte[] copy = new byte[len];
        int h = 1;
        if (paletteBuf.hasArray()) {
            byte[] a = paletteBuf.array();
            int base = paletteBuf.arrayOffset() + pos;
            System.arraycopy(a, base, copy, 0, len);
            for (int i = 0; i < len; i++) {
                h = 31 * h + copy[i];
            }
        } else {
            for (int i = 0; i < len; i++) {
                byte b = paletteBuf.get(pos + i);
                copy[i] = b;
                h = 31 * h + b;
            }
        }
        PaletteKey key = new PaletteKey(copy, h);
        keyBySlot[slot] = key;
        refCounts[slot] = 1;
        slotByKey.put(key, slot);
    }

    /**
     * Releases one reference to {@code slot}.
     *
     * @return {@code true} if the caller must free {@code slot} (either unshared {@code LOD 0} slot
     *     or shared slot whose refcount just reached {@code 0}); {@code false} if other active
     *     sections still reference {@code slot}
     */
    boolean releaseSlot(int slot) {
        if (slot < 0 || slot >= refCounts.length || refCounts[slot] <= 0) {
            return true;
        }
        int next = --refCounts[slot];
        if (next > 0) {
            return false;
        }
        PaletteKey key = keyBySlot[slot];
        keyBySlot[slot] = null;
        if (key != null) {
            slotByKey.remove(key, slot);
        }
        return true;
    }

    /**
     * Returns {@code true} if evicting a section using {@code slot} will immediately reclaim a VRAM
     * slot.
     */
    boolean willReclaimOnRelease(int slot) {
        return slot < 0 || slot >= refCounts.length || refCounts[slot] <= 1;
    }

    int activeSharedSlotCount() {
        return slotByKey.size();
    }

    void reset() {
        slotByKey.clear();
        Arrays.fill(keyBySlot, null);
        Arrays.fill(refCounts, 0);
    }
}
