package dev.voxelc.lod.control;

/**
 * Frozen {@code C-0} immutable GPU arena pressure &amp; compile-latency snapshot consumed by {@code
 * L-1a}'s dual-watermark {@code P_admit}/{@code P_evict} {@code N+3} control law and emitted by
 * {@code T-1} / {@code L-1b} {@link HorizonArenaPort} implementations.
 *
 * <p>{@code netNewInflight*} counts strictly exclude COW halo re-bakes and in-place replacements so
 * lighting/edit bursts never trip admission pause spuriously.
 */
public record ArenaPressureSnapshot(
        long frameIndex,
        long voxelQuadResident,
        long voxelQuadCapacity,
        long generalQuadResident,
        long generalQuadCapacity,
        int sectionSlotsResident,
        int sectionSlotsCapacity,
        int lightGridResident,
        int lightGridCapacity,
        int biomePaletteResident,
        int biomePaletteCapacity,
        long netNewInflightVoxelQuads,
        long netNewInflightGeneralQuads,
        int netNewInflightSectionSlots,
        int quarantinePendingSlots,
        double compileTimeEmaMs) {
    /** Zero-pressure baseline snapshot. */
    public static final ArenaPressureSnapshot EMPTY =
            new ArenaPressureSnapshot(0L, 0L, 1L, 0L, 1L, 0, 1, 0, 1, 0, 1, 0L, 0L, 0, 0, 0.0);

    public ArenaPressureSnapshot {
        if (voxelQuadResident < 0L
                || voxelQuadCapacity < 0L
                || generalQuadResident < 0L
                || generalQuadCapacity < 0L
                || sectionSlotsResident < 0
                || sectionSlotsCapacity < 0
                || lightGridResident < 0
                || lightGridCapacity < 0
                || biomePaletteResident < 0
                || biomePaletteCapacity < 0
                || netNewInflightVoxelQuads < 0L
                || netNewInflightGeneralQuads < 0L
                || netNewInflightSectionSlots < 0
                || quarantinePendingSlots < 0) {
            throw new IllegalArgumentException(
                    "ArenaPressureSnapshot counts and capacities must be non-negative");
        }
        if (!Double.isFinite(compileTimeEmaMs) || compileTimeEmaMs < 0.0) {
            throw new IllegalArgumentException(
                    "compileTimeEmaMs must be finite and >= 0: " + compileTimeEmaMs);
        }
    }

    /** Maximum resident utilization across pools ({@code P_evict = max(resident / capacity)}). */
    public double pEvict() {
        double p = ratio(voxelQuadResident, voxelQuadCapacity);
        p = Math.max(p, ratio(generalQuadResident, generalQuadCapacity));
        p = Math.max(p, ratio(sectionSlotsResident, sectionSlotsCapacity));
        p = Math.max(p, ratio(lightGridResident, lightGridCapacity));
        p = Math.max(p, ratio(biomePaletteResident, biomePaletteCapacity));
        return p;
    }

    /**
     * Maximum projected admission utilization across pools ({@code P_admit = max((resident +
     * netNewInflight) / capacity)}).
     */
    public double pAdmit() {
        double p = ratio(voxelQuadResident + netNewInflightVoxelQuads, voxelQuadCapacity);
        p =
                Math.max(
                        p,
                        ratio(
                                generalQuadResident + netNewInflightGeneralQuads,
                                generalQuadCapacity));
        p =
                Math.max(
                        p,
                        ratio(
                                (long) sectionSlotsResident + netNewInflightSectionSlots,
                                sectionSlotsCapacity));
        p = Math.max(p, ratio(lightGridResident, lightGridCapacity));
        p = Math.max(p, ratio(biomePaletteResident, biomePaletteCapacity));
        return p;
    }

    /** Remaining section-slot headroom after accounting for resident + net-new inflight slots. */
    public int sectionSlotHeadroom() {
        long used = (long) sectionSlotsResident + netNewInflightSectionSlots;
        return (int) Math.max(0L, sectionSlotsCapacity - used);
    }

    private static double ratio(long used, long capacity) {
        if (capacity <= 0L) {
            return used > 0L ? 1.0 : 0.0;
        }
        return (double) used / (double) capacity;
    }
}
