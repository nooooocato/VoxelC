package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;

import java.util.List;
import java.util.Objects;

/**
 * Pure fluid geometry extractor implementing Spec Sections 4.2 and 5.3:
 * <ul>
 *   <li>Corner heights use the diagonal-behind-solid guard ({@code side1H > 0 || side2H > 0}) so
 *       diagonal water behind two solid blocks never distorts corners.</li>
 *   <li>Non-coplanar tops ({@code |(h00 + h11) - (h10 + h01)| >= 1e-4}) and trapezoidal sides
 *       ({@code |hA - hB| >= 1e-4}) split into native triangles ({@code isTriangle = 1}).</li>
 *   <li>Bottom and 4 sides are inset inward by {@code 0.001f} to prevent Z-fighting with adjacent
 *       solid/ice blocks; zero-height sides are skipped.</li>
 *   <li>Water top is translucent + {@code doubleSided = true}; lava is opaque emissive with
 *       {@code disableDirShade = true}.</li>
 * </ul>
 */
public final class FluidQuadExtractor {

    /** Coplanarity / trapezoid split threshold (Spec 4.2). */
    public static final float SPLIT_EPSILON = 1e-4f;

    /** Inward inset for fluid bottom and side faces (Spec 4.2 & 5.3). */
    public static final float FACE_INSET = 0.001f;

    /** Fluid kind supported by VoxelC fluid extraction. */
    public enum FluidKind {
        NONE,
        WATER,
        LAVA
    }

    /**
     * Pure fluid cell sample at section-local padded coordinate {@code (x, y, z)}.
     *
     * @param kind         fluid kind
     * @param ownHeight    raw fluid height in {@code [0, 1]} ({@code 0} for non-fluid)
     * @param solidOccludes {@code true} if the cell is a solid block blocking fluid flow
     * @param packedColor  little-endian RGBA8 tint
     */
    public record FluidCell(
            FluidKind kind,
            float ownHeight,
            boolean solidOccludes,
            int packedColor
    ) {
        public static final FluidCell EMPTY = new FluidCell(FluidKind.NONE, 0f, false, 0xFFFFFFFF);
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

    private FluidQuadExtractor() {
    }

    /**
     * Computes one fluid corner height using the Spec 4.2 & 5.3 diagonal-behind-solid guard.
     *
     * <p>Diagonal neighbor {@code (dx, dz)} is sampled ONLY when {@code side1H > 0 || side2H > 0}.
     *
     * @param source fluid field source
     * @param x      local X
     * @param y      local Y
     * @param z      local Z
     * @param kind   fluid kind being meshed
     * @param dx     corner X step ({@code -1} or {@code +1})
     * @param dz     corner Z step ({@code -1} or {@code +1})
     * @return corner height in {@code [0, 1]}
     */
    public static float computeCornerHeight(
            FluidFieldSource source,
            int x,
            int y,
            int z,
            FluidKind kind,
            int dx,
            int dz) {
        Objects.requireNonNull(source, "source");
        if (source.sample(x, y + 1, z).kind() == kind) {
            return 1.0f;
        }

        float centerH = sameFluidHeight(source, x, y, z, kind);
        float side1H = sameFluidHeight(source, x + dx, y, z, kind);
        float side2H = sameFluidHeight(source, x, y, z + dz, kind);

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
     * @param source     fluid field source
     * @param visibility face visibility predicate
     * @param x          local X in {@code [0, 15]}
     * @param y          local Y in {@code [0, 15]}
     * @param z          local Z in {@code [0, 15]}
     * @param uvMinU     sprite min U
     * @param uvMinV     sprite min V
     * @param uvSizeU    sprite U span
     * @param uvSizeV    sprite V span
     * @param out        target quad list
     * @param maxQuads   Stream 1 cap ({@code 65,535})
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
                source, visibility, x, y, z,
                uvMinU, uvMinV, uvSizeU, uvSizeV,
                uvMinU, uvMinV, uvSizeU, uvSizeV,
                out, maxQuads);
    }

    /**
     * Extracts all visible fluid faces for voxel {@code (x, y, z)} using separate still and flowing
     * sprite UV bounds (sloped tops and vertical sides use flowing UVs; flat still tops use still UVs).
     */
    public static void extractCell(
            FluidFieldSource source,
            FaceVisibilityPredicate visibility,
            int x, int y, int z,
            float stillU0, float stillV0, float stillSizeU, float stillSizeV,
            float flowU0, float flowV0, float flowSizeU, float flowSizeV,
            List<GeneralQuadLayout.GeneralQuad> out,
            int maxQuads) {
        FluidCell cell = source.sample(x, y, z);
        if (cell.kind() == FluidKind.NONE || out.size() >= maxQuads) {
            return;
        }

        boolean isLava = cell.kind() == FluidKind.LAVA;
        int renderLayer = isLava ? GeneralQuadLayout.LAYER_OPAQUE : GeneralQuadLayout.LAYER_TRANSLUCENT;
        boolean disableDirShade = isLava;
        int color = cell.packedColor();

        float h00 = computeCornerHeight(source, x, y, z, cell.kind(), -1, -1);
        float h10 = computeCornerHeight(source, x, y, z, cell.kind(), +1, -1);
        float h01 = computeCornerHeight(source, x, y, z, cell.kind(), -1, +1);
        float h11 = computeCornerHeight(source, x, y, z, cell.kind(), +1, +1);

        // Top face (+Y): water top is doubleSided = true; splits into 2 triangles if non-coplanar.
        if (visibility.shouldRenderFace(x, y, z, QuadDirection.UP)) {
            boolean topDoubleSided = !isLava;
            boolean nonCoplanar = Math.abs((h00 + h11) - (h10 + h01)) >= SPLIT_EPSILON;
            boolean sloped = nonCoplanar
                    || Math.abs(h00 - h10) >= SPLIT_EPSILON
                    || Math.abs(h00 - h01) >= SPLIT_EPSILON
                    || Math.abs(h00 - h11) >= SPLIT_EPSILON;
            float topU0 = sloped ? flowU0 : stillU0;
            float topV0 = sloped ? flowV0 : stillV0;
            float topSizeU = sloped ? flowSizeU : stillSizeU;
            float topSizeV = sloped ? flowSizeV : stillSizeV;
            emitTopFace(
                    x, y, z, h00, h10, h01, h11,
                    renderLayer, topDoubleSided, disableDirShade, color,
                    topU0, topV0, topSizeU, topSizeV, nonCoplanar, out, maxQuads);
        }

        // Bottom face (-Y): inset inward by FACE_INSET (0.001f).
        if (visibility.shouldRenderFace(x, y, z, QuadDirection.DOWN) && out.size() < maxQuads) {
            int meta = GeneralQuadLayout.packMeta(
                    renderLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, false, false, true,
                    disableDirShade, QuadDirection.DOWN.dir(), false, 0);
            out.add(new GeneralQuadLayout.GeneralQuad(
                    x, y + FACE_INSET, z, meta,
                    1f, 0f, 0f, color,
                    0f, 0f, 1f, 0,
                    stillU0, stillV0, stillSizeU, 0f, 0f, stillSizeV,
                    0, 0));
        }

        // 4 Horizontal sides: inset inward by FACE_INSET; skip zero-height; split trapezoids (use flowing UVs).
        emitSideFace(visibility, x, y, z, QuadDirection.NORTH,
                x, z + FACE_INSET, 1f, 0f, h00, h10,
                renderLayer, disableDirShade, color, flowU0, flowV0, flowSizeU, flowSizeV, out, maxQuads);
        emitSideFace(visibility, x, y, z, QuadDirection.SOUTH,
                x, z + 1f - FACE_INSET, 1f, 0f, h01, h11,
                renderLayer, disableDirShade, color, flowU0, flowV0, flowSizeU, flowSizeV, out, maxQuads);
        emitSideFace(visibility, x, y, z, QuadDirection.WEST,
                x + FACE_INSET, z, 0f, 1f, h00, h01,
                renderLayer, disableDirShade, color, flowU0, flowV0, flowSizeU, flowSizeV, out, maxQuads);
        emitSideFace(visibility, x, y, z, QuadDirection.EAST,
                x + 1f - FACE_INSET, z, 0f, 1f, h10, h11,
                renderLayer, disableDirShade, color, flowU0, flowV0, flowSizeU, flowSizeV, out, maxQuads);
    }

    private static void emitTopFace(
            int x, int y, int z,
            float h00, float h10, float h01, float h11,
            int renderLayer, boolean doubleSided, boolean disableDirShade, int color,
            float uvMinU, float uvMinV, float uvSizeU, float uvSizeV,
            boolean nonCoplanar,
            List<GeneralQuadLayout.GeneralQuad> out,
            int maxQuads) {
        if (!nonCoplanar) {
            if (out.size() >= maxQuads) {
                return;
            }
            int meta = GeneralQuadLayout.packMeta(
                    renderLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, doubleSided, false, true,
                    disableDirShade, QuadDirection.UP.dir(), false, 0);
            // Outward +Y CCW: edgeU along +Z, edgeV along +X -> cross(+Z, +X) = +Y.
            out.add(new GeneralQuadLayout.GeneralQuad(
                    x, y + h00, z, meta,
                    0f, h01 - h00, 1f, color,
                    1f, h10 - h00, 0f, 0,
                    uvMinU, uvMinV, 0f, uvSizeV, uvSizeU, 0f,
                    0, 0));
            return;
        }

        int triMeta = GeneralQuadLayout.packMeta(
                renderLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, doubleSided, false, true,
                disableDirShade, QuadDirection.UP.dir(), true, 0);
        // Triangle 1 (+Y CCW): (0,h00,0) -> (0,h01,1) -> (1,h10,0)
        if (out.size() < maxQuads) {
            out.add(new GeneralQuadLayout.GeneralQuad(
                    x, y + h00, z, triMeta,
                    0f, h01 - h00, 1f, color,
                    1f, h10 - h00, 0f, 0,
                    uvMinU, uvMinV, 0f, uvSizeV, uvSizeU, 0f,
                    0, 0));
        }
        // Triangle 2 (+Y CCW): (1,h11,1) -> (1,h10,0) -> (0,h01,1)
        if (out.size() < maxQuads) {
            out.add(new GeneralQuadLayout.GeneralQuad(
                    x + 1f, y + h11, z + 1f, triMeta,
                    0f, h10 - h11, -1f, color,
                    -1f, h01 - h11, 0f, 0,
                    uvMinU + uvSizeU, uvMinV + uvSizeV, 0f, -uvSizeV, -uvSizeU, 0f,
                    0, 0));
        }
    }

    private static void emitSideFace(
            FaceVisibilityPredicate visibility,
            int x, int y, int z,
            QuadDirection dir,
            float baseX, float baseZ,
            float dx, float dz,
            float hA, float hB,
            int renderLayer, boolean disableDirShade, int color,
            float uvMinU, float uvMinV, float uvSizeU, float uvSizeV,
            List<GeneralQuadLayout.GeneralQuad> out,
            int maxQuads) {
        if ((hA <= 0f && hB <= 0f) || !visibility.shouldRenderFace(x, y, z, dir)) {
            return;
        }

        boolean isTrapezoid = Math.abs(hA - hB) >= SPLIT_EPSILON;
        if (!isTrapezoid) {
            if (out.size() >= maxQuads) {
                return;
            }
            int meta = GeneralQuadLayout.packMeta(
                    renderLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, false, false, true,
                    disableDirShade, dir.dir(), false, 0);
            out.add(new GeneralQuadLayout.GeneralQuad(
                    baseX, y, baseZ, meta,
                    dx, 0f, dz, color,
                    0f, hA, 0f, 0,
                    uvMinU, uvMinV, uvSizeU, 0f, 0f, uvSizeV * hA,
                    0, 0));
            return;
        }

        int triMeta = GeneralQuadLayout.packMeta(
                renderLayer, GeneralQuadLayout.ALPHA_CUTOFF_NONE, false, false, true,
                disableDirShade, dir.dir(), true, 0);
        // Triangle 1: bottom-A -> bottom-B -> top-A
        if (out.size() < maxQuads && hA > 0f) {
            out.add(new GeneralQuadLayout.GeneralQuad(
                    baseX, y, baseZ, triMeta,
                    dx, 0f, dz, color,
                    0f, hA, 0f, 0,
                    uvMinU, uvMinV, uvSizeU, 0f, 0f, uvSizeV * hA,
                    0, 0));
        }
        // Triangle 2: top-B -> top-A -> bottom-B
        if (out.size() < maxQuads && hB > 0f) {
            out.add(new GeneralQuadLayout.GeneralQuad(
                    baseX + dx, y + hB, baseZ + dz, triMeta,
                    -dx, hA - hB, -dz, color,
                    0f, -hB, 0f, 0,
                    uvMinU + uvSizeU, uvMinV + uvSizeV * hB,
                    -uvSizeU, uvSizeV * (hA - hB),
                    0f, -uvSizeV * hB,
                    0, 0));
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
