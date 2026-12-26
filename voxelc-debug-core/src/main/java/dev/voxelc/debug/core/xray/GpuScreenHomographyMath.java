package dev.voxelc.debug.core.xray;

import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.schema.layout.QuadDirection;

/**
 * Exact CPU mirror of VoxelC's GPU inverse screen homography, plane basis, D4 UV transforms,
 * variant hashing, dynamic 2-bit {@code MacroMaskHeader} cell lookup, 18x18x18 {@code LightGrid}
 * sampling, and {@code inv(camRelViewProj)} pixel-center ray unprojection matching {@code
 * quad_math.slang}, {@code blit_voxel.slang}, {@code blit_general.slang}, {@code
 * material_eval.slang}, and {@code light_sampling.slang}.
 */
public final class GpuScreenHomographyMath {

    private GpuScreenHomographyMath() {}

    /** Canonical axial face plane basis matching {@code quad_math.slang::buildPlaneBasis}. */
    public record PlaneBasis(
            float ox,
            float oy,
            float oz,
            float ux,
            float uy,
            float uz,
            float vx,
            float vy,
            float vz,
            float nx,
            float ny,
            float nz,
            float stSignU,
            float stSignV,
            float stOffsetU,
            float stOffsetV) {}

    /** Inverse 3x3 screen homography rows mapping {@code (px, py, 1) -> (u*w, v*w, w)}. */
    public record InvHomography(
            float r0x,
            float r0y,
            float r0z,
            float r1x,
            float r1y,
            float r1z,
            float r2x,
            float r2y,
            float r2z) {}

    /**
     * Perspective-correct plane {@code (u, v)} and screen-space Jacobian {@code (duv/dx, duv/dy)}.
     */
    public record SolvedUv(float u, float v, float duDx, float dvDx, float duDy, float dvDy) {}

    /**
     * Normalized camera-relative ray direction passing through pixel center {@code (x + 0.5, y +
     * 0.5)}.
     */
    public record Ray3D(float dirX, float dirY, float dirZ) {}

    /** Result of sampling a dynamic 2-bit {@code MacroMaskHeader} grid at sprite-local UV. */
    public record CutoutMaskSample(
            int tx,
            int ty,
            int cellIndex,
            MacroMaskHeaderLayout.MaskClassification classification) {}

    /** Column-major {@code M * vec4(x, y, z, w)} matching Slang {@code mul(camRelViewProj, v)}. */
    public static float[] mulColumnMajor4x4(float[] m, float x, float y, float z, float w) {
        return new float[] {
            m[0] * x + m[4] * y + m[8] * z + m[12] * w,
            m[1] * x + m[5] * y + m[9] * z + m[13] * w,
            m[2] * x + m[6] * y + m[10] * z + m[14] * w,
            m[3] * x + m[7] * y + m[11] * z + m[15] * w
        };
    }

    /** Exact mirror of {@code quad_math.slang::buildPlaneBasis}. */
    public static PlaneBasis buildPlaneBasis(QuadDirection dir) {
        return switch (dir) {
            case EAST -> new PlaneBasis(1, 0, 0, 0, 0, 1, 0, 1, 0, 1, 0, 0, -1, -1, 1, 1);
            case WEST -> new PlaneBasis(0, 0, 0, 0, 0, 1, 0, 1, 0, -1, 0, 0, 1, -1, 0, 1);
            case UP -> new PlaneBasis(0, 1, 0, 1, 0, 0, 0, 0, 1, 0, 1, 0, 1, 1, 0, 0);
            case DOWN -> new PlaneBasis(0, 0, 0, 1, 0, 0, 0, 0, 1, 0, -1, 0, 1, -1, 0, 1);
            case SOUTH -> new PlaneBasis(0, 0, 1, 1, 0, 0, 0, 1, 0, 0, 0, 1, 1, -1, 0, 1);
            case NORTH -> new PlaneBasis(0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, -1, -1, -1, 1, 1);
        };
    }

    /** Exact mirror of {@code quad_math.slang::computeInvScreenHomography}. */
    public static InvHomography computeInvScreenHomography(
            float ox,
            float oy,
            float oz,
            float ux,
            float uy,
            float uz,
            float vx,
            float vy,
            float vz,
            float[] camRelViewProj,
            float viewportW,
            float viewportH) {
        float[] c0 = mulColumnMajor4x4(camRelViewProj, ox, oy, oz, 1.0f);
        float[] du = mulColumnMajor4x4(camRelViewProj, ux, uy, uz, 0.0f);
        float[] dv = mulColumnMajor4x4(camRelViewProj, vx, vy, vz, 0.0f);

        float hxX = (du[0] + du[3]) * 0.5f * viewportW;
        float hxY = (dv[0] + dv[3]) * 0.5f * viewportW;
        float hxZ = (c0[0] + c0[3]) * 0.5f * viewportW;

        float hyX = (du[1] + du[3]) * 0.5f * viewportH;
        float hyY = (dv[1] + dv[3]) * 0.5f * viewportH;
        float hyZ = (c0[1] + c0[3]) * 0.5f * viewportH;

        float hwX = du[3];
        float hwY = dv[3];
        float hwZ = c0[3];

        // cof0 = cross(hy, hw), cof1 = cross(hw, hx), cof2 = cross(hx, hy)
        float c0x = hyY * hwZ - hyZ * hwY;
        float c0y = hyZ * hwX - hyX * hwZ;
        float c0z = hyX * hwY - hyY * hwX;

        float c1x = hwY * hxZ - hwZ * hxY;
        float c1y = hwZ * hxX - hwX * hxZ;
        float c1z = hwX * hxY - hwY * hxX;

        float c2x = hxY * hyZ - hxZ * hyY;
        float c2y = hxZ * hyX - hxX * hyZ;
        float c2z = hxX * hyY - hxY * hyX;

        float det = hxX * c0x + hxY * c0y + hxZ * c0z;
        float invDet = Math.abs(det) > 1e-12f ? (1.0f / det) : 0.0f;
        return new InvHomography(
                c0x * invDet,
                c1x * invDet,
                c2x * invDet,
                c0y * invDet,
                c1y * invDet,
                c2y * invDet,
                c0z * invDet,
                c1z * invDet,
                c2z * invDet);
    }

    /** Exact mirror of {@code quad_math.slang::solveScreenToPlaneUv}. */
    public static SolvedUv solveScreenToPlaneUv(
            InvHomography h, float pixelCenterX, float pixelCenterY) {
        float uw = h.r0x() * pixelCenterX + h.r0y() * pixelCenterY + h.r0z();
        float vw = h.r1x() * pixelCenterX + h.r1y() * pixelCenterY + h.r1z();
        float w = h.r2x() * pixelCenterX + h.r2y() * pixelCenterY + h.r2z();
        float invW = Math.abs(w) > 1e-12f ? (1.0f / w) : 0.0f;
        float u = uw * invW;
        float v = vw * invW;
        float duDx = (h.r0x() - u * h.r2x()) * invW;
        float dvDx = (h.r1x() - v * h.r2x()) * invW;
        float duDy = (h.r0y() - u * h.r2y()) * invW;
        float dvDy = (h.r1y() - v * h.r2y()) * invW;
        return new SolvedUv(u, v, duDx, dvDx, duDy, dvDy);
    }

    /** Exact mirror of {@code material_eval.slang::applyD4UvAndDerivs} for UV coordinates. */
    public static float[] applyD4Uv(float s, float t, int rawTransform) {
        int rot = rawTransform & 0x3;
        int flipU = (rawTransform >>> 2) & 0x1;
        int flipV = (rawTransform >>> 3) & 0x1;
        if (flipU != 0 && flipV != 0) {
            rot = (rot + 2) & 0x3;
            flipU = 0;
            flipV = 0;
        }
        float px = flipU != 0 ? (1.0f - s) : s;
        float py = flipV != 0 ? (1.0f - t) : t;
        return switch (rot) {
            case 1 -> new float[] {1.0f - py, px};
            case 2 -> new float[] {1.0f - px, 1.0f - py};
            case 3 -> new float[] {py, 1.0f - px};
            default -> new float[] {px, py};
        };
    }

    /**
     * Exact mirror of {@code material_eval.slang::applyD4UvAndDerivs} for UV screen-space
     * derivatives.
     */
    public static float[] applyD4UvDeriv(float du, float dv, int rawTransform) {
        int rot = rawTransform & 0x3;
        int flipU = (rawTransform >>> 2) & 0x1;
        int flipV = (rawTransform >>> 3) & 0x1;
        if (flipU != 0 && flipV != 0) {
            rot = (rot + 2) & 0x3;
            flipU = 0;
            flipV = 0;
        }
        float dx = flipU != 0 ? -du : du;
        float dy = flipV != 0 ? -dv : dv;
        return switch (rot) {
            case 1 -> new float[] {-dy, dx};
            case 2 -> new float[] {-dx, -dy};
            case 3 -> new float[] {dy, -dx};
            default -> new float[] {dx, dy};
        };
    }

    /** Exact mirror of {@code material_eval.slang::selectVariantIndex}. */
    public static int selectVariantIndex(
            int variantOffset, int variantCount, int worldX, int worldY, int worldZ) {
        if (variantCount <= 1) {
            return variantOffset;
        }
        long i = (long) (worldX * 3129871) ^ ((long) worldZ * 116129781L) ^ (long) worldY;
        i = i * i * 42317861L + i * 11L;
        long seed = ((i >> 16) ^ 25214903917L) & 0xFFFFFFFFFFFFL;
        long nextSeed = (seed * 25214903917L + 11L) & 0xFFFFFFFFFFFFL;
        int h = (int) (nextSeed >>> 17);
        if ((variantCount & (variantCount - 1)) == 0) {
            long prod = Integer.toUnsignedLong(variantCount) * Integer.toUnsignedLong(h);
            return variantOffset + (int) (prod >>> 31);
        }
        return variantOffset + Integer.remainderUnsigned(h, variantCount);
    }

    /** Exact mirror of {@code material_eval.slang::testMacroBlockMask} cell lookup. */
    public static CutoutMaskSample sampleMacroMask(
            MacroMaskHeaderLayout.MacroMaskEntry mask, float spriteLocalU, float spriteLocalV) {
        if (mask == null) {
            return new CutoutMaskSample(
                    -1, -1, -1, MacroMaskHeaderLayout.MaskClassification.INDETERMINATE);
        }
        int gridW = mask.header().gridW();
        int gridH = mask.header().gridH();
        float fu = spriteLocalU - (float) Math.floor(spriteLocalU);
        float fv = spriteLocalV - (float) Math.floor(spriteLocalV);
        int tx = Math.clamp((int) Math.floor(fu * gridW), 0, gridW - 1);
        int ty = Math.clamp((int) Math.floor(fv * gridH), 0, gridH - 1);
        int cellIdx = ty * gridW + tx;
        return new CutoutMaskSample(tx, ty, cellIdx, mask.classifyCell(tx, ty));
    }

    /**
     * Exact mirror of {@code light_sampling.slang::sampleLightGrid} returning {@code [blockLight,
     * skyLight]}.
     */
    public static int[] sampleLightGrid(
            byte[] sectionLightGridBytes, int localX, int localY, int localZ) {
        if (sectionLightGridBytes == null || sectionLightGridBytes.length < 5_832) {
            return new int[] {0, 0};
        }
        int px = Math.clamp(localX + 1, 0, 17);
        int py = Math.clamp(localY + 1, 0, 17);
        int pz = Math.clamp(localZ + 1, 0, 17);
        int byteIdx = (py * 18 + pz) * 18 + px;
        int packed = sectionLightGridBytes[byteIdx] & 0xFF;
        return new int[] {packed & 0xF, (packed >>> 4) & 0xF};
    }

    /**
     * Converts a top-left screen-space pixel Y coordinate ({@code 0 = top}, {@code height - 1 =
     * bottom}) to VoxelC/Renderpearl bottom-up GPU pixel Y ({@code 0 = bottom}, {@code height - 1 =
     * top}).
     */
    public static int screenYToGpuY(int screenY, int viewportH) {
        return Math.max(0, viewportH - 1 - screenY);
    }

    /**
     * Unprojects GPU pixel center {@code (gpuPixelX + 0.5, gpuPixelY + 0.5)} matching {@code
     * camRelViewProj}'s clip Y orientation ({@code ndcY = (gpuPixelY + 0.5)/H * 2 - 1}; use {@link
     * #screenYToGpuY(int, int)} for top-left screen coordinates under OpenGL/Renderpearl Y-up
     * matrices) through {@code inv(camRelViewProj)} to yield a normalized camera-relative ray.
     */
    public static Ray3D unprojectPixelRay(
            float[] camRelViewProj, int viewportW, int viewportH, int gpuPixelX, int gpuPixelY) {
        double[] inv = invertColumnMajor4x4(camRelViewProj);
        return unprojectPixelRayFromInverse(inv, viewportW, viewportH, gpuPixelX, gpuPixelY);
    }

    /**
     * Unprojects GPU pixel center {@code (gpuPixelX + 0.5, gpuPixelY + 0.5)} using a pre-inverted
     * {@code inv(camRelViewProj)} matrix. Automatically orients the ray outward under both
     * Reversed-Z ({@code z=1} near, {@code z=0.5} mid) and standard forward-Z projections.
     */
    public static Ray3D unprojectPixelRayFromInverse(
            double[] inv, int viewportW, int viewportH, int gpuPixelX, int gpuPixelY) {
        double ndcX = ((gpuPixelX + 0.5) / Math.max(1, viewportW)) * 2.0 - 1.0;
        double ndcY = ((gpuPixelY + 0.5) / Math.max(1, viewportH)) * 2.0 - 1.0;

        // Reversed-Z: near plane is z=1.0, mid plane is z=0.5 (handles infinite far cleanly)
        double[] pNear = mulColMajor4x4Double(inv, ndcX, ndcY, 1.0, 1.0);
        double[] pMid = mulColMajor4x4Double(inv, ndcX, ndcY, 0.5, 1.0);

        double nx = pNear[0] / pNear[3];
        double ny = pNear[1] / pNear[3];
        double nz = pNear[2] / pNear[3];
        double fx = pMid[0] / pMid[3];
        double fy = pMid[1] / pMid[3];
        double fz = pMid[2] / pMid[3];

        double nearDistSq = nx * nx + ny * ny + nz * nz;
        double midDistSq = fx * fx + fy * fy + fz * fz;
        double sign = midDistSq >= nearDistSq ? 1.0 : -1.0;
        double dx = (fx - nx) * sign;
        double dy = (fy - ny) * sign;
        double dz = (fz - nz) * sign;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-12) {
            return new Ray3D(0.0f, 0.0f, -1.0f);
        }
        return new Ray3D((float) (dx / len), (float) (dy / len), (float) (dz / len));
    }

    private static double[] mulColMajor4x4Double(
            double[] m, double x, double y, double z, double w) {
        return new double[] {
            m[0] * x + m[4] * y + m[8] * z + m[12] * w,
            m[1] * x + m[5] * y + m[9] * z + m[13] * w,
            m[2] * x + m[6] * y + m[10] * z + m[14] * w,
            m[3] * x + m[7] * y + m[11] * z + m[15] * w
        };
    }

    /** Double-precision Gauss-Jordan inversion of a column-major 4x4 matrix. */
    public static double[] invertColumnMajor4x4(float[] m) {
        double[][] a = new double[4][8];
        for (int row = 0; row < 4; row++) {
            for (int col = 0; col < 4; col++) {
                a[row][col] = m[col * 4 + row];
            }
            a[row][row + 4] = 1.0;
        }
        for (int col = 0; col < 4; col++) {
            int pivot = col;
            double maxAbs = Math.abs(a[col][col]);
            for (int r = col + 1; r < 4; r++) {
                double v = Math.abs(a[r][col]);
                if (v > maxAbs) {
                    maxAbs = v;
                    pivot = r;
                }
            }
            if (maxAbs < 1e-18) {
                throw new IllegalArgumentException("camRelViewProj matrix is singular");
            }
            if (pivot != col) {
                double[] tmp = a[col];
                a[col] = a[pivot];
                a[pivot] = tmp;
            }
            double diag = a[col][col];
            for (int c = 0; c < 8; c++) {
                a[col][c] /= diag;
            }
            for (int r = 0; r < 4; r++) {
                if (r == col) {
                    continue;
                }
                double factor = a[r][col];
                for (int c = 0; c < 8; c++) {
                    a[r][c] -= factor * a[col][c];
                }
            }
        }
        double[] out = new double[16];
        for (int row = 0; row < 4; row++) {
            for (int col = 0; col < 4; col++) {
                out[col * 4 + row] = a[row][col + 4];
            }
        }
        return out;
    }
}
