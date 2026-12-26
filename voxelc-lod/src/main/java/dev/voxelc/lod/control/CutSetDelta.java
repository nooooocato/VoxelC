package dev.voxelc.lod.control;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Frozen {@code C-0} immutable batched nested-monotone residency transition command emitted by
 * {@code L-1a}'s control plane and applied atomically by {@link HorizonArenaPort}.
 *
 * <p>All node key arrays carry runtime {@code PackedNodeKey[56:55]} tier bits and are defensively
 * copied on construction and access to guarantee strict immutability.
 */
public final class CutSetDelta {

    private static final long[] EMPTY_LONGS = new long[0];

    /** Empty no-op transition batch. */
    public static final CutSetDelta EMPTY =
            new CutSetDelta(0L, 0L, List.of(), EMPTY_LONGS, EMPTY_LONGS, EMPTY_LONGS);

    private final long frameIndex;
    private final long worldEpoch;
    private final List<UploadTicket> uploads;
    private final long[] hideKeys;
    private final long[] unhideKeys;
    private final long[] retireKeys;

    public CutSetDelta(
            long frameIndex,
            long worldEpoch,
            List<UploadTicket> uploads,
            long[] hideKeys,
            long[] unhideKeys,
            long[] retireKeys) {
        this.frameIndex = frameIndex;
        this.worldEpoch = worldEpoch;
        this.uploads = uploads == null || uploads.isEmpty() ? List.of() : List.copyOf(uploads);
        this.hideKeys = copyOrEmpty(hideKeys);
        this.unhideKeys = copyOrEmpty(unhideKeys);
        this.retireKeys = copyOrEmpty(retireKeys);
    }

    private static long[] copyOrEmpty(long[] src) {
        return (src == null || src.length == 0) ? EMPTY_LONGS : src.clone();
    }

    public long frameIndex() {
        return frameIndex;
    }

    public long worldEpoch() {
        return worldEpoch;
    }

    /** Immutable list of horizon node upload/replacement tickets. */
    public List<UploadTicket> uploads() {
        return uploads;
    }

    /**
     * Defensive copy of tiered parent node keys transitioning to dormant/hidden (stays pinned in
     * VRAM).
     */
    public long[] hideKeys() {
        return hideKeys.length == 0 ? EMPTY_LONGS : hideKeys.clone();
    }

    /** Defensive copy of tiered dormant parent node keys reactivating during 0 B coarsening. */
    public long[] unhideKeys() {
        return unhideKeys.length == 0 ? EMPTY_LONGS : unhideKeys.clone();
    }

    /** Defensive copy of tiered child node keys retiring through {@code N+3} quarantine. */
    public long[] retireKeys() {
        return retireKeys.length == 0 ? EMPTY_LONGS : retireKeys.clone();
    }

    public int hideCount() {
        return hideKeys.length;
    }

    public int unhideCount() {
        return unhideKeys.length;
    }

    public int retireCount() {
        return retireKeys.length;
    }

    public boolean isEmpty() {
        return uploads.isEmpty()
                && hideKeys.length == 0
                && unhideKeys.length == 0
                && retireKeys.length == 0;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof CutSetDelta other)) {
            return false;
        }
        return frameIndex == other.frameIndex
                && worldEpoch == other.worldEpoch
                && uploads.equals(other.uploads)
                && Arrays.equals(hideKeys, other.hideKeys)
                && Arrays.equals(unhideKeys, other.unhideKeys)
                && Arrays.equals(retireKeys, other.retireKeys);
    }

    @Override
    public int hashCode() {
        int h = Objects.hash(frameIndex, worldEpoch, uploads);
        h = 31 * h + Arrays.hashCode(hideKeys);
        h = 31 * h + Arrays.hashCode(unhideKeys);
        h = 31 * h + Arrays.hashCode(retireKeys);
        return h;
    }

    @Override
    public String toString() {
        return "CutSetDelta[frame="
                + frameIndex
                + ", epoch="
                + worldEpoch
                + ", uploads="
                + uploads.size()
                + ", hide="
                + hideKeys.length
                + ", unhide="
                + unhideKeys.length
                + ", retire="
                + retireKeys.length
                + "]";
    }
}
