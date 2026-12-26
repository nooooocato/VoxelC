package dev.voxelc.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

/**
 * Pure stateless Epoch-4 {@code LOD 1} volumetric optical sidecar codec and grid extractor (Track
 * {@code U3.1} {@code FR-2.3}).
 *
 * <p>Attaches strictly to eligible non-empty, non-fully-buried ({@code fullOpaque8 != 0xFF}) {@code
 * LOD 1} sections ({@code 0 B} on air sections, {@code 0 B} on {@code 0xFF} buried rock, {@code 0
 * B} on {@code LOD 2..4} pages, {@code 0 B} GPU VRAM). Encodes:
 *
 * <ul>
 *   <li>{@code 1 B} flags ({@code bit 0 = HAS_FLUID_MASK}, {@code bit 1 = COMPACT_2B}, {@code bit 2
 *       = HAS_OPTICAL_WORDS});
 *   <li>{@code 64 B} {@code solidCellMask512} ({@code 8×8×8} occupied {@code 2 m} cell bits);
 *   <li>optional {@code 64 B} {@code fluidMask512} (when any fluid cell exists);
 *   <li>{@code 16 B} {@code top64} ({@code topOccupied64 + topFull64});
 *   <li>optional {@code 64 B} {@code opticalWordMask512} + contiguous {@code 4 B} {@code
 *       CellOpticalWord} (or {@code 2 B} compact kill-switch word) strictly for non-uniform /
 *       non-plain-opaque surface and cavity-shell cells (plain full-opaque solid cells inherit
 *       exact defaults from {@code solidCellMask512} with {@code 0 B} per-cell word overhead).
 * </ul>
 */
public final class VolumetricSidecar {

    public static final int FLAG_HAS_FLUID_MASK = 1 << 0;
    public static final int FLAG_COMPACT_2B = 1 << 1;
    public static final int FLAG_HAS_OPTICAL_WORDS = 1 << 2;

    /**
     * In-RAM-only trailer carrying exact {@code 16×16×16} solid/fluid bitmasks for lossless {@code
     * LOD 2->3->4} rollup.
     */
    public static final int FLAG_EXACT_GRID16 = 1 << 7;

    public static final int ROLE_SOLID = 0;
    public static final int ROLE_FLUID = 1;
    public static final int ROLE_GLASS = 2;
    public static final int ROLE_CANOPY = 3;
    public static final int ROLE_STRUCTURE = 4;
    public static final int ROLE_FLORA = 5;
    public static final int ROLE_EMISSIVE = 6;
    public static final int ROLE_VERTICAL_LOG = 7;

    /** Default optical word implied by {@code solidCellMask512 == 1 && opticalWordMask512 == 0}. */
    public static final int DEFAULT_FULL_SOLID_WORD =
            packCellOpticalWord4B(15, 15, 15, 15, 0, 0, ROLE_SOLID);

    /** Hard L1.5 overhead gates triggering automatic {@code 4 B -> 2 B} optical word downgrade. */
    public static final int MAX_SIDECAR_OVERHEAD_PCT = 25;

    public static final long MAX_PAGE_ROLLUP_NANOS = 2_500_000L;
    public static final int AMORTIZED_BYTES_PER_SECTION_BUDGET = 64;

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final long[] EMPTY_LONGS = new long[0];
    private static final int[] EMPTY_INTS = new int[0];
    private static final ThreadLocal<int[]> SCRATCH_TEMP_WORDS =
            ThreadLocal.withInitial(() -> new int[512]);

    private VolumetricSidecar() {}

    /** Decoded Epoch-4 volumetric optical summary for one {@code LOD 1} ({@code 8×8×8}) section. */
    public record SectionSidecar(
            long[] solidCellMask512,
            long[] fluidMask512,
            long topOccupied64,
            long topFull64,
            long[] opticalWordMask512,
            int[] opticalWords,
            boolean compact2B) {
        public SectionSidecar {
            solidCellMask512 = solidCellMask512 != null ? solidCellMask512 : new long[8];
            fluidMask512 = fluidMask512 != null ? fluidMask512 : EMPTY_LONGS;
            opticalWordMask512 = opticalWordMask512 != null ? opticalWordMask512 : EMPTY_LONGS;
            opticalWords = opticalWords != null ? opticalWords : EMPTY_INTS;
        }

        public boolean hasFluidMask() {
            return fluidMask512.length == 8;
        }

        public boolean hasOpticalWords() {
            return opticalWordMask512.length == 8 && opticalWords.length > 0;
        }
    }

    /** Returns {@code true} iff an archive node is eligible for an Epoch-4 volumetric sidecar. */
    public static boolean shouldEmit(int lodLevel, byte nodeFullOpaque8, boolean hasGeometry) {
        return lodLevel == 1 && (nodeFullOpaque8 & 0xFF) != 0xFF && hasGeometry;
    }

    /**
     * Packs one 32-bit {@code CellOpticalWord} ({@code
     * alphaX4|alphaY4|alphaZ4|sigmaOrFill4|selfEmit4|haloBlk4|role4}).
     */
    public static int packCellOpticalWord4B(
            int alphaX4,
            int alphaY4,
            int alphaZ4,
            int sigmaOrFill4,
            int selfEmit4,
            int haloBlk4,
            int role4) {
        return (alphaX4 & 0xF)
                | ((alphaY4 & 0xF) << 4)
                | ((alphaZ4 & 0xF) << 8)
                | ((sigmaOrFill4 & 0xF) << 12)
                | ((selfEmit4 & 0xF) << 16)
                | ((haloBlk4 & 0xF) << 20)
                | ((role4 & 0xF) << 24);
    }

    public static int unpackAlphaX4(int word) {
        return word & 0xF;
    }

    public static int unpackAlphaY4(int word) {
        return (word >>> 4) & 0xF;
    }

    public static int unpackAlphaZ4(int word) {
        return (word >>> 8) & 0xF;
    }

    public static int unpackSigmaOrFill4(int word) {
        return (word >>> 12) & 0xF;
    }

    public static int unpackSelfEmit4(int word) {
        return (word >>> 16) & 0xF;
    }

    public static int unpackHaloBlk4(int word) {
        return (word >>> 20) & 0xF;
    }

    public static int unpackRole4(int word) {
        return (word >>> 24) & 0xF;
    }

    /**
     * Compresses a {@code 4 B} {@code CellOpticalWord} to {@code 2 B} for fallback kill-switch
     * mode.
     */
    public static short encodeCompact2B(int word4B) {
        int aMean = (unpackAlphaX4(word4B) + unpackAlphaY4(word4B) + unpackAlphaZ4(word4B) + 1) / 3;
        int fill = unpackSigmaOrFill4(word4B);
        int emit = Math.max(unpackSelfEmit4(word4B), unpackHaloBlk4(word4B));
        int role = unpackRole4(word4B);
        return (short)
                ((aMean & 0xF) | ((fill & 0xF) << 4) | ((emit & 0xF) << 8) | ((role & 0xF) << 12));
    }

    /** Expands a compact {@code 2 B} word back to symmetric {@code 4 B} {@code CellOpticalWord}. */
    public static int expandCompact2B(short word2B) {
        int w = word2B & 0xFFFF;
        int aMean = w & 0xF;
        int fill = (w >>> 4) & 0xF;
        int emit = (w >>> 8) & 0xF;
        int role = (w >>> 12) & 0xF;
        return packCellOpticalWord4B(aMean, aMean, aMean, fill, emit, emit, role);
    }

    /** Quantizes {@code [0, 1]} normalized density/fill to {@code [0, 15]}. */
    public static int quantizeUnit4(float v) {
        return Math.clamp(Math.round(v * 15.0f), 0, 15);
    }

    /**
     * Extracts and encodes the lean Epoch-4 sidecar directly from an already-built {@code LOD 1}
     * SoA grid.
     */
    public static byte[] extractFromLod1Grid(
            MacroCellAggregator.MacroCellGridSoa grid, boolean hasGeometry, boolean compact2B) {
        if (grid == null
                || grid.lodLevel != 1
                || (grid.cellsPerAxis != 8 && grid.cellsPerAxis != 16)
                || !hasGeometry) {
            return EMPTY_BYTES;
        }
        long[] solidMask = new long[8];
        long[] fluidMask = null;
        long[] optMask = null;
        int[] tempWords = SCRATCH_TEMP_WORDS.get();
        int optCount = 0;
        long topOccupied64 = 0L;
        long topFull64 = 0L;
        boolean allFullCols = true;

        if (grid.cellsPerAxis == 16) {
            for (int cy = 0; cy < 8; cy++) {
                for (int cz = 0; cz < 8; cz++) {
                    for (int cx = 0; cx < 8; cx++) {
                        int bitPos = (cz << 3) | cx;
                        long bit = 1L << bitPos;
                        boolean anySolid = false;
                        boolean anyFluid = false;
                        float maxAx = 0f, maxAy = 0f, maxAz = 0f, sumFill = 0f;
                        int maxEmit = 0, maxHalo = 0, role = ROLE_SOLID;
                        for (int dy = 0; dy < 2; dy++) {
                            for (int dz = 0; dz < 2; dz++) {
                                for (int dx = 0; dx < 2; dx++) {
                                    int idx =
                                            grid.index(
                                                    (cx << 1) | dx, (cy << 1) | dy, (cz << 1) | dz);
                                    short f = grid.flags[idx];
                                    boolean solid = (f & MacroCellAggregator.FLAG_SOLID) != 0;
                                    boolean fluid = (f & MacroCellAggregator.FLAG_FLUID) != 0;
                                    if (!solid && !fluid) {
                                        continue;
                                    }
                                    anySolid |= solid;
                                    anyFluid |= fluid;
                                    sumFill += grid.volumeFill[idx];
                                    maxAx = Math.max(maxAx, grid.alphaX[idx]);
                                    maxAy = Math.max(maxAy, grid.alphaY[idx]);
                                    maxAz = Math.max(maxAz, grid.alphaZ[idx]);
                                    maxEmit = Math.max(maxEmit, grid.emittedLight[idx] & 0xF);
                                    maxHalo = Math.max(maxHalo, grid.haloBlkLight[idx] & 0xF);
                                    int r = roleFromFlags(f, maxEmit);
                                    if (rolePriority(r) > rolePriority(role)) {
                                        role = r;
                                    }
                                }
                            }
                        }
                        if (!anySolid && !anyFluid) {
                            continue;
                        }
                        if (anySolid) {
                            solidMask[cy] |= bit;
                        }
                        if (anyFluid) {
                            if (fluidMask == null) fluidMask = new long[8];
                            fluidMask[cy] |= bit;
                        }
                        float avgFill = sumFill * 0.125f;
                        int effHalo = Math.max(maxEmit, maxHalo);
                        int word =
                                packCellOpticalWord4B(
                                        quantizeUnit4(maxAx),
                                        quantizeUnit4(maxAy),
                                        quantizeUnit4(maxAz),
                                        quantizeUnit4(avgFill),
                                        maxEmit,
                                        effHalo,
                                        role);
                        if (word != DEFAULT_FULL_SOLID_WORD) {
                            if (optMask == null) optMask = new long[8];
                            optMask[cy] |= bit;
                            tempWords[optCount++] = word;
                        }
                    }
                }
            }
        } else {
            for (int cy = 0; cy < 8; cy++) {
                int yBase = cy << 6;
                for (int cz = 0; cz < 8; cz++) {
                    int zRow = cz << 3;
                    for (int cx = 0; cx < 8; cx++) {
                        int bitPos = zRow | cx;
                        long bit = 1L << bitPos;
                        int idx = yBase | bitPos;
                        short f = grid.flags[idx];
                        boolean solid = (f & MacroCellAggregator.FLAG_SOLID) != 0;
                        boolean fluid = (f & MacroCellAggregator.FLAG_FLUID) != 0;
                        if (!solid && !fluid) {
                            continue;
                        }
                        if (solid) {
                            solidMask[cy] |= bit;
                        }
                        if (fluid) {
                            if (fluidMask == null) {
                                fluidMask = new long[8];
                            }
                            fluidMask[cy] |= bit;
                        }
                        int word = packWordFromGridCell(grid, idx);
                        if (word != DEFAULT_FULL_SOLID_WORD) {
                            if (optMask == null) {
                                optMask = new long[8];
                            }
                            optMask[cy] |= bit;
                            tempWords[optCount++] = word;
                        }
                    }
                }
            }
        }
        boolean anyFluid = fluidMask != null;
        for (int bitPos = 0; bitPos < 64; bitPos++) {
            long bit = 1L << bitPos;
            boolean colOccupied = false;
            boolean colAllFull = true;
            for (int cy = 0; cy < 8; cy++) {
                boolean hasS = (solidMask[cy] & bit) != 0L;
                boolean hasF = fluidMask != null && (fluidMask[cy] & bit) != 0L;
                if (hasS || hasF) {
                    colOccupied = true;
                }
                if (!hasS || hasF || (optMask != null && (optMask[cy] & bit) != 0L)) {
                    colAllFull = false;
                }
            }
            if (colOccupied) {
                topOccupied64 |= bit;
            }
            if (colAllFull) {
                topFull64 |= bit;
            } else {
                allFullCols = false;
            }
        }
        if (topOccupied64 == 0L || (allFullCols && !anyFluid && optCount == 0)) {
            return EMPTY_BYTES;
        }
        int[] exactWords = optCount > 0 ? Arrays.copyOf(tempWords, optCount) : EMPTY_INTS;
        return encode(
                new SectionSidecar(
                        solidMask,
                        fluidMask != null ? fluidMask : EMPTY_LONGS,
                        topOccupied64,
                        topFull64,
                        optMask != null ? optMask : EMPTY_LONGS,
                        exactWords,
                        compact2B));
    }

    private static int packWordFromGridCell(MacroCellAggregator.MacroCellGridSoa grid, int idx) {
        short f = grid.flags[idx];
        int emit = grid.emittedLight[idx] & 0xF;
        int halo = Math.max(emit, grid.haloBlkLight[idx] & 0xF);
        int role = roleFromFlags(f, emit);
        int fill = Math.max(quantizeUnit4(grid.volumeFill[idx]), quantizeUnit4(grid.opacity[idx]));
        int ax = quantizeUnit4(grid.alphaX[idx]);
        int ay = quantizeUnit4(grid.alphaY[idx]);
        int az = quantizeUnit4(grid.alphaZ[idx]);
        if (role == ROLE_SOLID
                && ax == 15
                && ay == 15
                && az == 15
                && fill == 15
                && emit == 0
                && halo < MacroVoxelDownsampler.NIGHT_HALO_EMISSION_THRESHOLD) {
            return DEFAULT_FULL_SOLID_WORD;
        }
        return packCellOpticalWord4B(ax, ay, az, fill, emit, halo, role);
    }

    /**
     * Encodes a {@link SectionSidecar} into compact little-endian bytes ({@code 0 B}
     * length-prefix).
     */
    public static byte[] encode(SectionSidecar sidecar) {
        if (sidecar == null) {
            return EMPTY_BYTES;
        }
        boolean hasFluid = sidecar.hasFluidMask();
        boolean compact2B = sidecar.compact2B();
        int wordCount = 0;
        if (sidecar.hasOpticalWords()) {
            for (int cy = 0; cy < 8; cy++) {
                wordCount += Long.bitCount(sidecar.opticalWordMask512()[cy]);
            }
        }
        boolean hasOptical = wordCount > 0;
        int totalBytes =
                1
                        + 64
                        + (hasFluid ? 64 : 0)
                        + 16
                        + (hasOptical ? (64 + wordCount * (compact2B ? 2 : 4)) : 0);
        byte[] out = new byte[totalBytes];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        int flags =
                (hasFluid ? FLAG_HAS_FLUID_MASK : 0)
                        | (compact2B ? FLAG_COMPACT_2B : 0)
                        | (hasOptical ? FLAG_HAS_OPTICAL_WORDS : 0);
        buf.put((byte) flags);
        for (int cy = 0; cy < 8; cy++) {
            buf.putLong(sidecar.solidCellMask512()[cy]);
        }
        if (hasFluid) {
            for (int cy = 0; cy < 8; cy++) {
                buf.putLong(sidecar.fluidMask512()[cy]);
            }
        }
        buf.putLong(sidecar.topOccupied64());
        buf.putLong(sidecar.topFull64());
        if (hasOptical) {
            for (int cy = 0; cy < 8; cy++) {
                buf.putLong(sidecar.opticalWordMask512()[cy]);
            }
            int avail = sidecar.opticalWords().length;
            for (int i = 0; i < wordCount; i++) {
                int w = i < avail ? sidecar.opticalWords()[i] : DEFAULT_FULL_SOLID_WORD;
                if (compact2B) {
                    buf.putShort(encodeCompact2B(w));
                } else {
                    buf.putInt(w);
                }
            }
        }
        return out;
    }

    /**
     * Computes exact encoded byte length inside {@code rawBuf[offset..]} with strictly {@code 0 B}
     * heap alloc.
     */
    public static int encodedLengthFromBuffer(ByteBuffer rawBuf, int offset, int limit) {
        Objects.requireNonNull(rawBuf, "rawBuf");
        if (offset < 0 || offset >= limit) {
            throw new IllegalArgumentException("Truncated volumetric sidecar flags");
        }
        int flags = rawBuf.get(offset) & 0xFF;
        boolean hasFluid = (flags & FLAG_HAS_FLUID_MASK) != 0;
        boolean compact2B = (flags & FLAG_COMPACT_2B) != 0;
        boolean hasOptical = (flags & FLAG_HAS_OPTICAL_WORDS) != 0;
        boolean hasGrid16 = (flags & FLAG_EXACT_GRID16) != 0;
        int grid16Bytes = hasGrid16 ? (512 + (hasFluid ? 512 : 0)) : 0;
        int baseLen = 1 + 64 + (hasFluid ? 64 : 0) + 16;
        if (offset + baseLen + grid16Bytes > limit) {
            throw new IllegalArgumentException("Truncated volumetric sidecar fixed header");
        }
        if (!hasOptical) {
            return baseLen + grid16Bytes;
        }
        int optMaskOff = offset + baseLen;
        if (optMaskOff + 64 > limit) {
            throw new IllegalArgumentException("Truncated volumetric sidecar opticalWordMask512");
        }
        int wordCount = 0;
        for (int cy = 0; cy < 8; cy++) {
            wordCount += Long.bitCount(rawBuf.getLong(optMaskOff + cy * 8));
        }
        int total = baseLen + 64 + wordCount * (compact2B ? 2 : 4) + grid16Bytes;
        if (offset + total > limit) {
            throw new IllegalArgumentException("Truncated volumetric sidecar optical words");
        }
        return total;
    }

    /** Decodes raw sidecar bytes back into a structured {@link SectionSidecar}. */
    public static SectionSidecar decode(byte[] encoded) {
        if (encoded == null || encoded.length == 0) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
        int exactLen = encodedLengthFromBuffer(buf, 0, encoded.length);
        int flags = buf.get(0) & 0xFF;
        boolean hasFluid = (flags & FLAG_HAS_FLUID_MASK) != 0;
        boolean compact2B = (flags & FLAG_COMPACT_2B) != 0;
        boolean hasOptical = (flags & FLAG_HAS_OPTICAL_WORDS) != 0;
        int pos = 1;
        long[] solid = new long[8];
        for (int cy = 0; cy < 8; cy++) {
            solid[cy] = buf.getLong(pos);
            pos += 8;
        }
        long[] fluid = hasFluid ? new long[8] : EMPTY_LONGS;
        if (hasFluid) {
            for (int cy = 0; cy < 8; cy++) {
                fluid[cy] = buf.getLong(pos);
                pos += 8;
            }
        }
        long topOcc = buf.getLong(pos);
        long topFull = buf.getLong(pos + 8);
        pos += 16;
        if (!hasOptical) {
            return new SectionSidecar(
                    solid, fluid, topOcc, topFull, EMPTY_LONGS, EMPTY_INTS, compact2B);
        }
        long[] optMask = new long[8];
        for (int cy = 0; cy < 8; cy++) {
            optMask[cy] = buf.getLong(pos);
            pos += 8;
        }
        int stride = compact2B ? 2 : 4;
        boolean hasGrid16 = (flags & FLAG_EXACT_GRID16) != 0;
        int grid16Bytes = hasGrid16 ? (512 + (hasFluid ? 512 : 0)) : 0;
        int wordCount = (exactLen - grid16Bytes - pos) / stride;
        int[] words = new int[wordCount];
        for (int i = 0; i < wordCount; i++) {
            words[i] = compact2B ? expandCompact2B(buf.getShort(pos)) : buf.getInt(pos);
            pos += stride;
        }
        return new SectionSidecar(solid, fluid, topOcc, topFull, optMask, words, compact2B);
    }

    /** Returns {@code true} iff the kill-switch should degrade {@code 4 B -> 2 B} for a page. */
    public static boolean shouldDegradeToCompact2B(
            long baseLod1Bytes, long sidecarBytes, long rollupAndEncodeNanos) {
        if (rollupAndEncodeNanos > MAX_PAGE_ROLLUP_NANOS) {
            return true;
        }
        return baseLod1Bytes > 0L
                && (sidecarBytes * 100L) > (baseLod1Bytes * MAX_SIDECAR_OVERHEAD_PCT);
    }

    /**
     * Re-encodes an existing {@code 4 B} sidecar payload into {@code 2 B} compact kill-switch bytes
     * without intermediate objects.
     */
    public static byte[] rewriteAsCompact2B(byte[] encoded) {
        if (encoded == null || encoded.length == 0) {
            return EMPTY_BYTES;
        }
        int flags = encoded[0] & 0xFF;
        if ((flags & FLAG_COMPACT_2B) != 0) {
            return encoded;
        }
        boolean hasFluid = (flags & FLAG_HAS_FLUID_MASK) != 0;
        boolean hasOptical = (flags & FLAG_HAS_OPTICAL_WORDS) != 0;
        int prefixLen = 1 + 64 + (hasFluid ? 64 : 0) + 16 + (hasOptical ? 64 : 0);
        if (encoded.length < prefixLen) {
            throw new IllegalArgumentException("Truncated volumetric sidecar payload");
        }
        if (!hasOptical) {
            byte[] out = Arrays.copyOf(encoded, prefixLen);
            out[0] = (byte) (flags | FLAG_COMPACT_2B);
            return out;
        }
        int wordCount = (encoded.length - prefixLen) >>> 2;
        byte[] out = new byte[prefixLen + wordCount * 2];
        System.arraycopy(encoded, 0, out, 0, prefixLen);
        out[0] = (byte) (flags | FLAG_COMPACT_2B);
        int srcPos = prefixLen;
        int dstPos = prefixLen;
        for (int i = 0; i < wordCount; i++) {
            int word4B =
                    (encoded[srcPos] & 0xFF)
                            | ((encoded[srcPos + 1] & 0xFF) << 8)
                            | ((encoded[srcPos + 2] & 0xFF) << 16)
                            | ((encoded[srcPos + 3] & 0xFF) << 24);
            short compact = encodeCompact2B(word4B);
            out[dstPos] = (byte) compact;
            out[dstPos + 1] = (byte) (compact >>> 8);
            srcPos += 4;
            dstPos += 2;
        }
        return out;
    }

    /**
     * Zero-allocation decode of {@code encoded} sidecar into caller-owned {@code long[8]} and
     * {@code int[512]} scratch arrays.
     */
    public static boolean decodeInto(
            byte[] encoded,
            long[] outSolid8,
            long[] outFluid8,
            long[] outOptMask8,
            int[] outOptWords512) {
        if (encoded == null || encoded.length < 1 + 64 + 16) {
            return false;
        }
        int flags = encoded[0] & 0xFF;
        boolean hasFluid = (flags & FLAG_HAS_FLUID_MASK) != 0;
        boolean compact2B = (flags & FLAG_COMPACT_2B) != 0;
        boolean hasOptical = (flags & FLAG_HAS_OPTICAL_WORDS) != 0;
        int pos = 1;
        int needed = pos + 64 + (hasFluid ? 64 : 0) + 16;
        if (encoded.length < needed) {
            return false;
        }
        for (int cy = 0; cy < 8; cy++) {
            outSolid8[cy] = getLongLE(encoded, pos);
            pos += 8;
        }
        if (hasFluid) {
            for (int cy = 0; cy < 8; cy++) {
                outFluid8[cy] = getLongLE(encoded, pos);
                pos += 8;
            }
        } else {
            Arrays.fill(outFluid8, 0L);
        }
        pos += 16; // topOccupied64 + topFull64
        if (!hasOptical) {
            Arrays.fill(outOptMask8, 0L);
            return true;
        }
        if (encoded.length < pos + 64) {
            return false;
        }
        int wordCount = 0;
        for (int cy = 0; cy < 8; cy++) {
            long m = getLongLE(encoded, pos);
            outOptMask8[cy] = m;
            wordCount += Long.bitCount(m);
            pos += 8;
        }
        int stride = compact2B ? 2 : 4;
        if (encoded.length < pos + wordCount * stride) {
            return false;
        }
        int limit = Math.min(wordCount, outOptWords512.length);
        for (int i = 0; i < limit; i++) {
            if (compact2B) {
                short w2 = (short) ((encoded[pos] & 0xFF) | ((encoded[pos + 1] & 0xFF) << 8));
                outOptWords512[i] = expandCompact2B(w2);
            } else {
                outOptWords512[i] =
                        (encoded[pos] & 0xFF)
                                | ((encoded[pos + 1] & 0xFF) << 8)
                                | ((encoded[pos + 2] & 0xFF) << 16)
                                | ((encoded[pos + 3] & 0xFF) << 24);
            }
            pos += stride;
        }
        return true;
    }

    /**
     * Zero-allocation decode of the in-RAM exact {@code 16×16×16} solid/fluid bitmasks appended to
     * {@code LOD 2/3} sidecars.
     */
    public static boolean decodeExactGrid16Masks(
            byte[] encoded, long[] outSolid64, long[] outFluid64) {
        if (encoded == null || encoded.length < 1 + 64 + 16 + 512) {
            return false;
        }
        int flags = encoded[0] & 0xFF;
        if ((flags & FLAG_EXACT_GRID16) == 0) {
            return false;
        }
        boolean hasFluid = (flags & FLAG_HAS_FLUID_MASK) != 0;
        boolean compact2B = (flags & FLAG_COMPACT_2B) != 0;
        boolean hasOptical = (flags & FLAG_HAS_OPTICAL_WORDS) != 0;
        int pos = 1 + 64 + (hasFluid ? 64 : 0) + 16;
        if (hasOptical) {
            if (encoded.length < pos + 64) {
                return false;
            }
            int wordCount = 0;
            for (int cy = 0; cy < 8; cy++) {
                wordCount += Long.bitCount(getLongLE(encoded, pos + cy * 8));
            }
            pos += 64 + wordCount * (compact2B ? 2 : 4);
        }
        int needed = pos + 512 + (hasFluid ? 512 : 0);
        if (encoded.length < needed) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            outSolid64[i] = getLongLE(encoded, pos);
            pos += 8;
        }
        if (hasFluid) {
            for (int i = 0; i < 64; i++) {
                outFluid64[i] = getLongLE(encoded, pos);
                pos += 8;
            }
        } else {
            Arrays.fill(outFluid64, 0L);
        }
        return true;
    }

    /**
     * Downsamples a {@code 16×16×16} rolled-up grid into an {@code 8×8×8} optical summary + exact
     * {@code 16³} in-RAM masks for {@code LOD 2->3->4}.
     */
    public static byte[] extractFromParentGridSummary(MacroCellAggregator.MacroCellGridSoa grid) {
        if (grid == null || grid.cellsPerAxis != 16) {
            return EMPTY_BYTES;
        }
        long[] solidMask = new long[8];
        long[] fluidMask = null;
        long[] optMask = null;
        long[] solid4096 = new long[64];
        long[] fluid4096 = null;
        int[] tempWords = SCRATCH_TEMP_WORDS.get();
        int optCount = 0;
        long topOcc64 = 0L;
        long topFull64 = 0L;
        for (int py = 0; py < 8; py++) {
            for (int pz = 0; pz < 8; pz++) {
                for (int px = 0; px < 8; px++) {
                    boolean anySolid = false;
                    boolean anyFluid = false;
                    float maxAx = 0f, maxAy = 0f, maxAz = 0f;
                    float fillSum = 0f;
                    int maxEmit = 0, maxHalo = 0, bestRole = ROLE_SOLID, count = 0;
                    for (int dy = 0; dy < 2; dy++) {
                        int gy = (py << 1) | dy;
                        for (int dz = 0; dz < 2; dz++) {
                            int gz = (pz << 1) | dz;
                            int wIdx = (gy << 2) | (gz >>> 2);
                            int zShift = (gz & 3) << 4;
                            for (int dx = 0; dx < 2; dx++) {
                                int gx = (px << 1) | dx;
                                int ci = grid.index(gx, gy, gz);
                                int e = grid.emittedLight(ci);
                                if (e > maxEmit) maxEmit = e;
                                int h = grid.haloBlkLight(ci);
                                if (h > maxHalo) maxHalo = h;
                                boolean cellSolid = grid.isSolid(ci);
                                boolean cellFluid = grid.isFluid(ci);
                                if (!cellSolid && !cellFluid) {
                                    continue;
                                }
                                long bit16 = 1L << (zShift | gx);
                                if (cellSolid) {
                                    solid4096[wIdx] |= bit16;
                                }
                                if (cellFluid) {
                                    if (fluid4096 == null) fluid4096 = new long[64];
                                    fluid4096[wIdx] |= bit16;
                                }
                                count++;
                                anySolid |= cellSolid;
                                anyFluid |= cellFluid;
                                maxAx = Math.max(maxAx, grid.alphaX[ci]);
                                maxAy = Math.max(maxAy, grid.alphaY[ci]);
                                maxAz = Math.max(maxAz, grid.alphaZ[ci]);
                                fillSum += grid.volumeFill[ci];
                                int r = roleFromFlags(grid.flags[ci], e);
                                if (rolePriority(r) > rolePriority(bestRole)) bestRole = r;
                            }
                        }
                    }
                    if (!anySolid && !anyFluid && maxEmit < 4) {
                        continue;
                    }
                    int bitPos = (pz << 3) | px;
                    long bit = 1L << bitPos;
                    if (anySolid) solidMask[py] |= bit;
                    if (anyFluid) {
                        if (fluidMask == null) fluidMask = new long[8];
                        fluidMask[py] |= bit;
                    }
                    topOcc64 |= bit;
                    int fill4 = quantizeUnit4(count > 0 ? (fillSum / count) : 0f);
                    int word =
                            packCellOpticalWord4B(
                                    quantizeUnit4(maxAx),
                                    quantizeUnit4(maxAy),
                                    quantizeUnit4(maxAz),
                                    fill4,
                                    maxEmit,
                                    Math.max(maxEmit, maxHalo),
                                    bestRole);
                    if (word != DEFAULT_FULL_SOLID_WORD || count < 8) {
                        if (optMask == null) optMask = new long[8];
                        optMask[py] |= bit;
                        tempWords[optCount++] = word;
                    }
                }
            }
        }
        if (topOcc64 == 0L) {
            return EMPTY_BYTES;
        }
        byte[] base =
                encode(
                        new SectionSidecar(
                                solidMask,
                                fluidMask != null ? fluidMask : EMPTY_LONGS,
                                topOcc64,
                                topFull64,
                                optMask != null ? optMask : EMPTY_LONGS,
                                optCount > 0 ? Arrays.copyOf(tempWords, optCount) : EMPTY_INTS,
                                false));
        boolean hasFluid = fluidMask != null;
        int extraBytes = 512 + (hasFluid ? 512 : 0);
        byte[] out = new byte[base.length + extraBytes];
        System.arraycopy(base, 0, out, 0, base.length);
        out[0] = (byte) ((out[0] & 0xFF) | FLAG_EXACT_GRID16);
        ByteBuffer tail =
                ByteBuffer.wrap(out, base.length, extraBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 64; i++) {
            tail.putLong(solid4096[i]);
        }
        if (hasFluid) {
            for (int i = 0; i < 64; i++) {
                tail.putLong(fluid4096 != null ? fluid4096[i] : 0L);
            }
        }
        return out;
    }

    private static int roleFromFlags(short f, int emit) {
        if (emit >= MacroVoxelDownsampler.NIGHT_VILLAGE_EMISSION_THRESHOLD) return ROLE_EMISSIVE;
        if ((f & MacroCellAggregator.FLAG_FLUID) != 0) return ROLE_FLUID;
        if ((f & MacroCellAggregator.FLAG_GLASS) != 0) return ROLE_GLASS;
        if ((f & MacroCellAggregator.FLAG_CANOPY) != 0) return ROLE_CANOPY;
        if ((f & MacroCellAggregator.FLAG_STRUCTURE) != 0) return ROLE_STRUCTURE;
        if ((f & MacroCellAggregator.FLAG_VERTICAL_LOG) != 0) return ROLE_VERTICAL_LOG;
        if ((f & MacroCellAggregator.FLAG_FLORA_SPLATTED) != 0) return ROLE_FLORA;
        return ROLE_SOLID;
    }

    static int rolePriority(int role) {
        return switch (role) {
            case ROLE_EMISSIVE -> 7;
            case ROLE_FLORA -> 6;
            case ROLE_STRUCTURE -> 5;
            case ROLE_CANOPY -> 4;
            case ROLE_GLASS -> 3;
            case ROLE_FLUID -> 2;
            case ROLE_VERTICAL_LOG -> 1;
            default -> 0;
        };
    }

    private static long getLongLE(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24)
                | ((b[off + 4] & 0xFFL) << 32)
                | ((b[off + 5] & 0xFFL) << 40)
                | ((b[off + 6] & 0xFFL) << 48)
                | ((b[off + 7] & 0xFFL) << 56);
    }

    /** Equality helper preserving bit-exactness across RAM deduplication. */
    public static boolean contentEquals(byte[] a, byte[] b) {
        if (a == b) {
            return true;
        }
        int la = a != null ? a.length : 0;
        int lb = b != null ? b.length : 0;
        if (la != lb) {
            return false;
        }
        return la == 0 || Arrays.equals(a, b);
    }
}
