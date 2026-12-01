package dev.voxelc.core.shader;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Cache identity for one compiled shader artifact (Spec FR-1 disk double cache).
 *
 * <p>Two compilations share a cache entry only when every input that can change the produced
 * SPIR-V/GLSL agrees:
 * <ul>
 *   <li>{@code slangBuildTag} — a compiler upgrade invalidates everything,</li>
 *   <li>{@code target} and {@code profile} — SPIR-V 1.5 vs GLSL 460 produce different output,</li>
 *   <li>{@code defines} — per-pass macros such as {@code LARRABEE_OPAQUE_ONLY},</li>
 *   <li>{@code sourceDigest} — SHA-256 over every shader source that can be reached,</li>
 *   <li>{@code gpuIdentity} — vendor/driver/{@code pipelineCacheUUID}, since drivers legitimately
 *       produce different binaries for identical input,</li>
 *   <li>{@code moduleName} and {@code entryPoint} — <b>a GLSL artifact is only meaningful together
 *       with the stage it was emitted for.</b> Omitting the entry point made
 *       {@code resolve -> vertexMain} and {@code resolve -> fragmentMain} collide, so one launch
 *       could serve vertex GLSL to the fragment pipeline and lose the device (see the class note in
 *       {@link SlangShaderCompiler} and the 2026-12-01 crash).</li>
 * </ul>
 *
 * <p>{@code defines} is held in a sorted map so insertion order can never split a cache entry.
 *
 * @param slangBuildTag Slang compiler build tag
 * @param target        compilation target name (e.g. {@code SPIRV})
 * @param profile       target profile (e.g. {@code spirv_1_5})
 * @param defines       preprocessor defines, normalised to sorted-key order
 * @param sourceDigest  lowercase hex SHA-256 over the shader sources
 * @param gpuIdentity   stable GPU/driver identity string
 * @param moduleName    classpath-relative module name (e.g. {@code "resolve"})
 * @param entryPoint    entry point function the artifact was built from
 */
public record ShaderCacheKey(
        String slangBuildTag,
        String target,
        String profile,
        Map<String, String> defines,
        String sourceDigest,
        String gpuIdentity,
        String moduleName,
        String entryPoint) {

    /**
     * Version of the on-disk artifact format; bump to invalidate every existing entry.
     *
     * <p>Bumped to 2 when {@code moduleName}/{@code entryPoint} joined the key: entries written by
     * schema 1 cannot be trusted, because an unknown subset of them holds the wrong stage's GLSL.
     */
    public static final int SCHEMA_VERSION = 2;

    public ShaderCacheKey {
        slangBuildTag = requireText("slangBuildTag", slangBuildTag);
        target = requireText("target", target);
        profile = requireText("profile", profile);
        sourceDigest = requireText("sourceDigest", sourceDigest);
        gpuIdentity = requireText("gpuIdentity", gpuIdentity);
        moduleName = requireText("moduleName", moduleName);
        entryPoint = requireText("entryPoint", entryPoint);
        Objects.requireNonNull(defines, "defines");
        // Map.copyOf does NOT sort: it returns an immutable map with a per-JVM salted iteration
        // order. Using it here would make canonicalForm() stable within one run but random across
        // launches, silently invalidating the entire on-disk cache on every restart.
        defines = Collections.unmodifiableSortedMap(new TreeMap<>(defines));
    }

    /**
     * Builds a key for one compiled artifact.
     *
     * <p>This is the only supported way to build a key: the entry point is part of the identity, and
     * a factory that could omit it would reintroduce the vertex/fragment collision that lost the
     * device on 2026-12-01.
     *
     * @param slangBuildTag Slang compiler build tag
     * @param target        compilation target name
     * @param profile       target profile
     * @param defines       preprocessor defines
     * @param sourceDigest  lowercase hex SHA-256 over the shader sources
     * @param gpuIdentity   stable GPU/driver identity string
     * @param moduleName    classpath-relative module name
     * @param entryPoint    entry point the artifact was compiled from
     * @return immutable cache key
     */
    public static ShaderCacheKey forArtifact(
            String slangBuildTag,
            String target,
            String profile,
            Map<String, String> defines,
            String sourceDigest,
            String gpuIdentity,
            String moduleName,
            String entryPoint) {
        return new ShaderCacheKey(slangBuildTag, target, profile, defines, sourceDigest, gpuIdentity,
                moduleName, entryPoint);
    }

    /**
     * Renders this key as a canonical, order-stable string.
     *
     * <p>Used both as the hash input and in diagnostic logs, so it must not depend on map iteration
     * order or locale.
     *
     * @return canonical key text
     */
    public String canonicalForm() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("schema=").append(SCHEMA_VERSION);
        sb.append("|slang=").append(slangBuildTag);
        sb.append("|target=").append(target);
        sb.append("|profile=").append(profile);
        sb.append("|gpu=").append(gpuIdentity);
        sb.append("|src=").append(sourceDigest);
        sb.append("|module=").append(moduleName);
        sb.append("|entry=").append(entryPoint);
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
     * Normalises a raw GPU presence into a whitespace-free identity token.
     *
     * @param vendorId device vendor id
     * @param deviceId device id
     * @param driverVersion packed driver version
     * @param pipelineCacheUuid short hex pipeline-cache UUID, or {@code null}
     * @return identity string such as {@code vendor=0x10de;device=0x1b81;driver=0x...;uuid=...}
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
