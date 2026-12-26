package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.Oct16NormalCodec;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.List;

/**
 * Sidecar-free Stream 1 {@link GeneralQuadLayout.GeneralQuad} binary encoder and {@code O(n + 256)}
 * descending {@code BSK-on-80B} survival sorter ({@code [DEC-20261212-01]}).
 */
public final class Stream1QuadEncoder {

    private Stream1QuadEncoder() {}

    /** Encodes one single static quad directly (outward-CCW canonicalized for cardinal faces). */
    public static GeneralQuadLayout.GeneralQuad encodeSingleQuad(
            float ox,
            float oy,
            float oz,
            float p1x,
            float p1y,
            float p1z,
            float p3x,
            float p3y,
            float p3z,
            int renderLayer,
            int alphaCutoffMode,
            boolean emissive,
            QuadDirection cardinalHint,
            int packedColor,
            int cutoutMaskId,
            float uvOx,
            float uvOy,
            float uvUx,
            float uvUy,
            float uvVx,
            float uvVy,
            int bakedShadeWord,
            int bakedLightWord,
            int materialId,
            boolean structuralLattice,
            boolean emissiveProtect,
            boolean shellPorosityAo) {
        return encodeSingleQuad(
                ox,
                oy,
                oz,
                p1x,
                p1y,
                p1z,
                p3x,
                p3y,
                p3z,
                renderLayer,
                alphaCutoffMode,
                emissive,
                cardinalHint,
                packedColor,
                cutoutMaskId,
                uvOx,
                uvOy,
                uvUx,
                uvUy,
                uvVx,
                uvVy,
                bakedShadeWord,
                bakedLightWord,
                materialId,
                structuralLattice,
                emissiveProtect,
                shellPorosityAo,
                false);
    }

    /** Encodes one single static quad with optional volumetric-canopy oct16 survival tagging. */
    public static GeneralQuadLayout.GeneralQuad encodeSingleQuad(
            float ox,
            float oy,
            float oz,
            float p1x,
            float p1y,
            float p1z,
            float p3x,
            float p3y,
            float p3z,
            int renderLayer,
            int alphaCutoffMode,
            boolean emissive,
            QuadDirection cardinalHint,
            int packedColor,
            int cutoutMaskId,
            float uvOx,
            float uvOy,
            float uvUx,
            float uvUy,
            float uvVx,
            float uvVy,
            int bakedShadeWord,
            int bakedLightWord,
            int materialId,
            boolean structuralLattice,
            boolean emissiveProtect,
            boolean layerFlag15,
            boolean volumetricOct16) {
        return encodeSingleQuad(
                ox,
                oy,
                oz,
                p1x,
                p1y,
                p1z,
                p3x,
                p3y,
                p3z,
                renderLayer,
                alphaCutoffMode,
                emissive,
                cardinalHint,
                packedColor,
                cutoutMaskId,
                uvOx,
                uvOy,
                uvUx,
                uvUy,
                uvVx,
                uvVy,
                bakedShadeWord,
                bakedLightWord,
                materialId,
                structuralLattice,
                emissiveProtect,
                layerFlag15,
                volumetricOct16,
                BskSurvivalCodec.KEY_ALWAYS_KEEP);
    }

    /**
     * Encodes one single static quad with explicit {@code BSK-on-80B} {@code u8 dSurv} survival
     * key.
     */
    public static GeneralQuadLayout.GeneralQuad encodeSingleQuad(
            float ox,
            float oy,
            float oz,
            float p1x,
            float p1y,
            float p1z,
            float p3x,
            float p3y,
            float p3z,
            int renderLayer,
            int alphaCutoffMode,
            boolean emissive,
            QuadDirection cardinalHint,
            int packedColor,
            int cutoutMaskId,
            float uvOx,
            float uvOy,
            float uvUx,
            float uvUy,
            float uvVx,
            float uvVy,
            int bakedShadeWord,
            int bakedLightWord,
            int materialId,
            boolean structuralLattice,
            boolean emissiveProtect,
            boolean layerFlag15,
            boolean volumetricOct16,
            int survivalKey) {
        float euX = p1x - ox, euY = p1y - oy, euZ = p1z - oz;
        float evX = p3x - ox, evY = p3y - oy, evZ = p3z - oz;
        int dirHint =
                cardinalHint != null
                        ? cardinalHint.dir()
                        : (volumetricOct16
                                ? GeneralQuadLayout.NORMAL_DIR_HINT_VOLUMETRIC_OCT16
                                : GeneralQuadLayout.NORMAL_DIR_HINT_OCT16);
        if (cardinalHint != null) {
            float nx = euY * evZ - euZ * evY;
            float ny = euZ * evX - euX * evZ;
            float nz = euX * evY - euY * evX;
            float dot =
                    nx * cardinalHint.normalX()
                            + ny * cardinalHint.normalY()
                            + nz * cardinalHint.normalZ();
            if (dot < 0f) {
                float tx = euX, ty = euY, tz = euZ;
                euX = evX;
                euY = evY;
                euZ = evZ;
                evX = tx;
                evY = ty;
                evZ = tz;
                float tu = uvUx, tv = uvUy;
                uvUx = uvVx;
                uvUy = uvVy;
                uvVx = tu;
                uvVy = tv;
                bakedShadeWord = GeneralQuadLayout.swapCorners1And3(bakedShadeWord);
                bakedLightWord = GeneralQuadLayout.swapCorners1And3(bakedLightWord);
            }
        }
        int clampedKey =
                Math.clamp(
                        survivalKey, BskSurvivalCodec.KEY_CULLED, BskSurvivalCodec.KEY_ALWAYS_KEEP);
        int effectiveColor =
                (renderLayer != GeneralQuadLayout.LAYER_TRANSLUCENT)
                        ? BskSurvivalCodec.packNonTranslucentColorWithKey(packedColor, clampedKey)
                        : packedColor;
        int packedLight;
        if (dirHint < GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            int topByte = (renderLayer == GeneralQuadLayout.LAYER_TRANSLUCENT) ? clampedKey : 128;
            packedLight = GeneralQuadLayout.packCutoutMaskAndOct16(cutoutMaskId, 128, topByte);
        } else {
            int oct16 = Oct16NormalCodec.encodeOct16FromEdges(euX, euY, euZ, evX, evY, evZ);
            packedLight =
                    GeneralQuadLayout.packCutoutMaskAndOct16(
                            cutoutMaskId,
                            Oct16NormalCodec.octX(oct16),
                            Oct16NormalCodec.octY(oct16));
        }
        boolean hasBakedVertexLight = bakedShadeWord != 0;
        int packedMeta =
                GeneralQuadLayout.packMeta(
                        renderLayer,
                        alphaCutoffMode,
                        false,
                        false,
                        false,
                        emissive,
                        dirHint,
                        hasBakedVertexLight,
                        false,
                        materialId);
        if (structuralLattice) {
            packedMeta = GeneralQuadLayout.withStructuralLattice(packedMeta, true);
        }
        if (emissiveProtect) {
            packedMeta = GeneralQuadLayout.withEmissiveProtect(packedMeta, true);
        }
        if (layerFlag15) {
            packedMeta = GeneralQuadLayout.withLayerFlag15(packedMeta, true);
        }
        return new GeneralQuadLayout.GeneralQuad(
                ox,
                oy,
                oz,
                packedMeta,
                euX,
                euY,
                euZ,
                effectiveColor,
                evX,
                evY,
                evZ,
                packedLight,
                uvOx,
                uvOy,
                uvUx,
                uvUy,
                uvVx,
                uvVy,
                bakedShadeWord,
                bakedLightWord);
    }

    /** Encodes selected entries from {@link Stream1InputQuadBuffer} directly into {@code out}. */
    public static void encodeCellQuadsInto(
            Stream1InputQuadBuffer buf,
            int[] selectedIndices,
            int n,
            boolean structuralLattice,
            boolean emissiveProtect,
            int shellDepth,
            Stream1QuadList.Builder out,
            int maxQuads) {
        encodeCellQuadsInto(
                buf,
                selectedIndices,
                n,
                structuralLattice,
                emissiveProtect,
                shellDepth,
                false,
                out,
                maxQuads);
    }

    /**
     * Encodes selected entries from {@link Stream1InputQuadBuffer} into {@code out}.
     *
     * <p>Only cardinal cube-skin faces ({@code cardinalHint != null}) promote at Shell 1 to {@code
     * LAYER_OPAQUE + porosityAo}; non-cardinal 3D bushy-leaf cards stay {@code LAYER_CUTOUT} so
     * transparent protruding borders never turn into solid black boards, while volumetric Shell-0
     * non-cardinal leaves receive {@link GeneralQuadLayout#NORMAL_DIR_HINT_VOLUMETRIC_OCT16} to
     * remain in survival Bucket 1 across {@code [0..R_live]}.
     */
    public static void encodeCellQuadsInto(
            Stream1InputQuadBuffer buf,
            int[] selectedIndices,
            int n,
            boolean structuralLattice,
            boolean emissiveProtect,
            int shellDepth,
            boolean volumetricCanopy,
            Stream1QuadList.Builder out,
            int maxQuads) {
        encodeCellQuadsInto(
                buf,
                selectedIndices,
                n,
                structuralLattice,
                emissiveProtect,
                shellDepth,
                volumetricCanopy,
                Stream1LodConfig.DEFAULTS.shell1BackplateMeters(),
                out,
                maxQuads);
    }

    /** Encodes selected entries with explicit Shell-1 backplate survival distance in meters. */
    public static void encodeCellQuadsInto(
            Stream1InputQuadBuffer buf,
            int[] selectedIndices,
            int n,
            boolean structuralLattice,
            boolean emissiveProtect,
            int shellDepth,
            boolean volumetricCanopy,
            float shell1BackplateMeters,
            Stream1QuadList.Builder out,
            int maxQuads) {
        if (n <= 0 || out.size() >= maxQuads) {
            return;
        }
        boolean isShell1 = shellDepth == 1;
        int shell1Key = BskSurvivalCodec.encodeMeters(shell1BackplateMeters);
        for (int i = 0; i < n && out.size() < maxQuads; i++) {
            int qi = selectedIndices != null ? selectedIndices[i] : i;
            int layer = buf.renderLayer[qi];
            QuadDirection hint = buf.cardinalHint[qi];
            boolean porosityAo =
                    isShell1 && hint != null && layer == GeneralQuadLayout.LAYER_CUTOUT;
            int effectiveLayer = porosityAo ? GeneralQuadLayout.LAYER_OPAQUE : layer;
            boolean shell0Canopy =
                    volumetricCanopy
                            && shellDepth == 0
                            && hint != null
                            && effectiveLayer == GeneralQuadLayout.LAYER_CUTOUT;
            boolean volumetricOct16 =
                    volumetricCanopy
                            && shellDepth == 0
                            && hint == null
                            && effectiveLayer == GeneralQuadLayout.LAYER_CUTOUT;
            boolean protectEmissive = emissiveProtect;
            boolean layerFlag15 = porosityAo || shell0Canopy;
            int survivalKey = BskSurvivalCodec.KEY_ALWAYS_KEEP;
            if (porosityAo) {
                survivalKey = shell1Key;
            } else if (shellDepth >= 2 && !protectEmissive && !structuralLattice) {
                survivalKey = BskSurvivalCodec.encodeMeters(50.0f);
            }
            out.add(
                    encodeSingleQuad(
                            buf.p0x[qi],
                            buf.p0y[qi],
                            buf.p0z[qi],
                            buf.p1x[qi],
                            buf.p1y[qi],
                            buf.p1z[qi],
                            buf.p3x[qi],
                            buf.p3y[qi],
                            buf.p3z[qi],
                            effectiveLayer,
                            buf.alphaCutoffMode[qi],
                            buf.emissive[qi],
                            hint,
                            buf.packedColor[qi],
                            buf.cutoutMaskId[qi],
                            buf.uvOriginU[qi],
                            buf.uvOriginV[qi],
                            buf.uvAxisUU[qi],
                            buf.uvAxisUV[qi],
                            buf.uvAxisVU[qi],
                            buf.uvAxisVV[qi],
                            buf.bakedShadeWord[qi],
                            buf.bakedLightWord[qi],
                            buf.materialId[qi],
                            structuralLattice,
                            protectEmissive,
                            layerFlag15,
                            volumetricOct16,
                            survivalKey));
        }
    }

    /**
     * Encodes a single volumetric canopy quad directly from {@link Stream1InputQuadBuffer} with
     * pure-geometry {@code inCellCubeFace} distinction:
     *
     * <ul>
     *   <li>{@code inCellCubeFace == true}: assigns cardinal {@code effectiveDir}, enabling {@code
     *       Shell 0} {@code holeFill4} solidification or {@code Shell 1} {@code LAYER_OPAQUE}
     *       Early-Z backplate promotion even when the resource pack omitted {@code cullface}.
     *   <li>{@code inCellCubeFace == false}: preserves {@code LAYER_CUTOUT}, disables {@code
     *       holeFill4}, tags {@link GeneralQuadLayout#NORMAL_DIR_HINT_VOLUMETRIC_OCT16}, and
     *       attaches explicit {@code survivalKey} so protruding/tilted bushy leaf cards never turn
     *       into opaque black boards.
     * </ul>
     */
    public static void encodeCanopyQuadInto(
            Stream1InputQuadBuffer buf,
            int qi,
            QuadDirection effectiveDir,
            boolean structuralLattice,
            boolean emissiveProtect,
            int shellDepth,
            boolean inCellCubeFace,
            int survivalKey,
            Stream1QuadList.Builder out,
            int maxQuads) {
        if (out.size() >= maxQuads) {
            return;
        }
        int layer = buf.renderLayer[qi];
        boolean protectEmissive = emissiveProtect;
        int effectiveLayer = layer;
        QuadDirection encodedHint;
        boolean layerFlag15;
        boolean volumetricOct16;
        if (inCellCubeFace && effectiveDir != null) {
            // Dynamic inside-out 4-shell canopy (matching 在LOD里打转):
            //   Shell 0 (depth 0, dSurv=0xFF): LAYER_CUTOUT + layerFlag15=1 -> solidifies LAST
            // [38..84m]
            //   Shell 1 (depth 1, dSurv=112m): LAYER_CUTOUT + layerFlag15=1 -> solidifies FIRST
            // [20..44m],
            //       un-solidifies cleanly back to crisp cutout up close or under Spyglass zoom!
            //   Shell 2/3 (depth 2..3): LAYER_CUTOUT + layerFlag15=0 -> crisp interior volume (44m
            // / 24m).
            encodedHint = effectiveDir;
            layerFlag15 = (shellDepth <= 1) && (effectiveLayer == GeneralQuadLayout.LAYER_CUTOUT);
            volumetricOct16 = false;
        } else {
            encodedHint = null;
            layerFlag15 = false;
            volumetricOct16 = (effectiveLayer == GeneralQuadLayout.LAYER_CUTOUT);
        }
        int effectiveKey = protectEmissive ? BskSurvivalCodec.KEY_ALWAYS_KEEP : survivalKey;
        out.add(
                encodeSingleQuad(
                        buf.p0x[qi],
                        buf.p0y[qi],
                        buf.p0z[qi],
                        buf.p1x[qi],
                        buf.p1y[qi],
                        buf.p1z[qi],
                        buf.p3x[qi],
                        buf.p3y[qi],
                        buf.p3z[qi],
                        effectiveLayer,
                        buf.alphaCutoffMode[qi],
                        buf.emissive[qi],
                        encodedHint,
                        buf.packedColor[qi],
                        buf.cutoutMaskId[qi],
                        buf.uvOriginU[qi],
                        buf.uvOriginV[qi],
                        buf.uvAxisUU[qi],
                        buf.uvAxisUV[qi],
                        buf.uvAxisVU[qi],
                        buf.uvAxisVV[qi],
                        buf.bakedShadeWord[qi],
                        buf.bakedLightWord[qi],
                        buf.materialId[qi],
                        structuralLattice,
                        protectEmissive,
                        layerFlag15,
                        volumetricOct16,
                        effectiveKey));
    }

    /**
     * Encodes selected quads with explicit per-quad {@code BSK-on-80B} {@code u8 dSurv} survival
     * keys and optional Way-A translucent solid-alpha tagging ({@code [DEC-20261212-01]}).
     */
    public static void encodeCellQuadsWithKeysInto(
            Stream1InputQuadBuffer buf,
            int[] selectedIndices,
            int[] survivalKeys,
            int n,
            boolean structuralLattice,
            boolean emissiveProtect,
            boolean wayATranslucentSolidAlpha,
            Stream1QuadList.Builder out,
            int maxQuads) {
        if (n <= 0 || out.size() >= maxQuads) {
            return;
        }
        for (int i = 0; i < n && out.size() < maxQuads; i++) {
            int qi = selectedIndices != null ? selectedIndices[i] : i;
            int layer = buf.renderLayer[qi];
            int cutoffMode = buf.alphaCutoffMode[qi];
            QuadDirection hint = buf.cardinalHint[qi];
            boolean protectEmissive = emissiveProtect;
            boolean layerFlag15 =
                    Stream1BskRules.isWayASolidAlphaTranslucent(
                            layer, cutoffMode, wayATranslucentSolidAlpha);
            int key = survivalKeys != null ? survivalKeys[i] : BskSurvivalCodec.KEY_ALWAYS_KEEP;
            if (protectEmissive) {
                key = BskSurvivalCodec.KEY_ALWAYS_KEEP;
            }
            out.add(
                    encodeSingleQuad(
                            buf.p0x[qi],
                            buf.p0y[qi],
                            buf.p0z[qi],
                            buf.p1x[qi],
                            buf.p1y[qi],
                            buf.p1z[qi],
                            buf.p3x[qi],
                            buf.p3y[qi],
                            buf.p3z[qi],
                            layer,
                            cutoffMode,
                            buf.emissive[qi],
                            hint,
                            buf.packedColor[qi],
                            buf.cutoutMaskId[qi],
                            buf.uvOriginU[qi],
                            buf.uvOriginV[qi],
                            buf.uvAxisUU[qi],
                            buf.uvAxisUV[qi],
                            buf.uvAxisVU[qi],
                            buf.uvAxisVV[qi],
                            buf.bakedShadeWord[qi],
                            buf.bakedLightWord[qi],
                            buf.materialId[qi],
                            structuralLattice,
                            protectEmissive,
                            layerFlag15,
                            false,
                            key));
        }
    }

    /**
     * {@code O(n + 256)} zero-allocation descending counting sort on {@code BSK-on-80B} {@code u8
     * dSurv}.
     */
    public static SectionMetaLayout.Stream1Bounds sortBySurvivalOrder(
            List<GeneralQuadLayout.GeneralQuad> quads) {
        return BskSurvivalCodec.sortDescendingInPlace(quads);
    }
}
