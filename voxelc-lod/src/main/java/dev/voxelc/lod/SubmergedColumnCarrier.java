package dev.voxelc.lod;

import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;

/**
 * {@code 2.5 KB} ({@code 2,560 B}) {@code 256}-column bottom-up chunk-column carrier propagating
 * deep-ocean {@code seabedY/Rgb} and submerged {@code kelpTopY/Rgb} (kelp, seagrass, coral, sea
 * pickles) across stacked {@code 16 m} sections directly into Stream-0 water ({@code +0} Stream-1
 * quads, {@code +0} VGPR — Track {@code U3} {@code FR-2}).
 */
public final class SubmergedColumnCarrier {

    /** Number of XZ columns in one {@code 16×16} chunk ({@code 256}). */
    public static final int COLUMN_COUNT = 256;

    /** Exact primitive payload footprint ({@code 512 + 1024 + 512 + 512 = 2,560 B = 2.5 KB}). */
    public static final int BYTE_FOOTPRINT =
            COLUMN_COUNT * Short.BYTES
                    + COLUMN_COUNT * Integer.BYTES
                    + COLUMN_COUNT * Short.BYTES
                    + COLUMN_COUNT * Short.BYTES;

    /** Sentinel Y indicating no seabed or submerged flora recorded yet in this column. */
    public static final short UNKNOWN_Y = Short.MIN_VALUE;

    /**
     * Maximum water depth below surface over which submerged kelp/seagrass/coral modulates seabed
     * optics.
     */
    public static final int MAX_OPTICAL_FLORA_DEPTH = 24;

    private static final int DEEP_SEABED_FALLBACK_ARGB = 0xFF4A5044;

    private final short[] seabedY = new short[COLUMN_COUNT];
    private final int[] seabedRgb = new int[COLUMN_COUNT];
    private final short[] kelpTopY = new short[COLUMN_COUNT];
    private final short[] kelpRgb565 = new short[COLUMN_COUNT];

    public SubmergedColumnCarrier() {
        reset();
    }

    /**
     * Resets all 256 columns with zero heap allocation before scanning a chunk column bottom-up.
     */
    public void reset() {
        Arrays.fill(seabedY, UNKNOWN_Y);
        Arrays.fill(seabedRgb, DEEP_SEABED_FALLBACK_ARGB);
        Arrays.fill(kelpTopY, UNKNOWN_Y);
        Arrays.fill(kelpRgb565, (short) 0);
    }

    /** Copies all 256 columns from {@code source} into this carrier without allocation. */
    public void copyFrom(SubmergedColumnCarrier source) {
        if (source == null || source == this) {
            return;
        }
        System.arraycopy(source.seabedY, 0, this.seabedY, 0, COLUMN_COUNT);
        System.arraycopy(source.seabedRgb, 0, this.seabedRgb, 0, COLUMN_COUNT);
        System.arraycopy(source.kelpTopY, 0, this.kelpTopY, 0, COLUMN_COUNT);
        System.arraycopy(source.kelpRgb565, 0, this.kelpRgb565, 0, COLUMN_COUNT);
    }

    /** Loads all 256 column arrays from raw primitive buffers with zero heap allocation. */
    public void loadFromArrays(
            short[] srcSeabedY, int[] srcSeabedRgb, short[] srcKelpTopY, short[] srcKelpRgb565) {
        System.arraycopy(srcSeabedY, 0, this.seabedY, 0, COLUMN_COUNT);
        System.arraycopy(srcSeabedRgb, 0, this.seabedRgb, 0, COLUMN_COUNT);
        System.arraycopy(srcKelpTopY, 0, this.kelpTopY, 0, COLUMN_COUNT);
        System.arraycopy(srcKelpRgb565, 0, this.kelpRgb565, 0, COLUMN_COUNT);
    }

    /** Copies all 256 column arrays out to raw primitive buffers with zero heap allocation. */
    public void copyToArrays(
            short[] dstSeabedY, int[] dstSeabedRgb, short[] dstKelpTopY, short[] dstKelpRgb565) {
        System.arraycopy(this.seabedY, 0, dstSeabedY, 0, COLUMN_COUNT);
        System.arraycopy(this.seabedRgb, 0, dstSeabedRgb, 0, COLUMN_COUNT);
        System.arraycopy(this.kelpTopY, 0, dstKelpTopY, 0, COLUMN_COUNT);
        System.arraycopy(this.kelpRgb565, 0, dstKelpRgb565, 0, COLUMN_COUNT);
    }

    /** Returns an independent {@code 2.5 KB} snapshot of all 256 columns. */
    public SubmergedColumnCarrier copy() {
        SubmergedColumnCarrier cloned = new SubmergedColumnCarrier();
        cloned.copyFrom(this);
        return cloned;
    }

    /** Returns the primitive array footprint in bytes ({@code 2,560 B = 2.5 KB}). */
    public int byteFootprint() {
        return BYTE_FOOTPRINT;
    }

    /** Column index in {@code [0..255]} for section-local {@code lx, lz ∈ [0..15]}. */
    public static int columnIndex(int lx, int lz) {
        return ((lz & 15) << 4) | (lx & 15);
    }

    /**
     * Scans one {@code 16×16×16} section bottom-up ({@code ly = 0..15}) at world section Y {@code
     * sectionY}, updating {@code seabedY/Rgb} and {@code kelpTopY/Rgb565} across stacked ocean
     * sections.
     */
    public void scanSectionBottomUp(
            VoxelSectionView snapshot, int sectionY, BlockStateDescriptorTable descriptors) {
        if (snapshot == null || descriptors == null) {
            return;
        }
        int baseWorldY = sectionY << 4;
        for (int ly = 0; ly < 16; ly++) {
            int worldY = Math.clamp(baseWorldY + ly, Short.MIN_VALUE + 1, Short.MAX_VALUE);
            for (int lz = 0; lz < 16; lz++) {
                int rowBase = lz << 4;
                for (int lx = 0; lx < 16; lx++) {
                    int sid = snapshot.blockStateId(lx, ly, lz);
                    if (sid <= 0) {
                        continue;
                    }
                    long flags = descriptors.flags(sid);
                    int col = rowBase | lx;
                    if (BlockStateFlagBit.SUBMERGED_FLORA.isSet(flags)) {
                        kelpTopY[col] = (short) worldY;
                        kelpRgb565[col] = packRgb565(descriptors.proxyArgb(sid));
                    } else if (!BlockStateFlagBit.FLUID.isSet(flags)
                            && !BlockStateFlagBit.TRANSLUCENT.isSet(flags)
                            && (BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags)
                                    || descriptors.opaqueRatio(sid) >= 0.45f)) {
                        seabedY[col] = (short) worldY;
                        seabedRgb[col] = descriptors.proxyArgb(sid);
                        kelpTopY[col] = UNKNOWN_Y;
                    }
                }
            }
        }
    }

    /** Returns recorded seabed world Y for column {@code (lx, lz)}, or {@link #UNKNOWN_Y}. */
    public int seabedY(int lx, int lz) {
        return seabedY[columnIndex(lx, lz)];
    }

    /** Returns recorded seabed ARGB8 color for column {@code (lx, lz)}. */
    public int seabedRgb(int lx, int lz) {
        return seabedRgb[columnIndex(lx, lz)];
    }

    /**
     * Returns recorded submerged flora top world Y for column {@code (lx, lz)}, or {@link
     * #UNKNOWN_Y}.
     */
    public int kelpTopY(int lx, int lz) {
        return kelpTopY[columnIndex(lx, lz)];
    }

    /** Returns unpacked submerged flora ARGB8 color for column {@code (lx, lz)}. */
    public int kelpRgb(int lx, int lz) {
        return unpackRgb565(kelpRgb565[columnIndex(lx, lz)]);
    }

    /**
     * Resolves packed {@code (effectiveDepth << 32) | (opticalSeabedRgb & 0xFFFFFFFFL)} across a
     * {@code cellDim × cellDim} macro water footprint so single submerged kelp/seagrass/coral
     * stalks anywhere inside the cell are preserved without center-column aliasing.
     */
    public long resolveWaterCell(int baseX, int baseZ, int cellDim, int waterSurfaceWorldY) {
        int dim = Math.max(1, cellDim);
        int minDepth = Integer.MAX_VALUE;
        int minKelpDepth = Integer.MAX_VALUE;
        int bedR = 0, bedG = 0, bedB = 0, bedCount = 0;
        int kelpR = 0, kelpG = 0, kelpB = 0, kelpCount = 0;
        for (int dz = 0; dz < dim; dz++) {
            int lz = Math.clamp(baseZ + dz, 0, 15);
            for (int dx = 0; dx < dim; dx++) {
                int lx = Math.clamp(baseX + dx, 0, 15);
                int col = columnIndex(lx, lz);
                int floorY = seabedY[col];
                int d = floorY != UNKNOWN_Y ? Math.max(1, waterSurfaceWorldY - floorY) : 12;
                if (d < minDepth) {
                    minDepth = d;
                }
                int bRgb = floorY != UNKNOWN_Y ? seabedRgb[col] : DEEP_SEABED_FALLBACK_ARGB;
                bedR += (bRgb >>> 16) & 0xFF;
                bedG += (bRgb >>> 8) & 0xFF;
                bedB += bRgb & 0xFF;
                bedCount++;

                int kTop = kelpTopY[col];
                if (kTop != UNKNOWN_Y && kTop <= waterSurfaceWorldY) {
                    int kd = Math.max(1, waterSurfaceWorldY - kTop);
                    if (kd <= MAX_OPTICAL_FLORA_DEPTH) {
                        if (kd < minKelpDepth) {
                            minKelpDepth = kd;
                        }
                        int kRgb = unpackRgb565(kelpRgb565[col]);
                        kelpR += (kRgb >>> 16) & 0xFF;
                        kelpG += (kRgb >>> 8) & 0xFF;
                        kelpB += kRgb & 0xFF;
                        kelpCount++;
                    }
                }
            }
        }
        int effDepth = minDepth == Integer.MAX_VALUE ? 12 : minDepth;
        int bedRgb =
                bedCount > 0
                        ? MacroCellAggregator.packRgb(
                                bedR / bedCount, bedG / bedCount, bedB / bedCount)
                        : DEEP_SEABED_FALLBACK_ARGB;
        if (kelpCount > 0) {
            int avgKelp =
                    MacroCellAggregator.packRgb(
                            kelpR / kelpCount, kelpG / kelpCount, kelpB / kelpCount);
            float atten = 1.0f - (float) minKelpDepth / (float) (MAX_OPTICAL_FLORA_DEPTH + 4);
            float cov =
                    Math.min(1.0f, (float) kelpCount / Math.max(1.0f, (float) (dim * dim) * 0.25f));
            float blend = Math.clamp(0.45f + 0.40f * atten * (0.5f + 0.5f * cov), 0.45f, 0.85f);
            bedRgb = MacroVoxelDownsampler.lerpArgb(bedRgb, avgKelp, blend);
            effDepth = Math.max(1, Math.min(effDepth, minKelpDepth + 1));
        }
        return (((long) effDepth) << 32) | (bedRgb & 0xFFFFFFFFL);
    }

    /**
     * Resolves packed {@code (effectiveDepth << 32) | (opticalSeabedRgb & 0xFFFFFFFFL)} for a water
     * surface at {@code (lx, waterSurfaceWorldY, lz)} using cross-section carried seabed and kelp
     * state.
     */
    public long resolveWaterColumn(int lx, int waterSurfaceWorldY, int lz) {
        int col = columnIndex(lx, lz);
        int floorY = seabedY[col];
        int bedRgb = floorY != UNKNOWN_Y ? seabedRgb[col] : DEEP_SEABED_FALLBACK_ARGB;
        int effDepth = floorY != UNKNOWN_Y ? Math.max(1, waterSurfaceWorldY - floorY) : 12;

        int kTop = kelpTopY[col];
        if (kTop != UNKNOWN_Y && kTop <= waterSurfaceWorldY) {
            int kelpDepth = Math.max(1, waterSurfaceWorldY - kTop);
            if (kelpDepth <= MAX_OPTICAL_FLORA_DEPTH) {
                int kRgb = unpackRgb565(kelpRgb565[col]);
                float atten = 1.0f - (float) kelpDepth / (float) (MAX_OPTICAL_FLORA_DEPTH + 4);
                float blend = Math.clamp(0.45f + 0.40f * atten, 0.45f, 0.85f);
                bedRgb = MacroVoxelDownsampler.lerpArgb(bedRgb, kRgb, blend);
                effDepth = Math.max(1, Math.min(effDepth, kelpDepth + 1));
            }
        }
        return (((long) effDepth) << 32) | (bedRgb & 0xFFFFFFFFL);
    }

    /** Packs 24-bit RGB into RGB565. */
    public static short packRgb565(int argb) {
        int r5 = (argb >>> 19) & 0x1F;
        int g6 = (argb >>> 10) & 0x3F;
        int b5 = (argb >>> 3) & 0x1F;
        return (short) ((r5 << 11) | (g6 << 5) | b5);
    }

    /** Unpacks RGB565 back into opaque {@code 0xFFRRGGBB} ARGB8. */
    public static int unpackRgb565(short rgb565) {
        int v = rgb565 & 0xFFFF;
        int r = ((v >>> 11) & 0x1F) * 255 / 31;
        int g = ((v >>> 5) & 0x3F) * 255 / 63;
        int b = (v & 0x1F) * 255 / 31;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}
