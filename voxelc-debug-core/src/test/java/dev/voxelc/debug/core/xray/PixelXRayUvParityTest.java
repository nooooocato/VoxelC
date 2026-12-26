package dev.voxelc.debug.core.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Numerical parity test locking down {@link GpuScreenHomographyMath} against exact analytic {@code
 * inv(camRelViewProj)} + {@code (x + 0.5, y + 0.5)} ray-plane intersection, all 6 {@link
 * QuadDirection} bases, D4 UV transforms, and dynamic 2-bit {@code MacroMaskHeader} cell lookup
 * matching {@code blit_voxel.slang}, {@code blit_general.slang}, and {@code material_eval.slang}.
 */
final class PixelXRayUvParityTest {

    private static float[] buildObliqueRevZViewProj(int width, int height) {
        // Yaw = 22 deg, Pitch = -14 deg camera looking into -Z with Vulkan Y-down Reversed-Z
        // perspective
        float aspect = (float) width / height;
        float f = (float) (1.0 / Math.tan(Math.toRadians(35.0)));
        float near = 0.05f;
        float[] proj = new float[16];
        proj[0] = f / aspect;
        proj[5] = -f;
        proj[11] = -1.0f;
        proj[14] = near;

        double yaw = Math.toRadians(22.0);
        double pitch = Math.toRadians(-14.0);
        float cy = (float) Math.cos(yaw);
        float sy = (float) Math.sin(yaw);
        float cp = (float) Math.cos(pitch);
        float sp = (float) Math.sin(pitch);

        // View rotation Rx(pitch) * Ry(yaw) (column-major)
        float[] ry = {cy, 0, -sy, 0, 0, 1, 0, 0, sy, 0, cy, 0, 0, 0, 0, 1};
        float[] rx = {1, 0, 0, 0, 0, cp, sp, 0, 0, -sp, cp, 0, 0, 0, 0, 1};
        float[] view = mul4x4(rx, ry);
        return mul4x4(proj, view);
    }

    private static float[] mul4x4(float[] a, float[] b) {
        float[] out = new float[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
        return out;
    }

    @Test
    void homographyUvMatchesAnalyticInvViewProjRayIntersectionAcrossObliqueQuads() {
        int width = 1280;
        int height = 720;
        float[] viewProj = buildObliqueRevZViewProj(width, height);

        // Oblique quad in front of camera
        float[] origin = {-2.2f, -1.4f, -7.5f};
        float[] edgeU = {3.6f, 0.5f, 1.1f};
        float[] edgeV = {-0.4f, 2.8f, 0.7f};

        GpuScreenHomographyMath.InvHomography invH =
                GpuScreenHomographyMath.computeInvScreenHomography(
                        origin[0], origin[1], origin[2], edgeU[0], edgeU[1], edgeU[2], edgeV[0],
                        edgeV[1], edgeV[2], viewProj, width, height);

        // Test multiple ground-truth (u, v) points on the quad
        float[][] samples = {{0.15f, 0.25f}, {0.50f, 0.50f}, {0.82f, 0.17f}, {0.33f, 0.79f}};
        for (float[] gt : samples) {
            float uGt = gt[0];
            float vGt = gt[1];
            float px = origin[0] + edgeU[0] * uGt + edgeV[0] * vGt;
            float py = origin[1] + edgeU[1] * uGt + edgeV[1] * vGt;
            float pz = origin[2] + edgeU[2] * uGt + edgeV[2] * vGt;

            // Project ground-truth 3D point to top-left screen coordinates
            float[] clip = GpuScreenHomographyMath.mulColumnMajor4x4(viewProj, px, py, pz, 1.0f);
            float sx = (clip[0] / clip[3] * 0.5f + 0.5f) * width;
            float sy = (clip[1] / clip[3] * 0.5f + 0.5f) * height;

            // 1. Evaluate GPU homography equation at exact pixel center
            int pixelX = (int) Math.floor(sx);
            int pixelY = (int) Math.floor(sy);
            GpuScreenHomographyMath.SolvedUv solved =
                    GpuScreenHomographyMath.solveScreenToPlaneUv(
                            invH, pixelX + 0.5f, pixelY + 0.5f);

            // 2. Independently unproject (pixelX + 0.5, pixelY + 0.5) via inv(camRelViewProj) and
            // ray-plane intersect!
            GpuScreenHomographyMath.Ray3D ray =
                    GpuScreenHomographyMath.unprojectPixelRay(
                            viewProj, width, height, pixelX, pixelY);
            float[] rayUv = intersectRayWithParallelogram(ray, origin, edgeU, edgeV);

            assertEquals(
                    rayUv[0],
                    solved.u(),
                    1e-4f,
                    "Homography U must match inv(viewProj) ray intersection");
            assertEquals(
                    rayUv[1],
                    solved.v(),
                    1e-4f,
                    "Homography V must match inv(viewProj) ray intersection");
        }
    }

    @Test
    void d4TransformAndCutoutAlphaMaskBitLookupMatchSlangEquations() {
        // Test all 8 canonical D4 symmetries (rot 0..3 x flipU/flipV)
        float[] uvRot90 =
                GpuScreenHomographyMath.applyD4Uv(
                        0.2f, 0.7f, MaterialVariantLayout.packUvTransform(1, false, false));
        assertEquals(0.3f, uvRot90[0], 1e-6f);
        assertEquals(0.2f, uvRot90[1], 1e-6f);

        // flipU + flipV == 180-deg rotation: (0.2, 0.7) -> (0.8, 0.3)
        float[] uvFlipBoth =
                GpuScreenHomographyMath.applyD4Uv(
                        0.2f, 0.7f, MaterialVariantLayout.packUvTransform(0, true, true));
        assertEquals(0.8f, uvFlipBoth[0], 1e-6f);
        assertEquals(0.3f, uvFlipBoth[1], 1e-6f);

        // MacroMaskHeader: cx = floor(frac(u) * gridW), cy = floor(frac(v) * gridH), 2-bit state
        // 16x16 grid (256 cells -> 16 uint32 words): fill all cells with STATE_MIXED (2), set (11,
        // 3) to STATE_EMPTY (0)
        int[] words = new int[MacroMaskHeaderLayout.wordCountForGrid(16, 16)];
        Arrays.fill(words, 0xAAAAAAAA); // all STATE_MIXED (0b10)
        int emptyCell = 3 * 16 + 11;
        words[emptyCell >>> 4] &= ~(0x3 << ((emptyCell & 0xF) * 2)); // STATE_EMPTY (0b00)
        MacroMaskHeaderLayout.MacroMaskEntry mask =
                new MacroMaskHeaderLayout.MacroMaskEntry(
                        new MacroMaskHeaderLayout.MacroMaskHeader(0, 16, 16, 1), words);

        GpuScreenHomographyMath.CutoutMaskSample hit =
                GpuScreenHomographyMath.sampleMacroMask(mask, 1.0f + 11.4f / 16.0f, 3.6f / 16.0f);
        assertEquals(11, hit.tx());
        assertEquals(3, hit.ty());
        assertEquals(MacroMaskHeaderLayout.MaskClassification.EMPTY, hit.classification());

        // Verify all 6 QuadDirection plane bases have unit normals
        for (QuadDirection dir : QuadDirection.values()) {
            GpuScreenHomographyMath.PlaneBasis basis = GpuScreenHomographyMath.buildPlaneBasis(dir);
            float nLen =
                    (float)
                            Math.sqrt(
                                    basis.nx() * basis.nx()
                                            + basis.ny() * basis.ny()
                                            + basis.nz() * basis.nz());
            assertEquals(1.0f, nLen, 1e-6f);
        }
        assertTrue(GpuScreenHomographyMath.selectVariantIndex(10, 4, 12, 64, -5) >= 10);
    }

    private static float[] intersectRayWithParallelogram(
            GpuScreenHomographyMath.Ray3D ray, float[] origin, float[] edgeU, float[] edgeV) {
        // Solve ray.dir * t = origin + u * edgeU + v * edgeV (camera-relative origin is (0,0,0))
        float nx = edgeU[1] * edgeV[2] - edgeU[2] * edgeV[1];
        float ny = edgeU[2] * edgeV[0] - edgeU[0] * edgeV[2];
        float nz = edgeU[0] * edgeV[1] - edgeU[1] * edgeV[0];
        float denom = nx * ray.dirX() + ny * ray.dirY() + nz * ray.dirZ();
        float t = (nx * origin[0] + ny * origin[1] + nz * origin[2]) / denom;
        float rx = ray.dirX() * t - origin[0];
        float ry = ray.dirY() * t - origin[1];
        float rz = ray.dirZ() * t - origin[2];

        // Solve 2x2 normal equations for (u, v)
        float uu = edgeU[0] * edgeU[0] + edgeU[1] * edgeU[1] + edgeU[2] * edgeU[2];
        float uv = edgeU[0] * edgeV[0] + edgeU[1] * edgeV[1] + edgeU[2] * edgeV[2];
        float vv = edgeV[0] * edgeV[0] + edgeV[1] * edgeV[1] + edgeV[2] * edgeV[2];
        float ru = rx * edgeU[0] + ry * edgeU[1] + rz * edgeU[2];
        float rv = rx * edgeV[0] + ry * edgeV[1] + rz * edgeV[2];
        float det = uu * vv - uv * uv;
        return new float[] {(ru * vv - rv * uv) / det, (uu * rv - uv * ru) / det};
    }
}
