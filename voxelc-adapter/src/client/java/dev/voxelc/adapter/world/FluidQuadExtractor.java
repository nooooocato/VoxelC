package dev.voxelc.adapter.world;

import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Pure fluid geometry extractor implementing Spec Sections 4.2 and 5.3:
 *
 * <ul>
 *   <li>Corner heights use the diagonal-behind-solid guard ({@code side1H > 0 || side2H > 0}) so
 *       diagonal water behind two solid blocks never distorts corners.
 *   <li>Non-coplanar tops ({@code |(h00 + h11) - (h10 + h01)| >= 1e-4}) and trapezoidal sides
 *       ({@code |hA - hB| >= 1e-4}) split into native triangles ({@code isTriangle = 1}).
 *   <li>Bottom and 4 sides are inset inward by {@code 0.001f} to prevent Z-fighting with adjacent
 *       solid/ice blocks; zero-height sides are skipped.
 *   <li>Water top is translucent + {@code doubleSided = true}; lava is opaque emissive with {@code
 *       disableDirShade = true}.
 * </ul>
 */
public final class FluidQuadExtractor {

    /** Coplanarity / trapezoid split threshold (Spec 4.2). */
    public static final float SPLIT_EPSILON = 1e-4f;

    /**
     * Inward inset for fluid bottom and side faces (Spec U1c: >= 0.005m against revZ24 Z-fighting).
     */
    public static final float FACE_INSET = 0.005f;

    /** Fluid kind supported by VoxelC fluid extraction. */
    public enum FluidKind {
        NONE,
        WATER,
        LAVA
    }

    /**
     * Pure fluid cell sample at section-local padded coordinate {@code (x, y, z)}.
     *
     * @param kind fluid kind
     * @param ownHeight raw fluid height in {@code [0, 1]} ({@code 0} for non-fluid)
     * @param solidOccludes {@code true} if the cell is a solid block blocking fluid flow
     * @param packedColor little-endian RGBA8 tint
     */
    public record FluidCell(
            FluidKind kind,
            float ownHeight,
            boolean solidOccludes,
            int packedColor,
            float flowX,
            float flowZ) {
        public FluidCell(FluidKind kind, float ownHeight, boolean solidOccludes, int packedColor) {
            this(kind, ownHeight, solidOccludes, packedColor, 0f, 0f);
        }

        public static final FluidCell EMPTY =
                new FluidCell(FluidKind.NONE, 0f, false, 0xFFFFFFFF, 0f, 0f);
    }

    /** Callback querying fluid cells in {@code [-1..16]^3}. */
    @FunctionalInterface
    public interface FluidFieldSource {
        FluidCell sample(int x, int y, int z);
    }

    /** Callback delegating face visibility to vanilla {@code FluidRenderer.shouldRenderFace}. */
    @FunctionalInterface
    public interface FaceVisibilityPredicate {
        boolean shouldRenderFace(int x, int y, int z, QuadDirection dir);
    }

    private FluidQuadExtractor() {}

    /**
     * Computes one fluid corner height using the Spec 4.2 & 5.3 diagonal-behind-solid guard.
     *
     * <p>Diagonal neighbor {@code (dx, dz)} is sampled ONLY when {@code side1H > 0 || side2H > 0}.
     *
     * @param source fluid field source
     * @param x local X
     * @param y local Y
     * @param z local Z
     * @param kind fluid kind being meshed
     * @param dx corner X step ({@code -1} or {@code +1})
     * @param dz corner Z step ({@code -1} or {@code +1})
     * @return corner height in {@code [0, 1]}
     */
    public static float computeCornerHeight(
            FluidFieldSource source, int x, int y, int z, FluidKind kind, int dx, int dz) {
        Objects.requireNonNull(source, "source");
        if (source.sample(x, y + 1, z).kind() == kind) {
            return 1.0f;
        }

        float centerH = sameFluidHeight(source, x, y, z, kind);
        float side1H = sameFluidHeight(source, x + dx, y, z, kind);
        float side2H = sameFluidHeight(source, x, y, z + dz, kind);
        if (side1H >= 1.0f || side2H >= 1.0f) {
            return 1.0f;
        }

        float sum = 0f;
        int weight = 0;

        sum += weightedHeight(centerH);
        weight += heightWeight(centerH);

        if (side1H > 0f) {
            sum += weightedHeight(side1H);
            weight += heightWeight(side1H);
        } else if (!source.sample(x + dx, y, z).solidOccludes()) {
            weight += 1;
        }

        if (side2H > 0f) {
            sum += weightedHeight(side2H);
            weight += heightWeight(side2H);
        } else if (!source.sample(x, y, z + dz).solidOccludes()) {
            weight += 1;
        }

        // Spec 4.2 & 5.3: diagonal-behind-solid guard.
        if (side1H > 0f || side2H > 0f) {
            float diagH = sameFluidHeight(source, x + dx, y, z + dz, kind);
            if (diagH >= 1.0f) {
                return 1.0f;
            }
            if (diagH > 0f) {
                sum += weightedHeight(diagH);
                weight += heightWeight(diagH);
            } else if (!source.sample(x + dx, y, z + dz).solidOccludes()) {
                weight += 1;
            }
        }

        return weight <= 0 ? centerH : Math.min(1.0f, sum / weight);
    }

    /**
     * Extracts all visible fluid quads/triangles for cell {@code (x, y, z)} into {@code out}.
     *
     * @param source fluid field source
     * @param visibility face visibility predicate
     * @param x local X in {@code [0, 15]}
     * @param y local Y in {@code [0, 15]}
     * @param z local Z in {@code [0, 15]}
     * @param uvMinU sprite min U
     * @param uvMinV sprite min V
     * @param uvSizeU sprite U span
     * @param uvSizeV sprite V span
     * @param out target quad list
     * @param maxQuads Stream 1 cap ({@code 65,535})
     */
    public static void extractCell(
            FluidFieldSource source,
            FaceVisibilityPredicate visibility,
            int x,
            int y,
            int z,
            float uvMinU,
            float uvMinV,
            float uvSizeU,
            float uvSizeV,
            List<GeneralQuadLayout.GeneralQuad> out,
            int maxQuads) {
        extractCell(
                source,
                visibility,
                x,
                y,
                z,
                uvMinU,
                uvMinV,
                uvSizeU,
                uvSizeV,
                uvMinU,
                uvMinV,
                uvSizeU,
                uvSizeV,
                out,
                maxQuads);
    }

    /**
     * Extracts all visible fluid faces for voxel {@code (x, y, z)} using separate still and flowing
     * sprite UV bounds (sloped tops and vertical sides use flowing UVs; flat still tops use still
     * UVs).
     */
    public static void extractCell(
            FluidFieldSource source,
            FaceVisibilityPredicate visibility,
            int x,
            int y,
            int z,
            float stillU0,
            float stillV0,
            float stillSizeU,
            float stillSizeV,
            float flowU0,
            float flowV0,
            float flowSizeU,
            float flowSizeV,
            List<GeneralQuadLayout.GeneralQuad> out,
            int maxQuads) {
        extractCell(
                source,
                visibility,
                x,
                y,
                z,
                stillU0,
                stillV0,
                stillSizeU,
                stillSizeV,
                flowU0,
                flowV0,
                flowSizeU,
                flowSizeV,
                Stream1LodConfig.DEFAULTS,
                "",
                Set.of(),
                out,
                maxQuads);
    }

    /** Extracts all visible fluid faces for voxel {@code (x, y, z)}. */
    public static void extractCell(
            FluidFieldSource source,
            FaceVisibilityPredicate visibility,
            int x,
            int y,
            int z,
            float stillU0,
            float stillV0,
            float stillSizeU,
            float stillSizeV,
            float flowU0,
            float flowV0,
            float flowSizeU,
            float flowSizeV,
            Stream1LodConfig lodConfig,
            String blockId,
            Set<String> blockTags,
            List<GeneralQuadLayout.GeneralQuad> out,
            int maxQuads) {
        if (out.size() >= maxQuads) {
            return;
        }
        Stream1QuadList.Builder builder = Stream1QuadList.builder(6);
        extractCell(
                source,
                visibility,
                x,
                y,
                z,
                stillU0,
                stillV0,
                stillSizeU,
                stillSizeV,
                flowU0,
                flowV0,
                flowSizeU,
                flowSizeV,
                lodConfig,
                blockId,
                blockTags,
                builder,
                maxQuads - out.size());
        out.addAll(builder.build().quads());
    }

    /**
     * Extracts all visible fluid faces for voxel {@code (x, y, z)} directly into a {@link
     * Stream1QuadList.Builder}.
     */
    public static void extractCell(
            FluidFieldSource source,
            FaceVisibilityPredicate visibility,
            int x,
            int y,
            int z,
            float stillU0,
            float stillV0,
            float stillSizeU,
            float stillSizeV,
            float flowU0,
            float flowV0,
            float flowSizeU,
            float flowSizeV,
            Stream1LodConfig lodConfig,
            String blockId,
            Set<String> blockTags,
            Stream1QuadList.Builder out,
            int maxQuads) {
        FluidCell cell = source.sample(x, y, z);
        if (cell.kind() == FluidKind.NONE || out.size() >= maxQuads) {
            return;
        }

        boolean isLava = cell.kind() == FluidKind.LAVA;
        int renderLayer =
                isLava ? GeneralQuadLayout.LAYER_OPAQUE : GeneralQuadLayout.LAYER_TRANSLUCENT;
        boolean disableDirShade = false;
        int color = cell.packedColor();

        float h00 = computeCornerHeight(source, x, y, z, cell.kind(), -1, -1);
        float h10 = computeCornerHeight(source, x, y, z, cell.kind(), +1, -1);
        float h01 = computeCornerHeight(source, x, y, z, cell.kind(), -1, +1);
        float h11 = computeCornerHeight(source, x, y, z, cell.kind(), +1, +1);

        if (visibility.shouldRenderFace(x, y, z, QuadDirection.UP)) {
            boolean topDoubleSided = !isLava;
            boolean nonCoplanar = Math.abs((h00 + h11) - (h10 + h01)) >= SPLIT_EPSILON;
            emitTopFace(
                    x,
                    y,
                    z,
                    h00,
                    h10,
                    h01,
                    h11,
                    renderLayer,
                    topDoubleSided,
                    disableDirShade,
                    color,
                    stillU0,
                    stillV0,
                    stillSizeU,
                    stillSizeV,
                    flowU0,
                    flowV0,
                    flowSizeU,
                    flowSizeV,
                    cell.flowX(),
                    cell.flowZ(),
                    nonCoplanar,
                    out,
                    maxQuads);
        }

        int opaqueAlphaTag =
                (!isLava && ((color >>> 24) & 0xFF) != 0)
                        ? (GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG | (0xFF << 24))
                        : (0xFF << 24);
        if (visibility.shouldRenderFace(x, y, z, QuadDirection.DOWN) && out.size() < maxQuads) {
            int meta =
                    packFluidMeta(
                            renderLayer, false, disableDirShade, QuadDirection.DOWN.dir(), false);
            if (!isLava && ((color >>> 24) & 0xFF) != 0) {
                meta = GeneralQuadLayout.withTranslucentSolidAlpha(meta, true);
            }
            out.add(
                    new GeneralQuadLayout.GeneralQuad(
                            x,
                            y + FACE_INSET,
                            z,
                            meta,
                            1f,
                            0f,
                            0f,
                            color,
                            0f,
                            0f,
                            1f,
                            opaqueAlphaTag,
                            stillU0,
                            stillV0,
                            stillSizeU,
                            0f,
                            0f,
                            stillSizeV,
                            0,
                            0));
        }

        emitSideFace(
                visibility,
                x,
                y,
                z,
                QuadDirection.NORTH,
                x + 1f,
                z + FACE_INSET,
                -1f,
                0f,
                h10,
                h00,
                renderLayer,
                false,
                disableDirShade,
                color,
                flowU0,
                flowV0,
                flowSizeU,
                flowSizeV,
                out,
                maxQuads);
        emitSideFace(
                visibility,
                x,
                y,
                z,
                QuadDirection.SOUTH,
                x,
                z + 1f - FACE_INSET,
                1f,
                0f,
                h01,
                h11,
                renderLayer,
                false,
                disableDirShade,
                color,
                flowU0,
                flowV0,
                flowSizeU,
                flowSizeV,
                out,
                maxQuads);
        emitSideFace(
                visibility,
                x,
                y,
                z,
                QuadDirection.WEST,
                x + FACE_INSET,
                z,
                0f,
                1f,
                h00,
                h01,
                renderLayer,
                false,
                disableDirShade,
                color,
                flowU0,
                flowV0,
                flowSizeU,
                flowSizeV,
                out,
                maxQuads);
        emitSideFace(
                visibility,
                x,
                y,
                z,
                QuadDirection.EAST,
                x + 1f - FACE_INSET,
                z + 1f,
                0f,
                -1f,
                h11,
                h10,
                renderLayer,
                false,
                disableDirShade,
                color,
                flowU0,
                flowV0,
                flowSizeU,
                flowSizeV,
                out,
                maxQuads);
    }

    private static int packFluidMeta(
            int renderLayer,
            boolean doubleSided,
            boolean disableDirShade,
            int facingGroup,
            boolean isTriangle) {
        return GeneralQuadLayout.packMeta(
                renderLayer,
                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                doubleSided,
                false,
                true,
                disableDirShade,
                facingGroup,
                false,
                isTriangle,
                0);
    }

    private static void emitTopFace(
            int x,
            int y,
            int z,
            float h00,
            float h10,
            float h01,
            float h11,
            int renderLayer,
            boolean doubleSided,
            boolean disableDirShade,
            int color,
            float stillU0,
            float stillV0,
            float stillSizeU,
            float stillSizeV,
            float flowU0,
            float flowV0,
            float flowSizeU,
            float flowSizeV,
            float flowX,
            float flowZ,
            boolean nonCoplanar,
            Stream1QuadList.Builder out,
            int maxQuads) {
        boolean flowing = Math.abs(flowX) > 1e-5f || Math.abs(flowZ) > 1e-5f;
        float u00;
        float v00;
        float duZ;
        float dvZ;
        float duX;
        float dvX;
        if (flowing) {
            float angle = (float) (Math.atan2(flowZ, flowX) - Math.PI * 0.5);
            float s = (float) Math.sin(angle) * 0.5f;
            float c = (float) Math.cos(angle) * 0.5f;
            float centerU = flowU0 + flowSizeU;
            float centerV = flowV0 + flowSizeV;
            u00 = centerU + (-c - s) * flowSizeU;
            v00 = centerV + (-c + s) * flowSizeV;
            duZ = 2f * s * flowSizeU;
            dvZ = 2f * c * flowSizeV;
            duX = 2f * c * flowSizeU;
            dvX = -2f * s * flowSizeV;
        } else {
            u00 = stillU0;
            v00 = stillV0;
            duZ = 0f;
            dvZ = stillSizeV;
            duX = stillSizeU;
            dvX = 0f;
        }

        boolean solidTranslucent =
                renderLayer == GeneralQuadLayout.LAYER_TRANSLUCENT && ((color >>> 24) & 0xFF) != 0;
        int opaqueAlphaTag =
                (solidTranslucent ? GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG : 0)
                        | (0xFF << 24);
        if (!nonCoplanar) {
            if (out.size() >= maxQuads) {
                return;
            }
            int meta =
                    packFluidMeta(
                            renderLayer,
                            doubleSided,
                            disableDirShade,
                            QuadDirection.UP.dir(),
                            false);
            if (solidTranslucent) {
                meta = GeneralQuadLayout.withTranslucentSolidAlpha(meta, true);
            }
            out.add(
                    new GeneralQuadLayout.GeneralQuad(
                            x,
                            y + h00,
                            z,
                            meta,
                            0f,
                            h01 - h00,
                            1f,
                            color,
                            1f,
                            h10 - h00,
                            0f,
                            opaqueAlphaTag,
                            u00,
                            v00,
                            duZ,
                            dvZ,
                            duX,
                            dvX,
                            0,
                            0));
            return;
        }

        int triMeta =
                packFluidMeta(
                        renderLayer, doubleSided, disableDirShade, QuadDirection.UP.dir(), true);
        if (solidTranslucent) {
            triMeta = GeneralQuadLayout.withTranslucentSolidAlpha(triMeta, true);
        }
        if (out.size() < maxQuads) {
            out.add(
                    new GeneralQuadLayout.GeneralQuad(
                            x,
                            y + h00,
                            z,
                            triMeta,
                            0f,
                            h01 - h00,
                            1f,
                            color,
                            1f,
                            h10 - h00,
                            0f,
                            opaqueAlphaTag,
                            u00,
                            v00,
                            duZ,
                            dvZ,
                            duX,
                            dvX,
                            0,
                            0));
        }
        if (out.size() < maxQuads) {
            out.add(
                    new GeneralQuadLayout.GeneralQuad(
                            x + 1f,
                            y + h11,
                            z + 1f,
                            triMeta,
                            0f,
                            h10 - h11,
                            -1f,
                            color,
                            -1f,
                            h01 - h11,
                            0f,
                            opaqueAlphaTag,
                            u00 + duZ + duX,
                            v00 + dvZ + dvX,
                            -duZ,
                            -dvZ,
                            -duX,
                            -dvX,
                            0,
                            0));
        }
    }

    private static void emitSideFace(
            FaceVisibilityPredicate visibility,
            int x,
            int y,
            int z,
            QuadDirection dir,
            float baseX,
            float baseZ,
            float dx,
            float dz,
            float hA,
            float hB,
            int renderLayer,
            boolean doubleSided,
            boolean disableDirShade,
            int color,
            float uvMinU,
            float uvMinV,
            float uvSizeU,
            float uvSizeV,
            Stream1QuadList.Builder out,
            int maxQuads) {
        if ((hA <= 0f && hB <= 0f) || !visibility.shouldRenderFace(x, y, z, dir)) {
            return;
        }

        float bottomV = uvMinV + uvSizeV;
        boolean solidTranslucent =
                renderLayer == GeneralQuadLayout.LAYER_TRANSLUCENT && ((color >>> 24) & 0xFF) != 0;
        int opaqueAlphaTag =
                (solidTranslucent ? GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG : 0)
                        | (0xFF << 24);
        boolean isTrapezoid = Math.abs(hA - hB) >= SPLIT_EPSILON;
        if (!isTrapezoid) {
            if (out.size() >= maxQuads) {
                return;
            }
            int meta = packFluidMeta(renderLayer, doubleSided, disableDirShade, dir.dir(), false);
            if (solidTranslucent) {
                meta = GeneralQuadLayout.withTranslucentSolidAlpha(meta, true);
            }
            out.add(
                    new GeneralQuadLayout.GeneralQuad(
                            baseX,
                            y,
                            baseZ,
                            meta,
                            dx,
                            0f,
                            dz,
                            color,
                            0f,
                            hA,
                            0f,
                            opaqueAlphaTag,
                            uvMinU,
                            bottomV,
                            uvSizeU,
                            0f,
                            0f,
                            -uvSizeV * hA,
                            0,
                            0));
            return;
        }

        int triMeta = packFluidMeta(renderLayer, doubleSided, disableDirShade, dir.dir(), true);
        if (solidTranslucent) {
            triMeta = GeneralQuadLayout.withTranslucentSolidAlpha(triMeta, true);
        }
        if (out.size() < maxQuads && hA > 0f) {
            out.add(
                    new GeneralQuadLayout.GeneralQuad(
                            baseX,
                            y,
                            baseZ,
                            triMeta,
                            dx,
                            0f,
                            dz,
                            color,
                            0f,
                            hA,
                            0f,
                            opaqueAlphaTag,
                            uvMinU,
                            bottomV,
                            uvSizeU,
                            0f,
                            0f,
                            -uvSizeV * hA,
                            0,
                            0));
        }
        if (out.size() < maxQuads && hB > 0f) {
            out.add(
                    new GeneralQuadLayout.GeneralQuad(
                            baseX + dx,
                            y + hB,
                            baseZ + dz,
                            triMeta,
                            -dx,
                            hA - hB,
                            -dz,
                            color,
                            0f,
                            -hB,
                            0f,
                            opaqueAlphaTag,
                            uvMinU + uvSizeU,
                            bottomV - uvSizeV * hB,
                            -uvSizeU,
                            uvSizeV * (hB - hA),
                            0f,
                            uvSizeV * hB,
                            0,
                            0));
        }
    }

    private static float sameFluidHeight(
            FluidFieldSource source, int x, int y, int z, FluidKind kind) {
        if (source.sample(x, y + 1, z).kind() == kind) {
            return 1.0f;
        }
        FluidCell cell = source.sample(x, y, z);
        return cell.kind() == kind ? cell.ownHeight() : 0f;
    }

    private static float weightedHeight(float h) {
        return h >= 0.8f ? h * 10f : h;
    }

    private static int heightWeight(float h) {
        return h >= 0.8f ? 10 : 1;
    }
}
