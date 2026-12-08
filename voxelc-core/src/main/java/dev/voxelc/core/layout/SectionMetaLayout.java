package dev.voxelc.core.layout;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.function.IntUnaryOperator;

/**
 * {@code SectionMeta} binary layout (64 bytes, 16-byte aligned, {@code std430}) matching FR-1.
 */
public final class SectionMetaLayout {

    /** Size in bytes of one {@code SectionMeta} struct. */
    public static final int BYTE_SIZE = 64;
    /** Alignment in bytes of {@code SectionMeta}. */
    public static final int ALIGNMENT = 16;

    /** Offset of {@code int3 sectionCoord} (12B). */
    public static final int OFFSET_SECTION_COORD = 0;
    /** Offset of {@code uint voxelQuadOffset} (4B). */
    public static final int OFFSET_VOXEL_QUAD_OFFSET = 12;
    /** Offset of {@code uint voxelQuadCount} (4B). */
    public static final int OFFSET_VOXEL_QUAD_COUNT = 16;
    /** Offset of {@code uint generalQuadOffset} (4B). */
    public static final int OFFSET_GENERAL_QUAD_OFFSET = 20;
    /** Offset of {@code uint generalQuadCount} (4B). */
    public static final int OFFSET_GENERAL_QUAD_COUNT = 24;
    /** Offset of {@code uint packedModifyStamps} (4B: {@code geoFrame16 | (lightFrame16 << 16)}). */
    public static final int OFFSET_PACKED_MODIFY_STAMPS = 28;
    /** Offset of {@code uint lodAndFlags} (4B: {@code [2:0]} LOD, {@code [3..7]} flags, {@code [15:8]} fadePhase8, {@code [16]} fadeIn). */
    public static final int OFFSET_LOD_AND_FLAGS = 32;
    /** Offset of {@code uint lightGridSlot} (4B). */
    public static final int OFFSET_LIGHT_GRID_SLOT = 36;
    /** Offset of Stream 1 prefix bounds {@code uint2 reserved} (8B). */
    public static final int OFFSET_RESERVED = 40;
    /** Offset of packed Stream 0 cumulative direction ends {@code [dirEnd0, dirEnd1]} (4B). */
    public static final int OFFSET_VOXEL_DIR_END_01 = 48;
    /** Offset of packed Stream 0 cumulative direction ends {@code [dirEnd2, dirEnd3]} (4B). */
    public static final int OFFSET_VOXEL_DIR_END_23 = 52;
    /** Offset of packed Stream 0 cumulative direction ends {@code [dirEnd4, dirEnd5]} (4B). */
    public static final int OFFSET_VOXEL_DIR_END_45 = 56;
    /** Offset of {@code uniformLightAndReserved} (4B: {@code [7:0]} uniform light, {@code [31:8]} 24-bit {@code biomePaletteSlot}). */
    public static final int OFFSET_UNIFORM_LIGHT_AND_RESERVED = 60;

    /** Per-section padded 18x18x18 {@code LightGrid} byte size (5,832B). */
    public static final int LIGHT_GRID_BYTES_PER_SECTION = 5_832;
    /** Per-section 256-entry ARGB {@code BiomePalette} byte size (1,024B). */
    public static final int BIOME_PALETTE_BYTES_PER_SECTION = 1_024;
    /** Maximum quads addressable per {@code ownerSlot} slice under 16-bit {@code localIndex} ({@code 65,535}). */
    public static final int MAX_QUADS_PER_SLICE = 0xFFFF;
    /** 24-bit sentinel indicating no {@code BiomePalette} is bound for a section ({@code 0xFFFFFF}). */
    public static final int BIOME_PALETTE_SLOT_NONE = 0x00FFFFFF;

    /** Bitmask for LOD bits {@code [2:0]} ({@code 0..7}). */
    public static final int LOD_MASK = 0x7;
    /** Flag bit 3: section is active and resident. */
    public static final int FLAG_ACTIVE = 1 << 3;
    /** Flag bit 4: section contains translucent Stream 1 quads. */
    public static final int FLAG_HAS_TRANSLUCENT = 1 << 4;
    /** Flag bit 5: {@code reserved.xy} holds valid monotonic Stream 1 Cutout LOD prefix bounds. */
    public static final int FLAG_HAS_STREAM1_BOUNDS = 1 << 5;
    /** Flag bit 6: section's 18x18x18 LightGrid is uniform; {@code uniformLightAndReserved[7:0]} holds light. */
    public static final int FLAG_UNIFORM_LIGHT = 1 << 6;
    /** Flag bit 7: CPU error-partitioned continuation {@code ownerSlot} slice ({@code Slice >= 1}, {@code voxelQuadCount == 0}). */
    public static final int FLAG_CONTINUATION_SLICE = 1 << 7;
    /** Bit shift for 8-bit blue-noise cross-fade phase {@code [15:8]} ({@code 0} = steady opaque). */
    public static final int FADE_PHASE_SHIFT = 8;
    /** Bitmask for 8-bit cross-fade phase. */
    public static final int FADE_PHASE_MASK = 0xFF;
    /** Flag bit 16: cross-fade direction ({@code 0} = fading out, {@code 1} = fading in). */
    public static final int FLAG_FADE_IN = 1 << 16;

    /**
     * Strict 18x18x18 LightGrid uniformity check result.
     *
     * @param uniform         {@code true} when all 5,832 padded voxels share the exact same packed light byte
     * @param packedLightByte unsigned {@code (sky << 4) | block} byte in {@code [0, 255]} when uniform
     */
    public record LightUniformity(boolean uniform, int packedLightByte) {
        public static final LightUniformity NON_UNIFORM = new LightUniformity(false, 0);
    }

    /**
     * Packed Stream 0 direction bucket bounds and strict uniform-light metadata for 64B {@code SectionMeta}.
     *
     * @param voxelDirEnd01    packed {@code [dirEnd0, dirEnd1]}
     * @param voxelDirEnd23    packed {@code [dirEnd2, dirEnd3]}
     * @param voxelDirEnd45    packed {@code [dirEnd4, dirEnd5]}
     * @param uniformLight     {@code true} when {@link #FLAG_UNIFORM_LIGHT} should be set
     * @param uniformLightByte unsigned {@code (sky << 4) | block} byte in {@code [0, 255]}
     */
    public record Stream0LayoutHints(
            int voxelDirEnd01,
            int voxelDirEnd23,
            int voxelDirEnd45,
            boolean uniformLight,
            int uniformLightByte
    ) {
        public static final Stream0LayoutHints EMPTY = new Stream0LayoutHints(0, 0, 0, false, 0);

        /**
         * Builds {@link Stream0LayoutHints} from 6-direction cumulative end counts and light uniformity.
         *
         * @param dirEnds    optional 6-element monotonic cumulative quad end array ({@code dir 0..5})
         * @param uniformity light uniformity detection result
         * @return packed layout hints
         */
        public static Stream0LayoutHints of(int[] dirEnds, LightUniformity uniformity) {
            int end01 = 0;
            int end23 = 0;
            int end45 = 0;
            if (dirEnds != null) {
                if (dirEnds.length != 6) {
                    throw new IllegalArgumentException("dirEnds length must be 6, got " + dirEnds.length);
                }
                int prev = 0;
                for (int d = 0; d < 6; d++) {
                    int end = dirEnds[d];
                    if (end < prev || end > 0xFFFF) {
                        throw new IllegalArgumentException(
                                "dirEnds[" + d + "] must be monotonic in [" + prev + ", 65535], got " + end);
                    }
                    prev = end;
                }
                end01 = packDirEndPair(dirEnds[0], dirEnds[1]);
                end23 = packDirEndPair(dirEnds[2], dirEnds[3]);
                end45 = packDirEndPair(dirEnds[4], dirEnds[5]);
            }
            boolean isUniform = uniformity != null && uniformity.uniform();
            int lightByte = isUniform ? (uniformity.packedLightByte() & 0xFF) : 0;
            return new Stream0LayoutHints(end01, end23, end45, isUniform, lightByte);
        }
    }

    /**
     * Checks whether all {@code 18x18x18} ({@link #LIGHT_GRID_BYTES_PER_SECTION}) bytes of
     * {@code lightGrid} are strictly equal ({@code minLight == maxLight}).
     *
     * @param lightGrid padded 18x18x18 LightGrid bytes
     * @return {@link LightUniformity} with {@code uniform=true} iff all 5,832 entries match
     */
    public static LightUniformity detectUniformLight(byte[] lightGrid) {
        if (lightGrid == null || lightGrid.length != LIGHT_GRID_BYTES_PER_SECTION) {
            return LightUniformity.NON_UNIFORM;
        }
        byte first = lightGrid[0];
        for (int i = 1; i < LIGHT_GRID_BYTES_PER_SECTION; i++) {
            if (lightGrid[i] != first) {
                return LightUniformity.NON_UNIFORM;
            }
        }
        return new LightUniformity(true, first & 0xFF);
    }

    /**
     * Packed Stream 1 bucket prefix boundaries stored inside {@code SectionMeta.reserved.xy}
     * ({@code uint16[4]} cumulative counts: {@code [p0, p1, p2, p3]}).
     *
     * @param valid      {@code true} when {@code stream1Quads} is partitioned in survival order
     * @param boundsLow  {@code (p0 & 0xFFFF) | ((p1 & 0xFFFF) << 16)}
     * @param boundsHigh {@code (p2 & 0xFFFF) | ((p3 & 0xFFFF) << 16)}
     */
    public record Stream1Bounds(boolean valid, int boundsLow, int boundsHigh) {
        public static final Stream1Bounds EMPTY = new Stream1Bounds(false, 0, 0);
    }

    private SectionMetaLayout() {
    }

    /**
     * Immutable CPU mirror of the 64-byte {@code SectionMeta} GPU struct.
     *
     * @param sectionX                world section X coordinate
     * @param sectionY                world section Y coordinate
     * @param sectionZ                world section Z coordinate
     * @param voxelQuadOffset         start index in {@code QuadData[]} (Stream 0)
     * @param voxelQuadCount          count of Stream 0 quads
     * @param generalQuadOffset       start index in {@code staticGeneralQuads[]} (Stream 1)
     * @param generalQuadCount        count of Stream 1 quads
     * @param packedModifyStamps      {@code geoModifyFrame16 | (lightModifyFrame16 << 16)} at offset {@code +28}
     * @param lodAndFlags             packed {@code lodAndFlags} word
     * @param lightGridSlot           index into {@code LightGrid[]} (shared across continuation slices)
     * @param stream1BoundsLow        packed {@code uint16[2]} Stream 1 survival prefix ends {@code (p0, p1)}
     * @param stream1BoundsHigh       packed {@code uint16[2]} Stream 1 survival prefix ends {@code (p2, p3)}
     * @param voxelDirEnd01           packed {@code uint16[2]} Stream 0 cumulative direction ends {@code (dir0, dir1)}
     * @param voxelDirEnd23           packed {@code uint16[2]} Stream 0 cumulative direction ends {@code (dir2, dir3)}
     * @param voxelDirEnd45           packed {@code uint16[2]} Stream 0 cumulative direction ends {@code (dir4, dir5)}
     * @param uniformLightAndReserved {@code [7:0]} packed uniform {@code (sky << 4) | block}, {@code [31:8]} 24-bit {@code biomePaletteSlot}
     */
    public record SectionMeta(
            int sectionX,
            int sectionY,
            int sectionZ,
            int voxelQuadOffset,
            int voxelQuadCount,
            int generalQuadOffset,
            int generalQuadCount,
            int packedModifyStamps,
            int lodAndFlags,
            int lightGridSlot,
            int stream1BoundsLow,
            int stream1BoundsHigh,
            int voxelDirEnd01,
            int voxelDirEnd23,
            int voxelDirEnd45,
            int uniformLightAndReserved
    ) {
        /** Backward-compatible constructor with zeroed Stream 1 bounds, direction ends, and uniform light. */
        public SectionMeta(
                int sectionX,
                int sectionY,
                int sectionZ,
                int voxelQuadOffset,
                int voxelQuadCount,
                int generalQuadOffset,
                int generalQuadCount,
                int packedModifyStamps,
                int lodAndFlags,
                int lightGridSlot
        ) {
            this(sectionX, sectionY, sectionZ,
                    voxelQuadOffset, voxelQuadCount,
                    generalQuadOffset, generalQuadCount,
                    packedModifyStamps, lodAndFlags, lightGridSlot,
                    0, 0, 0, 0, 0, 0);
        }

        /** Backward-compatible constructor with Stream 1 bounds and zeroed direction ends / uniform light. */
        public SectionMeta(
                int sectionX,
                int sectionY,
                int sectionZ,
                int voxelQuadOffset,
                int voxelQuadCount,
                int generalQuadOffset,
                int generalQuadCount,
                int packedModifyStamps,
                int lodAndFlags,
                int lightGridSlot,
                int stream1BoundsLow,
                int stream1BoundsHigh
        ) {
            this(sectionX, sectionY, sectionZ,
                    voxelQuadOffset, voxelQuadCount,
                    generalQuadOffset, generalQuadCount,
                    packedModifyStamps, lodAndFlags, lightGridSlot,
                    stream1BoundsLow, stream1BoundsHigh,
                    0, 0, 0, 0);
        }
    }

    /**
     * Packs {@code lodAndFlags} from reserved LOD bits and section flags.
     *
     * @param lod            reserved LOD level in {@code [0, 7]}
     * @param active         whether section is active
     * @param hasTranslucent whether section has translucent geometry
     * @return packed {@code lodAndFlags} word
     */
    public static int packLodAndFlags(int lod, boolean active, boolean hasTranslucent) {
        return packLodAndFlags(lod, active, hasTranslucent, false, false);
    }

    /**
     * Packs {@code lodAndFlags} including whether {@code reserved.xy} holds Stream 1 prefix bounds.
     */
    public static int packLodAndFlags(
            int lod, boolean active, boolean hasTranslucent, boolean hasStream1Bounds) {
        return packLodAndFlags(lod, active, hasTranslucent, hasStream1Bounds, false);
    }

    /**
     * Packs {@code lodAndFlags} with all section flags including {@link #FLAG_UNIFORM_LIGHT}.
     *
     * @param lod              reserved LOD level in {@code [0, 7]}
     * @param active           whether section is active
     * @param hasTranslucent   whether section has translucent geometry
     * @param hasStream1Bounds whether {@code reserved.xy} holds Stream 1 prefix bounds
     * @param uniformLight     whether the section's 18x18x18 light grid is strictly uniform
     * @return packed {@code lodAndFlags} word
     */
    public static int packLodAndFlags(
            int lod,
            boolean active,
            boolean hasTranslucent,
            boolean hasStream1Bounds,
            boolean uniformLight
    ) {
        return packLodAndFlags(lod, active, hasTranslucent, hasStream1Bounds, uniformLight, false, 0, false);
    }

    /** Packs {@code lodAndFlags} with full V4 LOD, continuation-slice, and blue-noise cross-fade fields. */
    public static int packLodAndFlags(
            int lod,
            boolean active,
            boolean hasTranslucent,
            boolean hasStream1Bounds,
            boolean uniformLight,
            boolean continuationSlice,
            int fadePhase8,
            boolean fadeIn
    ) {
        LayoutBuffers.requireRange("lod", lod, 0, LOD_MASK);
        LayoutBuffers.requireRange("fadePhase8", fadePhase8, 0, FADE_PHASE_MASK);
        return lod
                | (active ? FLAG_ACTIVE : 0)
                | (hasTranslucent ? FLAG_HAS_TRANSLUCENT : 0)
                | (hasStream1Bounds ? FLAG_HAS_STREAM1_BOUNDS : 0)
                | (uniformLight ? FLAG_UNIFORM_LIGHT : 0)
                | (continuationSlice ? FLAG_CONTINUATION_SLICE : 0)
                | ((fadePhase8 & FADE_PHASE_MASK) << FADE_PHASE_SHIFT)
                | (fadeIn ? FLAG_FADE_IN : 0);
    }

    /** @param lodAndFlags packed word @return {@code true} if {@link #FLAG_CONTINUATION_SLICE} is set. */
    public static boolean isContinuationSlice(int lodAndFlags) {
        return (lodAndFlags & FLAG_CONTINUATION_SLICE) != 0;
    }

    /** @param lodAndFlags packed word @return 8-bit cross-fade phase in {@code [0, 255]}. */
    public static int unpackFadePhase8(int lodAndFlags) {
        return (lodAndFlags >>> FADE_PHASE_SHIFT) & FADE_PHASE_MASK;
    }

    /** @param lodAndFlags packed word @return {@code true} when fading in, {@code false} when fading out. */
    public static boolean isFadeIn(int lodAndFlags) {
        return (lodAndFlags & FLAG_FADE_IN) != 0;
    }

    /** Packs {@code geoModifyFrame16} ({@code [15:0]}) and {@code lightModifyFrame16} ({@code [31:16]}). */
    public static int packModifyStamps(int geoFrame16, int lightFrame16) {
        return (geoFrame16 & 0xFFFF) | ((lightFrame16 & 0xFFFF) << 16);
    }

    /** Unpacks {@code geoModifyFrame16} ({@code [15:0]}) from {@code packedModifyStamps}. */
    public static int unpackGeoModifyFrame16(int packedModifyStamps) {
        return packedModifyStamps & 0xFFFF;
    }

    /** Unpacks {@code lightModifyFrame16} ({@code [31:16]}) from {@code packedModifyStamps}. */
    public static int unpackLightModifyFrame16(int packedModifyStamps) {
        return (packedModifyStamps >>> 16) & 0xFFFF;
    }

    /** Returns {@code packedModifyStamps} with only {@code lightModifyFrame16} replaced. */
    public static int withLightModifyFrame16(int packedModifyStamps, int lightFrame16) {
        return (packedModifyStamps & 0xFFFF) | ((lightFrame16 & 0xFFFF) << 16);
    }

    /** @param lodAndFlags packed word @return {@code true} if Stream 1 prefix bounds are packed. */
    public static boolean hasStream1Bounds(int lodAndFlags) {
        return (lodAndFlags & FLAG_HAS_STREAM1_BOUNDS) != 0;
    }

    /** @param lodAndFlags packed word @return {@code true} if {@link #FLAG_UNIFORM_LIGHT} is set. */
    public static boolean hasUniformLight(int lodAndFlags) {
        return (lodAndFlags & FLAG_UNIFORM_LIGHT) != 0;
    }

    /**
     * Packs two 16-bit cumulative Stream 0 direction end counts into one 32-bit word.
     *
     * @param endLow  first cumulative end count in {@code [0, 65535]}
     * @param endHigh second cumulative end count in {@code [0, 65535]}
     * @return packed {@code uint16[2]} word
     */
    public static int packDirEndPair(int endLow, int endHigh) {
        LayoutBuffers.requireRange("endLow", endLow, 0, 0xFFFF);
        LayoutBuffers.requireRange("endHigh", endHigh, 0, 0xFFFF);
        return (endLow & 0xFFFF) | ((endHigh & 0xFFFF) << 16);
    }

    /** @param packedDirEndPair packed word @return low 16-bit cumulative direction end count. */
    public static int unpackDirEndLow(int packedDirEndPair) {
        return packedDirEndPair & 0xFFFF;
    }

    /** @param packedDirEndPair packed word @return high 16-bit cumulative direction end count. */
    public static int unpackDirEndHigh(int packedDirEndPair) {
        return (packedDirEndPair >>> 16) & 0xFFFF;
    }

    /**
     * Packs uniform block/sky light nibbles into bits {@code [7:0]} as {@code (sky << 4) | block}.
     *
     * @param blockLight block light in {@code [0, 15]}
     * @param skyLight   sky light in {@code [0, 15]}
     * @return packed {@code uniformLightAndReserved} word with upper bits {@code [31:8]} zeroed
     */
    public static int packUniformLight(int blockLight, int skyLight) {
        LayoutBuffers.requireRange("blockLight", blockLight, 0, 15);
        LayoutBuffers.requireRange("skyLight", skyLight, 0, 15);
        return (blockLight & 0xF) | ((skyLight & 0xF) << 4);
    }

    /** Packs uniform light ({@code [7:0]}) and 24-bit {@code biomePaletteSlot} ({@code [31:8]}). */
    public static int packUniformLightAndBiomeSlot(int blockLight, int skyLight, int biomePaletteSlot) {
        LayoutBuffers.requireRange("biomePaletteSlot", biomePaletteSlot, 0, BIOME_PALETTE_SLOT_NONE);
        return packUniformLight(blockLight, skyLight) | ((biomePaletteSlot & BIOME_PALETTE_SLOT_NONE) << 8);
    }

    /** Replaces only the low uniform-light byte {@code [7:0]} while preserving 24-bit {@code biomePaletteSlot}. */
    public static int withUniformLightByte(int uniformLightAndReserved, int packedLightByte) {
        return (uniformLightAndReserved & 0xFFFFFF00) | (packedLightByte & 0xFF);
    }

    /** @param uniformLightAndReserved packed word @return 24-bit {@code biomePaletteSlot} ({@code 0xFFFFFF} = none). */
    public static int unpackBiomePaletteSlot(int uniformLightAndReserved) {
        return (uniformLightAndReserved >>> 8) & BIOME_PALETTE_SLOT_NONE;
    }

    /** @param uniformLightAndReserved packed word @return uniform block light in {@code [0, 15]}. */
    public static int unpackUniformBlockLight(int uniformLightAndReserved) {
        return uniformLightAndReserved & 0xF;
    }

    /** @param uniformLightAndReserved packed word @return uniform sky light in {@code [0, 15]}. */
    public static int unpackUniformSkyLight(int uniformLightAndReserved) {
        return (uniformLightAndReserved >>> 4) & 0xF;
    }

    /**
     * Maps a {@code cutoutLodTag} ({@code 0..7}) to its survival-order Stream 1 bucket ({@code 0..4}).
     * Longest-living quads come first so GPU {@code quad_setup} can truncate the tail without
     * loading culled 80-byte {@code GeneralQuad} structs.
     */
    public static int stream1SurvivalBucket(int cutoutLodTag) {
        return switch (cutoutLodTag) {
            case GeneralQuadLayout.CUTOUT_LOD_CLUTTER -> 1;
            case GeneralQuadLayout.CUTOUT_LOD_SHELL_1 -> 2;
            case GeneralQuadLayout.CUTOUT_LOD_SHELL_2 -> 3;
            case GeneralQuadLayout.CUTOUT_LOD_SHELL_3 -> 4;
            default -> 0;
        };
    }

    /**
     * Verifies bucket monotonicity and computes 4 {@code uint16} prefix end bounds
     * {@code [p0=end(bucket0), p1=end(bucket1), p2=end(bucket2), p3=end(bucket3)]}
     * using parallel {@code StaticGeneralLodSidecar} entries and {@code profileIdToBucket}.
     *
     * @param quads             Stream 1 quads partitioned in survival order
     * @param sidecars          parallel {@code StaticGeneralLodSidecar} list (nullable when no LOD sidecars)
     * @param profileIdToBucket maps 4-bit {@code lodProfileId} ({@code 0..15}) to survival bucket ({@code 0..4})
     * @return monotonic prefix bounds or {@link Stream1Bounds#EMPTY} if unsorted
     */
    public static Stream1Bounds computeSortedBounds(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            IntUnaryOperator profileIdToBucket
    ) {
        Objects.requireNonNull(profileIdToBucket, "profileIdToBucket");
        if (quads == null || quads.isEmpty()) {
            return new Stream1Bounds(true, 0, 0);
        }
        int count = quads.size();
        if (count > 0xFFFF) {
            return Stream1Bounds.EMPTY;
        }
        int prevBucket = 0;
        int[] ends = new int[5];
        for (int i = 0; i < count; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            int profileId = (GeneralQuadLayout.hasLodSidecar(q.packedMeta())
                    && sidecars != null && i < sidecars.size())
                    ? StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(i).lodMeta())
                    : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            int bucket = Math.clamp(profileIdToBucket.applyAsInt(profileId), 0, 4);
            if (bucket < prevBucket) {
                return Stream1Bounds.EMPTY;
            }
            while (prevBucket < bucket) {
                ends[prevBucket++] = i;
            }
        }
        while (prevBucket < 5) {
            ends[prevBucket++] = count;
        }
        int low = (ends[0] & 0xFFFF) | ((ends[1] & 0xFFFF) << 16);
        int high = (ends[2] & 0xFFFF) | ((ends[3] & 0xFFFF) << 16);
        return new Stream1Bounds(true, low, high);
    }

    /** @param lodAndFlags packed word @return reserved LOD level in {@code [0, 3]}. */
    public static int unpackLod(int lodAndFlags) {
        return lodAndFlags & LOD_MASK;
    }

    /** @param lodAndFlags packed word @return {@code true} if active flag is set. */
    public static boolean isActive(int lodAndFlags) {
        return (lodAndFlags & FLAG_ACTIVE) != 0;
    }

    /** @param lodAndFlags packed word @return {@code true} if hasTranslucent flag is set. */
    public static boolean hasTranslucent(int lodAndFlags) {
        return (lodAndFlags & FLAG_HAS_TRANSLUCENT) != 0;
    }

    /**
     * Writes a {@link SectionMeta} struct in little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param meta       section metadata to serialize
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeTo(SectionMeta meta, ByteBuffer buf, int byteOffset) {
        Objects.requireNonNull(meta, "meta");
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        buf.putInt(byteOffset + OFFSET_SECTION_COORD, meta.sectionX());
        buf.putInt(byteOffset + OFFSET_SECTION_COORD + 4, meta.sectionY());
        buf.putInt(byteOffset + OFFSET_SECTION_COORD + 8, meta.sectionZ());
        buf.putInt(byteOffset + OFFSET_VOXEL_QUAD_OFFSET, meta.voxelQuadOffset());
        buf.putInt(byteOffset + OFFSET_VOXEL_QUAD_COUNT, meta.voxelQuadCount());
        buf.putInt(byteOffset + OFFSET_GENERAL_QUAD_OFFSET, meta.generalQuadOffset());
        buf.putInt(byteOffset + OFFSET_GENERAL_QUAD_COUNT, meta.generalQuadCount());
        buf.putInt(byteOffset + OFFSET_PACKED_MODIFY_STAMPS, meta.packedModifyStamps());
        buf.putInt(byteOffset + OFFSET_LOD_AND_FLAGS, meta.lodAndFlags());
        buf.putInt(byteOffset + OFFSET_LIGHT_GRID_SLOT, meta.lightGridSlot());
        buf.putInt(byteOffset + OFFSET_RESERVED, meta.stream1BoundsLow());
        buf.putInt(byteOffset + OFFSET_RESERVED + 4, meta.stream1BoundsHigh());
        buf.putInt(byteOffset + OFFSET_VOXEL_DIR_END_01, meta.voxelDirEnd01());
        buf.putInt(byteOffset + OFFSET_VOXEL_DIR_END_23, meta.voxelDirEnd23());
        buf.putInt(byteOffset + OFFSET_VOXEL_DIR_END_45, meta.voxelDirEnd45());
        buf.putInt(byteOffset + OFFSET_UNIFORM_LIGHT_AND_RESERVED, meta.uniformLightAndReserved());
    }

    /**
     * Writes 64 zero bytes (used to clear evicted section slots).
     *
     * @param buf        target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeZeroed(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        for (int off = 0; off < BYTE_SIZE; off += 4) {
            buf.putInt(byteOffset + off, 0);
        }
    }

    /**
     * Reads a {@link SectionMeta} struct from little-endian {@code std430} layout at {@code byteOffset}.
     *
     * @param buf        source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link SectionMeta}
     */
    public static SectionMeta readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        return new SectionMeta(
                buf.getInt(byteOffset + OFFSET_SECTION_COORD),
                buf.getInt(byteOffset + OFFSET_SECTION_COORD + 4),
                buf.getInt(byteOffset + OFFSET_SECTION_COORD + 8),
                buf.getInt(byteOffset + OFFSET_VOXEL_QUAD_OFFSET),
                buf.getInt(byteOffset + OFFSET_VOXEL_QUAD_COUNT),
                buf.getInt(byteOffset + OFFSET_GENERAL_QUAD_OFFSET),
                buf.getInt(byteOffset + OFFSET_GENERAL_QUAD_COUNT),
                buf.getInt(byteOffset + OFFSET_PACKED_MODIFY_STAMPS),
                buf.getInt(byteOffset + OFFSET_LOD_AND_FLAGS),
                buf.getInt(byteOffset + OFFSET_LIGHT_GRID_SLOT),
                buf.getInt(byteOffset + OFFSET_RESERVED),
                buf.getInt(byteOffset + OFFSET_RESERVED + 4),
                buf.getInt(byteOffset + OFFSET_VOXEL_DIR_END_01),
                buf.getInt(byteOffset + OFFSET_VOXEL_DIR_END_23),
                buf.getInt(byteOffset + OFFSET_VOXEL_DIR_END_45),
                buf.getInt(byteOffset + OFFSET_UNIFORM_LIGHT_AND_RESERVED)
        );
    }
}
