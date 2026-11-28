package dev.voxelc.adapter.world;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3fc;

/**
 * Indigo-inspired smooth trilinear AO and light calculator for Stream 1 static block models.
 *
 * <p>Key improvements over vanilla {@code BlockModelLighter}:
 * <ul>
 *   <li>Fixes {@code MC-138211} (samples diagonal permeability on the actual face plane rather than
 *       offsetting an extra block along the face normal).</li>
 *   <li>Blends inner ({@code pos}) and outer ({@code pos + face}) face AO/light planes by exact
 *       vertex inset depth, eliminating harsh AO jumps on beds, fences, stairs, slabs, and other
 *       non-full-cube models.</li>
 *   <li>Preserves inner light when an inset face sits near an opaque neighbor so contact shadows
 *       darken AO smoothly without crushing block/sky light to zero.</li>
 *   <li>Uses the exact same {@code smoothBlendCorner} formula as Stream 0 {@code blit_voxel.slang}
 *       for seamless Stream 0 / Stream 1 transitions.</li>
 * </ul>
 */
public final class SmoothBlockLighter {

    private static final float FLUSH_EPS = 1e-4f;

    /** Cached 4-corner AO + smooth light on one axial plane of the current block. */
    static final class FacePlaneData {
        float ao00, ao10, ao11, ao01;
        float blk00, blk10, blk11, blk01;
        float sky00, sky10, sky11, sky01;
        boolean hasLight;
    }

    /** Per-quad baked lighting output: 4×uint8 shade + 4×uint8 packed (sky<<4 | block). */
    public record BakedQuadLight(int shadeWord, int lightWord) {
    }

    private final FacePlaneData[] outerPlanes = new FacePlaneData[6];
    private final FacePlaneData[] innerPlanes = new FacePlaneData[6];
    private int outerValidMask;
    private int innerValidMask;

    private final BlockPos.MutableBlockPos basePos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos samplePos = new BlockPos.MutableBlockPos();

    private BlockAndTintGetter level;
    private int blockX;
    private int blockY;
    private int blockZ;

    public SmoothBlockLighter() {
        for (int i = 0; i < 6; i++) {
            outerPlanes[i] = new FacePlaneData();
            innerPlanes[i] = new FacePlaneData();
        }
    }

    /** Resets per-block cached face planes for a new block position. */
    public void prepareBlock(BlockAndTintGetter level, int wx, int wy, int wz) {
        this.level = level;
        this.blockX = wx;
        this.blockY = wy;
        this.blockZ = wz;
        this.outerValidMask = 0;
        this.innerValidMask = 0;
    }

    /**
     * Evaluates smooth trilinear AO and light for all 4 vertices of {@code quad}.
     *
     * @param quad         baked static model quad
     * @param quadEmission per-quad light emission in {@code [0, 15]}
     * @param fullBright   whether the quad is emissive / full-bright
     * @return packed {@link BakedQuadLight}
     */
    public BakedQuadLight lightQuadAo(BakedQuad quad, int quadEmission, boolean fullBright) {
        Direction face = quad.direction();
        if (face == null) {
            face = Direction.UP;
        }
        CardinalLighting cardinal = level.cardinalLighting();
        Direction shadeOverride = quad.materialInfo().shadeDirectionOverride();
        float dirShade = cardinal.byFace(shadeOverride != null ? shadeOverride : face);

        int shadeWord = 0;
        int lightWord = 0;
        for (int c = 0; c < 4; c++) {
            Vector3fc p = quad.position(c);
            float u = clamp01(faceU(face, p.x(), p.y(), p.z()));
            float v = clamp01(faceV(face, p.x(), p.y(), p.z()));
            float depth = clamp01(faceDepth(face, p.x(), p.y(), p.z()));

            float ao;
            float blk;
            float sky;
            if (depth >= 1.0f - FLUSH_EPS) {
                FacePlaneData outer = getOrComputePlane(face, true);
                ao = bilerp(outer.ao00, outer.ao10, outer.ao11, outer.ao01, u, v);
                blk = bilerp(outer.blk00, outer.blk10, outer.blk11, outer.blk01, u, v);
                sky = bilerp(outer.sky00, outer.sky10, outer.sky11, outer.sky01, u, v);
            } else if (depth <= FLUSH_EPS) {
                FacePlaneData inner = getOrComputePlane(face, false);
                ao = bilerp(inner.ao00, inner.ao10, inner.ao11, inner.ao01, u, v);
                blk = bilerp(inner.blk00, inner.blk10, inner.blk11, inner.blk01, u, v);
                sky = bilerp(inner.sky00, inner.sky10, inner.sky11, inner.sky01, u, v);
            } else {
                FacePlaneData inner = getOrComputePlane(face, false);
                FacePlaneData outer = getOrComputePlane(face, true);
                float aoIn = bilerp(inner.ao00, inner.ao10, inner.ao11, inner.ao01, u, v);
                float aoOut = bilerp(outer.ao00, outer.ao10, outer.ao11, outer.ao01, u, v);
                ao = aoIn + (aoOut - aoIn) * depth;

                float blkIn = bilerp(inner.blk00, inner.blk10, inner.blk11, inner.blk01, u, v);
                float skyIn = bilerp(inner.sky00, inner.sky10, inner.sky11, inner.sky01, u, v);
                if (outer.hasLight) {
                    float blkOut = bilerp(outer.blk00, outer.blk10, outer.blk11, outer.blk01, u, v);
                    float skyOut = bilerp(outer.sky00, outer.sky10, outer.sky11, outer.sky01, u, v);
                    blk = blkIn + (blkOut - blkIn) * depth;
                    sky = skyIn + (skyOut - skyIn) * depth;
                } else {
                    blk = blkIn;
                    sky = skyIn;
                }
            }

            int shadeByte = Math.clamp(Math.round(ao * dirShade * 255.0f), 1, 255);
            int lightByte;
            if (fullBright) {
                lightByte = 0xFF;
            } else {
                int blkInt = Math.clamp(Math.max(Math.round(blk), quadEmission), 0, 15);
                int skyInt = Math.clamp(Math.round(sky), 0, 15);
                lightByte = (skyInt << 4) | blkInt;
            }
            shadeWord |= (shadeByte & 0xFF) << (c * 8);
            lightWord |= (lightByte & 0xFF) << (c * 8);
        }
        return new BakedQuadLight(shadeWord, lightWord);
    }

    private FacePlaneData getOrComputePlane(Direction face, boolean outer) {
        int idx = face.get3DDataValue();
        int bit = 1 << idx;
        if (outer) {
            if ((outerValidMask & bit) == 0) {
                computePlane(outerPlanes[idx], face, true);
                outerValidMask |= bit;
            }
            return outerPlanes[idx];
        }
        if ((innerValidMask & bit) == 0) {
            computePlane(innerPlanes[idx], face, false);
            innerValidMask |= bit;
        }
        return innerPlanes[idx];
    }

    private void computePlane(FacePlaneData out, Direction face, boolean outer) {
        int bx = blockX + (outer ? face.getStepX() : 0);
        int by = blockY + (outer ? face.getStepY() : 0);
        int bz = blockZ + (outer ? face.getStepZ() : 0);
        basePos.set(bx, by, bz);

        BlockState cState = level.getBlockState(basePos);
        float cShade = cState.getShadeBrightness(level, basePos);
        int cLight = sampleLightCoords(cState, basePos);
        float cBlk = LightCoordsUtil.block(cLight);
        float cSky = LightCoordsUtil.sky(cLight);
        out.hasLight = !cState.isSolidRender() || cBlk > 0.0f || cSky > 0.0f;

        Direction uDir = uAxisDir(face);
        Direction vDir = vAxisDir(face);
        int ux = uDir.getStepX(), uy = uDir.getStepY(), uz = uDir.getStepZ();
        int vx = vDir.getStepX(), vy = vDir.getStepY(), vz = vDir.getStepZ();

        // 4 edge neighbors on the actual face plane (fixes MC-138211).
        samplePos.set(bx - ux, by - uy, bz - uz);
        BlockState sU0 = level.getBlockState(samplePos);
        float shU0 = sU0.getShadeBrightness(level, samplePos);
        boolean lpU0 = sU0.isLightPermeable();
        int lU0 = sampleLightCoords(sU0, samplePos);

        samplePos.set(bx + ux, by + uy, bz + uz);
        BlockState sU1 = level.getBlockState(samplePos);
        float shU1 = sU1.getShadeBrightness(level, samplePos);
        boolean lpU1 = sU1.isLightPermeable();
        int lU1 = sampleLightCoords(sU1, samplePos);

        samplePos.set(bx - vx, by - vy, bz - vz);
        BlockState sV0 = level.getBlockState(samplePos);
        float shV0 = sV0.getShadeBrightness(level, samplePos);
        boolean lpV0 = sV0.isLightPermeable();
        int lV0 = sampleLightCoords(sV0, samplePos);

        samplePos.set(bx + vx, by + vy, bz + vz);
        BlockState sV1 = level.getBlockState(samplePos);
        float shV1 = sV1.getShadeBrightness(level, samplePos);
        boolean lpV1 = sV1.isLightPermeable();
        int lV1 = sampleLightCoords(sV1, samplePos);

        // Corner (0, 0): -u, -v
        float dSh00 = shU0;
        int dL00 = 0;
        if (lpU0 || lpV0) {
            samplePos.set(bx - ux - vx, by - uy - vy, bz - uz - vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh00 = ds.getShadeBrightness(level, samplePos);
            dL00 = sampleLightCoords(ds, samplePos);
        }
        out.ao00 = (cShade + shU0 + shV0 + dSh00) * 0.25f;
        out.blk00 = smoothBlendBlock(cBlk, cSky, lU0, lV0, dL00);
        out.sky00 = smoothBlendSky(cBlk, cSky, lU0, lV0, dL00);

        // Corner (1, 0): +u, -v
        float dSh10 = shU1;
        int dL10 = 0;
        if (lpU1 || lpV0) {
            samplePos.set(bx + ux - vx, by + uy - vy, bz + uz - vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh10 = ds.getShadeBrightness(level, samplePos);
            dL10 = sampleLightCoords(ds, samplePos);
        }
        out.ao10 = (cShade + shU1 + shV0 + dSh10) * 0.25f;
        out.blk10 = smoothBlendBlock(cBlk, cSky, lU1, lV0, dL10);
        out.sky10 = smoothBlendSky(cBlk, cSky, lU1, lV0, dL10);

        // Corner (1, 1): +u, +v
        float dSh11 = shU1;
        int dL11 = 0;
        if (lpU1 || lpV1) {
            samplePos.set(bx + ux + vx, by + uy + vy, bz + uz + vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh11 = ds.getShadeBrightness(level, samplePos);
            dL11 = sampleLightCoords(ds, samplePos);
        }
        out.ao11 = (cShade + shU1 + shV1 + dSh11) * 0.25f;
        out.blk11 = smoothBlendBlock(cBlk, cSky, lU1, lV1, dL11);
        out.sky11 = smoothBlendSky(cBlk, cSky, lU1, lV1, dL11);

        // Corner (0, 1): -u, +v
        float dSh01 = shU0;
        int dL01 = 0;
        if (lpU0 || lpV1) {
            samplePos.set(bx - ux + vx, by - uy + vy, bz - uz + vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh01 = ds.getShadeBrightness(level, samplePos);
            dL01 = sampleLightCoords(ds, samplePos);
        }
        out.ao01 = (cShade + shU0 + shV1 + dSh01) * 0.25f;
        out.blk01 = smoothBlendBlock(cBlk, cSky, lU0, lV1, dL01);
        out.sky01 = smoothBlendSky(cBlk, cSky, lU0, lV1, dL01);
    }

    private int sampleLightCoords(BlockState state, BlockPos pos) {
        return LightCoordsUtil.getLightCoords(
                LightCoordsUtil.BrightnessGetter.DEFAULT, level, state, pos);
    }

    /** Matches Stream 0 {@code smoothBlendCorner} block-light channel. */
    static float smoothBlendBlock(float cBlk, float cSky, int l1, int l2, int lDiag) {
        float b1 = LightCoordsUtil.block(l1), s1 = LightCoordsUtil.sky(l1);
        float b2 = LightCoordsUtil.block(l2), s2 = LightCoordsUtil.sky(l2);
        float bd = LightCoordsUtil.block(lDiag), sd = LightCoordsUtil.sky(lDiag);
        if (cSky > 2.0f || cBlk > 2.0f) {
            if (b1 <= 0.0f && s1 <= 0.0f) b1 = cBlk;
            if (b2 <= 0.0f && s2 <= 0.0f) b2 = cBlk;
            if (bd <= 0.0f && sd <= 0.0f) bd = cBlk;
        }
        return (cBlk + b1 + b2 + bd) * 0.25f;
    }

    /** Matches Stream 0 {@code smoothBlendCorner} sky-light channel. */
    static float smoothBlendSky(float cBlk, float cSky, int l1, int l2, int lDiag) {
        float s1 = LightCoordsUtil.sky(l1);
        float s2 = LightCoordsUtil.sky(l2);
        float sd = LightCoordsUtil.sky(lDiag);
        if (cSky > 2.0f || cBlk > 2.0f) {
            if (s1 <= 0.0f) s1 = cSky;
            if (s2 <= 0.0f) s2 = cSky;
            if (sd <= 0.0f) sd = cSky;
        }
        return (cSky + s1 + s2 + sd) * 0.25f;
    }

    static float bilerp(float c00, float c10, float c11, float c01, float u, float v) {
        float bottom = c00 + (c10 - c00) * u;
        float top = c01 + (c11 - c01) * u;
        return bottom + (top - bottom) * v;
    }

    static float clamp01(float x) {
        return Math.max(0.0f, Math.min(1.0f, x));
    }

    static Direction uAxisDir(Direction face) {
        return switch (face) {
            case EAST, WEST -> Direction.SOUTH;
            case UP, DOWN, SOUTH, NORTH -> Direction.EAST;
        };
    }

    static Direction vAxisDir(Direction face) {
        return switch (face) {
            case UP, DOWN -> Direction.SOUTH;
            case EAST, WEST, SOUTH, NORTH -> Direction.UP;
        };
    }

    static float faceU(Direction face, float x, float y, float z) {
        return switch (face) {
            case EAST, WEST -> z;
            case UP, DOWN, SOUTH, NORTH -> x;
        };
    }

    static float faceV(Direction face, float x, float y, float z) {
        return switch (face) {
            case UP, DOWN -> z;
            case EAST, WEST, SOUTH, NORTH -> y;
        };
    }

    static float faceDepth(Direction face, float x, float y, float z) {
        return switch (face) {
            case EAST -> x;
            case WEST -> 1.0f - x;
            case UP -> y;
            case DOWN -> 1.0f - y;
            case SOUTH -> z;
            case NORTH -> 1.0f - z;
        };
    }
}
