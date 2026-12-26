package dev.voxelc.lod;

import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.DecoArchetype;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * Pure-Java binary codec for {@code BakeDictionary.bin} (Track {@code U3} {@code FR-5}, zero disk
 * I/O in {@code voxelc-core}).
 *
 * <p>Exports runtime block-state optical flags (including {@code NATURAL_LEAVES}, {@code
 * VERTICAL_LOG}, {@code STRUCTURE}, {@code WOODEN_FENCE}), {@code +8 B/state} packed {@link
 * MacroCard16} descriptors (priority class, card {@code MaterialKey}, flora height, connection
 * mask), and the biome grass/foliage/water colormap table (including swamp and dark-forest blends)
 * hash-bound to the active modset and resource packs so the isolated child-JVM {@code .mca} baker
 * synthesizes {@code LOD 1..4} Stream-0 and {@code LOD 1..2} {@link MacroCard16} geometry with zero
 * {@code net.minecraft.*}, {@code BakedModel}, or atlas-UV dependencies.
 */
public final class BakeDictionaryCodec {

    /** 4-byte ASCII magic header {@code "VBDT"}. */
    public static final int MAGIC = 0x56424454;

    /**
     * Current binary dictionary schema version (Track L-2 v3: DecoArchetype in flags64[63:36] +
     * connMask parity, 0 B/state bloat).
     */
    public static final int FORMAT_VERSION = 3;

    /**
     * Policy version salt folded into {@link VclodCodec#MACRO_GEOMETRY_ABI_SALT} for v3 soft-serve
     * rebake.
     */
    public static final int OPTICAL_POLICY_VERSION = 3;

    /** Biome blend modifier flag: vanilla swamp per-position dual-tone grass/foliage tint. */
    public static final int BIOME_FLAG_SWAMP = 1 << 0;

    /**
     * Biome blend modifier flag: vanilla dark-forest grass darkening {@code ((rgb & 0xFEFEFE) +
     * 0x28340A) >> 1}.
     */
    public static final int BIOME_FLAG_DARK_FOREST = 1 << 1;

    /** Default plains grass/foliage/water fallback ARGBs. */
    public static final int DEFAULT_GRASS_ARGB = 0xFF91BD59;

    public static final int DEFAULT_FOLIAGE_ARGB = 0xFF77AB2F;
    public static final int DEFAULT_WATER_ARGB = 0xFF3F76E4;

    private static final int SWAMP_GRASS_LIGHT = 0xFF6A7039;
    private static final int SWAMP_GRASS_DARK = 0xFF4C763C;

    private BakeDictionaryCodec() {}

    /**
     * Packs {@code +8 B/state} {@link MacroCard16} descriptor fields into a single {@code long}.
     */
    public static long packMacroCardSpec(
            boolean hasCard,
            int priorityClass2,
            int cardMaterialId16,
            int floraHeightQ8,
            int connectionMask6,
            boolean doubleSided,
            boolean noDirShade,
            int alphaMode2,
            int biasMode2,
            int uvTemplate4,
            int tilePitchLog2U2,
            int tilePitchLog2V2,
            boolean emissive,
            boolean lattice,
            int tintMode2) {
        long lo =
                (hasCard ? 1L : 0L)
                        | ((priorityClass2 & 3L) << 1)
                        | ((cardMaterialId16 & 0xFFFFL) << 3)
                        | ((floraHeightQ8 & 0xFFL) << 19)
                        | ((connectionMask6 & 0x3FL) << 27);
        long hi =
                (doubleSided ? 1L : 0L)
                        | ((noDirShade ? 1L : 0L) << 1)
                        | ((alphaMode2 & 3L) << 2)
                        | ((biasMode2 & 3L) << 4)
                        | ((uvTemplate4 & 0xFL) << 6)
                        | ((tilePitchLog2U2 & 3L) << 10)
                        | ((tilePitchLog2V2 & 3L) << 12)
                        | ((emissive ? 1L : 0L) << 14)
                        | ((lattice ? 1L : 0L) << 15)
                        | ((tintMode2 & 3L) << 16);
        return (lo & 0x1_FFFF_FFFFL) | ((hi & 0x7FFF_FFFFL) << 33);
    }

    public static boolean specHasCard(long spec) {
        return (spec & 1L) != 0L;
    }

    public static int specPriorityClass(long spec) {
        return (int) ((spec >>> 1) & 3L);
    }

    public static int specCardMaterialId(long spec) {
        return (int) ((spec >>> 3) & 0xFFFFL);
    }

    public static float specFloraHeightBlocks(long spec) {
        return ((spec >>> 19) & 0xFFL) * (1.0f / 64.0f);
    }

    public static int specConnectionMask(long spec) {
        return (int) ((spec >>> 27) & 0x3FL);
    }

    public static boolean specDoubleSided(long spec) {
        return ((spec >>> 33) & 1L) != 0L;
    }

    public static boolean specNoDirShade(long spec) {
        return ((spec >>> 34) & 1L) != 0L;
    }

    public static int specAlphaMode(long spec) {
        return (int) ((spec >>> 35) & 3L);
    }

    public static int specBiasMode(long spec) {
        return (int) ((spec >>> 37) & 3L);
    }

    public static int specUvTemplate(long spec) {
        return (int) ((spec >>> 39) & 0xFL);
    }

    public static int specTilePitchLog2U(long spec) {
        return (int) ((spec >>> 43) & 3L);
    }

    public static int specTilePitchLog2V(long spec) {
        return (int) ((spec >>> 45) & 3L);
    }

    public static boolean specEmissive(long spec) {
        return ((spec >>> 47) & 1L) != 0L;
    }

    public static boolean specLattice(long spec) {
        return ((spec >>> 48) & 1L) != 0L;
    }

    public static int specTintMode(long spec) {
        return (int) ((spec >>> 49) & 3L);
    }

    /** Returns the {@link DecoArchetype} encoded inside {@code flags64[63:36]}. */
    public static DecoArchetype stateDecoArchetype(long flags64) {
        return DecoArchetype.fromFlags(flags64);
    }

    /** Single block-state entry in {@code BakeDictionary.bin} v3. */
    public record StateEntry(
            String canonicalKey,
            long flags64,
            int lightEmission,
            int lodProfileId,
            int opaqueRatioU8,
            int[] faceMat6,
            int faceTintMask6,
            int overlayMaterialId,
            int proxyArgb,
            int floraHeightAndRough,
            long modelMask4x4x4,
            long macroCardSpec) {
        public StateEntry {
            Objects.requireNonNull(canonicalKey, "canonicalKey");
            int[] sanitized = new int[6];
            if (faceMat6 != null) {
                for (int d = 0; d < Math.min(6, faceMat6.length); d++) {
                    sanitized[d] = faceMat6[d] & 0xFFFF;
                }
            }
            faceMat6 = sanitized;
            faceTintMask6 &= 0x3F;
        }

        /**
         * @return unsigned 16-bit material ID for cardinal direction {@code d in [0..5]}.
         */
        public int faceMat(int d) {
            return (d >= 0 && d < 6) ? faceMat6[d] : 0;
        }
    }

    /** Single biome colormap entry in {@code BakeDictionary.bin}. */
    public record BiomeColorEntry(
            String biomeId, int grassArgb, int foliageArgb, int waterArgb, int biomeFlags) {
        public BiomeColorEntry {
            Objects.requireNonNull(biomeId, "biomeId");
        }
    }

    /**
     * Formats a Minecraft block name + property map into canonical sorted {@code name[k=v,...]}.
     */
    public static String formatCanonicalStateKey(String blockName, Map<String, String> properties) {
        Objects.requireNonNull(blockName, "blockName");
        if (properties == null || properties.isEmpty()) {
            return blockName;
        }
        TreeMap<String, String> sorted = new TreeMap<>(properties);
        StringBuilder sb = new StringBuilder(blockName.length() + sorted.size() * 16);
        sb.append(blockName).append('[');
        boolean first = true;
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        sb.append(']');
        return sb.toString();
    }

    /** Immutable loaded {@code BakeDictionary.bin} ready for zero-MC child-JVM baking. */
    public static final class BakedDictionary {
        private final int geometryEpoch;
        private final long modsetAndPackHash;
        private final long opticalPolicyHash;
        private final List<VclodCodec.MaterialKey> materialKeys;
        private final List<StateEntry> states;
        private final Map<String, Integer> exactStateLookup;
        private final Map<String, Integer> baseBlockFallbackLookup;
        private final Map<String, BiomeColorEntry> biomesById;
        private final BlockStateDescriptorTable descriptorTable;
        private final long[] macroCardSpecs;

        public BakedDictionary(
                int geometryEpoch,
                long modsetAndPackHash,
                long opticalPolicyHash,
                List<VclodCodec.MaterialKey> materialKeys,
                List<StateEntry> states,
                List<BiomeColorEntry> biomes) {
            this.geometryEpoch = geometryEpoch;
            this.modsetAndPackHash = modsetAndPackHash;
            this.opticalPolicyHash = opticalPolicyHash;
            this.materialKeys = List.copyOf(Objects.requireNonNull(materialKeys, "materialKeys"));
            this.states = List.copyOf(Objects.requireNonNull(states, "states"));
            this.exactStateLookup = new HashMap<>(Math.max(16, this.states.size() * 2));
            this.baseBlockFallbackLookup = new HashMap<>(Math.max(16, this.states.size()));
            this.macroCardSpecs = new long[this.states.size() + 1];

            BlockStateDescriptorTable.Builder builder =
                    new BlockStateDescriptorTable.Builder(this.states.size() + 1);
            for (int i = 0; i < this.states.size(); i++) {
                int denseId = i + 1;
                StateEntry e = this.states.get(i);
                exactStateLookup.putIfAbsent(e.canonicalKey(), denseId);
                String baseName = extractBaseBlockName(e.canonicalKey());
                baseBlockFallbackLookup.putIfAbsent(baseName, denseId);
                macroCardSpecs[denseId] = e.macroCardSpec();
                float opaqueRatio = (e.opaqueRatioU8() & 0xFF) * (1.0f / 255.0f);
                float floraH = (e.floraHeightAndRough() & 0xF) * (1.0f / 15.0f);
                float floraRough = ((e.floraHeightAndRough() >>> 4) & 0xF) * (1.0f / 15.0f);
                builder.set(
                        denseId,
                        e.flags64(),
                        e.lightEmission(),
                        e.lodProfileId(),
                        opaqueRatio,
                        e.faceMat6(),
                        e.faceTintMask6(),
                        e.overlayMaterialId(),
                        e.proxyArgb(),
                        floraH,
                        floraRough,
                        e.modelMask4x4x4());
                if (e.macroCardSpec() != 0L && specHasCard(e.macroCardSpec())) {
                    builder.setConnectionMask(denseId, specConnectionMask(e.macroCardSpec()));
                }
            }
            this.descriptorTable = builder.build();

            Map<String, BiomeColorEntry> bMap =
                    new HashMap<>(Math.max(16, biomes != null ? biomes.size() * 2 : 16));
            if (biomes != null) {
                for (BiomeColorEntry b : biomes) {
                    bMap.put(b.biomeId(), b);
                }
            }
            this.biomesById = Collections.unmodifiableMap(bMap);
        }

        public int geometryEpoch() {
            return geometryEpoch;
        }

        public long modsetAndPackHash() {
            return modsetAndPackHash;
        }

        public long opticalPolicyHash() {
            return opticalPolicyHash;
        }

        public List<VclodCodec.MaterialKey> materialKeys() {
            return materialKeys;
        }

        public List<StateEntry> states() {
            return states;
        }

        public Map<String, BiomeColorEntry> biomesById() {
            return biomesById;
        }

        public BlockStateDescriptorTable toDescriptorTable() {
            return descriptorTable;
        }

        /**
         * Returns the {@code +8 B/state} packed {@link MacroCard16} spec for dense {@code stateId}.
         */
        public long macroCardSpec(int stateId) {
            return (stateId >= 0 && stateId < macroCardSpecs.length) ? macroCardSpecs[stateId] : 0L;
        }

        /**
         * Resolves a canonical {@code blockName + properties} tuple to its dense state ID (or
         * {@code 0} for air/unknown).
         */
        public int resolveStateId(String blockName, Map<String, String> properties) {
            if (blockName == null
                    || blockName.isEmpty()
                    || "minecraft:air".equals(blockName)
                    || "minecraft:cave_air".equals(blockName)
                    || "minecraft:void_air".equals(blockName)) {
                return 0;
            }
            String canonical = formatCanonicalStateKey(blockName, properties);
            Integer exact = exactStateLookup.get(canonical);
            if (exact != null) {
                return exact;
            }
            Integer base = baseBlockFallbackLookup.get(blockName);
            return base != null ? base : 0;
        }

        /**
         * Resolves a dense material ID to its stable {@link VclodCodec.MaterialKey} (zero atlas
         * UVs).
         */
        public VclodCodec.MaterialKeyLookup toMaterialKeyLookup() {
            return matId ->
                    (matId >= 0 && matId < materialKeys.size())
                            ? materialKeys.get(matId)
                            : VclodCodec.MaterialKey.SENTINEL;
        }

        /**
         * Resolves biome {@code (grassArgb, foliageArgb, waterArgb)} into {@code out3}, applying
         * deterministic vanilla swamp and dark-forest tint modifiers with zero MC class
         * dependencies.
         */
        public void resolveBiomeColors(String biomeId, int worldX, int worldZ, int[] out3) {
            BiomeColorEntry entry = biomeId != null ? biomesById.get(biomeId) : null;
            int grass = entry != null ? entry.grassArgb() : DEFAULT_GRASS_ARGB;
            int foliage = entry != null ? entry.foliageArgb() : DEFAULT_FOLIAGE_ARGB;
            int water = entry != null ? entry.waterArgb() : DEFAULT_WATER_ARGB;
            int flags = entry != null ? entry.biomeFlags() : 0;
            if ((flags & BIOME_FLAG_SWAMP) != 0) {
                double n = Math.sin(worldX * 0.0225) * Math.cos(worldZ * 0.0225);
                grass = n < -0.1 ? SWAMP_GRASS_DARK : SWAMP_GRASS_LIGHT;
            }
            if ((flags & BIOME_FLAG_DARK_FOREST) != 0) {
                int rgb = (((grass & 0xFEFEFE) + 0x28340A) >>> 1) & 0xFFFFFF;
                grass = 0xFF000000 | rgb;
            }
            out3[0] = 0xFF000000 | (grass & 0xFFFFFF);
            out3[1] = 0xFF000000 | (foliage & 0xFFFFFF);
            out3[2] = 0xFF000000 | (water & 0xFFFFFF);
        }

        private static String extractBaseBlockName(String canonicalKey) {
            int bracket = canonicalKey.indexOf('[');
            return bracket >= 0 ? canonicalKey.substring(0, bracket) : canonicalKey;
        }
    }

    /** Serializes a {@link BakedDictionary} into deterministic CRC32-protected binary bytes. */
    public static byte[] encode(BakedDictionary dict) {
        Objects.requireNonNull(dict, "dict");
        try {
            ByteArrayOutputStream bodyBaos =
                    new ByteArrayOutputStream(Math.max(4096, dict.states().size() * 48));
            DataOutputStream body = new DataOutputStream(bodyBaos);

            for (VclodCodec.MaterialKey matKey : dict.materialKeys()) {
                VclodCodec.MaterialKey safe =
                        matKey != null ? matKey : VclodCodec.MaterialKey.SENTINEL;
                writeUtf(body, safe.spriteKey());
                body.writeByte(safe.faceRole());
            }
            for (StateEntry s : dict.states()) {
                writeUtf(body, s.canonicalKey());
                body.writeLong(s.flags64());
                body.writeByte(s.lightEmission() & 0xF);
                body.writeByte(s.lodProfileId() & 0xF);
                body.writeByte(s.opaqueRatioU8() & 0xFF);
                body.writeByte(s.floraHeightAndRough() & 0xFF);
                body.writeByte(s.faceTintMask6() & 0x3F);
                for (int d = 0; d < 6; d++) {
                    body.writeShort(s.faceMat(d) & 0xFFFF);
                }
                body.writeInt(s.overlayMaterialId());
                body.writeInt(s.proxyArgb());
                body.writeLong(s.modelMask4x4x4());
                body.writeLong(s.macroCardSpec());
            }
            List<BiomeColorEntry> sortedBiomes = new ArrayList<>(dict.biomesById().values());
            sortedBiomes.sort((a, b) -> a.biomeId().compareTo(b.biomeId()));
            for (BiomeColorEntry b : sortedBiomes) {
                writeUtf(body, b.biomeId());
                body.writeInt(b.grassArgb());
                body.writeInt(b.foliageArgb());
                body.writeInt(b.waterArgb());
                body.writeInt(b.biomeFlags());
            }
            body.flush();
            byte[] bodyBytes = bodyBaos.toByteArray();

            CRC32 crc = new CRC32();
            crc.update(bodyBytes);
            int crcVal = (int) crc.getValue();

            ByteArrayOutputStream full = new ByteArrayOutputStream(40 + bodyBytes.length);
            DataOutputStream out = new DataOutputStream(full);
            out.writeInt(MAGIC);
            out.writeShort(FORMAT_VERSION);
            out.writeShort(dict.geometryEpoch() & 0xFFFF);
            out.writeLong(dict.modsetAndPackHash());
            out.writeLong(dict.opticalPolicyHash());
            out.writeInt(dict.materialKeys().size());
            out.writeInt(dict.states().size());
            out.writeInt(sortedBiomes.size());
            out.writeInt(crcVal);
            out.write(bodyBytes);
            out.flush();
            return full.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to encode BakeDictionary.bin", ex);
        }
    }

    /**
     * Decodes and CRC32-verifies {@code BakeDictionary.bin} bytes (optionally checking {@code
     * expectedModsetHash}).
     */
    public static BakedDictionary decode(byte[] bytes, Long expectedModsetHash) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length < 40) {
            throw new IllegalArgumentException("BakeDictionary.bin too short: " + bytes.length);
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int magic = in.readInt();
            if (magic != MAGIC) {
                throw new IllegalArgumentException(
                        "Invalid BakeDictionary.bin magic: 0x" + Integer.toHexString(magic));
            }
            int version = in.readUnsignedShort();
            if (version != FORMAT_VERSION) {
                throw new IllegalArgumentException(
                        "Unsupported BakeDictionary.bin version: " + version);
            }
            int geomEpoch = in.readUnsignedShort();
            long modsetHash = in.readLong();
            long opticalHash = in.readLong();
            int matCount = in.readInt();
            int stateCount = in.readInt();
            int biomeCount = in.readInt();
            int expectedCrc = in.readInt();
            if (matCount < 0
                    || stateCount < 0
                    || biomeCount < 0
                    || matCount > 1_000_000
                    || stateCount > 2_000_000
                    || biomeCount > 100_000) {
                throw new IllegalArgumentException("Corrupt BakeDictionary.bin header counts");
            }
            if (expectedModsetHash != null && expectedModsetHash != modsetHash) {
                throw new IllegalArgumentException(
                        "BakeDictionary.bin modset/pack hash mismatch: expected="
                                + expectedModsetHash
                                + ", actual="
                                + modsetHash);
            }
            CRC32 crc = new CRC32();
            crc.update(bytes, 40, bytes.length - 40);
            int actualCrc = (int) crc.getValue();
            if (actualCrc != expectedCrc) {
                throw new IllegalArgumentException("BakeDictionary.bin CRC32 mismatch");
            }

            List<VclodCodec.MaterialKey> matKeys = new ArrayList<>(matCount);
            for (int i = 0; i < matCount; i++) {
                String spriteKey = readUtf(in);
                byte faceRole = in.readByte();
                matKeys.add(new VclodCodec.MaterialKey(spriteKey, faceRole));
            }
            List<StateEntry> states = new ArrayList<>(stateCount);
            for (int i = 0; i < stateCount; i++) {
                String key = readUtf(in);
                long flags64 = in.readLong();
                int emit = in.readUnsignedByte() & 0xF;
                int prof = in.readUnsignedByte() & 0xF;
                int opU8 = in.readUnsignedByte();
                int floraHr = in.readUnsignedByte();
                int faceTintMask6 = in.readUnsignedByte() & 0x3F;
                int[] faceMat6 = new int[6];
                for (int d = 0; d < 6; d++) {
                    faceMat6[d] = in.readUnsignedShort();
                }
                int ovlMat = in.readInt();
                int argb = in.readInt();
                long modelMask = in.readLong();
                long cardSpec = in.readLong();
                states.add(
                        new StateEntry(
                                key,
                                flags64,
                                emit,
                                prof,
                                opU8,
                                faceMat6,
                                faceTintMask6,
                                ovlMat,
                                argb,
                                floraHr,
                                modelMask,
                                cardSpec));
            }
            List<BiomeColorEntry> biomes = new ArrayList<>(biomeCount);
            for (int i = 0; i < biomeCount; i++) {
                String bId = readUtf(in);
                int g = in.readInt();
                int f = in.readInt();
                int w = in.readInt();
                int bFlags = in.readInt();
                biomes.add(new BiomeColorEntry(bId, g, f, w, bFlags));
            }
            return new BakedDictionary(geomEpoch, modsetHash, opticalHash, matKeys, states, biomes);
        } catch (IOException ex) {
            throw new IllegalArgumentException(
                    "Corrupt BakeDictionary.bin stream: " + ex.getMessage(), ex);
        }
    }

    private static void writeUtf(DataOutputStream out, String s) throws IOException {
        byte[] utf = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf.length);
        out.write(utf);
    }

    private static String readUtf(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 1_048_576) {
            throw new IOException("Invalid UTF string length: " + len);
        }
        byte[] buf = new byte[len];
        in.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }

    /** Convenience copy helper for tests asserting deterministic encoding. */
    static int[] copyInts(int[] src) {
        return src != null ? Arrays.copyOf(src, src.length) : new int[0];
    }
}
