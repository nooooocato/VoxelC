package dev.voxelc.core.arena;

import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Immutable request DTO encapsulating all compiled section buffers, auxiliary pools, and eviction
 * predicates for {@link VmaRegionArena#uploadSection(SectionUploadPayload)}.
 */
public record SectionUploadPayload(
        VmaRegionArena.SectionKey key,
        ByteBuffer voxelQuads,
        int voxelQuadCount,
        ByteBuffer generalQuads,
        ByteBuffer generalLodSidecars,
        int generalQuadCount,
        ByteBuffer occupancy,
        ByteBuffer lightGrid,
        ByteBuffer biomePalette,
        boolean hasTranslucent,
        long frameIndex,
        Predicate<VmaRegionArena.SectionKey> inFrustumFn,
        ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
        short visibilityMask,
        SectionMetaLayout.Stream1Bounds stream1Bounds,
        SectionMetaLayout.Stream0LayoutHints stream0Hints
) {
    public SectionUploadPayload {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(inFrustumFn, "inFrustumFn");
        Objects.requireNonNull(chebyshevDistFn, "chebyshevDistFn");
        stream1Bounds = stream1Bounds != null ? stream1Bounds : SectionMetaLayout.Stream1Bounds.EMPTY;
        stream0Hints = stream0Hints != null ? stream0Hints : SectionMetaLayout.Stream0LayoutHints.EMPTY;
    }

    /** Creates a fluent builder for {@link SectionUploadPayload}. */
    public static Builder builder(
            VmaRegionArena.SectionKey key,
            long frameIndex,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn
    ) {
        return new Builder(key, frameIndex, inFrustumFn, chebyshevDistFn);
    }

    /** Fluent builder for {@link SectionUploadPayload}. */
    public static final class Builder {
        private final VmaRegionArena.SectionKey key;
        private final long frameIndex;
        private final Predicate<VmaRegionArena.SectionKey> inFrustumFn;
        private final ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn;
        private ByteBuffer voxelQuads;
        private int voxelQuadCount;
        private ByteBuffer generalQuads;
        private ByteBuffer generalLodSidecars;
        private int generalQuadCount;
        private ByteBuffer occupancy;
        private ByteBuffer lightGrid;
        private ByteBuffer biomePalette;
        private boolean hasTranslucent;
        private short visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;
        private SectionMetaLayout.Stream1Bounds stream1Bounds = SectionMetaLayout.Stream1Bounds.EMPTY;
        private SectionMetaLayout.Stream0LayoutHints stream0Hints = SectionMetaLayout.Stream0LayoutHints.EMPTY;

        private Builder(
                VmaRegionArena.SectionKey key,
                long frameIndex,
                Predicate<VmaRegionArena.SectionKey> inFrustumFn,
                ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn
        ) {
            this.key = Objects.requireNonNull(key, "key");
            this.frameIndex = frameIndex;
            this.inFrustumFn = Objects.requireNonNull(inFrustumFn, "inFrustumFn");
            this.chebyshevDistFn = Objects.requireNonNull(chebyshevDistFn, "chebyshevDistFn");
        }

        public Builder voxelQuads(ByteBuffer buf, int count) {
            this.voxelQuads = buf;
            this.voxelQuadCount = count;
            return this;
        }

        public Builder generalQuads(ByteBuffer quads, ByteBuffer sidecars, int count) {
            this.generalQuads = quads;
            this.generalLodSidecars = sidecars;
            this.generalQuadCount = count;
            return this;
        }

        public Builder occupancy(ByteBuffer buf) {
            this.occupancy = buf;
            return this;
        }

        public Builder lightGrid(ByteBuffer buf) {
            this.lightGrid = buf;
            return this;
        }

        public Builder biomePalette(ByteBuffer buf) {
            this.biomePalette = buf;
            return this;
        }

        public Builder hasTranslucent(boolean value) {
            this.hasTranslucent = value;
            return this;
        }

        public Builder visibilityMask(short mask) {
            this.visibilityMask = mask;
            return this;
        }

        public Builder stream1Bounds(SectionMetaLayout.Stream1Bounds bounds) {
            this.stream1Bounds = bounds;
            return this;
        }

        public Builder stream0Hints(SectionMetaLayout.Stream0LayoutHints hints) {
            this.stream0Hints = hints;
            return this;
        }

        public SectionUploadPayload build() {
            return new SectionUploadPayload(
                    key, voxelQuads, voxelQuadCount,
                    generalQuads, generalLodSidecars, generalQuadCount,
                    occupancy, lightGrid, biomePalette,
                    hasTranslucent, frameIndex, inFrustumFn, chebyshevDistFn,
                    visibilityMask, stream1Bounds, stream0Hints);
        }
    }
}
