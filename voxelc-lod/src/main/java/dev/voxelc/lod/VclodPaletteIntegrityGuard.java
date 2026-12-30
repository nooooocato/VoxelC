package dev.voxelc.lod;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Pure stateless integrity guard for {@code .vclod} v5 material palettes and production
 * palette-adapter readiness.
 *
 * <p>Enforces two invariants across codec, flusher, decoder, disk cache, and offline baker paths:
 *
 * <ul>
 *   <li>Unconditional rejection of non-empty voxel pages whose entire material palette collapses to
 *       {@link VclodCodec.MaterialKey#SENTINEL} ({@code palCount <= 1 && vqCount > 0}) while
 *       preserving empty pages / buried-solid stubs ({@code vqCount == 0}) and multi-entry pages
 *       with a single unresolved fallback entry.
 *   <li>Explicit production strict-mode verification that a non-zero {@code resourcePackHash} and
 *       non-identity {@link VclodCodec.MaterialKeyLookup} / {@link VclodCodec.MaterialIdResolver}
 *       are installed before any disk flush, RMW merge, rollup, or disk read.
 * </ul>
 */
public final class VclodPaletteIntegrityGuard {

    private VclodPaletteIntegrityGuard() {}

    /** Returns {@code true} iff {@code key} is non-null and carries a non-empty sprite key. */
    public static boolean isMaterialKeyValid(VclodCodec.MaterialKey key) {
        return key != null && !key.spriteKey().isEmpty();
    }

    /**
     * Returns {@code true} iff a production-grade palette adapter is installed (non-zero {@code
     * resourcePackHash} and neither lookup nor resolver is the test-only {@code IDENTITY_*}
     * fallback).
     */
    public static boolean isProductionPaletteAdapterReady(
            long resourcePackHash,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.MaterialIdResolver idResolver) {
        return resourcePackHash != 0L
                && keyLookup != null
                && idResolver != null
                && keyLookup != VclodCodec.IDENTITY_KEY_LOOKUP
                && idResolver != VclodCodec.IDENTITY_ID_RESOLVER;
    }

    /**
     * Returns {@code true} iff disk persistence / decode is permitted under {@code requireAdapter}.
     */
    public static boolean isPaletteAdapterPermitted(
            boolean requireAdapter,
            long resourcePackHash,
            VclodCodec.MaterialKeyLookup keyLookup,
            VclodCodec.MaterialIdResolver idResolver) {
        return !requireAdapter
                || isProductionPaletteAdapterReady(resourcePackHash, keyLookup, idResolver);
    }

    /**
     * Validates that an offline {@link BakeDictionaryCodec.BakedDictionary} carries a non-zero
     * optical policy hash and at least one non-sentinel material key before baking {@code
     * .vclod-inbox} pages.
     */
    public static void requireValidBakeDictionary(BakeDictionaryCodec.BakedDictionary dict) {
        if (dict == null) {
            throw new IllegalArgumentException("Offline baker requires a non-null BakeDictionary");
        }
        if (dict.opticalPolicyHash() == 0L) {
            throw new IllegalArgumentException(
                    "Offline baker refuses zero opticalPolicyHash in BakeDictionary");
        }
        for (VclodCodec.MaterialKey key : dict.materialKeys()) {
            if (isMaterialKeyValid(key)) {
                return;
            }
        }
        throw new IllegalArgumentException(
                "Offline baker refuses [SENTINEL]-only BakeDictionary material palette");
    }

    /**
     * Returns {@code true} iff a non-empty voxel payload ({@code voxelQuadCount > 0}) has only the
     * {@code [SENTINEL]} palette slot ({@code palCount <= 1}).
     */
    public static boolean isSentinelOnlyNonEmptyVoxelPage(int palCount, int voxelQuadCount) {
        return palCount <= 1 && voxelQuadCount > 0;
    }

    /** Rejects encoding a non-empty voxel page whose palette contains only {@code [SENTINEL]}. */
    public static void validateEncodedVoxelPalette(int palCount, int totalVoxelQuads) {
        if (isSentinelOnlyNonEmptyVoxelPage(palCount, totalVoxelQuads)) {
            throw new IllegalArgumentException(
                    "Refusing to encode .vclod v5 page: all "
                            + totalVoxelQuads
                            + " voxel quad(s) resolved to [SENTINEL] (palCount="
                            + palCount
                            + ")");
        }
    }

    /** Rejects decoding a tampered/legacy non-empty voxel page with a sentinel-only palette. */
    public static void validateDecodedVoxelPalette(int palCount, int voxelQuadCount) {
        if (isSentinelOnlyNonEmptyVoxelPage(palCount, voxelQuadCount)) {
            throw new IllegalArgumentException(
                    "Rejecting corrupt .vclod v5 page: "
                            + voxelQuadCount
                            + " voxel quad(s) with [SENTINEL]-only material palette (palCount="
                            + palCount
                            + ")");
        }
    }

    /**
     * Returns {@code true} iff {@code nodes} contains at least one voxel quad and every material ID
     * across the page resolves to {@code 0}, {@code null}, or {@link
     * VclodCodec.MaterialKey#SENTINEL} under {@code keyLookup} (i.e. encoding would yield {@code
     * palCount == 1 && vqCount > 0}).
     */
    public static boolean isAllSentinelVoxelPage(
            List<VclodV5Codec.PageNodeEntry> nodes, VclodCodec.MaterialKeyLookup keyLookup) {
        if (nodes == null || nodes.isEmpty()) {
            return false;
        }
        VclodCodec.MaterialKeyLookup lookup =
                keyLookup != null ? keyLookup : VclodCodec.IDENTITY_KEY_LOOKUP;
        boolean hasVoxelQuad = false;
        boolean hasValidMaterial = false;
        for (int i = 0, n = nodes.size(); i < n; i++) {
            VclodV5Codec.PageNodeEntry node = nodes.get(i);
            if (node == null) {
                continue;
            }
            int[] vq = node.packedVoxelQuads();
            if (vq.length >= 2) {
                hasVoxelQuad = true;
                if (!hasValidMaterial) {
                    for (int q = 0; q + 1 < vq.length; q += 2) {
                        int matId = vq[q + 1] & 0xFFFF;
                        if (matId != 0 && isMaterialKeyValid(lookup.keyForMaterialId(matId))) {
                            hasValidMaterial = true;
                            break;
                        }
                    }
                }
            }
            if (!hasValidMaterial) {
                int[] mc = node.macroCards16();
                int cardCount = mc.length / MacroCard16.INT_STRIDE;
                for (int c = 0; c < cardCount; c++) {
                    int base = c * MacroCard16.INT_STRIDE;
                    int matId = MacroCard16.unpackRuntimeMatId16(mc[base + 1], mc[base + 3]);
                    if (matId != 0 && isMaterialKeyValid(lookup.keyForMaterialId(matId))) {
                        hasValidMaterial = true;
                        break;
                    }
                }
            }
            if (hasVoxelQuad && hasValidMaterial) {
                return false;
            }
        }
        return hasVoxelQuad && !hasValidMaterial;
    }

    /**
     * Returns {@code true} iff {@code packedVoxelQuads} is non-empty and every quad carries
     * sentinel runtime material ID {@code 0}.
     */
    public static boolean isAllZeroMaterialVoxelNode(int[] packedVoxelQuads) {
        if (packedVoxelQuads == null || packedVoxelQuads.length < 2) {
            return false;
        }
        for (int i = 0; i + 1 < packedVoxelQuads.length; i += 2) {
            if ((packedVoxelQuads[i + 1] & 0xFFFF) != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} iff a decoded non-empty voxel page contains at least one voxel quad
     * whose stored non-sentinel material key failed resolution ({@code liveMat == 0}).
     */
    public static boolean hasUnresolvedSentinelVoxelQuads(
            int totalVoxelQuadCount, int unresolvedVoxelQuadCount) {
        return totalVoxelQuadCount > 0 && unresolvedVoxelQuadCount > 0;
    }

    /**
     * Returns {@code true} iff {@code decoded} contains at least one voxel quad whose stored
     * non-sentinel material key failed resolution ({@code liveMat == 0}).
     */
    public static boolean hasUnresolvedSentinelVoxelQuads(
            VclodV5Codec.OffHeapPageDecodeScratch decoded) {
        return decoded != null
                && hasUnresolvedSentinelVoxelQuads(
                        decoded.totalVoxelQuadCount(), decoded.unresolvedVoxelQuadCount());
    }

    /** Decodes and resolves a v5 page material palette from {@code buf}. */
    static int[] readMaterialPalette(
            ByteBuffer buf, VclodCodec.MaterialIdResolver resolver, int maxPaletteEntries) {
        int palCount = buf.getInt();
        if (palCount <= 0 || palCount > maxPaletteEntries) {
            throw new IllegalArgumentException(
                    "Invalid .vclod v5 material palette count: " + palCount);
        }
        int[] liveMats = new int[palCount];
        for (int p = 0; p < palCount; p++) {
            int strLen = buf.getShort() & 0xFFFF;
            byte[] strBytes = new byte[strLen];
            buf.get(strBytes);
            byte role = buf.get();
            if (p == 0 && strLen == 0) {
                liveMats[0] = 0;
            } else if (strLen == 0) {
                throw new IllegalArgumentException(
                        "Invalid empty .vclod v5 MaterialKey at slot " + p);
            } else {
                int resolved =
                        resolver.resolveMaterialId(
                                new VclodCodec.MaterialKey(
                                        new String(strBytes, StandardCharsets.UTF_8), role));
                if (resolved <= 0 || resolved > 0xFFFF) {
                    throw new IllegalArgumentException("Unresolved .vclod v5 MaterialKey");
                }
                liveMats[p] = resolved;
            }
        }
        return liveMats;
    }
}
