package dev.voxelc.core.material;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Global {@code MaterialEntry} (32B) and {@code MaterialVariant} (24B) table with weighted GCD
 * expansion ({@code <= 64} variants), D4 Jacobian classification, and clean reset on resource-pack
 * reload (Spec Sections 2.6, 4.2, and 5.2.7).
 */
public final class MaterialTable {

    /** Maximum expanded variants per material entry. */
    public static final int MAX_EXPANDED_VARIANTS = 64;

    /**
     * Input variant specification with positive selection weight.
     *
     * @param uvMinU minimum atlas/sprite U
     * @param uvMinV minimum atlas/sprite V
     * @param uvMaxU maximum atlas/sprite U
     * @param uvMaxV maximum atlas/sprite V
     * @param uvTransform packed D4 UV transform
     * @param colorTexHandle packed Tier A/B color texture handle (use {@link
     *     MaterialEntryLayout#packTierBHandle} or {@link MaterialEntryLayout#packTierAHandle})
     * @param weight positive selection weight ({@code >= 1})
     */
    public record WeightedVariantInput(
            float uvMinU,
            float uvMinV,
            float uvMaxU,
            float uvMaxV,
            int uvTransform,
            PackedTextureHandle colorTexHandle,
            int weight) {
        public WeightedVariantInput {
            Objects.requireNonNull(colorTexHandle, "colorTexHandle").requireColorHandle();
            if (weight < 1) {
                throw new IllegalArgumentException("weight must be >= 1, got " + weight);
            }
        }

        /**
         * Creates a Tier B block-atlas (slot 0) variant without risking a raw {@code 0} Tier A
         * handle.
         */
        public static WeightedVariantInput blockAtlas(
                float uvMinU,
                float uvMinV,
                float uvMaxU,
                float uvMaxV,
                int uvTransform,
                int weight) {
            return new WeightedVariantInput(
                    uvMinU,
                    uvMinV,
                    uvMaxU,
                    uvMaxV,
                    uvTransform,
                    PackedTextureHandle.blockAtlas(),
                    weight);
        }

        /** Creates a Tier B bindless {@code g_Tex2D} variant targeting {@code bindlessSlot}. */
        public static WeightedVariantInput tierB(
                float uvMinU,
                float uvMinV,
                float uvMaxU,
                float uvMaxV,
                int uvTransform,
                int bindlessSlot,
                int weight) {
            return new WeightedVariantInput(
                    uvMinU,
                    uvMinV,
                    uvMaxU,
                    uvMaxV,
                    uvTransform,
                    PackedTextureHandle.tierB(bindlessSlot),
                    weight);
        }

        /**
         * Creates a Tier A {@code Sampler2DArray} variant targeting {@code (arrayPoolId,
         * baseLayer)}.
         */
        public static WeightedVariantInput tierA(
                float uvMinU,
                float uvMinV,
                float uvMaxU,
                float uvMaxV,
                int uvTransform,
                int arrayPoolId,
                int baseLayer,
                int weight) {
            return new WeightedVariantInput(
                    uvMinU,
                    uvMinV,
                    uvMaxU,
                    uvMaxV,
                    uvTransform,
                    PackedTextureHandle.tierA(arrayPoolId, baseLayer),
                    weight);
        }
    }

    private final List<MaterialEntryLayout.MaterialEntry> entries = new ArrayList<>();
    private final List<MaterialVariantLayout.MaterialVariant> variants = new ArrayList<>();

    /**
     * Registers a material entry without a standalone alpha texture and expands its weighted
     * variants.
     */
    public int registerMaterial(
            int tintType,
            int flags,
            int overlayMatId,
            PackedTextureHandle colorTexHandle,
            int animSlot,
            int macroMaskId,
            List<WeightedVariantInput> weighted) {
        return registerMaterial(
                tintType,
                flags,
                overlayMatId,
                colorTexHandle,
                PackedTextureHandle.alphaNone(),
                animSlot,
                macroMaskId,
                weighted);
    }

    /**
     * Registers a material entry and expands its weighted variants via GCD normalization (capped at
     * 64).
     *
     * @param tintType tint type ({@code 0..6})
     * @param flags packed {@code MaterialEntry.flags}
     * @param overlayMatId overlay material ID ({@code 0 = none})
     * @param colorTexHandle strongly-typed Tier A/B color texture handle (rejects {@link
     *     PackedTextureHandle#alphaNone()})
     * @param alphaTexHandle strongly-typed Tier A/B alpha texture handle ({@link
     *     PackedTextureHandle#alphaNone()} if none)
     * @param animSlot 1-based animation slot ({@code 0 = static})
     * @param macroMaskId 1-based macro-block mask ID ({@code 0 = none})
     * @param weighted non-empty list of weighted variants
     * @return assigned material ID
     */
    public int registerMaterial(
            int tintType,
            int flags,
            int overlayMatId,
            PackedTextureHandle colorTexHandle,
            PackedTextureHandle alphaTexHandle,
            int animSlot,
            int macroMaskId,
            List<WeightedVariantInput> weighted) {
        Objects.requireNonNull(colorTexHandle, "colorTexHandle").requireColorHandle();
        Objects.requireNonNull(alphaTexHandle, "alphaTexHandle");
        Objects.requireNonNull(weighted, "weighted");
        if (weighted.isEmpty()) {
            throw new IllegalArgumentException("weighted variants must not be empty");
        }
        if (entries.size() >= MaterialEntryLayout.MAX_ENTRIES) {
            throw new IllegalStateException(
                    "MaterialEntry table full (" + MaterialEntryLayout.MAX_ENTRIES + ")");
        }

        int[] counts = expandWeights(weighted);
        int totalExpanded = 0;
        for (int c : counts) {
            totalExpanded += c;
        }
        if (variants.size() + totalExpanded > MaterialVariantLayout.MAX_VARIANTS) {
            throw new IllegalStateException(
                    "MaterialVariant table full (" + MaterialVariantLayout.MAX_VARIANTS + ")");
        }

        int variantOffset = variants.size();
        for (int i = 0; i < weighted.size(); i++) {
            WeightedVariantInput w = weighted.get(i);
            MaterialVariantLayout.MaterialVariant v =
                    new MaterialVariantLayout.MaterialVariant(
                            w.uvMinU(),
                            w.uvMinV(),
                            w.uvMaxU(),
                            w.uvMaxV(),
                            w.uvTransform(),
                            w.colorTexHandle());
            for (int r = 0; r < counts[i]; r++) {
                variants.add(v);
            }
        }

        int materialId = entries.size();
        int animAndMacroId = MaterialEntryLayout.packAnimAndMacroId(animSlot, macroMaskId);
        entries.add(
                new MaterialEntryLayout.MaterialEntry(
                        variantOffset,
                        totalExpanded,
                        tintType,
                        flags,
                        overlayMatId,
                        colorTexHandle,
                        alphaTexHandle,
                        animAndMacroId));
        return materialId;
    }

    /**
     * Computes the exact GCD-normalized, {@value #MAX_EXPANDED_VARIANTS}-capped expansion repeat
     * counts matching {@link #registerMaterial} so callers can align per-input metadata (such as
     * {@code TextureAtlasSprite} bindings) with every expanded {@code MaterialVariant} index.
     *
     * @param weighted list of weighted variant inputs
     * @return repeat count per input in {@code weighted} order (empty if {@code weighted} is empty)
     */
    public static int[] expandedVariantCounts(List<WeightedVariantInput> weighted) {
        Objects.requireNonNull(weighted, "weighted");
        if (weighted.isEmpty()) {
            return new int[0];
        }
        return expandWeights(weighted);
    }

    private static int[] expandWeights(List<WeightedVariantInput> weighted) {
        int n = weighted.size();
        int g = weighted.getFirst().weight();
        for (int i = 1; i < n; i++) {
            g = gcd(g, weighted.get(i).weight());
        }
        int[] counts = new int[n];
        int sum = 0;
        for (int i = 0; i < n; i++) {
            counts[i] = weighted.get(i).weight() / g;
            sum += counts[i];
        }
        if (sum <= MAX_EXPANDED_VARIANTS) {
            return counts;
        }
        // Proportional downscale preserving >= 1 per variant and total <= 64
        double scale = (double) MAX_EXPANDED_VARIANTS / sum;
        int scaledSum = 0;
        for (int i = 0; i < n; i++) {
            counts[i] = Math.max(1, (int) Math.floor(counts[i] * scale));
            scaledSum += counts[i];
        }
        for (int i = n - 1; i >= 0 && scaledSum > MAX_EXPANDED_VARIANTS; i--) {
            if (counts[i] > 1) {
                int drop = Math.min(counts[i] - 1, scaledSum - MAX_EXPANDED_VARIANTS);
                counts[i] -= drop;
                scaledSum -= drop;
            }
        }
        return counts;
    }

    private static int gcd(int a, int b) {
        int x = a;
        int y = b;
        while (y != 0) {
            int t = x % y;
            x = y;
            y = t;
        }
        return Math.max(1, x);
    }

    /**
     * Classifies a 2D sprite UV Jacobian {@code [[duDs, duDt], [dvDs, dvDt]]} into a canonical D4
     * transform, detecting mirrored models via {@code det < 0} (Spec Section 4.2).
     *
     * @param duDs {@code dU / ds}
     * @param dvDs {@code dV / ds}
     * @param duDt {@code dU / dt}
     * @param dvDt {@code dV / dt}
     * @return packed {@code uvTransform} ({@code [1:0]} rot90, {@code [2]} flipU, {@code [3]}
     *     flipV)
     */
    public static int classifyD4Transform(float duDs, float dvDs, float duDt, float dvDt) {
        float det = duDs * dvDt - dvDs * duDt;
        boolean flipU = det < 0.0f;
        float adjDuDs = flipU ? -duDs : duDs;
        float adjDvDs = flipU ? -dvDs : dvDs;

        int rot90;
        if (Math.abs(adjDuDs) >= Math.abs(adjDvDs)) {
            rot90 = adjDuDs >= 0.0f ? 0 : 2;
        } else {
            rot90 = adjDvDs >= 0.0f ? 1 : 3;
        }
        return MaterialVariantLayout.packUvTransform(rot90, flipU, false);
    }

    /**
     * @param materialId entry index @return {@link MaterialEntryLayout.MaterialEntry}.
     */
    public MaterialEntryLayout.MaterialEntry entry(int materialId) {
        return entries.get(materialId);
    }

    /**
     * @param variantIndex variant index @return {@link MaterialVariantLayout.MaterialVariant}.
     */
    public MaterialVariantLayout.MaterialVariant variant(int variantIndex) {
        return variants.get(variantIndex);
    }

    /**
     * Atomically updates an existing {@link MaterialEntryLayout.MaterialEntry}'s Tier A/B texture
     * handles, animation slot, and macro-block mask ID in-place (preserving variant span, tint,
     * flags, and overlay links) for Stage-0 progressive Tier B to Tier A promotion.
     */
    public void updateMaterialHandles(
            int materialId,
            PackedTextureHandle colorTexHandle,
            PackedTextureHandle alphaTexHandle,
            int animSlot,
            int macroMaskId) {
        Objects.requireNonNull(colorTexHandle, "colorTexHandle").requireColorHandle();
        Objects.requireNonNull(alphaTexHandle, "alphaTexHandle");
        MaterialEntryLayout.MaterialEntry prev = entries.get(materialId);
        int animAndMacroId = MaterialEntryLayout.packAnimAndMacroId(animSlot, macroMaskId);
        entries.set(
                materialId,
                new MaterialEntryLayout.MaterialEntry(
                        prev.variantOffset(),
                        prev.variantCount(),
                        prev.tintType(),
                        prev.flags(),
                        prev.overlayMatId(),
                        colorTexHandle,
                        alphaTexHandle,
                        animAndMacroId));
    }

    /**
     * Atomically updates an existing {@link MaterialVariantLayout.MaterialVariant}'s color texture
     * handle in-place while preserving its fallback atlas UV bounds and D4 {@code uvTransform}.
     */
    public void updateVariantColorHandle(int variantIndex, PackedTextureHandle colorTexHandle) {
        Objects.requireNonNull(colorTexHandle, "colorTexHandle").requireColorHandle();
        MaterialVariantLayout.MaterialVariant prev = variants.get(variantIndex);
        variants.set(
                variantIndex,
                new MaterialVariantLayout.MaterialVariant(
                        prev.uvMinU(),
                        prev.uvMinV(),
                        prev.uvMaxU(),
                        prev.uvMaxV(),
                        prev.uvTransform(),
                        colorTexHandle));
    }

    /**
     * @return number of registered material entries.
     */
    public int entryCount() {
        return entries.size();
    }

    /**
     * @return number of expanded material variants.
     */
    public int variantCount() {
        return variants.size();
    }

    /**
     * Writes all material entries into {@code buf} starting at {@code byteOffset}.
     *
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public void writeEntriesTo(ByteBuffer buf, int byteOffset) {
        for (int i = 0; i < entries.size(); i++) {
            MaterialEntryLayout.writeTo(
                    entries.get(i), buf, byteOffset + i * MaterialEntryLayout.BYTE_SIZE);
        }
    }

    /**
     * Writes all material variants into {@code buf} starting at {@code byteOffset}.
     *
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public void writeVariantsTo(ByteBuffer buf, int byteOffset) {
        for (int i = 0; i < variants.size(); i++) {
            MaterialVariantLayout.writeTo(
                    variants.get(i), buf, byteOffset + i * MaterialVariantLayout.BYTE_SIZE);
        }
    }

    /**
     * Resets both entry and variant tables on resource-pack reload (prevents orphan growth, Spec
     * 5.2.7).
     */
    public void reset() {
        entries.clear();
        variants.clear();
    }
}
