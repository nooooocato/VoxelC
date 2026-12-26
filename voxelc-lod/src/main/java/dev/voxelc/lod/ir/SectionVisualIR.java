package dev.voxelc.lod.ir;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import java.util.Arrays;
import java.util.Objects;

/**
 * Canonical pure-JDK intermediate representation for one {@code 16×16×16} section plus its 6-way
 * cardinal halo, packed sky/block light, resolved biome tints, and bottom-up {@code
 * ColumnOpticalState} (Track {@code L-2} {@code FR-1}).
 *
 * <p>Shared identically by live streaming ({@code CowSectionSnapshot}) and offline Anvil baking
 * ({@code McaPureJdkDecoder}) into {@code CanonicalColumnSectionCarrier} with zero MC, Fabric,
 * Vulkan, or LZ4 dependencies.
 */
public final class SectionVisualIR implements VoxelSectionView {

    /** Number of XZ columns in a {@code 16×16} chunk section ({@code 256}). */
    public static final int COLUMN_COUNT = 256;

    /**
     * Per-macro-cell water biome tint sub-grid dimension ({@code 8×8 = 64} cells at {@code 2 m}
     * spacing).
     */
    public static final int WATER_TINT_GRID_DIM = 8;

    /** Total cells in {@link #waterTintGrid8x8Array()} ({@code 64}). */
    public static final int WATER_TINT_GRID_CELLS = WATER_TINT_GRID_DIM * WATER_TINT_GRID_DIM;

    private static final short UNKNOWN_Y = Short.MIN_VALUE;
    private static final int DEEP_SEABED_FALLBACK_ARGB = 0xFF4A5044;

    private final int[] haloBlockStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
    private final byte[] haloPackedLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
    private final int[] neighborOctantMasks = {-1, -1, -1, -1, -1, -1};
    private final int[] waterTintGrid8x8 = new int[WATER_TINT_GRID_CELLS];

    private final short[] seabedY = new short[COLUMN_COUNT];
    private final int[] seabedRgb = new int[COLUMN_COUNT];
    private final short[] kelpTopY = new short[COLUMN_COUNT];
    private final short[] kelpRgb565 = new short[COLUMN_COUNT];

    private long sectionKey;
    private int sectionX;
    private int sectionY;
    private int sectionZ;
    private boolean centerOnlyAir = true;
    private int residentCardinalMask = 0x3F;
    private boolean authoritativeSkyLight;
    private int maxSkyLightWithTopHalo;
    private int octantFullOpaque8Hint = -1;
    private int grassTintArgb = 0xFF91BD59;
    private int foliageTintArgb = 0xFF77AB2F;
    private int waterTintArgb = 0xFF3F76E4;
    private boolean hasPerCellWaterTintGrid;
    private boolean hasColumnOpticalState;
    private int lastOpticalSectionY = Integer.MIN_VALUE;

    public SectionVisualIR() {
        resetColumnOpticalState();
    }

    /** Resets scalar metadata and clears halo arrays with zero heap allocation for reuse. */
    public void reset(long sectionKey, int grassTintArgb, int foliageTintArgb, int waterTintArgb) {
        this.sectionKey = sectionKey;
        this.sectionX = PackedNodeKey.nx(sectionKey);
        this.sectionY = PackedNodeKey.ny(sectionKey);
        this.sectionZ = PackedNodeKey.nz(sectionKey);
        this.grassTintArgb = grassTintArgb;
        this.foliageTintArgb = foliageTintArgb;
        this.waterTintArgb = waterTintArgb;
        this.hasPerCellWaterTintGrid = false;
        this.centerOnlyAir = true;
        this.residentCardinalMask = 0x3F;
        this.authoritativeSkyLight = false;
        this.maxSkyLightWithTopHalo = 0;
        this.octantFullOpaque8Hint = -1;
        Arrays.fill(haloBlockStates, 0);
        Arrays.fill(haloPackedLight, (byte) 0);
        Arrays.fill(neighborOctantMasks, -1);
    }

    /** Resets bottom-up {@code 24 m} column optical state back to deep-ocean fallback. */
    public void resetColumnOpticalState() {
        Arrays.fill(seabedY, UNKNOWN_Y);
        Arrays.fill(seabedRgb, DEEP_SEABED_FALLBACK_ARGB);
        Arrays.fill(kelpTopY, UNKNOWN_Y);
        Arrays.fill(kelpRgb565, (short) 0);
        this.hasColumnOpticalState = false;
        this.lastOpticalSectionY = Integer.MIN_VALUE;
    }

    /**
     * Populates this IR from any {@link VoxelSectionView} (core + 6 cardinal borders + light +
     * octants).
     */
    public void copyFromVoxelSectionView(
            long sectionKey,
            VoxelSectionView view,
            int grassTintArgb,
            int foliageTintArgb,
            int waterTintArgb) {
        Objects.requireNonNull(view, "view");
        reset(sectionKey, grassTintArgb, foliageTintArgb, waterTintArgb);
        view.copyCoreAndCardinalBlockStateIds(haloBlockStates);
        copyCoreAndCardinalPackedLight(view, haloPackedLight);
        this.residentCardinalMask = view.residentCardinalMask() & 0x3F;
        this.authoritativeSkyLight = view.hasAuthoritativeSkyLight();
        for (int d = 0; d < 6; d++) {
            this.neighborOctantMasks[d] = view.neighborOctantFullOpaque8(d);
        }
        recomputeDerivedFlags(view.maxSkyLightWithTopHalo());
    }

    /**
     * Recomputes {@code centerOnlyAir} and {@code maxSkyLightWithTopHalo} directly from populated
     * halos.
     */
    public void recomputeDerivedFlags() {
        recomputeDerivedFlags(-1);
    }

    private void recomputeDerivedFlags(int externalMaxSky) {
        boolean anyNonAir = false;
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int y = 0; y < 16 && !anyNonAir; y++) {
            int yOff = (y + 1) * dY;
            for (int z = 0; z < 16 && !anyNonAir; z++) {
                int row = yOff + (z + 1) * dZ + 1;
                for (int x = 0; x < 16; x++) {
                    if (haloBlockStates[row + x] > 0) {
                        anyNonAir = true;
                        break;
                    }
                }
            }
        }
        this.centerOnlyAir = !anyNonAir;
        if (externalMaxSky >= 0) {
            this.maxSkyLightWithTopHalo = externalMaxSky;
            return;
        }
        int maxSky = 0;
        if (authoritativeSkyLight) {
            for (int ly = 0; ly <= 16; ly++) {
                int yBase = (ly + 1) * dY;
                for (int lz = 0; lz < 16; lz++) {
                    int rowBase = yBase + (lz + 1) * dZ + 1;
                    for (int lx = 0; lx < 16; lx++) {
                        int sky = (haloPackedLight[rowBase + lx] >>> 4) & 0xF;
                        if (sky > maxSky) {
                            maxSky = sky;
                            if (maxSky == 15) {
                                this.maxSkyLightWithTopHalo = 15;
                                return;
                            }
                        }
                    }
                }
            }
        }
        this.maxSkyLightWithTopHalo = maxSky;
    }

    private static void copyCoreAndCardinalPackedLight(VoxelSectionView view, byte[] outHalo5832) {
        int dY = VoxelSectionSnapshot.HALO_SLICE;
        int dZ = VoxelSectionSnapshot.HALO_DIM;
        for (int y = 0; y < 16; y++) {
            int yBase = (y + 1) * dY;
            for (int z = 0; z < 16; z++) {
                int row = yBase + (z + 1) * dZ + 1;
                for (int x = 0; x < 16; x++) {
                    outHalo5832[row + x] = (byte) view.packedLight(x, y, z);
                }
            }
        }
        for (int a = 0; a < 16; a++) {
            int yBase = (a + 1) * dY;
            for (int b = 0; b < 16; b++) {
                int row = yBase + (b + 1) * dZ;
                outHalo5832[row] = (byte) view.packedLight(-1, a, b);
                outHalo5832[row + 17] = (byte) view.packedLight(16, a, b);
                outHalo5832[yBase + (b + 1)] = (byte) view.packedLight(b, a, -1);
                outHalo5832[yBase + 17 * dZ + (b + 1)] = (byte) view.packedLight(b, a, 16);
                int zRow = (a + 1) * dZ + (b + 1);
                outHalo5832[zRow] = (byte) view.packedLight(b, -1, a);
                outHalo5832[17 * dY + zRow] = (byte) view.packedLight(b, 16, a);
            }
        }
    }

    /** Copies bottom-up column optical arrays into this IR without heap allocation. */
    public void setColumnOpticalState(
            short[] srcSeabedY,
            int[] srcSeabedRgb,
            short[] srcKelpTopY,
            short[] srcKelpRgb565,
            int lastScannedSectionY) {
        System.arraycopy(srcSeabedY, 0, this.seabedY, 0, COLUMN_COUNT);
        System.arraycopy(srcSeabedRgb, 0, this.seabedRgb, 0, COLUMN_COUNT);
        System.arraycopy(srcKelpTopY, 0, this.kelpTopY, 0, COLUMN_COUNT);
        System.arraycopy(srcKelpRgb565, 0, this.kelpRgb565, 0, COLUMN_COUNT);
        this.hasColumnOpticalState = true;
        this.lastOpticalSectionY = lastScannedSectionY;
    }

    /** Copies carried column optical arrays out into caller buffers with zero heap allocation. */
    public void copyColumnOpticalStateTo(
            short[] dstSeabedY, int[] dstSeabedRgb, short[] dstKelpTopY, short[] dstKelpRgb565) {
        System.arraycopy(this.seabedY, 0, dstSeabedY, 0, COLUMN_COUNT);
        System.arraycopy(this.seabedRgb, 0, dstSeabedRgb, 0, COLUMN_COUNT);
        System.arraycopy(this.kelpTopY, 0, dstKelpTopY, 0, COLUMN_COUNT);
        System.arraycopy(this.kelpRgb565, 0, dstKelpRgb565, 0, COLUMN_COUNT);
    }

    public int[] haloBlockStatesArray() {
        return haloBlockStates;
    }

    public byte[] haloPackedLightArray() {
        return haloPackedLight;
    }

    public long sectionKey() {
        return sectionKey;
    }

    public int sectionX() {
        return sectionX;
    }

    public int sectionY() {
        return sectionY;
    }

    public int sectionZ() {
        return sectionZ;
    }

    public boolean centerOnlyAir() {
        return centerOnlyAir;
    }

    public void setCenterOnlyAir(boolean centerOnlyAir) {
        this.centerOnlyAir = centerOnlyAir;
    }

    public void setResidentCardinalMask(int mask) {
        this.residentCardinalMask = mask & 0x3F;
    }

    public void setAuthoritativeSkyLight(boolean authoritativeSkyLight) {
        this.authoritativeSkyLight = authoritativeSkyLight;
    }

    public void setMaxSkyLightWithTopHalo(int maxSky) {
        this.maxSkyLightWithTopHalo = maxSky;
    }

    public int octantFullOpaque8Hint() {
        return octantFullOpaque8Hint;
    }

    public void setOctantFullOpaque8Hint(int hint) {
        this.octantFullOpaque8Hint = hint < 0 ? -1 : (hint & 0xFF);
    }

    public void setNeighborOctantMask(int dir, int mask) {
        if (dir >= 0 && dir < 6) {
            neighborOctantMasks[dir] = mask < 0 ? -1 : (mask & 0xFF);
        }
    }

    public int grassTintArgb() {
        return grassTintArgb;
    }

    public int foliageTintArgb() {
        return foliageTintArgb;
    }

    public int waterTintArgb() {
        return waterTintArgb;
    }

    public int[] waterTintGrid8x8Array() {
        return waterTintGrid8x8;
    }

    public boolean hasPerCellWaterTintGrid() {
        return hasPerCellWaterTintGrid;
    }

    public void setHasPerCellWaterTintGrid(boolean enabled) {
        this.hasPerCellWaterTintGrid = enabled;
    }

    public void setWaterTintGrid8x8(int[] grid64) {
        Objects.requireNonNull(grid64, "grid64");
        if (grid64.length < WATER_TINT_GRID_CELLS) {
            throw new IllegalArgumentException("Expected >= 64 water tints, got " + grid64.length);
        }
        System.arraycopy(grid64, 0, this.waterTintGrid8x8, 0, WATER_TINT_GRID_CELLS);
        this.hasPerCellWaterTintGrid = true;
    }

    /** Resolves blended per-macro-cell water tint ARGB at local section XZ {@code [0..15]}. */
    public int waterTintForLocalXz(int lx, int lz) {
        if (!hasPerCellWaterTintGrid) {
            return waterTintArgb;
        }
        int mx = Math.clamp(lx, 0, 15) >>> 1;
        int mz = Math.clamp(lz, 0, 15) >>> 1;
        return waterTintGrid8x8[(mz << 3) | mx];
    }

    public boolean hasColumnOpticalState() {
        return hasColumnOpticalState;
    }

    public int lastOpticalSectionY() {
        return lastOpticalSectionY;
    }

    @Override
    public int blockStateId(int lx, int ly, int lz) {
        if (lx < -1 || lx > 16 || ly < -1 || ly > 16 || lz < -1 || lz > 16) {
            return 0;
        }
        return haloBlockStates[VoxelSectionSnapshot.index(lx, ly, lz)];
    }

    @Override
    public void copyCoreAndCardinalBlockStateIds(int[] outHalo5832) {
        System.arraycopy(haloBlockStates, 0, outHalo5832, 0, VoxelSectionSnapshot.HALO_VOLUME);
    }

    @Override
    public int packedLight(int lx, int ly, int lz) {
        if (lx < -1 || lx > 16 || ly < -1 || ly > 16 || lz < -1 || lz > 16) {
            return 0;
        }
        return haloPackedLight[VoxelSectionSnapshot.index(lx, ly, lz)] & 0xFF;
    }

    @Override
    public int residentCardinalMask() {
        return residentCardinalMask;
    }

    @Override
    public boolean hasAuthoritativeSkyLight() {
        return authoritativeSkyLight;
    }

    @Override
    public int maxSkyLightWithTopHalo() {
        return maxSkyLightWithTopHalo;
    }

    @Override
    public int neighborOctantFullOpaque8(int dir) {
        return (dir >= 0 && dir < 6) ? neighborOctantMasks[dir] : -1;
    }
}
