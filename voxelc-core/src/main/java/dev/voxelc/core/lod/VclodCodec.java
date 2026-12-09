package dev.voxelc.core.lod;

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
 * Pure-Java binary codec and standard LZ4 block compressor/decompressor for {@code .vclod} v3
 * Clipmap LOD region files ({@code FR-5}).
 *
 * <p>Version 3 abandons raw runtime {@code materialId} serialization in favor of a region-level
 * stable {@code (spriteKey, faceRole)} palette + 64-bit {@code resourcePackHash} check, preserving
 * {@code QuadData.word1[21:18]} ({@code topDrop4}) and all high-word flags verbatim.
 *
 * <p>Strictly pure-memory (zero {@code java.nio.file.Files} disk I/O in {@code voxelc-core},
 * honoring {@code [DEC-20261208-01]}). Physical file persistence and 4-layer SSD wear protection
 * live at the {@code voxelc-adapter} I/O edge in {@code VclodRegionDiskCache}.
 */
public final class VclodCodec {

    /** 4-byte ASCII magic header {@code "VCLD"}. */
    public static final int MAGIC = 0x56434C44;

    /** Current binary schema version (v3: stable {@code (spriteKey, faceRole)} palette + resource pack hash). */
    public static final int FORMAT_VERSION = 3;

    /**
     * Geometry/optical ABI salt folded into the runtime cache hash so pre-4.4 {@code .vclod} v3
     * archives (lacking {@code topDrop4}, Beer-Lambert ocean tint, and exposed-top skylight clamp)
     * automatically invalidate on upgrade without breaking the v3 binary wire format.
     */
    public static final long MACRO_GEOMETRY_ABI_SALT = 0x56434C44_3434_0005L;

    /** Header byte size: magic(4) + version(4) + packHash(8) + entryCount(4) + rawLen(4) + crc32(4) = 28 bytes. */
    public static final int HEADER_BYTES = 28;

    /** Per-entry fixed header bytes inside uncompressed stream: key(8)+lod(1)+light(1)+vis(2)+qLen(4)+pLen(4). */
    private static final int ENTRY_HEADER_BYTES = 20;

    private static final int MAX_DECODED_BYTES = 64 * 1024 * 1024;
    private static final int MAX_PALETTE_ENTRIES = 65_535;
    private static final int LZ4_MIN_MATCH = 4;
    private static final int LZ4_HASH_LOG = 14;
    private static final int LZ4_HASH_SIZE = 1 << LZ4_HASH_LOG;
    private static final int LZ4_MAX_DISTANCE = 65_535;

    private VclodCodec() {
    }

    /** Stable cross-session material identity replacing ephemeral runtime {@code materialId}s. */
    public record MaterialKey(String spriteKey, byte faceRole) {
        public static final byte ROLE_TOP = 0;
        public static final byte ROLE_SIDE = 1;
        public static final byte ROLE_FLUID = 2;
        public static final byte ROLE_OVERLAY = 3;
        public static final MaterialKey SENTINEL = new MaterialKey("", ROLE_TOP);

        public MaterialKey {
            spriteKey = Objects.requireNonNullElse(spriteKey, "");
        }
    }

    /** Translates a live runtime {@code materialId} to a stable {@link MaterialKey} during v3 encoding. */
    @FunctionalInterface
    public interface MaterialKeyLookup {
        MaterialKey keyForMaterialId(int materialId);
    }

    /** Resolves a stable {@link MaterialKey} back into the current session's runtime {@code materialId} ({@code -1} if missing). */
    @FunctionalInterface
    public interface MaterialIdResolver {
        int resolveMaterialId(MaterialKey key);
    }

    /** Default identity lookup for pure codec tests using synthetic {@code "mat:<id>"} keys. */
    public static final MaterialKeyLookup IDENTITY_KEY_LOOKUP =
            id -> id == 0 ? MaterialKey.SENTINEL : new MaterialKey("mat:" + id, MaterialKey.ROLE_TOP);

    /** Default identity resolver pairing with {@link #IDENTITY_KEY_LOOKUP}. */
    public static final MaterialIdResolver IDENTITY_ID_RESOLVER = key -> {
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
            int[] biomePalette
    ) {
        public RegionEntry {
            packedVoxelQuads = packedVoxelQuads != null ? packedVoxelQuads : new int[0];
            biomePalette = biomePalette != null ? biomePalette : new int[0];
        }

        public int rawByteEstimate() {
            return ENTRY_HEADER_BYTES + packedVoxelQuads.length * 4 + biomePalette.length * 4;
        }
    }

    /** Computes standard LZ4 worst-case compressed output size {@code srcLen + srcLen / 255 + 16}. */
    public static int maxCompressedLength(int srcLen) {
        if (srcLen < 0) {
            throw new IllegalArgumentException("Negative srcLen: " + srcLen);
        }
        long bound = (long) srcLen + ((long) srcLen / 255L) + 16L;
        if (bound > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("Input too large for LZ4 block: " + srcLen);
        }
        return (int) bound;
    }

    /** Convenience v3 encoder using {@code resourcePackHash = 0L} and synthetic identity material keys. */
    public static byte[] encodeRegion(List<RegionEntry> entries) {
        return encodeRegion(entries, 0L, IDENTITY_KEY_LOOKUP);
    }

    /**
     * Encodes a region's entries into a v3 CRC32-checked LZ4-compressed {@code .vclod} archive
     * storing a stable {@code (spriteKey, faceRole)} material palette and {@code resourcePackHash}.
     * Preserves {@code QuadData.word1[31:16]} (including {@code word1[21:18]} {@code topDrop4}) verbatim.
     */
    public static byte[] encodeRegion(
            List<RegionEntry> entries,
            long resourcePackHash,
            MaterialKeyLookup keyLookup
    ) {
        Objects.requireNonNull(entries, "entries");
        MaterialKeyLookup lookup = keyLookup != null ? keyLookup : IDENTITY_KEY_LOOKUP;

        // Build deduplicated stable palette (slot 0 always reserved for SENTINEL / materialId 0)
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
                            throw new IllegalArgumentException(".vclod v3 material palette overflow");
                        }
                        palIdx = palette.size();
                        palette.add(mk);
                        palIndexByKey.put(mk, palIdx);
                    }
                }
                // Preserve word1[31:16] verbatim (centerOccluded, floraSplat, topDrop4[21:18], biomeColorIdx)
                remapped[i + 1] = (w1 & 0xFFFF0000) | (palIdx & 0xFFFF);
            }
            if ((srcQuads.length & 1) != 0) {
                remapped[srcQuads.length - 1] = srcQuads[srcQuads.length - 1];
            }
            remappedQuadsList.add(remapped);
            entriesRawBytes += ENTRY_HEADER_BYTES
                    + (long) remapped.length * 4L
                    + (long) e.biomePalette().length * 4L;
        }

        byte[][] encodedKeys = new byte[palette.size()][];
        long paletteBytes = 4L; // paletteCount
        for (int p = 0; p < palette.size(); p++) {
            byte[] utf8 = palette.get(p).spriteKey().getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 0xFFFF) {
                throw new IllegalArgumentException("Sprite key too long for .vclod v3: " + utf8.length);
            }
            encodedKeys[p] = utf8;
            paletteBytes += 2L + utf8.length + 1L;
        }

        long rawSizeLong = paletteBytes + entriesRawBytes;
        if (rawSizeLong > MAX_DECODED_BYTES) {
            throw new IllegalArgumentException(".vclod region exceeds 64 MiB limit: " + rawSizeLong);
        }
        ByteBuffer raw = ByteBuffer.allocate((int) rawSizeLong).order(ByteOrder.LITTLE_ENDIAN);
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
        byte[] rawBytes = raw.array();
        byte[] compressed = lz4Compress(rawBytes);

        int crcValue = contentCrc32(rawBytes);
        ByteBuffer out = ByteBuffer.allocate(HEADER_BYTES + compressed.length).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(MAGIC);
        out.putInt(FORMAT_VERSION);
        out.putLong(resourcePackHash);
        out.putInt(entries.size());
        out.putInt(rawBytes.length);
        out.putInt(crcValue);
        out.put(compressed);
        return out.array();
    }

    /** Convenience v3 decoder skipping pack-hash enforcement and using synthetic identity keys. */
    public static List<RegionEntry> decodeRegion(byte[] archiveBytes) {
        return decodeRegion(archiveBytes, 0L, IDENTITY_ID_RESOLVER);
    }

    /**
     * Decodes a {@code .vclod} v3 archive, verifying magic, version, {@code resourcePackHash}
     * (when {@code expectedResourcePackHash != 0}), LZ4 length, palette resolution, entry framing,
     * and CRC32. Always throws {@link IllegalArgumentException} on corruption, truncation, pack
     * hash mismatch, or unresolvable material keys.
     */
    public static List<RegionEntry> decodeRegion(
            byte[] archiveBytes,
            long expectedResourcePackHash,
            MaterialIdResolver idResolver
    ) {
        if (archiveBytes == null || archiveBytes.length < HEADER_BYTES) {
            throw new IllegalArgumentException("Truncated .vclod archive");
        }
        MaterialIdResolver resolver = idResolver != null ? idResolver : IDENTITY_ID_RESOLVER;
        ByteBuffer in = ByteBuffer.wrap(archiveBytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = in.getInt();
        int version = in.getInt();
        long storedPackHash = in.getLong();
        int entryCount = in.getInt();
        int rawLen = in.getInt();
        int expectedCrc = in.getInt();
        if (magic != MAGIC) {
            throw new IllegalArgumentException("Invalid .vclod magic: 0x" + Integer.toHexString(magic));
        }
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported .vclod version: " + version);
        }
        if (expectedResourcePackHash != 0L && storedPackHash != expectedResourcePackHash) {
            throw new IllegalArgumentException("Stale .vclod resourcePackHash mismatch: stored=0x"
                    + Long.toHexString(storedPackHash) + " expected=0x" + Long.toHexString(expectedResourcePackHash));
        }
        if (entryCount < 0 || rawLen < 4 || rawLen > MAX_DECODED_BYTES
                || (long) entryCount * ENTRY_HEADER_BYTES > rawLen) {
            throw new IllegalArgumentException("Invalid .vclod header counts");
        }
        byte[] compressed = Arrays.copyOfRange(archiveBytes, HEADER_BYTES, archiveBytes.length);
        byte[] rawBytes = lz4Decompress(compressed, rawLen);

        if (contentCrc32(rawBytes) != expectedCrc) {
            throw new IllegalArgumentException(".vclod CRC32 mismatch");
        }

        ByteBuffer buf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN);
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
                    throw new IllegalArgumentException("Out-of-range .vclod v3 palette index: " + palIdx);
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

    /** Computes a deterministic 32-bit CRC content hash for Layer-4 skip-unchanged SSD protection. */
    public static int contentCrc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }

    /** Pure-Java standard LZ4 block compressor using the exact {@code srcLen + srcLen / 255 + 16} bound. */
    public static byte[] lz4Compress(byte[] src) {
        Objects.requireNonNull(src, "src");
        int srcLen = src.length;
        if (srcLen == 0) {
            return new byte[0];
        }
        byte[] dst = new byte[maxCompressedLength(srcLen)];
        int[] hashTable = new int[LZ4_HASH_SIZE];
        Arrays.fill(hashTable, -1);

        int anchor = 0;
        int ip = 0;
        int op = 0;
        int mflimit = srcLen - 12;
        int matchLimit = srcLen - 5;

        while (ip <= mflimit) {
            int seq = readIntLE(src, ip);
            int h = hash4(seq);
            int ref = hashTable[h];
            hashTable[h] = ip;

            if (ref < 0 || (ip - ref) > LZ4_MAX_DISTANCE || readIntLE(src, ref) != seq) {
                ip++;
                continue;
            }

            int litLen = ip - anchor;
            int tokenPos = op++;
            dst[tokenPos] = (byte) (Math.min(litLen, 15) << 4);
            if (litLen >= 15) {
                op = writeExtendedLength(dst, op, litLen - 15);
            }
            System.arraycopy(src, anchor, dst, op, litLen);
            op += litLen;

            int offset = ip - ref;
            dst[op++] = (byte) offset;
            dst[op++] = (byte) (offset >>> 8);

            int matchLen = LZ4_MIN_MATCH;
            while (ip + matchLen < matchLimit && src[ref + matchLen] == src[ip + matchLen]) {
                matchLen++;
            }
            int extraMatch = matchLen - LZ4_MIN_MATCH;
            dst[tokenPos] = (byte) ((dst[tokenPos] & 0xF0) | Math.min(extraMatch, 15));
            if (extraMatch >= 15) {
                op = writeExtendedLength(dst, op, extraMatch - 15);
            }
            ip += matchLen;
            anchor = ip;
        }

        // Emit final literals
        int lastLit = srcLen - anchor;
        int tokenPos = op++;
        dst[tokenPos] = (byte) (Math.min(lastLit, 15) << 4);
        if (lastLit >= 15) {
            op = writeExtendedLength(dst, op, lastLit - 15);
        }
        System.arraycopy(src, anchor, dst, op, lastLit);
        op += lastLit;
        return Arrays.copyOf(dst, op);
    }

    /** Pure-Java standard LZ4 block decompressor with overflow-safe bounds checks. */
    public static byte[] lz4Decompress(byte[] src, int expectedUncompressedLen) {
        Objects.requireNonNull(src, "src");
        if (expectedUncompressedLen < 0 || expectedUncompressedLen > MAX_DECODED_BYTES) {
            throw new IllegalArgumentException("Invalid uncompressed length: " + expectedUncompressedLen);
        }
        if (expectedUncompressedLen == 0) {
            if (src.length != 0) {
                throw new IllegalArgumentException("Non-empty LZ4 stream for 0-byte output");
            }
            return new byte[0];
        }
        byte[] dst = new byte[expectedUncompressedLen];
        int ip = 0;
        int op = 0;
        int srcLen = src.length;

        while (ip < srcLen) {
            int token = src[ip++] & 0xFF;
            int litLen = token >>> 4;
            if (litLen == 15) {
                int b;
                do {
                    if (ip >= srcLen) {
                        throw new IllegalArgumentException("Truncated LZ4 literal length");
                    }
                    b = src[ip++] & 0xFF;
                    if (litLen > expectedUncompressedLen - op - b) {
                        throw new IllegalArgumentException("LZ4 literal length overflow");
                    }
                    litLen += b;
                } while (b == 255);
            }
            if (litLen > srcLen - ip || litLen > expectedUncompressedLen - op) {
                throw new IllegalArgumentException("LZ4 literal overflow");
            }
            System.arraycopy(src, ip, dst, op, litLen);
            ip += litLen;
            op += litLen;

            if (ip >= srcLen) {
                break;
            }
            if (srcLen - ip < 2) {
                throw new IllegalArgumentException("Truncated LZ4 match offset");
            }
            int offset = (src[ip++] & 0xFF) | ((src[ip++] & 0xFF) << 8);
            if (offset <= 0 || offset > op) {
                throw new IllegalArgumentException("Invalid LZ4 match offset: " + offset);
            }
            int matchLen = (token & 0xF) + LZ4_MIN_MATCH;
            if ((token & 0xF) == 15) {
                int b;
                do {
                    if (ip >= srcLen) {
                        throw new IllegalArgumentException("Truncated LZ4 match length");
                    }
                    b = src[ip++] & 0xFF;
                    if (matchLen > expectedUncompressedLen - op - b) {
                        throw new IllegalArgumentException("LZ4 match length overflow");
                    }
                    matchLen += b;
                } while (b == 255);
            }
            if (matchLen > expectedUncompressedLen - op) {
                throw new IllegalArgumentException("LZ4 match overflow");
            }
            int matchPos = op - offset;
            for (int i = 0; i < matchLen; i++) {
                dst[op++] = dst[matchPos + i];
            }
        }
        if (op != expectedUncompressedLen) {
            throw new IllegalArgumentException(
                    "LZ4 uncompressed size mismatch: expected " + expectedUncompressedLen + ", got " + op);
        }
        return dst;
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static int hash4(int seq) {
        return (seq * 0x9E3779B1) >>> (32 - LZ4_HASH_LOG);
    }

    private static int writeExtendedLength(byte[] dst, int op, int remaining) {
        int rem = remaining;
        while (rem >= 255) {
            dst[op++] = (byte) 255;
            rem -= 255;
        }
        dst[op++] = (byte) rem;
        return op;
    }
}
