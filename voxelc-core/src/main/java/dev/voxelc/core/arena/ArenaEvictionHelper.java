package dev.voxelc.core.arena;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Shared retention policy and allocate-with-eviction loop (Spec Sections 4.2 and 6.2).
 */
public final class ArenaEvictionHelper {

    private ArenaEvictionHelper() {
    }

    /**
     * Eviction candidate metadata for one resident section.
     *
     * @param key               section key
     * @param inFrustum         whether the section is currently in the camera frustum
     * @param lastUsedFrame     last frame index in which the section was visible/touched
     * @param chebyshevDistance Chebyshev section distance from camera
     * @param <K>               key type
     */
    public record ResidentCandidate<K>(
            K key,
            boolean inFrustum,
            long lastUsedFrame,
            int chebyshevDistance
    ) {
        public ResidentCandidate {
            Objects.requireNonNull(key, "key");
        }
    }

    /**
     * Evaluates Spec Section 4.2's section retention rule:
     * {@code (inFrustum && chebyshevDist <= maxFrustumDist) || (chebyshevDist <= outOfFrustumRetentionDist)}.
     *
     * @param inFrustum                 whether section is inside view frustum
     * @param chebyshevDist             Chebyshev distance in sections
     * @param maxFrustumDist            maximum frustum distance in sections
     * @param outOfFrustumRetentionDist out-of-frustum retention distance in sections
     * @return {@code true} if the section should remain resident
     */
    public static boolean shouldRetain(
            boolean inFrustum,
            int chebyshevDist,
            int maxFrustumDist,
            int outOfFrustumRetentionDist
    ) {
        return (inFrustum && chebyshevDist <= maxFrustumDist)
                || (chebyshevDist <= outOfFrustumRetentionDist);
    }

    /**
     * Returns the canonical eviction priority comparator:
     * out-of-frustum first, then oldest {@code lastUsedFrame} ascending, then farthest distance descending.
     *
     * @param <K> key type
     * @return eviction order comparator
     */
    public static <K> Comparator<ResidentCandidate<K>> evictionOrder() {
        return Comparator
                .<ResidentCandidate<K>, Boolean>comparing(ResidentCandidate::inFrustum)
                .thenComparingLong(ResidentCandidate::lastUsedFrame)
                .thenComparing(Comparator.comparingInt(ResidentCandidate<K>::chebyshevDistance).reversed());
    }

    /**
     * Attempts {@code allocator}; on {@code -1}, repeatedly evicts the highest-priority candidate until
     * allocation succeeds or no candidates remain.
     *
     * @param allocator          allocation attempt returning slot offset or {@code -1}
     * @param candidatesSupplier supplies current evictable resident candidates
     * @param evictAction        evicts a single candidate key
     * @param <K>                key type
     * @return allocated offset, or {@code -1} if allocation still fails after exhausting candidates
     */
    public static <K> int allocateWithEviction(
            IntSupplier allocator,
            Supplier<List<ResidentCandidate<K>>> candidatesSupplier,
            Consumer<K> evictAction
    ) {
        Objects.requireNonNull(allocator, "allocator");
        Objects.requireNonNull(candidatesSupplier, "candidatesSupplier");
        Objects.requireNonNull(evictAction, "evictAction");

        int slot = allocator.getAsInt();
        while (slot < 0) {
            List<ResidentCandidate<K>> candidates = candidatesSupplier.get();
            if (candidates.isEmpty()) {
                return -1;
            }
            ResidentCandidate<K> victim = candidates.stream()
                    .min(evictionOrder())
                    .orElse(null);
            if (victim == null) {
                return -1;
            }
            evictAction.accept(victim.key());
            slot = allocator.getAsInt();
        }
        return slot;
    }
}
