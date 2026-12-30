package dev.voxelc.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Pure-Java binary v3 codec for {@code .vclod} Clipmap LOD region payloads ({@code FR-5}).
 *
 * <p>Emits and parses raw uncompressed v3 palette + section payloads and 28-byte CRC32-checked
 * headers with zero pure-Java LZ4 loops and zero {@code java.nio.file.Files} I/O in {@code
 * voxelc-core}. Block compression ({@code lz4-java}) and physical persistence live strictly at the
 * {@code voxelc-adapter} I/O edge in {@code VclodRegionDiskCache}.
 */
public final class VclodCodec {

    /** 4-byte ASCII magic header {@code "VCLD"}. */
    public static final int MAGIC = 0x56434C44;

    /**
     * Current binary schema version (v4: stable palette, pack hash, and zero-ABI per-face macro
     * lighting).
     */
    public static final int FORMAT_VERSION = 4;

    /**
     * Geometry/optical ABI salt folded into the runtime cache hash so pre-L-2 {@code .vclod5}
     * archives soft-serve {@code STALE_OPTICAL_POLICY} and rebake cleanly onto {@code
     * BakeDictionary} v3.
     */
    public static final long MACRO_GEOMETRY_ABI_SALT = 0x56434C44_3434_000BL;

    /**
     * Header byte size: magic(4) + version(4) + packHash(8) + entryCount(4) + rawLen(4) + crc32(4)
     * = 28 bytes.
     */
    public static final int HEADER_BYTES = 28;

    private static final int ENTRY_HEADER_BYTES = 20;
    private static final int MAX_DECODED_BYTES = 64 * 1024 * 1024;
    private static final int MAX_PALETTE_ENTRIES = 65_535;

    private VclodCodec() {}

    /** Grow-only reusable byte buffer for single-I/O-thread zero-churn v3 encoding. */
    public static final class ReusableByteBuffer {
        private byte[] data;

        public ReusableByteBuffer(int initialCapacity) {
            this.data = new byte[Math.max(256, initialCapacity)];
        }

        public byte[] ensureCapacity(int required) {
            if (data.length < required) {
                int next = data.length;
                while (next < required) {
                    next = Math.max(required, next << 1);
                }
                data = new byte[next];
            }
            return data;
        }

        public byte[] array() {
            return data;
        }
    }

    /** Parsed and validated 28-byte {@code .vclod} v3 archive header. */
    public record ArchiveHeader(long resourcePackHash, int entryCount, int rawLen, int crc32) {}

    /** Stable cross-session material identity replacing ephemeral runtime {@code materialId}s. */
    public record MaterialKey(String spriteKey, byte faceRole) {
        public static final byte ROLE_TOP = 0;
        public static final byte ROLE_SIDE = 1;
        public static final byte ROLE_FLUID = 2;
        public static final byte ROLE_OVERLAY = 3;
        public static final byte ROLE_BOTTOM = 4;
        public static final MaterialKey SENTINEL = new MaterialKey("", ROLE_TOP);

        public MaterialKey {
            spriteKey = Objects.requireNonNullElse(spriteKey, "");
        }
    }

    /**
     * Translates a live runtime {@code materialId} to a stable {@link MaterialKey} during v3
     * encoding.
     */
    @FunctionalInterface
    public interface MaterialKeyLookup {
        MaterialKey keyForMaterialId(int materialId);
    }

    /**
     * Resolves a stable {@link MaterialKey} back into the current session's runtime {@code
     * materialId} ({@code -1} if missing).
     */
    @FunctionalInterface
    public interface MaterialIdResolver {
        int resolveMaterialId(MaterialKey key);
    }

    /** Default identity lookup for pure codec tests using synthetic {@code "mat:<id>"} keys. */
    public static final MaterialKeyLookup IDENTITY_KEY_LOOKUP =
            id ->
                    id == 0
                            ? MaterialKey.SENTINEL
                            : new MaterialKey("mat:" + id, MaterialKey.ROLE_TOP);

    /** Default identity resolver pairing with {@link #IDENTITY_KEY_LOOKUP}. */
    public static final MaterialIdResolver IDENTITY_ID_RESOLVER =
            key -> {
                if (key == null || key.spriteKey().isEmpty()) {
                    return 0;
                }
                if (key.spriteKey().startsWith("mat:")) {
                    try {
                        return Integer.parseInt(key.spriteKey().substring(4)) & 0xFFFF;
                    } catch (NumberFormatException _) {
                        return -1;
                    }
                }
                return -1;
            };

    /** Single cached Clipmap LOD section payload inside a {@code .vclod} region archive. */
    public record RegionEntry(
            long sectionKey,
            byte lodLevel,
            short visibilityMask,
            byte uniformLight,
            int[] packedVoxelQuads,
            int[] biomePalette,
            int[] macroCards16,
            byte octantFullOpaque8,
            byte[] volumetricSidecar,
            boolean fine1m) {
        private static final byte[] EMPTY_BYTES = new byte[0];

        public RegionEntry {
            packedVoxelQuads = packedVoxelQuads != null ? packedVoxelQuads : new int[0];
            biomePalette = biomePalette != null ? biomePalette : new int[0];
            macroCards16 = macroCards16 != null ? macroCards16 : new int[0];
            volumetricSidecar = volumetricSidecar != null ? volumetricSidecar : EMPTY_BYTES;
        }

        public RegionEntry(
                long sectionKey,
                byte lodLevel,
                short visibilityMask,
                byte uniformLight,
                int[] packedVoxelQuads,
                int[] biomePalette,
                int[] macroCards16,
                byte octantFullOpaque8,
                byte[] volumetricSidecar) {
            this(
                    sectionKey,
                    lodLevel,
                    visibilityMask,
                    uniformLight,
                    packedVoxelQuads,
                    biomePalette,
                    macroCards16,
                    octantFullOpaque8,
                    volumetricSidecar,
                    false);
        }

        public RegionEntry(
                long sectionKey,
                byte lodLevel,
                short visibilityMask,
                byte uniformLight,
                int[] packedVoxelQuads,
                int[] biomePalette,
                int[] macroCards16,
                byte octantFullOpaque8) {
            this(
                    sectionKey,
                    lodLevel,
                    visibilityMask,
                    uniformLight,
                    packedVoxelQuads,
                    biomePalette,
                    macroCards16,
                    octantFullOpaque8,
                    EMPTY_BYTES);
        }

        public RegionEntry(
                long sectionKey,
                byte lodLevel,
                short visibilityMask,
                byte uniformLight,
                int[] packedVoxelQuads,
                int[] biomePalette,
                int[] macroCards16) {
            this(
                    sectionKey,
                    lodLevel,
                    visibilityMask,
                    uniformLight,
                    packedVoxelQuads,
                    biomePalette,
                    macroCards16,
                    (byte) 0,
                    EMPTY_BYTES);
        }

        public RegionEntry(
                long sectionKey,
                byte lodLevel,
                short visibilityMask,
                byte uniformLight,
                int[] packedVoxelQuads,
                int[] biomePalette) {
            this(
                    sectionKey,
                    lodLevel,
                    visibilityMask,
                    uniformLight,
                    packedVoxelQuads,
                    biomePalette,
                    new int[0],
                    (byte) 0,
                    EMPTY_BYTES);
        }

        /**
         * Returns {@code true} iff this entry is air/empty with zero opaque octants (demolished
         * tombstone).
         */
        public boolean isTombstone() {
            return packedVoxelQuads.length == 0
                    && macroCards16.length == 0
                    && octantFullOpaque8 == 0;
        }

        /**
         * Returns {@code true} iff all persisted payload fields match {@code other} bit-for-bit.
         */
        public boolean contentEquals(RegionEntry other) {
            if (other == this) {
                return true;
            }
            return other != null
                    && sectionKey == other.sectionKey
                    && lodLevel == other.lodLevel
                    && visibilityMask == other.visibilityMask
                    && uniformLight == other.uniformLight
                    && octantFullOpaque8 == other.octantFullOpaque8
                    && Arrays.equals(packedVoxelQuads, other.packedVoxelQuads)
                    && Arrays.equals(biomePalette, other.biomePalette)
                    && Arrays.equals(macroCards16, other.macroCards16)
                    && VolumetricSidecar.contentEquals(volumetricSidecar, other.volumetricSidecar)
                    && fine1m == other.fine1m;
        }

        public int rawByteEstimate() {
            return ENTRY_HEADER_BYTES
                    + packedVoxelQuads.length * 4
                    + biomePalette.length * 4
                    + macroCards16.length * 4
                    + volumetricSidecar.length;
        }
    }

    /**
     * Encodes raw uncompressed v3 palette + entries directly into {@code outBuf}, returning {@code
     * rawLen}.
     */
    public static int encodeRawPayload(
            List<RegionEntry> entries, MaterialKeyLookup keyLookup, ReusableByteBuffer outBuf) {
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(outBuf, "outBuf");
        MaterialKeyLookup lookup = keyLookup != null ? keyLookup : IDENTITY_KEY_LOOKUP;

        List<MaterialKey> palette = new ArrayList<>(64);
        Map<MaterialKey, Integer> palIndexByKey = new LinkedHashMap<>(64);
        palette.add(MaterialKey.SENTINEL);
        palIndexByKey.put(MaterialKey.SENTINEL, 0);

        List<int[]> remappedQuadsList = new ArrayList<>(entries.size());
        long entriesRawBytes = 0L;
        for (RegionEntry e : entries) {
            int[] srcQuads = e.packedVoxelQuads();
            int[] remapped = new int[srcQuads.length];
            for (int i = 0; i + 1 < srcQuads.length; i += 2) {
                remapped[i] = srcQuads[i];
                int w1 = srcQuads[i + 1];
                int matId = w1 & 0xFFFF;
                int palIdx = 0;
                if (matId != 0) {
                    MaterialKey mk = lookup.keyForMaterialId(matId);
                    if (mk == null) {
                        mk = MaterialKey.SENTINEL;
                    }
                    Integer existing = palIndexByKey.get(mk);
                    if (existing != null) {
                        palIdx = existing;
                    } else {
                        if (palette.size() >= MAX_PALETTE_ENTRIES) {
                            throw new IllegalArgumentException(
                                    ".vclod v3 material palette overflow");
                        }
                        palIdx = palette.size();
                        palette.add(mk);
                        palIndexByKey.put(mk, palIdx);
                    }
                }
                remapped[i + 1] = (w1 & 0xFFFF0000) | (palIdx & 0xFFFF);
            }
            if ((srcQuads.length & 1) != 0) {
                remapped[srcQuads.length - 1] = srcQuads[srcQuads.length - 1];
            }
            remappedQuadsList.add(remapped);
            entriesRawBytes +=
                    ENTRY_HEADER_BYTES
                            + (long) remapped.length * 4L
                            + (long) e.biomePalette().length * 4L;
        }

        byte[][] encodedKeys = new byte[palette.size()][];
        long paletteBytes = 4L;
        for (int p = 0; p < palette.size(); p++) {
            byte[] utf8 = palette.get(p).spriteKey().getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 0xFFFF) {
                throw new IllegalArgumentException(
                        "Sprite key too long for .vclod v3: " + utf8.length);
            }
            encodedKeys[p] = utf8;
            paletteBytes += 2L + utf8.length + 1L;
        }

        long rawSizeLong = paletteBytes + entriesRawBytes;
        if (rawSizeLong > MAX_DECODED_BYTES) {
            throw new IllegalArgumentException(
                    ".vclod region exceeds 64 MiB limit: " + rawSizeLong);
        }
        int rawLen = (int) rawSizeLong;
        byte[] dst = outBuf.ensureCapacity(rawLen);
        ByteBuffer raw = ByteBuffer.wrap(dst, 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        raw.putInt(palette.size());
        for (int p = 0; p < palette.size(); p++) {
            byte[] utf8 = encodedKeys[p];
            raw.putShort((short) utf8.length);
            raw.put(utf8);
            raw.put(palette.get(p).faceRole());
        }
        for (int idx = 0; idx < entries.size(); idx++) {
            RegionEntry e = entries.get(idx);
            int[] remapped = remappedQuadsList.get(idx);
            raw.putLong(e.sectionKey());
            raw.put(e.lodLevel());
            raw.put(e.uniformLight());
            raw.putShort(e.visibilityMask());
            raw.putInt(remapped.length);
            raw.putInt(e.biomePalette().length);
            for (int w : remapped) {
                raw.putInt(w);
            }
            for (int c : e.biomePalette()) {
                raw.putInt(c);
            }
        }
        return rawLen;
    }

    /** Writes the 28-byte {@code .vclod} v3 header into {@code dst} at {@code offset}. */
    public static void writeHeader(
            byte[] dst, int offset, long resourcePackHash, int entryCount, int rawLen, int crc32) {
        ByteBuffer hdr = ByteBuffer.wrap(dst, offset, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(MAGIC);
        hdr.putInt(FORMAT_VERSION);
        hdr.putLong(resourcePackHash);
        hdr.putInt(entryCount);
        hdr.putInt(rawLen);
        hdr.putInt(crc32);
    }

    /** Parses and validates the 28-byte {@code .vclod} v3 archive header. */
    public static ArchiveHeader parseAndValidateHeader(
            byte[] archiveBytes, long expectedResourcePackHash) {
        if (archiveBytes == null || archiveBytes.length < HEADER_BYTES) {
            throw new IllegalArgumentException("Truncated .vclod archive");
        }
        ByteBuffer in =
                ByteBuffer.wrap(archiveBytes, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        int magic = in.getInt();
        int version = in.getInt();
        long storedPackHash = in.getLong();
        int entryCount = in.getInt();
        int rawLen = in.getInt();
        int expectedCrc = in.getInt();
        if (magic != MAGIC) {
            throw new IllegalArgumentException(
                    "Invalid .vclod magic: 0x" + Integer.toHexString(magic));
        }
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported .vclod version: " + version);
        }
        if (expectedResourcePackHash != 0L && storedPackHash != expectedResourcePackHash) {
            throw new IllegalArgumentException(
                    "Stale .vclod resourcePackHash mismatch: stored=0x"
                            + Long.toHexString(storedPackHash)
                            + " expected=0x"
                            + Long.toHexString(expectedResourcePackHash));
        }
        if (entryCount < 0
                || rawLen < 4
                || rawLen > MAX_DECODED_BYTES
                || (long) entryCount * ENTRY_HEADER_BYTES > rawLen) {
            throw new IllegalArgumentException("Invalid .vclod header counts");
        }
        return new ArchiveHeader(storedPackHash, entryCount, rawLen, expectedCrc);
    }

    /**
     * Decodes raw uncompressed v3 palette + entries from {@code
     * rawBytes[rawOffset..rawOffset+rawLen)}.
     */
    public static List<RegionEntry> decodeRawPayload(
            byte[] rawBytes,
            int rawOffset,
            int rawLen,
            int entryCount,
            MaterialIdResolver idResolver) {
        MaterialIdResolver resolver = idResolver != null ? idResolver : IDENTITY_ID_RESOLVER;
        ByteBuffer buf =
                ByteBuffer.wrap(rawBytes, rawOffset, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        int paletteCount = buf.getInt();
        if (paletteCount <= 0 || paletteCount > MAX_PALETTE_ENTRIES) {
            throw new IllegalArgumentException("Invalid .vclod v3 palette count: " + paletteCount);
        }
        int[] liveMatIds = new int[paletteCount];
        for (int p = 0; p < paletteCount; p++) {
            if (buf.remaining() < 3) {
                throw new IllegalArgumentException("Truncated .vclod v3 palette at " + p);
            }
            int strLen = buf.getShort() & 0xFFFF;
            if (buf.remaining() < strLen + 1) {
                throw new IllegalArgumentException("Truncated .vclod v3 palette string at " + p);
            }
            byte[] strBytes = new byte[strLen];
            buf.get(strBytes);
            byte role = buf.get();
            MaterialKey mk = new MaterialKey(new String(strBytes, StandardCharsets.UTF_8), role);
            if (p == 0 && mk.spriteKey().isEmpty()) {
                liveMatIds[0] = 0;
            } else {
                int resolved = resolver.resolveMaterialId(mk);
                if (resolved < 0 || resolved > 0xFFFF) {
                    throw new IllegalArgumentException("Unresolved .vclod v3 material key: " + mk);
                }
                liveMatIds[p] = resolved;
            }
        }

        List<RegionEntry> result = new ArrayList<>(entryCount);
        for (int i = 0; i < entryCount; i++) {
            if (buf.remaining() < ENTRY_HEADER_BYTES) {
                throw new IllegalArgumentException("Truncated .vclod entry header at index " + i);
            }
            long key = buf.getLong();
            byte lod = buf.get();
            byte uniformLight = buf.get();
            short visMask = buf.getShort();
            int quadIntLen = buf.getInt();
            int palLen = buf.getInt();
            long payloadBytes = ((long) quadIntLen + (long) palLen) * 4L;
            if (quadIntLen < 0 || palLen < 0 || payloadBytes > buf.remaining()) {
                throw new IllegalArgumentException("Corrupted .vclod entry lengths");
            }
            int[] quads = new int[quadIntLen];
            for (int q = 0; q < quadIntLen; q++) {
                quads[q] = buf.getInt();
            }
            for (int q = 0; q + 1 < quadIntLen; q += 2) {
                int w1 = quads[q + 1];
                int palIdx = w1 & 0xFFFF;
                if (palIdx >= paletteCount) {
                    throw new IllegalArgumentException(
                            "Out-of-range .vclod v3 palette index: " + palIdx);
                }
                quads[q + 1] = (w1 & 0xFFFF0000) | (liveMatIds[palIdx] & 0xFFFF);
            }
            int[] pal = new int[palLen];
            for (int p = 0; p < palLen; p++) {
                pal[p] = buf.getInt();
            }
            result.add(new RegionEntry(key, lod, visMask, uniformLight, quads, pal));
        }
        return result;
    }

    /**
     * Convenience pure-memory v3 raw encoder using {@code resourcePackHash = 0L} and synthetic
     * identity keys.
     */
    public static byte[] encodeRegion(List<RegionEntry> entries) {
        return encodeRegion(entries, 0L, IDENTITY_KEY_LOOKUP);
    }

    /** Encodes a raw (uncompressed) CRC32-checked v3 {@code .vclod} payload for pure-core tests. */
    public static byte[] encodeRegion(
            List<RegionEntry> entries, long resourcePackHash, MaterialKeyLookup keyLookup) {
        ReusableByteBuffer rawBuf = new ReusableByteBuffer(4096);
        int rawLen = encodeRawPayload(entries, keyLookup, rawBuf);
        int crcValue = contentCrc32(rawBuf.array(), 0, rawLen);
        byte[] out = new byte[HEADER_BYTES + rawLen];
        writeHeader(out, 0, resourcePackHash, entries.size(), rawLen, crcValue);
        System.arraycopy(rawBuf.array(), 0, out, HEADER_BYTES, rawLen);
        return out;
    }

    /**
     * Convenience raw v3 decoder skipping pack-hash enforcement and using synthetic identity keys.
     */
    public static List<RegionEntry> decodeRegion(byte[] archiveBytes) {
        return decodeRegion(archiveBytes, 0L, IDENTITY_ID_RESOLVER);
    }

    /**
     * Decodes a raw (uncompressed) v3 archive, verifying header, packHash, length, and intrinsic
     * CRC32.
     */
    public static List<RegionEntry> decodeRegion(
            byte[] archiveBytes, long expectedResourcePackHash, MaterialIdResolver idResolver) {
        ArchiveHeader hdr = parseAndValidateHeader(archiveBytes, expectedResourcePackHash);
        if (archiveBytes.length - HEADER_BYTES != hdr.rawLen()) {
            throw new IllegalArgumentException("Truncated raw .vclod payload");
        }
        if (contentCrc32(archiveBytes, HEADER_BYTES, hdr.rawLen()) != hdr.crc32()) {
            throw new IllegalArgumentException(".vclod CRC32 mismatch");
        }
        return decodeRawPayload(
                archiveBytes, HEADER_BYTES, hdr.rawLen(), hdr.entryCount(), idResolver);
    }

    /**
     * Computes an intrinsic hardware-accelerated CRC32 over {@code data[offset..offset+length)}.
     */
    public static int contentCrc32(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    /** Computes an intrinsic hardware-accelerated CRC32 over {@code data}. */
    public static int contentCrc32(byte[] data) {
        return contentCrc32(data, 0, data.length);
    }
}
