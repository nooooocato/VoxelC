package dev.voxelc.core.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.SectionMetaLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Immutable sidecar-free container of Stream 1 {@link GeneralQuadLayout.GeneralQuad}s.
 */
public final class Stream1QuadList {

    /** Shared empty Stream 1 quad list. */
    public static final Stream1QuadList EMPTY = new Stream1QuadList(List.of());

    private final List<GeneralQuadLayout.GeneralQuad> quads;

    private Stream1QuadList(List<GeneralQuadLayout.GeneralQuad> quads) {
        this.quads = quads;
    }

    /** Creates an immutable {@link Stream1QuadList} from {@code quads}. */
    public static Stream1QuadList of(List<GeneralQuadLayout.GeneralQuad> quads) {
        Objects.requireNonNull(quads, "quads");
        return quads.isEmpty() ? EMPTY : new Stream1QuadList(List.copyOf(quads));
    }

    /** Creates a new mutable {@link Builder} for Stream 1 quad assembly. */
    public static Builder builder() {
        return new Builder(16);
    }

    /** Creates a new mutable {@link Builder} pre-sized to {@code initialCapacity}. */
    public static Builder builder(int initialCapacity) {
        return new Builder(Math.max(0, initialCapacity));
    }

    public int size() {
        return quads.size();
    }

    public boolean isEmpty() {
        return quads.isEmpty();
    }

    public GeneralQuadLayout.GeneralQuad quad(int index) {
        return quads.get(index);
    }

    public List<GeneralQuadLayout.GeneralQuad> quads() {
        return quads;
    }

    /** Verifies bucket monotonicity and computes {@code uint16[4]} prefix end bounds. */
    public SectionMetaLayout.Stream1Bounds computeSortedBounds() {
        return SectionMetaLayout.computeSortedBounds(quads);
    }

    public Builder toBuilder() {
        Builder b = new Builder(quads.size());
        b.addAll(this);
        return b;
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof Stream1QuadList other && quads.equals(other.quads));
    }

    @Override
    public int hashCode() {
        return Objects.hash(quads);
    }

    /** Mutable builder for Stream 1 quad assembly. */
    public static final class Builder {
        private final List<GeneralQuadLayout.GeneralQuad> quads;

        private Builder(int initialCapacity) {
            this.quads = new ArrayList<>(initialCapacity);
        }

        public Builder add(GeneralQuadLayout.GeneralQuad quad) {
            quads.add(Objects.requireNonNull(quad, "quad"));
            return this;
        }

        public Builder addAll(Stream1QuadList other) {
            Objects.requireNonNull(other, "other");
            if (!other.isEmpty()) {
                quads.addAll(other.quads);
            }
            return this;
        }

        public Builder clear() {
            quads.clear();
            return this;
        }

        public List<GeneralQuadLayout.GeneralQuad> mutableQuads() {
            return quads;
        }

        public int size() {
            return quads.size();
        }

        public boolean isEmpty() {
            return quads.isEmpty();
        }

        public Stream1QuadList build() {
            return quads.isEmpty() ? EMPTY : new Stream1QuadList(List.copyOf(quads));
        }
    }
}
