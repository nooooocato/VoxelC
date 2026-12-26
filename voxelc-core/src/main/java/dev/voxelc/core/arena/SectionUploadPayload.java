package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Immutable request DTO encapsulating all compiled section buffers, auxiliary pools, and eviction
 * predicates for {@link VmaRegionArena#uploadSection(SectionUploadPayload)}.
 *
 * @param key world section coordinate key
 * @param voxelQuads Stream 0 packed {@code QuadData} buffer
 * @param voxelQuadCount number of Stream 0 voxel quads
 * @param generalQuads Stream 1 packed {@code GeneralQuad} buffer
 * @param generalQuadCount number of Stream 1 static general quads
 * @param lightGrid optional 5,832B padded section light grid
 * @param biomePalette optional biome palette words
 * @param hasTranslucent whether this section contains translucent Stream 1 quads
 * @param frameIndex authoritative upload frame index
 * @param inFrustumFn frustum visibility predicate used for high-water eviction decisions
 * @param chebyshevDistFn Chebyshev distance metric used for eviction priority ordering
 * @param visibilityMask 15-bit 6-face inter-section visibility mask
 * @param stream1Bounds Stream 1 static general quad bounds metadata
 * @param stream0Hints Stream 0 directional face-end offsets and uniform-light hints
 */
public record SectionUploadPayload(
        VmaRegionArena.SectionKey key,
        ByteBuffer voxelQuads,
        int voxelQuadCount,
        ByteBuffer generalQuads,
        int generalQuadCount,
        ByteBuffer lightGrid,
        ByteBuffer biomePalette,
        boolean hasTranslucent,
        long frameIndex,
        Predicate<VmaRegionArena.SectionKey> inFrustumFn,
        ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
        short visibilityMask,
        SectionMetaLayout.Stream1Bounds stream1Bounds,
        SectionMetaLayout.Stream0LayoutHints stream0Hints,
        int lodLevel,
        int nodeShift,
        boolean fine1mCells,
        int p0GeneralQuadCount,
        ResidencyTier residencyTier) {
    public SectionUploadPayload {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(inFrustumFn, "inFrustumFn");
        Objects.requireNonNull(chebyshevDistFn, "chebyshevDistFn");
        stream1Bounds =
                stream1Bounds != null ? stream1Bounds : SectionMetaLayout.Stream1Bounds.EMPTY;
        stream0Hints =
                stream0Hints != null ? stream0Hints : SectionMetaLayout.Stream0LayoutHints.EMPTY;
        lodLevel = Math.clamp(lodLevel, 0, SectionMetaLayout.LOD_MASK);
        nodeShift = Math.clamp(nodeShift, 0, PackedNodeKey.MAX_NODE_SHIFT);
        p0GeneralQuadCount = Math.max(0, Math.min(p0GeneralQuadCount, generalQuadCount));
        residencyTier = residencyTier != null ? residencyTier : ResidencyTier.L0_LIVE;
    }

    /** Backward-compatible constructor defaulting {@code residencyTier = ResidencyTier.L0_LIVE}. */
    public SectionUploadPayload(
            VmaRegionArena.SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel,
            int nodeShift,
            boolean fine1mCells,
            int p0GeneralQuadCount) {
        this(
                key,
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                hasTranslucent,
                frameIndex,
                inFrustumFn,
                chebyshevDistFn,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                lodLevel,
                nodeShift,
                fine1mCells,
                p0GeneralQuadCount,
                ResidencyTier.L0_LIVE);
    }

    /** Backward-compatible constructor defaulting {@code p0GeneralQuadCount = 0}. */
    public SectionUploadPayload(
            VmaRegionArena.SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel,
            int nodeShift,
            boolean fine1mCells) {
        this(
                key,
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                hasTranslucent,
                frameIndex,
                inFrustumFn,
                chebyshevDistFn,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                lodLevel,
                nodeShift,
                fine1mCells,
                0);
    }

    /** Backward-compatible constructor defaulting {@code fine1mCells = false}. */
    public SectionUploadPayload(
            VmaRegionArena.SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel,
            int nodeShift) {
        this(
                key,
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                hasTranslucent,
                frameIndex,
                inFrustumFn,
                chebyshevDistFn,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                lodLevel,
                nodeShift,
                false);
    }

    /**
     * Returns the runtime tiered {@link PackedNodeKey} carrying {@link ResidencyTier} bits {@code
     * [56:55]}.
     */
    public long nodeKey() {
        return ArenaTierKeys.packTieredKey(nodeShift, key.sx(), key.sy(), key.sz(), residencyTier);
    }

    /** Backward-compatible constructor defaulting {@code nodeShift = 0}. */
    public SectionUploadPayload(
            VmaRegionArena.SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints,
            int lodLevel) {
        this(
                key,
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                hasTranslucent,
                frameIndex,
                inFrustumFn,
                chebyshevDistFn,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                lodLevel,
                0);
    }

    /** Backward-compatible constructor defaulting {@code lodLevel = 0, nodeShift = 0}. */
    public SectionUploadPayload(
            VmaRegionArena.SectionKey key,
            ByteBuffer voxelQuads,
            int voxelQuadCount,
            ByteBuffer generalQuads,
            int generalQuadCount,
            ByteBuffer lightGrid,
            ByteBuffer biomePalette,
            boolean hasTranslucent,
            long frameIndex,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            short visibilityMask,
            SectionMetaLayout.Stream1Bounds stream1Bounds,
            SectionMetaLayout.Stream0LayoutHints stream0Hints) {
        this(
                key,
                voxelQuads,
                voxelQuadCount,
                generalQuads,
                generalQuadCount,
                lightGrid,
                biomePalette,
                hasTranslucent,
                frameIndex,
                inFrustumFn,
                chebyshevDistFn,
                visibilityMask,
                stream1Bounds,
                stream0Hints,
                0,
                0);
    }

    /** Creates a fluent builder for {@link SectionUploadPayload}. */
    public static Builder builder(
            VmaRegionArena.SectionKey key,
            long frameIndex,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn) {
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
        private int generalQuadCount;
        private ByteBuffer lightGrid;
        private ByteBuffer biomePalette;
        private boolean hasTranslucent;
        private short visibilityMask = SectionVisibilityBuilder.ALL_VISIBLE;
        private SectionMetaLayout.Stream1Bounds stream1Bounds =
                SectionMetaLayout.Stream1Bounds.EMPTY;
        private SectionMetaLayout.Stream0LayoutHints stream0Hints =
                SectionMetaLayout.Stream0LayoutHints.EMPTY;
        private int lodLevel;
        private int nodeShift;
        private boolean fine1mCells;
        private int p0GeneralQuadCount;
        private ResidencyTier residencyTier = ResidencyTier.L0_LIVE;

        private Builder(
                VmaRegionArena.SectionKey key,
                long frameIndex,
                Predicate<VmaRegionArena.SectionKey> inFrustumFn,
                ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn) {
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

        public Builder generalQuads(ByteBuffer quads, int count) {
            this.generalQuads = quads;
            this.generalQuadCount = count;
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

        public Builder lodLevel(int lodLevel) {
            this.lodLevel = lodLevel;
            return this;
        }

        public Builder nodeShift(int nodeShift) {
            this.nodeShift = nodeShift;
            return this;
        }

        public Builder fine1mCells(boolean fine1mCells) {
            this.fine1mCells = fine1mCells;
            return this;
        }

        public Builder p0GeneralQuadCount(int p0GeneralQuadCount) {
            this.p0GeneralQuadCount = Math.max(0, p0GeneralQuadCount);
            return this;
        }

        public Builder residencyTier(ResidencyTier residencyTier) {
            this.residencyTier = residencyTier != null ? residencyTier : ResidencyTier.L0_LIVE;
            return this;
        }

        public SectionUploadPayload build() {
            return new SectionUploadPayload(
                    key,
                    voxelQuads,
                    voxelQuadCount,
                    generalQuads,
                    generalQuadCount,
                    lightGrid,
                    biomePalette,
                    hasTranslucent,
                    frameIndex,
                    inFrustumFn,
                    chebyshevDistFn,
                    visibilityMask,
                    stream1Bounds,
                    stream0Hints,
                    lodLevel,
                    nodeShift,
                    fine1mCells,
                    p0GeneralQuadCount,
                    residencyTier);
        }
    }
}
