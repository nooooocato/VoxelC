package dev.voxelc.compiler.cache;

import dev.voxelc.compiler.api.VirtualShaderOverlay;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Cache identity for one compiled shader artifact.
 *
 * <p>Includes {@code compilerBuildTag}, {@code target}, {@code profile}, {@code capabilities},
 * {@code defines}, {@code sourceDigest}, {@code overlayDigest}, {@code gpuIdentity},
 * {@code moduleName}, {@code entryPoint}, {@code optimizationLevel}, and {@code matrixLayout}.
 *
 * @param compilerBuildTag  compiler build tag
 * @param target            compilation target name (e.g. {@code SPIRV})
 * @param profile           target profile (e.g. {@code spirv_1_5})
 * @param capabilities      compiler capability atoms in canonical order
 * @param defines           preprocessor defines, normalized to sorted-key order
 * @param sourceDigest      lowercase hex SHA-256 over the base shader sources
 * @param overlayDigest     lowercase hex SHA-256 over any virtual overlay sources
 * @param gpuIdentity       stable GPU/driver identity string
 * @param moduleName        classpath-relative module name (e.g. {@code "resolve"})
 * @param entryPoint        entry point function the artifact was built from
 * @param optimizationLevel compiler optimization level (e.g. {@code DEFAULT})
 * @param matrixLayout      compiler matrix layout (e.g. {@code COLUMN_MAJOR})
 */
public record ShaderCacheKey(
        String compilerBuildTag,
        String target,
        String profile,
        List<String> capabilities,
        Map<String, String> defines,
        String sourceDigest,
        String overlayDigest,
        String gpuIdentity,
        String moduleName,
        String entryPoint,
        String optimizationLevel,
        String matrixLayout) {

    /** Version of the on-disk artifact format; bumped to 4 for optimization level + matrix layout + SHA-256 payload digest. */
    public static final int SCHEMA_VERSION = 4;

    public ShaderCacheKey {
        compilerBuildTag = requireText("compilerBuildTag", compilerBuildTag);
        target = requireText("target", target);
        profile = requireText("profile", profile);
        capabilities = List.copyOf(Objects.requireNonNull(capabilities, "capabilities"));
        Objects.requireNonNull(defines, "defines");
        defines = Collections.unmodifiableSortedMap(new TreeMap<>(defines));
        sourceDigest = requireText("sourceDigest", sourceDigest);
        overlayDigest = requireText("overlayDigest", overlayDigest);
        gpuIdentity = requireText("gpuIdentity", gpuIdentity);
        moduleName = requireText("moduleName", moduleName);
        entryPoint = requireText("entryPoint", entryPoint);
        optimizationLevel = requireText("optimizationLevel", optimizationLevel);
        matrixLayout = requireText("matrixLayout", matrixLayout);
    }

    /**
     * Builds a key for one compiled artifact including optimization level and matrix layout.
     *
     * @param compilerBuildTag  compiler build tag
     * @param target            compilation target name
     * @param profile           target profile
     * @param capabilities      compiler capability atoms
     * @param defines           preprocessor defines
     * @param sourceDigest      lowercase hex SHA-256 over base shader sources
     * @param overlayDigest     lowercase hex SHA-256 over virtual overlay sources
     * @param gpuIdentity       stable GPU/driver identity string
     * @param moduleName        classpath-relative module name
     * @param entryPoint        entry point function name
     * @param optimizationLevel compiler optimization level name
     * @param matrixLayout      compiler matrix layout name
     * @return immutable cache key
     */
    public static ShaderCacheKey forArtifact(
            String compilerBuildTag,
            String target,
            String profile,
            List<String> capabilities,
            Map<String, String> defines,
            String sourceDigest,
            String overlayDigest,
            String gpuIdentity,
            String moduleName,
            String entryPoint,
            String optimizationLevel,
            String matrixLayout) {
        return new ShaderCacheKey(
                compilerBuildTag,
                target,
                profile,
                capabilities,
                defines,
                sourceDigest,
                overlayDigest,
                gpuIdentity,
                moduleName,
                entryPoint,
                optimizationLevel,
                matrixLayout);
    }

    /**
     * Builds a key for one compiled artifact with default optimization level and matrix layout.
     *
     * @param compilerBuildTag compiler build tag
     * @param target           compilation target name
     * @param profile          target profile
     * @param capabilities     compiler capability atoms
     * @param defines          preprocessor defines
     * @param sourceDigest     lowercase hex SHA-256 over base shader sources
     * @param overlayDigest    lowercase hex SHA-256 over virtual overlay sources
     * @param gpuIdentity      stable GPU/driver identity string
     * @param moduleName       classpath-relative module name
     * @param entryPoint       entry point function name
     * @return immutable cache key
     */
    public static ShaderCacheKey forArtifact(
            String compilerBuildTag,
            String target,
            String profile,
            List<String> capabilities,
            Map<String, String> defines,
            String sourceDigest,
            String overlayDigest,
            String gpuIdentity,
            String moduleName,
            String entryPoint) {
        return forArtifact(
                compilerBuildTag,
                target,
                profile,
                capabilities,
                defines,
                sourceDigest,
                overlayDigest,
                gpuIdentity,
                moduleName,
                entryPoint,
                "DEFAULT",
                "COLUMN_MAJOR");
    }

    /**
     * Convenience overload with empty capabilities and empty virtual overlay digest.
     *
     * @param compilerBuildTag compiler build tag
     * @param target           compilation target name
     * @param profile          target profile
     * @param defines          preprocessor defines
     * @param sourceDigest     lowercase hex SHA-256 over base shader sources
     * @param gpuIdentity      stable GPU/driver identity string
     * @param moduleName       classpath-relative module name
     * @param entryPoint       entry point function name
     * @return immutable cache key
     */
    public static ShaderCacheKey forArtifact(
            String compilerBuildTag,
            String target,
            String profile,
            Map<String, String> defines,
            String sourceDigest,
            String gpuIdentity,
            String moduleName,
            String entryPoint) {
        return forArtifact(
                compilerBuildTag,
                target,
                profile,
                List.of(),
                defines,
                sourceDigest,
                VirtualShaderOverlay.empty().contentDigest(),
                gpuIdentity,
                moduleName,
                entryPoint);
    }

    /**
     * Renders this key as a canonical, order-stable string.
     *
     * @return canonical key text
     */
    public String canonicalForm() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("schema=").append(SCHEMA_VERSION);
        sb.append("|compiler=").append(compilerBuildTag);
        sb.append("|target=").append(target);
        sb.append("|profile=").append(profile);
        sb.append("|caps=").append(String.join(",", capabilities));
        sb.append("|gpu=").append(gpuIdentity);
        sb.append("|src=").append(sourceDigest);
        sb.append("|overlay=").append(overlayDigest);
        sb.append("|module=").append(moduleName);
        sb.append("|entry=").append(entryPoint);
        sb.append("|opt=").append(optimizationLevel);
        sb.append("|matrix=").append(matrixLayout);
        sb.append("|defines=");
        boolean first = true;
        for (Map.Entry<String, String> entry : defines.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    /**
     * Returns the artifact file name: lowercase hex SHA-256 of {@link #canonicalForm()}.
     *
     * @return 64-character hex digest with no extension
     */
    public String artifactId() {
        return sha256Hex(canonicalForm());
    }

    /**
     * Computes a lowercase hex SHA-256 digest of {@code text}.
     *
     * @param text input text
     * @return 64-character hex digest
     */
    public static String sha256Hex(String text) {
        return HexFormat.of().formatHex(sha256Bytes(text.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Computes the raw SHA-256 digest of {@code bytes}.
     *
     * @param bytes input bytes
     * @return 32-byte digest
     */
    public static byte[] sha256Bytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }

    /**
     * Normalizes a raw GPU presence into a whitespace-free identity token.
     *
     * @param vendorId          device vendor id
     * @param deviceId          device id
     * @param driverVersion     packed driver version
     * @param pipelineCacheUuid short hex pipeline-cache UUID, or {@code null}
     * @return identity string
     */
    public static String gpuIdentity(long vendorId, long deviceId, long driverVersion, String pipelineCacheUuid) {
        return String.format(Locale.ROOT, "vendor=0x%04x;device=0x%04x;driver=0x%08x;uuid=%s",
                vendorId & 0xFFFF, deviceId & 0xFFFF, driverVersion & 0xFFFFFFFFL,
                pipelineCacheUuid == null || pipelineCacheUuid.isBlank() ? "none" : pipelineCacheUuid);
    }

    private static String requireText(String name, String value) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
