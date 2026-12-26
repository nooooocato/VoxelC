package dev.voxelc.adapter.world;

import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.function.ToIntFunction;
import net.minecraft.core.Holder;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/**
 * Zero-allocation, C2-inlined atomic snapshot helper for Minecraft {@link PalettedContainer}
 * sections.
 *
 * <p>Eliminates both {@code PalettedContainer.copy()}'s {@code
 * CrudeIncrementalIntIdentityHashBiMap} GC storm and per-voxel {@code PalettedContainer.get(x, y,
 * z)} virtual call overhead on the Render Thread by atomically snapshotting the raw {@code long[]}
 * bit-storage via one {@code System.arraycopy} plus the tiny local {@code Palette} ({@code <= 256}
 * entries) into bounded pools and unpacking on background worker threads.
 */
final class PalettedSectionFastReader {

    private static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    private static final int SECTION_VOLUME = 4096;
    private static final int MAX_POOLED_BUFFERS = 512;
    private static final int POOLED_LONGS_CAP = 512; // covers bits <= 8 (4096 * 8 / 64 = 512 longs)
    private static final int POOLED_PALETTE_CAP =
            256; // covers LinearPalette & HashMapPalette (bits <= 8)

    private static final BoundedArrayPool<long[]> RAW_LONGS_512_POOL =
            new BoundedArrayPool<>(MAX_POOLED_BUFFERS);
    private static final BoundedArrayPool<BlockState[]> PALETTE_256_POOL =
            new BoundedArrayPool<>(MAX_POOLED_BUFFERS);

    private static final ThreadLocal<BlockState[]> BORDER_PALETTE_SCRATCH =
            ThreadLocal.withInitial(() -> new BlockState[POOLED_PALETTE_CAP]);
    private static final ThreadLocal<int[]> WORKER_PALETTE_IDS_SCRATCH =
            ThreadLocal.withInitial(() -> new int[POOLED_PALETTE_CAP]);

    private static final MethodHandle GET_DATA;
    private static final MethodHandle GET_STORAGE;
    private static final MethodHandle GET_PALETTE;
    private static final boolean AVAILABLE;

    static {
        MethodHandle dataMh = null;
        MethodHandle storageMh = null;
        MethodHandle paletteMh = null;
        boolean ok = false;
        try {
            MethodHandles.Lookup pcLookup =
                    MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup());
            Field dataField = null;
            for (Field f : PalettedContainer.class.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())
                        && "Data".equals(f.getType().getSimpleName())) {
                    dataField = f;
                    break;
                }
            }
            if (dataField != null) {
                Class<?> dataClass = dataField.getType();
                MethodHandles.Lookup dataLookup =
                        MethodHandles.privateLookupIn(dataClass, MethodHandles.lookup());
                Method storageMethod = null;
                Method paletteMethod = null;
                for (Method m : dataClass.getDeclaredMethods()) {
                    if (m.getParameterCount() != 0) {
                        continue;
                    }
                    if (BitStorage.class.isAssignableFrom(m.getReturnType())) {
                        storageMethod = m;
                    } else if (Palette.class.isAssignableFrom(m.getReturnType())) {
                        paletteMethod = m;
                    }
                }
                if (storageMethod != null && paletteMethod != null) {
                    dataMh =
                            pcLookup.unreflectGetter(dataField)
                                    .asType(
                                            MethodType.methodType(
                                                    Object.class, PalettedContainer.class));
                    storageMh =
                            dataLookup
                                    .unreflect(storageMethod)
                                    .asType(MethodType.methodType(BitStorage.class, Object.class));
                    paletteMh =
                            dataLookup
                                    .unreflect(paletteMethod)
                                    .asType(MethodType.methodType(Palette.class, Object.class));
                    ok = true;
                }
            }
        } catch (Throwable _) {
            ok = false;
        }
        GET_DATA = dataMh;
        GET_STORAGE = storageMh;
        GET_PALETTE = paletteMh;
        AVAILABLE = ok;
    }

    private PalettedSectionFastReader() {}

    static boolean isAvailable() {
        return AVAILABLE;
    }

    static int pooledRawLongsCount() {
        return RAW_LONGS_512_POOL.size();
    }

    static int pooledPaletteCount() {
        return PALETTE_256_POOL.size();
    }

    static void clearPoolsForTest() {
        RAW_LONGS_512_POOL.clear();
        PALETTE_256_POOL.clear();
    }

    private static long[] acquirePooledRawLongs512() {
        long[] buf = RAW_LONGS_512_POOL.poll();
        return buf != null ? buf : new long[POOLED_LONGS_CAP];
    }

    private static void returnPooledRawLongs512(long[] buf) {
        if (buf == null || buf.length != POOLED_LONGS_CAP || RAW_LONGS_512_POOL.isFull()) {
            return;
        }
        RAW_LONGS_512_POOL.offer(buf);
    }

    private static BlockState[] acquirePooledPalette256() {
        BlockState[] buf = PALETTE_256_POOL.poll();
        return buf != null ? buf : new BlockState[POOLED_PALETTE_CAP];
    }

    private static void returnPooledPalette256(BlockState[] buf, int usedLen) {
        if (buf == null || buf.length != POOLED_PALETTE_CAP || PALETTE_256_POOL.isFull()) {
            return;
        }
        Arrays.fill(buf, 0, Math.min(usedLen, buf.length), null);
        PALETTE_256_POOL.offer(buf);
    }

    /**
     * Immutable-after-publish raw bit-storage + palette snapshot released when {@link
     * CowSectionSnapshot} drops.
     */
    static final class RawCenterSnapshot {
        final int bits;
        final BlockState uniformState;
        long[] rawLongs;
        final boolean pooledRawLongs;
        final int valuesPerLong;
        final int mask;
        BlockState[] palette;
        final int paletteSize;
        final boolean pooledPalette;

        private RawCenterSnapshot(
                int bits,
                BlockState uniformState,
                long[] rawLongs,
                boolean pooledRawLongs,
                BlockState[] palette,
                int paletteSize,
                boolean pooledPalette) {
            this.bits = bits;
            this.uniformState = uniformState;
            this.rawLongs = rawLongs;
            this.pooledRawLongs = pooledRawLongs;
            this.valuesPerLong = bits > 0 ? (64 / bits) : 0;
            this.mask = bits > 0 ? ((1 << bits) - 1) : 0;
            this.palette = palette;
            this.paletteSize = paletteSize;
            this.pooledPalette = pooledPalette;
        }

        static RawCenterSnapshot ofUniform(BlockState state) {
            return new RawCenterSnapshot(
                    0, state != null ? state : AIR_STATE, null, false, null, 0, false);
        }

        boolean isUniform() {
            return bits == 0;
        }

        BlockState getAt(int lx, int ly, int lz) {
            if (bits == 0) {
                return uniformState;
            }
            long[] raw = this.rawLongs;
            if (raw == null) {
                return AIR_STATE;
            }
            int idx = (ly << 8) | (lz << 4) | lx;
            int palId;
            if (bits == 4) {
                palId = (int) ((raw[idx >>> 4] >>> ((idx & 15) << 2)) & 0xFL);
            } else {
                int longIdx = idx / valuesPerLong;
                int bitOff = (idx - longIdx * valuesPerLong) * bits;
                palId = (int) ((raw[longIdx] >>> bitOff) & mask);
            }
            BlockState[] pal = this.palette;
            if (pal != null) {
                BlockState st = palId < paletteSize ? pal[palId] : null;
                return st != null ? st : AIR_STATE;
            }
            BlockState global = Block.BLOCK_STATE_REGISTRY.byId(palId);
            return global != null ? global : AIR_STATE;
        }

        /**
         * Sequentially unpacks all 4,096 center voxels in {@code (y<<8)|(z<<4)|x} order with zero
         * division.
         */
        void unpackCenter4096(BlockState[] out4096) {
            if (bits == 0) {
                Arrays.fill(out4096, uniformState);
                return;
            }
            long[] raw = this.rawLongs;
            if (raw == null) {
                Arrays.fill(out4096, AIR_STATE);
                return;
            }
            BlockState[] pal = this.palette;
            if (pal != null) {
                int pSize = this.paletteSize;
                if (bits == 4) {
                    for (int li = 0, dst = 0; li < 256; li++) {
                        long word = raw[li];
                        for (int k = 0; k < 16; k++, dst++) {
                            int pid = (int) (word & 0xFL);
                            word >>>= 4;
                            BlockState st = pid < pSize ? pal[pid] : null;
                            out4096[dst] = st != null ? st : AIR_STATE;
                        }
                    }
                    return;
                }
                int idx = 0;
                int vpl = this.valuesPerLong;
                int m = this.mask;
                int b = this.bits;
                for (int li = 0; idx < SECTION_VOLUME; li++) {
                    long word = raw[li];
                    int n = Math.min(vpl, SECTION_VOLUME - idx);
                    for (int k = 0; k < n; k++) {
                        int pid = (int) (word & m);
                        word >>>= b;
                        BlockState st = pid < pSize ? pal[pid] : null;
                        out4096[idx++] = st != null ? st : AIR_STATE;
                    }
                }
                return;
            }
            int idx = 0;
            int vpl = this.valuesPerLong;
            int m = this.mask;
            int b = this.bits;
            for (int li = 0; idx < SECTION_VOLUME; li++) {
                long word = raw[li];
                int n = Math.min(vpl, SECTION_VOLUME - idx);
                for (int k = 0; k < n; k++) {
                    int regId = (int) (word & m);
                    word >>>= b;
                    BlockState st = Block.BLOCK_STATE_REGISTRY.byId(regId);
                    out4096[idx++] = st != null ? st : AIR_STATE;
                }
            }
        }

        void unpackIntoHalo5832(int[] outHalo5832, ToIntFunction<BlockState> stateIdResolver) {
            int dY = VoxelSectionSnapshot.HALO_SLICE;
            int dZ = VoxelSectionSnapshot.HALO_DIM;
            if (bits == 0) {
                int firstId = stateIdResolver.applyAsInt(uniformState);
                for (int y = 0; y < 16; y++) {
                    int dstY = (y + 1) * dY;
                    for (int z = 0; z < 16; z++) {
                        int row = dstY + (z + 1) * dZ + 1;
                        Arrays.fill(outHalo5832, row, row + 16, firstId);
                    }
                }
                return;
            }
            long[] raw = this.rawLongs;
            if (raw == null) {
                return;
            }
            BlockState[] pal = this.palette;
            if (pal != null) {
                int[] palIds = WORKER_PALETTE_IDS_SCRATCH.get();
                for (int i = 0; i < paletteSize; i++) {
                    palIds[i] = stateIdResolver.applyAsInt(pal[i]);
                }
                if (bits == 4) {
                    int li = 0;
                    for (int y = 0; y < 16; y++) {
                        int dstY = (y + 1) * dY;
                        for (int z = 0; z < 16; z++) {
                            int row = dstY + (z + 1) * dZ + 1;
                            long word = raw[li++];
                            for (int x = 0; x < 16; x++) {
                                int pid = (int) (word & 0xFL);
                                word >>>= 4;
                                outHalo5832[row + x] = pid < paletteSize ? palIds[pid] : 0;
                            }
                        }
                    }
                    return;
                }
                int idx = 0;
                int vpl = this.valuesPerLong;
                int m = this.mask;
                int b = this.bits;
                for (int li = 0; idx < SECTION_VOLUME; li++) {
                    long word = raw[li];
                    int n = Math.min(vpl, SECTION_VOLUME - idx);
                    for (int k = 0; k < n; k++) {
                        int pid = (int) (word & m);
                        word >>>= b;
                        int y = idx >>> 8;
                        int z = (idx >>> 4) & 15;
                        int x = idx & 15;
                        outHalo5832[(y + 1) * dY + (z + 1) * dZ + (x + 1)] =
                                pid < paletteSize ? palIds[pid] : 0;
                        idx++;
                    }
                }
                return;
            }
            // GlobalPalette: direct registry IDs.
            int idx = 0;
            int vpl = this.valuesPerLong;
            int m = this.mask;
            int b = this.bits;
            for (int li = 0; idx < SECTION_VOLUME; li++) {
                long word = raw[li];
                int n = Math.min(vpl, SECTION_VOLUME - idx);
                for (int k = 0; k < n; k++) {
                    int regId = (int) (word & m);
                    word >>>= b;
                    BlockState st = Block.BLOCK_STATE_REGISTRY.byId(regId);
                    int y = idx >>> 8;
                    int z = (idx >>> 4) & 15;
                    int x = idx & 15;
                    outHalo5832[(y + 1) * dY + (z + 1) * dZ + (x + 1)] =
                            stateIdResolver.applyAsInt(st);
                    idx++;
                }
            }
        }

        void release() {
            long[] raw = this.rawLongs;
            this.rawLongs = null;
            if (pooledRawLongs) {
                returnPooledRawLongs512(raw);
            }
            BlockState[] pal = this.palette;
            this.palette = null;
            if (pooledPalette) {
                returnPooledPalette256(pal, paletteSize);
            }
        }
    }

    /**
     * Atomically captures raw bit-storage + palette for a {@code 16^3} section, or {@code null} on
     * fallback.
     */
    @SuppressWarnings("unchecked")
    static RawCenterSnapshot tryCaptureCenter(PalettedContainer<BlockState> src) {
        if (!AVAILABLE || src == null) {
            return null;
        }
        try {
            Object data = GET_DATA.invokeExact(src);
            if (data == null) {
                return null;
            }
            BitStorage storage = (BitStorage) GET_STORAGE.invokeExact(data);
            Palette<BlockState> palette = (Palette<BlockState>) GET_PALETTE.invokeExact(data);
            if (storage == null || palette == null) {
                return null;
            }
            int bits = storage.getBits();
            if (bits == 0) {
                return RawCenterSnapshot.ofUniform(palette.valueFor(0));
            }
            if (!(storage instanceof SimpleBitStorage)
                    || storage.getSize() != SECTION_VOLUME
                    || bits > 30) {
                return null;
            }
            long[] raw = storage.getRaw();
            boolean pooledRaw = raw.length <= POOLED_LONGS_CAP;
            long[] rawCopy = pooledRaw ? acquirePooledRawLongs512() : new long[raw.length];
            System.arraycopy(raw, 0, rawCopy, 0, raw.length);

            if (palette instanceof GlobalPalette<?>) {
                return new RawCenterSnapshot(bits, null, rawCopy, pooledRaw, null, 0, false);
            }
            int palSize = palette.getSize();
            if (palSize <= 0) {
                if (pooledRaw) {
                    returnPooledRawLongs512(rawCopy);
                }
                return RawCenterSnapshot.ofUniform(AIR_STATE);
            }
            if (palSize == 1) {
                if (pooledRaw) {
                    returnPooledRawLongs512(rawCopy);
                }
                return RawCenterSnapshot.ofUniform(palette.valueFor(0));
            }
            boolean pooledPal = palSize <= POOLED_PALETTE_CAP;
            BlockState[] palCopy = pooledPal ? acquirePooledPalette256() : new BlockState[palSize];
            for (int i = 0; i < palSize; i++) {
                palCopy[i] = palette.valueFor(i);
            }
            return new RawCenterSnapshot(
                    bits, null, rawCopy, pooledRaw, palCopy, palSize, pooledPal);
        } catch (Throwable _) {
            return null;
        }
    }

    /**
     * Fast border slice copy avoiding volatile {@code data} reloads, edge/corner palette copies,
     * and per-voxel division.
     */
    static boolean tryCopyNeighborBorderStates(
            PalettedContainer<BlockState> src, int dx, int dy, int dz, BlockState[] dst) {
        return tryCopyNeighborBorderStates(src, dx, dy, dz, dst, null);
    }

    /**
     * Fast border slice copy avoiding volatile {@code data} reloads, edge/corner palette copies,
     * and ThreadLocal hits.
     */
    @SuppressWarnings("unchecked")
    static boolean tryCopyNeighborBorderStates(
            PalettedContainer<BlockState> src,
            int dx,
            int dy,
            int dz,
            BlockState[] dst,
            BlockState[] paletteScratch) {
        if (!AVAILABLE || src == null) {
            return false;
        }
        try {
            Object data = GET_DATA.invokeExact(src);
            if (data == null) {
                return false;
            }
            BitStorage storage = (BitStorage) GET_STORAGE.invokeExact(data);
            Palette<BlockState> palette = (Palette<BlockState>) GET_PALETTE.invokeExact(data);
            if (storage == null || palette == null) {
                return false;
            }
            int sum = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
            int bits = storage.getBits();
            if (bits == 0 || (!(palette instanceof GlobalPalette<?>) && palette.getSize() == 1)) {
                BlockState u = palette.valueFor(0);
                fillBorderUniform(u, dx, dy, dz, sum, dst);
                return true;
            }
            if (!(storage instanceof SimpleBitStorage sbs) || storage.getSize() != SECTION_VOLUME) {
                return false;
            }
            long[] raw = sbs.getRaw();
            int valuesPerLong = 64 / bits;
            long mask = (1L << bits) - 1L;
            if (sum >= 2) {
                // Edges (16 voxels) and corners (1 voxel): never copy up to 256 palette entries!
                copyEdgeOrCornerBorderRaw(
                        raw, bits, valuesPerLong, mask, palette, dx, dy, dz, sum, dst);
                return true;
            }
            BlockState[] palTable = null;
            int palSize = 0;
            if (!(palette instanceof GlobalPalette<?>)) {
                palSize = palette.getSize();
                if (palSize > POOLED_PALETTE_CAP) {
                    return false;
                }
                palTable =
                        (paletteScratch != null && paletteScratch.length >= POOLED_PALETTE_CAP)
                                ? paletteScratch
                                : BORDER_PALETTE_SCRATCH.get();
                for (int i = 0; i < palSize; i++) {
                    palTable[i] = palette.valueFor(i);
                }
            }
            copyFaceBorderRaw(raw, bits, valuesPerLong, mask, palTable, palSize, dx, dy, dz, dst);
            return true;
        } catch (Throwable _) {
            return false;
        }
    }

    private static BlockState resolveBorderId(BlockState[] palTable, int palSize, int id) {
        return palTable != null
                ? (id < palSize ? palTable[id] : AIR_STATE)
                : Block.BLOCK_STATE_REGISTRY.byId(id);
    }

    private static int readRawIndex(long[] raw, int bits, int valuesPerLong, long mask, int idx) {
        return switch (bits) {
            case 4 -> (int) ((raw[idx >>> 4] >>> ((idx & 15) << 2)) & 0xFL);
            case 2 -> (int) ((raw[idx >>> 5] >>> ((idx & 31) << 1)) & 3L);
            case 1 -> (int) ((raw[idx >>> 6] >>> (idx & 63)) & 1L);
            case 8 -> (int) ((raw[idx >>> 3] >>> ((idx & 7) << 3)) & 0xFFL);
            default -> {
                int longIdx = idx / valuesPerLong;
                int bitOff = (idx - longIdx * valuesPerLong) * bits;
                yield (int) ((raw[longIdx] >>> bitOff) & mask);
            }
        };
    }

    private static void copyFaceBorderRaw(
            long[] raw,
            int bits,
            int valuesPerLong,
            long mask,
            BlockState[] palTable,
            int palSize,
            int dx,
            int dy,
            int dz,
            BlockState[] dst) {
        if (bits == 4) {
            copyFaceBorderBits4(raw, palTable, palSize, dx, dy, dz, dst);
            return;
        }
        if (dx != 0) {
            int base = dx < 0 ? 0 : 256;
            int sx = dx < 0 ? 15 : 0;
            int longIdx = sx / valuesPerLong;
            int posInLong = sx - longIdx * valuesPerLong;
            for (int ly = 0; ly < 16; ly++) {
                int row = base + (ly << 4);
                for (int lz = 0; lz < 16; lz++) {
                    int id = (int) ((raw[longIdx] >>> (posInLong * bits)) & mask);
                    dst[row + lz] = resolveBorderId(palTable, palSize, id);
                    posInLong += 16;
                    while (posInLong >= valuesPerLong) {
                        posInLong -= valuesPerLong;
                        longIdx++;
                    }
                }
            }
        } else if (dy != 0) {
            int base = dy < 0 ? 512 : 768;
            int startIdx = (dy < 0 ? 15 : 0) << 8;
            int longIdx = startIdx / valuesPerLong;
            int posInLong = startIdx - longIdx * valuesPerLong;
            long word = raw[longIdx] >>> (posInLong * bits);
            for (int i = 0; i < 256; i++) {
                dst[base + i] = resolveBorderId(palTable, palSize, (int) (word & mask));
                word >>>= bits;
                if (++posInLong == valuesPerLong) {
                    posInLong = 0;
                    if (++longIdx < raw.length) {
                        word = raw[longIdx];
                    }
                }
            }
        } else {
            int base = dz < 0 ? 1024 : 1280;
            int zOff = (dz < 0 ? 15 : 0) << 4;
            for (int ly = 0; ly < 16; ly++) {
                int row = base + (ly << 4);
                int startIdx = (ly << 8) | zOff;
                int longIdx = startIdx / valuesPerLong;
                int posInLong = startIdx - longIdx * valuesPerLong;
                long word = raw[longIdx] >>> (posInLong * bits);
                for (int lx = 0; lx < 16; lx++) {
                    dst[row + lx] = resolveBorderId(palTable, palSize, (int) (word & mask));
                    word >>>= bits;
                    if (++posInLong == valuesPerLong) {
                        posInLong = 0;
                        if (++longIdx < raw.length) {
                            word = raw[longIdx];
                        }
                    }
                }
            }
        }
    }

    private static void copyFaceBorderBits4(
            long[] raw,
            BlockState[] palTable,
            int palSize,
            int dx,
            int dy,
            int dz,
            BlockState[] dst) {
        if (palTable != null && palSize < 16) {
            Arrays.fill(palTable, palSize, 16, AIR_STATE);
        }
        if (dx != 0) {
            int base = dx < 0 ? 0 : 256;
            boolean high = dx < 0; // sx == 15 -> top nibble (>>> 60); sx == 0 -> low nibble (& 0xF)
            for (int ly = 0; ly < 16; ly++) {
                int row = base + (ly << 4);
                int yWord = ly << 4;
                if (palTable != null) {
                    if (high) {
                        for (int lz = 0; lz < 16; lz++) {
                            dst[row + lz] = palTable[(int) (raw[yWord | lz] >>> 60)];
                        }
                    } else {
                        for (int lz = 0; lz < 16; lz++) {
                            dst[row + lz] = palTable[(int) (raw[yWord | lz] & 0xFL)];
                        }
                    }
                } else if (high) {
                    for (int lz = 0; lz < 16; lz++) {
                        dst[row + lz] =
                                Block.BLOCK_STATE_REGISTRY.byId((int) (raw[yWord | lz] >>> 60));
                    }
                } else {
                    for (int lz = 0; lz < 16; lz++) {
                        dst[row + lz] =
                                Block.BLOCK_STATE_REGISTRY.byId((int) (raw[yWord | lz] & 0xFL));
                    }
                }
            }
        } else if (dy != 0) {
            int base = dy < 0 ? 512 : 768;
            int yWord = (dy < 0 ? 15 : 0) << 4;
            BlockState pal0 = palTable != null ? palTable[0] : Block.BLOCK_STATE_REGISTRY.byId(0);
            for (int lz = 0; lz < 16; lz++) {
                int row = base + (lz << 4);
                long word = raw[yWord | lz];
                if (word == 0L) {
                    Arrays.fill(dst, row, row + 16, pal0);
                } else if (palTable != null) {
                    for (int lx = 0; lx < 16; lx++) {
                        dst[row + lx] = palTable[(int) (word & 0xFL)];
                        word >>>= 4;
                    }
                } else {
                    for (int lx = 0; lx < 16; lx++) {
                        dst[row + lx] = Block.BLOCK_STATE_REGISTRY.byId((int) (word & 0xFL));
                        word >>>= 4;
                    }
                }
            }
        } else {
            int base = dz < 0 ? 1024 : 1280;
            int zWord = dz < 0 ? 15 : 0;
            BlockState pal0 = palTable != null ? palTable[0] : Block.BLOCK_STATE_REGISTRY.byId(0);
            for (int ly = 0; ly < 16; ly++) {
                int row = base + (ly << 4);
                long word = raw[(ly << 4) | zWord];
                if (word == 0L) {
                    Arrays.fill(dst, row, row + 16, pal0);
                } else if (palTable != null) {
                    for (int lx = 0; lx < 16; lx++) {
                        dst[row + lx] = palTable[(int) (word & 0xFL)];
                        word >>>= 4;
                    }
                } else {
                    for (int lx = 0; lx < 16; lx++) {
                        dst[row + lx] = Block.BLOCK_STATE_REGISTRY.byId((int) (word & 0xFL));
                        word >>>= 4;
                    }
                }
            }
        }
    }

    private static void copyEdgeOrCornerBorderRaw(
            long[] raw,
            int bits,
            int valuesPerLong,
            long mask,
            Palette<BlockState> palette,
            int dx,
            int dy,
            int dz,
            int sum,
            BlockState[] dst) {
        boolean global = palette instanceof GlobalPalette<?>;
        if (sum == 3) {
            int srcIdx = ((dy < 0 ? 15 : 0) << 8) | ((dz < 0 ? 15 : 0) << 4) | (dx < 0 ? 15 : 0);
            int id = readRawIndex(raw, bits, valuesPerLong, mask, srcIdx);
            dst[1728 + ((dx > 0 ? 4 : 0) | (dy > 0 ? 2 : 0) | (dz > 0 ? 1 : 0))] =
                    resolvePaletteDirect(palette, global, id);
            return;
        }
        int dstBase;
        int srcStart;
        int srcStride;
        if (dx == 0) {
            int yLocal = dy < 0 ? 15 : 0;
            int zLocal = dz < 0 ? 15 : 0;
            dstBase = 1536 + (((dy < 0 ? 0 : 2) + (dz < 0 ? 0 : 1)) << 4);
            if (bits == 4) {
                copyEdgeXBits4(raw[(yLocal << 4) | zLocal], palette, global, dst, dstBase);
                return;
            }
            srcStart = (yLocal << 8) | (zLocal << 4);
            srcStride = 1;
        } else if (dy == 0) {
            dstBase = 1536 + ((4 + (dx < 0 ? 0 : 2) + (dz < 0 ? 0 : 1)) << 4);
            srcStart = ((dz < 0 ? 15 : 0) << 4) | (dx < 0 ? 15 : 0);
            srcStride = 256;
        } else {
            dstBase = 1536 + ((8 + (dx < 0 ? 0 : 2) + (dy < 0 ? 0 : 1)) << 4);
            srcStart = ((dy < 0 ? 15 : 0) << 8) | (dx < 0 ? 15 : 0);
            srcStride = 16;
        }
        BlockState pal0 = null;
        int lastId = -1;
        BlockState lastState = AIR_STATE;
        for (int i = 0, srcIdx = srcStart; i < 16; i++, srcIdx += srcStride) {
            int id = readRawIndex(raw, bits, valuesPerLong, mask, srcIdx);
            if (id == 0) {
                if (pal0 == null) pal0 = resolvePaletteDirect(palette, global, 0);
                dst[dstBase + i] = pal0;
            } else {
                if (id != lastId) {
                    lastId = id;
                    lastState = resolvePaletteDirect(palette, global, id);
                }
                dst[dstBase + i] = lastState;
            }
        }
    }

    private static void copyEdgeXBits4(
            long word, Palette<BlockState> palette, boolean global, BlockState[] dst, int dstBase) {
        if (word == 0L) {
            Arrays.fill(dst, dstBase, dstBase + 16, resolvePaletteDirect(palette, global, 0));
            return;
        }
        BlockState pal0 = null;
        int lastId = -1;
        BlockState lastState = AIR_STATE;
        for (int lx = 0; lx < 16; lx++) {
            int id = (int) (word & 0xFL);
            word >>>= 4;
            if (id == 0) {
                if (pal0 == null) pal0 = resolvePaletteDirect(palette, global, 0);
                dst[dstBase + lx] = pal0;
            } else {
                if (id != lastId) {
                    lastId = id;
                    lastState = resolvePaletteDirect(palette, global, id);
                }
                dst[dstBase + lx] = lastState;
            }
        }
    }

    private static BlockState resolvePaletteDirect(
            Palette<BlockState> palette, boolean global, int id) {
        return global ? Block.BLOCK_STATE_REGISTRY.byId(id) : palette.valueFor(id);
    }

    private static void fillBorderUniform(
            BlockState u, int dx, int dy, int dz, int sum, BlockState[] dst) {
        if (sum == 1) {
            int base =
                    dx != 0
                            ? (dx < 0 ? 0 : 256)
                            : (dy != 0 ? (dy < 0 ? 512 : 768) : (dz < 0 ? 1024 : 1280));
            Arrays.fill(dst, base, base + 256, u);
            return;
        }
        if (sum == 2) {
            int base =
                    dx == 0
                            ? 1536 + (((dy < 0 ? 0 : 2) + (dz < 0 ? 0 : 1)) << 4)
                            : (dy == 0
                                    ? 1536 + ((4 + (dx < 0 ? 0 : 2) + (dz < 0 ? 0 : 1)) << 4)
                                    : 1536 + ((8 + (dx < 0 ? 0 : 2) + (dy < 0 ? 0 : 1)) << 4));
            Arrays.fill(dst, base, base + 16, u);
            return;
        }
        dst[1728 + ((dx > 0 ? 4 : 0) | (dy > 0 ? 2 : 0) | (dz > 0 ? 1 : 0))] = u;
    }

    /**
     * Fast-path biome copy handling both uniform sections and direct {@link SimpleBitStorage}
     * unpacking.
     */
    @SuppressWarnings("unchecked")
    static boolean tryCopyNeighborBiomesFast(
            PalettedContainerRO<Holder<Biome>> src,
            int dx,
            int dy,
            int dz,
            int dimXz,
            int offXz,
            Holder<Biome>[] dst) {
        if (!AVAILABLE || !(src instanceof PalettedContainer<?> pc)) {
            return false;
        }
        try {
            Object data = GET_DATA.invokeExact(pc);
            if (data == null) {
                return false;
            }
            BitStorage storage = (BitStorage) GET_STORAGE.invokeExact(data);
            Palette<Holder<Biome>> palette = (Palette<Holder<Biome>>) GET_PALETTE.invokeExact(data);
            if (storage == null || palette == null) {
                return false;
            }
            int qx0 = dx < 0 ? -offXz : (dx > 0 ? 4 : 0),
                    qx1 = dx < 0 ? -1 : (dx > 0 ? 3 + offXz : 3);
            int qy0 = dy < 0 ? -1 : (dy > 0 ? 4 : 0), qy1 = dy < 0 ? -1 : (dy > 0 ? 4 : 3);
            int qz0 = dz < 0 ? -offXz : (dz > 0 ? 4 : 0),
                    qz1 = dz < 0 ? -1 : (dz > 0 ? 3 + offXz : 3);
            int slice = dimXz * dimXz;
            int bits = storage.getBits();
            if (bits == 0 || (!(palette instanceof GlobalPalette<?>) && palette.getSize() == 1)) {
                Holder<Biome> u = palette.valueFor(0);
                if (qx0 == qx1) {
                    int xCol = qx0 + offXz;
                    if (qy0 == qy1 && qz0 == qz1) {
                        dst[(qy0 + 1) * slice + (qz0 + offXz) * dimXz + xCol] = u;
                    } else {
                        for (int qy = qy0; qy <= qy1; qy++) {
                            int yBase = (qy + 1) * slice + xCol;
                            for (int qz = qz0; qz <= qz1; qz++) {
                                dst[yBase + (qz + offXz) * dimXz] = u;
                            }
                        }
                    }
                    return true;
                }
                int xStart = qx0 + offXz;
                int xEnd = qx1 + offXz + 1;
                for (int qy = qy0; qy <= qy1; qy++) {
                    int yBase = (qy + 1) * slice;
                    for (int qz = qz0; qz <= qz1; qz++) {
                        int rowBase = yBase + (qz + offXz) * dimXz;
                        Arrays.fill(dst, rowBase + xStart, rowBase + xEnd, u);
                    }
                }
                return true;
            }
            if (!(storage instanceof SimpleBitStorage sbs) || storage.getSize() != 64) {
                return false;
            }
            long[] raw = sbs.getRaw();
            int valuesPerLong = 64 / bits;
            long mask = (1L << bits) - 1L;
            Holder<Biome> pal0 = null;
            int lastId = -1;
            Holder<Biome> lastBiome = null;
            for (int qy = qy0; qy <= qy1; qy++) {
                int yBase = (qy + 1) * slice;
                int yOff = (qy & 3) << 4;
                for (int qz = qz0; qz <= qz1; qz++) {
                    int rowBase = yBase + (qz + offXz) * dimXz;
                    int yzOff = yOff | ((qz & 3) << 2);
                    for (int qx = qx0; qx <= qx1; qx++) {
                        int id = readRawIndex(raw, bits, valuesPerLong, mask, yzOff | (qx & 3));
                        Holder<Biome> b;
                        if (id == 0) {
                            if (pal0 == null) pal0 = palette.valueFor(0);
                            b = pal0;
                        } else if (id == lastId) {
                            b = lastBiome;
                        } else {
                            lastId = id;
                            lastBiome = palette.valueFor(id);
                            b = lastBiome;
                        }
                        dst[rowBase + (qx + offXz)] = b;
                    }
                }
            }
            return true;
        } catch (Throwable _) {
            return false;
        }
    }
}
