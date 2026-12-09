package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.IntUnaryOperator;

/**
 * Immutable lockstep container of Stream 1 {@link GeneralQuadLayout.GeneralQuad}s and their
 * parallel 8-byte {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar} entries.
 *
 * <p>Guarantees {@code quads().size() == sidecars().size()} at construction so parallel sidecar
 * buffers can never drift out of sync across baking, horizontal chain tagging, survival sorting,
 * bounds computation, and section packing.
 */
public final class Stream1QuadList {

    /** Shared empty Stream 1 quad + sidecar list. */
    public static final Stream1QuadList EMPTY = new Stream1QuadList(List.of(), List.of());

    private final List<GeneralQuadLayout.GeneralQuad> quads;
    private final List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars;

    private Stream1QuadList(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars) {
        this.quads = quads;
        this.sidecars = sidecars;
    }

    /**
     * Creates an immutable {@link Stream1QuadList} after validating exact lockstep sizing and non-null entries.
     *
     * @param quads    Stream 1 quads
     * @param sidecars parallel LOD sidecars (must have exact same size as {@code quads})
     * @return immutable {@link Stream1QuadList}
     */
    public static Stream1QuadList of(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars) {
        Objects.requireNonNull(quads, "quads");
        Objects.requireNonNull(sidecars, "sidecars");
        if (quads.size() != sidecars.size()) {
            throw new IllegalArgumentException(
                    "Stream1QuadList lockstep invariant violated: quads.size()=" + quads.size()
                            + " != sidecars.size()=" + sidecars.size());
        }
        if (quads.isEmpty()) {
            return EMPTY;
        }
        return new Stream1QuadList(List.copyOf(quads), List.copyOf(sidecars));
    }

    /**
     * Creates a {@link Stream1QuadList} pairing every quad with {@link StaticGeneralLodSidecarLayout#EMPTY}.
     */
    public static Stream1QuadList ofQuadsWithoutSidecars(List<GeneralQuadLayout.GeneralQuad> quads) {
        Objects.requireNonNull(quads, "quads");
        if (quads.isEmpty()) {
            return EMPTY;
        }
        List<GeneralQuadLayout.GeneralQuad> copiedQuads = List.copyOf(quads);
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> emptySidecars =
                Collections.nCopies(copiedQuads.size(), StaticGeneralLodSidecarLayout.EMPTY);
        return new Stream1QuadList(copiedQuads, emptySidecars);
    }

    /** Creates a {@link Stream1QuadList} from baked {@link QuadLodBaker.BakedQuadEntry} pairs. */
    public static Stream1QuadList ofEntries(List<QuadLodBaker.BakedQuadEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) {
            return EMPTY;
        }
        Builder builder = builder(entries.size());
        for (QuadLodBaker.BakedQuadEntry entry : entries) {
            builder.addEntry(entry);
        }
        return builder.build();
    }

    /** Creates a new mutable {@link Builder} for lockstep Stream 1 quad + sidecar assembly. */
    public static Builder builder() {
        return new Builder(16);
    }

    /** Creates a new mutable {@link Builder} pre-sized to {@code initialCapacity}. */
    public static Builder builder(int initialCapacity) {
        return new Builder(Math.max(0, initialCapacity));
    }

    /** @return number of quads (always identical to sidecar count). */
    public int size() {
        return quads.size();
    }

    /** @return {@code true} when this list contains zero quads. */
    public boolean isEmpty() {
        return quads.isEmpty();
    }

    /** @return Stream 1 quad at {@code index}. */
    public GeneralQuadLayout.GeneralQuad quad(int index) {
        return quads.get(index);
    }

    /** @return parallel LOD sidecar at {@code index}. */
    public StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar(int index) {
        return sidecars.get(index);
    }

    /** @return unmodifiable list of Stream 1 quads. */
    public List<GeneralQuadLayout.GeneralQuad> quads() {
        return quads;
    }

    /** @return unmodifiable list of parallel LOD sidecars (same size as {@link #quads()}). */
    public List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars() {
        return sidecars;
    }

    /**
     * Verifies bucket monotonicity and computes 4 {@code uint16} prefix end bounds from this
     * lockstep quad/sidecar list.
     *
     * @param profileIdToBucket maps 4-bit {@code lodProfileId} ({@code 0..15}) to survival bucket ({@code 0..4})
     * @return monotonic prefix bounds or {@link SectionMetaLayout.Stream1Bounds#EMPTY} if unsorted
     */
    public SectionMetaLayout.Stream1Bounds computeSortedBounds(IntUnaryOperator profileIdToBucket) {
        return SectionMetaLayout.computeSortedBounds(quads, sidecars, profileIdToBucket);
    }

    /** Static helper delegating to {@link #computeSortedBounds(IntUnaryOperator)}. */
    public static SectionMetaLayout.Stream1Bounds computeSortedBounds(
            Stream1QuadList stream1,
            IntUnaryOperator profileIdToBucket) {
        Objects.requireNonNull(stream1, "stream1");
        return stream1.computeSortedBounds(profileIdToBucket);
    }

    /** @return mutable {@link Builder} initialized with the contents of this list. */
    public Builder toBuilder() {
        Builder b = new Builder(quads.size());
        b.addAll(this);
        return b;
    }

    @Override
    public boolean equals(Object o) {
        return this == o
                || (o instanceof Stream1QuadList other
                        && quads.equals(other.quads)
                        && sidecars.equals(other.sidecars));
    }

    @Override
    public int hashCode() {
        return Objects.hash(quads, sidecars);
    }

    /** Mutable lockstep builder guaranteeing every appended quad has an explicit paired sidecar. */
    public static final class Builder {
        private final List<GeneralQuadLayout.GeneralQuad> quads;
        private final List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars;

        private Builder(int initialCapacity) {
            this.quads = new ArrayList<>(initialCapacity);
            this.sidecars = new ArrayList<>(initialCapacity);
        }

        /** Appends a quad paired with its LOD sidecar. */
        public Builder add(
                GeneralQuadLayout.GeneralQuad quad,
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar) {
            quads.add(Objects.requireNonNull(quad, "quad"));
            sidecars.add(Objects.requireNonNull(sidecar, "sidecar"));
            return this;
        }

        /** Appends a quad paired with {@link StaticGeneralLodSidecarLayout#EMPTY}. */
        public Builder addWithoutSidecar(GeneralQuadLayout.GeneralQuad quad) {
            return add(quad, StaticGeneralLodSidecarLayout.EMPTY);
        }

        /** Appends a baked {@link QuadLodBaker.BakedQuadEntry}. */
        public Builder addEntry(QuadLodBaker.BakedQuadEntry entry) {
            Objects.requireNonNull(entry, "entry");
            return add(entry.quad(), entry.sidecar());
        }

        /** Appends all quad/sidecar pairs from {@code other}. */
        public Builder addAll(Stream1QuadList other) {
            Objects.requireNonNull(other, "other");
            if (!other.isEmpty()) {
                quads.addAll(other.quads);
                sidecars.addAll(other.sidecars);
            }
            return this;
        }

        /** Replaces the sidecar at {@code index}. */
        public Builder setSidecar(int index, StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar) {
            sidecars.set(index, Objects.requireNonNull(sidecar, "sidecar"));
            return this;
        }

        /** Clears all accumulated quads and sidecars so a thread-local builder can be reused. */
        public Builder clear() {
            quads.clear();
            sidecars.clear();
            return this;
        }

        /** Returns the underlying mutable quad list for lockstep in-place post-processing. */
        public List<GeneralQuadLayout.GeneralQuad> mutableQuads() {
            return quads;
        }

        /** Returns the underlying mutable sidecar list for lockstep in-place post-processing. */
        public List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> mutableSidecars() {
            return sidecars;
        }

        /** @return current quad/sidecar count. */
        public int size() {
            return quads.size();
        }

        /** @return {@code true} if empty. */
        public boolean isEmpty() {
            return quads.isEmpty();
        }

        /** Builds an immutable {@link Stream1QuadList} snapshot. */
        public Stream1QuadList build() {
            if (quads.isEmpty()) {
                return EMPTY;
            }
            return new Stream1QuadList(List.copyOf(quads), List.copyOf(sidecars));
        }
    }
}
