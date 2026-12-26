package dev.voxelc.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Closed compile-time catalog ({@code COUNT <= 64}) of all scalar VoxelC configuration keys.
 * Ordinals index directly into {@link ConfigTable}'s primitive arrays and 64-bit masks.
 */
public enum ConfigKey {
    VIEW_MODE(
            "viewMode",
            null,
            Kind.ENUM,
            DebugViewMode.SHADED.ordinal(),
            0,
            DebugViewMode.values().length - 1,
            ReloadImpact.NONE,
            Layers.SESSION_ONLY,
            false),
    SUPPRESS_VANILLA_FULL_BLOCKS(
            "suppressVanillaFullBlocks",
            null,
            Kind.BOOL,
            0,
            0,
            1,
            ReloadImpact.NONE,
            Layers.SESSION_ONLY,
            false),
    DETAILED_F3_MODE(
            "detailedF3Mode",
            null,
            Kind.BOOL,
            0,
            0,
            1,
            ReloadImpact.NONE,
            Layers.SESSION_ONLY,
            false),
    TWO_PHASE_HIZ_ENABLED(
            "twoPhaseHiZEnabled",
            "render.twoPhaseHiZEnabled",
            Kind.BOOL,
            1,
            0,
            1,
            ReloadImpact.NONE,
            Layers.RUNTIME,
            false),
    MAX_FRUSTUM_DISTANCE(
            "maxFrustumDistance",
            "render.maxFrustumDistance",
            Kind.INT,
            128,
            2,
            256,
            ReloadImpact.NONE,
            Layers.SOLVER_RUNTIME,
            false),
    OUT_OF_FRUSTUM_RETENTION_DISTANCE(
            "outOfFrustumRetentionDistance",
            "render.outOfFrustumRetentionDistance",
            Kind.INT,
            128,
            0,
            256,
            ReloadImpact.NONE,
            Layers.SOLVER_RUNTIME,
            false),
    MAX_UPLOADS_PER_FRAME(
            "maxUploadsPerFrame",
            "render.maxUploadsPerFrame",
            Kind.INT,
            16,
            1,
            256,
            ReloadImpact.NONE,
            Layers.RUNTIME,
            false),
    MAX_SETUP_QUADS(
            "maxSetupQuads",
            "render.maxSetupQuads",
            Kind.INT,
            2_097_152,
            1,
            4_194_304,
            ReloadImpact.NONE,
            Layers.SOLVER_RUNTIME,
            false),
    NEAR_EPSILON(
            "nearEpsilon",
            "render.nearEpsilon",
            Kind.FLOAT,
            fBits(0.05f),
            fBits(0.001f),
            fBits(1.0f),
            ReloadImpact.NONE,
            Layers.RUNTIME,
            true),
    BOB_MARGIN(
            "bobMargin",
            "render.bobMargin",
            Kind.FLOAT,
            fBits(0.15f),
            fBits(0.0f),
            fBits(1.0f),
            ReloadImpact.NONE,
            Layers.RUNTIME,
            false),
    CUTOUT_LOD_ENABLED(
            "cutoutLodEnabled",
            "lod.cutoutLodEnabled",
            Kind.BOOL,
            1,
            0,
            1,
            ReloadImpact.NONE,
            Layers.RUNTIME,
            false),
    QUALITY_ERROR_PX(
            "qualityErrorPx",
            "quality.errorPx",
            Kind.FLOAT,
            fBits(1.5f),
            fBits(0.25f),
            fBits(8.0f),
            ReloadImpact.NONE,
            Layers.SOLVER_RUNTIME,
            false),
    SAMPLER_MIP_LOD_BIAS(
            "samplerMipLodBias",
            "sampler.mipLodBias",
            Kind.FLOAT,
            fBits(0.0f),
            fBits(-2.0f),
            fBits(2.0f),
            ReloadImpact.SAMPLER,
            Layers.PACK_RUNTIME,
            false),
    SAMPLER_MAX_ANISOTROPY(
            "samplerMaxAnisotropy",
            "sampler.maxAnisotropy",
            Kind.INT,
            4,
            1,
            16,
            ReloadImpact.SAMPLER,
            Layers.RUNTIME,
            false),
    MICRO_LOD_SCALE(
            "microLodScale",
            "microLod.scale",
            Kind.FLOAT,
            fBits(1.0f),
            fBits(0.25f),
            fBits(4.0f),
            ReloadImpact.NONE,
            Layers.PACK_RUNTIME,
            false),
    CLIPMAP_LOD_SCALE(
            "clipmapLodScale",
            "clipmapLod.scale",
            Kind.FLOAT,
            fBits(1.0f),
            fBits(0.25f),
            fBits(4.0f),
            ReloadImpact.NONE,
            Layers.PACK_RUNTIME,
            false),
    CLIPMAP_MAX_LOD(
            "clipmapMaxLod",
            "clipmapLod.maxLod",
            Kind.INT,
            4,
            0,
            4,
            ReloadImpact.NONE,
            Layers.SOLVER_RUNTIME,
            false),
    CLIPMAP_DISABLE_VANILLA_FOG(
            "clipmapDisableVanillaFog",
            "clipmapLod.disableVanillaFog",
            Kind.BOOL,
            1,
            0,
            1,
            ReloadImpact.NONE,
            Layers.RUNTIME,
            false),
    QUAD_ARENA_CAPACITY_SLOTS(
            "quadArenaCapacitySlots",
            "arena.quadCapacitySlots",
            Kind.INT,
            4_194_304,
            1,
            67_108_864,
            ReloadImpact.ARENA,
            Layers.SOLVER_STARTUP,
            false),
    MAX_RESIDENT_SECTIONS(
            "maxResidentSections",
            "arena.maxResidentSections",
            Kind.INT,
            16_384,
            1,
            262_144,
            ReloadImpact.ARENA,
            Layers.SOLVER_STARTUP,
            false),
    MESHER_THREADS(
            "mesherThreads",
            "threading.mesherThreads",
            Kind.INT,
            3,
            1,
            64,
            ReloadImpact.ARENA,
            Layers.STARTUP,
            false),
    MAX_QUEUED_SECTIONS(
            "maxQueuedSections",
            "threading.maxQueuedSections",
            Kind.INT,
            1024,
            128,
            8192,
            ReloadImpact.ARENA,
            Layers.STARTUP,
            false),
    TEXTURE_ENCODE_THREADS(
            "textureEncodeThreads",
            "threading.textureEncodeThreads",
            Kind.INT,
            3,
            1,
            64,
            ReloadImpact.ARENA,
            Layers.STARTUP,
            false),
    ENABLE_STREAMING_TEXTURE_COMPILE(
            "enableStreamingTextureCompile",
            "texture.enableStreamingCompile",
            Kind.BOOL,
            1,
            0,
            1,
            ReloadImpact.ARENA,
            Layers.STARTUP,
            false),
    HORIZON_MAX_DISTANCE(
            "horizonMaxDistance",
            "render.horizonMaxDistance",
            Kind.INT,
            256,
            2,
            2048,
            ReloadImpact.POLICY,
            Layers.SOLVER_RUNTIME,
            false),
    LOD_PRESET(
            "lodPreset",
            "lod.preset",
            Kind.INT,
            1,
            0,
            4,
            ReloadImpact.POLICY,
            Layers.SOLVER_RUNTIME,
            false),
    HORIZON_BACKEND_MODE(
            "horizonBackendMode",
            "lod.horizonBackendMode",
            Kind.INT,
            1,
            0,
            2,
            ReloadImpact.POLICY,
            Layers.RUNTIME,
            false),
    VEGETATION_QUALITY(
            "vegetationQuality",
            "lod.vegetationQuality",
            Kind.INT,
            1,
            0,
            2,
            ReloadImpact.POLICY,
            Layers.SOLVER_RUNTIME,
            false),
    LOD_FINE_1M_DISK_CAP_MIB(
            "lodFine1mDiskCapMib",
            "lod.fine1mDiskCapMib",
            Kind.INT,
            256,
            128,
            4096,
            ReloadImpact.POLICY,
            Layers.RUNTIME,
            false);

    public enum Kind {
        INT,
        FLOAT,
        BOOL,
        ENUM
    }

    public static final int LAYER_BUILTIN = 0, LAYER_SOLVER = 1, LAYER_PACK = 2, LAYER_CURATOR = 3;
    public static final int LAYER_USER = 4, LAYER_JVM = 5, LAYER_SESSION = 6, LAYER_COUNT = 7;

    private static final class Layers {
        static final byte SESSION_ONLY = (1 << LAYER_BUILTIN) | (1 << LAYER_SESSION);
        static final byte STARTUP =
                (1 << LAYER_BUILTIN) | (1 << LAYER_CURATOR) | (1 << LAYER_USER) | (1 << LAYER_JVM);
        static final byte SOLVER_STARTUP = (byte) (STARTUP | (1 << LAYER_SOLVER));
        static final byte RUNTIME = (byte) (STARTUP | (1 << LAYER_SESSION));
        static final byte SOLVER_RUNTIME = (byte) (RUNTIME | (1 << LAYER_SOLVER));
        static final byte PACK_RUNTIME = (byte) (RUNTIME | (1 << LAYER_PACK));
    }

    private static final ConfigKey[] VALUES = values();
    private static final DebugViewMode[] VIEW_MODES = DebugViewMode.values();
    public static final int COUNT = VALUES.length;
    public static final long ALL_KEYS_MASK = allKeysMask(COUNT);
    public static final long ARENA_MASK = maskForImpact(ReloadImpact.ARENA);
    public static final long REMESH_MASK = maskForImpact(ReloadImpact.REMESH);
    public static final long SAMPLER_MASK = maskForImpact(ReloadImpact.SAMPLER);
    public static final long POLICY_MASK = maskForImpact(ReloadImpact.POLICY);
    public static final long PACK_WRITABLE_MASK = maskForLayer(LAYER_PACK);
    public static final long SESSION_WRITABLE_MASK = maskForLayer(LAYER_SESSION);
    public static final long STARTUP_ONLY_MASK = ALL_KEYS_MASK & ~SESSION_WRITABLE_MASK;

    private static final Map<String, ConfigKey> BY_API_KEY = buildIndex(true);
    private static final Map<String, ConfigKey> BY_JSON_PATH = buildIndex(false);

    private final String apiKey, jsonPath;
    private final Kind kind;
    private final int defaultBits, minBits, maxBits;
    private final ReloadImpact impact;
    private final byte layerMask;
    private final boolean minExclusive;

    ConfigKey(
            String apiKey,
            String jsonPath,
            Kind kind,
            int defaultBits,
            int minBits,
            int maxBits,
            ReloadImpact impact,
            byte layerMask,
            boolean minExclusive) {
        this.apiKey = apiKey;
        this.jsonPath = jsonPath;
        this.kind = kind;
        this.defaultBits = defaultBits;
        this.minBits = minBits;
        this.maxBits = maxBits;
        this.impact = impact;
        this.layerMask = layerMask;
        this.minExclusive = minExclusive;
    }

    public String apiKey() {
        return apiKey;
    }

    public String jsonPath() {
        return jsonPath;
    }

    public Kind kind() {
        return kind;
    }

    public int defaultBits() {
        return defaultBits;
    }

    public int minBits() {
        return minBits;
    }

    public int maxBits() {
        return maxBits;
    }

    public ReloadImpact impact() {
        return impact;
    }

    public byte layerMask() {
        return layerMask;
    }

    public boolean minExclusive() {
        return minExclusive;
    }

    public long bit() {
        return 1L << ordinal();
    }

    public boolean isAllowedInLayer(int layer) {
        return layer >= 0 && layer < LAYER_COUNT && (layerMask & (1 << layer)) != 0;
    }

    public boolean isSessionMutable() {
        return isAllowedInLayer(LAYER_SESSION);
    }

    public boolean isStartupOnly() {
        return !isSessionMutable();
    }

    public boolean isPersistable() {
        return jsonPath != null;
    }

    public int defaultInt() {
        return defaultBits;
    }

    public float defaultFloat() {
        return Float.intBitsToFloat(defaultBits);
    }

    public boolean defaultBool() {
        return defaultBits != 0;
    }

    public DebugViewMode defaultViewMode() {
        return VIEW_MODES[defaultBits];
    }

    /** Canonicalizes raw bits ({@code -0.0f -> +0.0f} for floats, {@code 0/1} for booleans). */
    public int canonicalizeBits(int rawBits) {
        return switch (kind) {
            case FLOAT -> {
                float f = Float.intBitsToFloat(rawBits);
                yield f == 0.0f ? 0 : Float.floatToRawIntBits(f);
            }
            case BOOL -> rawBits != 0 ? 1 : 0;
            case INT, ENUM -> rawBits;
        };
    }

    /** Validates and canonicalizes raw bits against this key's type and bounds. */
    public int validateRawBits(int rawBits) {
        int c = canonicalizeBits(rawBits);
        if (kind == Kind.INT || kind == Kind.ENUM) {
            if (c < minBits || c > maxBits) {
                throw new IllegalArgumentException(
                        apiKey + " must be in [" + minBits + ", " + maxBits + "], got " + c);
            }
        } else if (kind == Kind.FLOAT) {
            float f = Float.intBitsToFloat(c),
                    lo = Float.intBitsToFloat(minBits),
                    hi = Float.intBitsToFloat(maxBits);
            if (!Float.isFinite(f) || (minExclusive ? f <= lo : f < lo) || f > hi) {
                throw new IllegalArgumentException(apiKey + " out of range: " + f);
            }
        }
        return c;
    }

    public static ConfigKey byOrdinal(int ordinal) {
        return VALUES[ordinal];
    }

    public static ConfigKey byApiKey(String apiKey) {
        return apiKey == null ? null : BY_API_KEY.get(apiKey);
    }

    public static ConfigKey byJsonPath(String jsonPath) {
        return jsonPath == null ? null : BY_JSON_PATH.get(jsonPath);
    }

    private static int fBits(float v) {
        return v == 0.0f ? 0 : Float.floatToRawIntBits(v);
    }

    /** Computes an unsigned bitmask of the lowest {@code count} keys without shift-wrap at 64. */
    static long allKeysMask(int count) {
        return count <= 0 ? 0L : (count >= Long.SIZE ? -1L : (1L << count) - 1L);
    }

    private static long maskForImpact(ReloadImpact impact) {
        long m = 0L;
        for (ConfigKey k : VALUES) {
            if (k.impact == impact) {
                m |= k.bit();
            }
        }
        return m;
    }

    private static long maskForLayer(int layer) {
        long m = 0L;
        for (ConfigKey k : VALUES) {
            if (k.isAllowedInLayer(layer)) {
                m |= k.bit();
            }
        }
        return m;
    }

    private static Map<String, ConfigKey> buildIndex(boolean api) {
        Map<String, ConfigKey> map = new LinkedHashMap<>();
        for (ConfigKey k : VALUES) {
            String key = api ? k.apiKey : k.jsonPath;
            if (key != null) {
                map.put(key, k);
            }
        }
        return Map.copyOf(map);
    }
}
