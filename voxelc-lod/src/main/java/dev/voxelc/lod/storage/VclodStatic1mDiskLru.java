package dev.voxelc.lod.storage;

import dev.voxelc.lod.ThinShellStructureDetector;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * Bounded disk LRU index (default {@code 1024 MiB = 1 GiB}, configurable {@code 128..4096 MiB})
 * tracking static {@code 1 m} ({@code L1_1M / fine1m}) pages across writes, lock-free reads,
 * oldest-accessed in-place {@code 2 m} downgrades, and reconnect/reopen cycles.
 *
 * <p>Read touches are strictly lock-free and zero-allocation ({@link #touch(long)} updates a single
 * {@code volatile long lastAccessSeq} field via {@link AtomicLong#incrementAndGet()}). Mutations and
 * victim selection execute under the owning store's {@code ioOwnerLock}.
 */
final class VclodStatic1mDiskLru {

    /** Default hard disk ceiling for static {@code 1 m} {@code L1} pages ({@code 1024 MiB = 1 GiB}). */
    static final long DEFAULT_MAX_BYTES = ThinShellStructureDetector.MAX_FINE_1M_DISK_BYTES;

    private static final String STATE_FILE_NAME = "1m_lru_state.bin";
    private static final int STATE_MAGIC = 0x314D4C52; // "1MLR"
    private static final int STATE_VERSION = 1;
    private static final int HEADER_BYTES = 12;
    private static final int ENTRY_BYTES = 24;
    private static final int FOOTER_BYTES = 4;

    private static final class Entry {
        final long pageKey;
        volatile long recordBytes;
        volatile long lastAccessSeq;

        Entry(long pageKey, long recordBytes, long lastAccessSeq) {
            this.pageKey = pageKey;
            this.recordBytes = recordBytes;
            this.lastAccessSeq = lastAccessSeq;
        }
    }

    private final ConcurrentHashMap<Long, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong accessClock = new AtomicLong(0L);
    private final AtomicLong totalBytes = new AtomicLong(0L);
    private final AtomicLong evictionCount = new AtomicLong(0L);
    private final AtomicLong evictedBytes = new AtomicLong(0L);
    private volatile long maxBytes;
    private volatile boolean dirty;

    VclodStatic1mDiskLru(long maxBytes) {
        this.maxBytes = Math.max(0L, maxBytes);
    }

    long maxBytes() {
        return maxBytes;
    }

    void setMaxBytes(long maxBytes) {
        this.maxBytes = Math.max(0L, maxBytes);
    }

    long totalBytes() {
        return totalBytes.get();
    }

    int entryCount() {
        return entries.size();
    }

    long evictionCount() {
        return evictionCount.get();
    }

    long evictedBytes() {
        return evictedBytes.get();
    }

    boolean contains(long pageKey) {
        return entries.containsKey(pageKey);
    }

    boolean fitsSingleEntry(long recordBytes) {
        return recordBytes > 0L && recordBytes <= maxBytes;
    }

    /** Wait-free zero-allocation LRU recency update on concurrent read hit. */
    void touch(long pageKey) {
        Entry e = entries.get(pageKey);
        if (e != null) {
            e.lastAccessSeq = accessClock.incrementAndGet();
            dirty = true;
        }
    }

    /** Records or updates a persisted {@code 1 m} page in the LRU with current access sequence. */
    void recordPut(long pageKey, long recordBytes) {
        long clamped = Math.max(0L, recordBytes);
        long seq = accessClock.incrementAndGet();
        Entry prev = entries.get(pageKey);
        if (prev != null) {
            long delta = clamped - prev.recordBytes;
            prev.recordBytes = clamped;
            prev.lastAccessSeq = seq;
            totalBytes.addAndGet(delta);
        } else {
            entries.put(pageKey, new Entry(pageKey, clamped, seq));
            totalBytes.addAndGet(clamped);
        }
        dirty = true;
    }

    /** Removes a page from the {@code 1 m} LRU (e.g. overwritten as {@code 2 m} or invalidated). */
    boolean remove(long pageKey) {
        Entry removed = entries.remove(pageKey);
        if (removed == null) {
            return false;
        }
        totalBytes.updateAndGet(cur -> Math.max(0L, cur - removed.recordBytes));
        dirty = true;
        return true;
    }

    void clear() {
        entries.clear();
        totalBytes.set(0L);
        dirty = true;
    }

    /**
     * Evicts deterministic oldest-accessed {@code 1 m} pages (excluding {@code keepPageKey}) until
     * {@code totalBytes <= maxBytes} (or no evictable entries remain).
     */
    long[] drainVictimsOverCap(long keepPageKey) {
        long limit = this.maxBytes;
        if (totalBytes.get() <= limit) {
            return new long[0];
        }
        List<Long> victims = new ArrayList<>();
        while (totalBytes.get() > limit) {
            Entry oldest = findOldestVictim(keepPageKey);
            if (oldest == null) {
                break;
            }
            if (entries.remove(oldest.pageKey, oldest)) {
                totalBytes.updateAndGet(cur -> Math.max(0L, cur - oldest.recordBytes));
                evictionCount.incrementAndGet();
                evictedBytes.addAndGet(oldest.recordBytes);
                victims.add(oldest.pageKey);
                dirty = true;
            }
        }
        if (victims.isEmpty()) {
            return new long[0];
        }
        long[] out = new long[victims.size()];
        for (int i = 0; i < victims.size(); i++) {
            out[i] = victims.get(i);
        }
        return out;
    }

    private Entry findOldestVictim(long keepPageKey) {
        Entry oldest = null;
        for (Entry e : entries.values()) {
            if (e.pageKey == keepPageKey) {
                continue;
            }
            if (oldest == null
                    || e.lastAccessSeq < oldest.lastAccessSeq
                    || (e.lastAccessSeq == oldest.lastAccessSeq && Long.compare(e.pageKey, oldest.pageKey) < 0)) {
                oldest = e;
            }
        }
        return oldest;
    }

    /** Persists the current {@code 1 m} LRU index atomically for fast reconnect/reopen recovery. */
    void saveState(Path storeDir) {
        if (storeDir == null || !dirty) {
            return;
        }
        try {
            Files.createDirectories(storeDir);
            List<Entry> snapshot = new ArrayList<>(entries.values());
            int totalLen = HEADER_BYTES + snapshot.size() * ENTRY_BYTES + FOOTER_BYTES;
            byte[] bytes = new byte[totalLen];
            ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(STATE_MAGIC);
            buf.putInt(STATE_VERSION);
            buf.putInt(snapshot.size());
            for (Entry e : snapshot) {
                buf.putLong(e.pageKey);
                buf.putLong(e.recordBytes);
                buf.putLong(e.lastAccessSeq);
            }
            CRC32 crc = new CRC32();
            crc.update(bytes, 0, totalLen - FOOTER_BYTES);
            buf.putInt((int) crc.getValue());

            Path target = storeDir.resolve(STATE_FILE_NAME);
            Path tmp = storeDir.resolve(STATE_FILE_NAME + ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException _) {
            // Best-effort LRU hint persistence; crash recovery falls back to segment scan.
        }
    }

    /**
     * Loads persisted {@code 1 m} LRU metadata into {@code outByPageKey} (keyed by {@code pageKey}),
     * returning {@code true} iff the file existed and passed CRC32 verification.
     */
    boolean loadStateHint(Path storeDir, Map<Long, long[]> outByPageKey) {
        if (storeDir == null || outByPageKey == null) {
            return false;
        }
        Path target = storeDir.resolve(STATE_FILE_NAME);
        if (!Files.isRegularFile(target)) {
            return false;
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            if (bytes.length < HEADER_BYTES + FOOTER_BYTES) {
                return false;
            }
            ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            int magic = buf.getInt();
            int version = buf.getInt();
            int count = buf.getInt();
            if (magic != STATE_MAGIC || version != STATE_VERSION || count < 0) {
                return false;
            }
            long expectedLen = (long) HEADER_BYTES + (long) count * ENTRY_BYTES + FOOTER_BYTES;
            if (expectedLen != bytes.length) {
                return false;
            }
            CRC32 crc = new CRC32();
            crc.update(bytes, 0, bytes.length - FOOTER_BYTES);
            int expectedCrc = buf.getInt(bytes.length - FOOTER_BYTES);
            if ((int) crc.getValue() != expectedCrc) {
                return false;
            }
            long maxSeq = 0L;
            for (int i = 0; i < count; i++) {
                long pk = buf.getLong();
                long rb = buf.getLong();
                long seq = buf.getLong();
                outByPageKey.put(pk, new long[]{rb, seq});
                if (seq > maxSeq) {
                    maxSeq = seq;
                }
            }
            long loadedMaxSeq = maxSeq;
            accessClock.updateAndGet(cur -> Math.max(cur, loadedMaxSeq));
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    void restoreEntry(long pageKey, long recordBytes, long lastAccessSeq) {
        long seq = lastAccessSeq > 0L ? lastAccessSeq : accessClock.incrementAndGet();
        accessClock.updateAndGet(cur -> Math.max(cur, seq));
        long clamped = Math.max(0L, recordBytes);
        Entry prev = entries.get(pageKey);
        if (prev != null) {
            totalBytes.addAndGet(clamped - prev.recordBytes);
            prev.recordBytes = clamped;
            prev.lastAccessSeq = seq;
        } else {
            entries.put(pageKey, new Entry(pageKey, clamped, seq));
            totalBytes.addAndGet(clamped);
        }
    }
}
