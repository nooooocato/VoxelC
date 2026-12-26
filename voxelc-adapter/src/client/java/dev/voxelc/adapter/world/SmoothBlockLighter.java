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
 *
 * <ul>
 *   <li>Fixes {@code MC-138211} (samples diagonal permeability on the actual face plane rather than
 *       offsetting an extra block along the face normal).
 *   <li>Blends inner ({@code pos}) and outer ({@code pos + face}) face AO/light planes by exact
 *       vertex inset depth, eliminating harsh AO jumps on beds, fences, stairs, slabs, and other
 *       non-full-cube models.
 *   <li>Preserves inner light when an inset face sits near an opaque neighbor so contact shadows
 *       darken AO smoothly without crushing block/sky light to zero.
 *   <li>Uses the exact same {@code smoothBlendCorner} formula as Stream 0 {@code blit_voxel.slang}
 *       for seamless Stream 0 / Stream 1 transitions.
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
    public record BakedQuadLight(int shadeWord, int lightWord) {}

    private final FacePlaneData[] outerPlanes = new FacePlaneData[6];
    private final FacePlaneData[] innerPlanes = new FacePlaneData[6];
    private int outerValidMask;
    private int innerValidMask;

    private final BlockPos.MutableBlockPos basePos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos samplePos = new BlockPos.MutableBlockPos();

    private BlockAndTintGetter level;
    private BlockState blockState;
    private int blockX;
    private int blockY;
    private int blockZ;
    private boolean collisionShapeFull;

    public SmoothBlockLighter() {
        for (int i = 0; i < 6; i++) {
            outerPlanes[i] = new FacePlaneData();
            innerPlanes[i] = new FacePlaneData();
        }
    }

    /** Drops transient level/block references when pooling across sections. */
    public void clearLevelRef() {
        this.level = null;
        this.blockState = null;
    }

    /** Resets per-block cached face planes for a new block position. */
    public void prepareBlock(BlockAndTintGetter level, BlockState state, int wx, int wy, int wz) {
        this.level = level;
        this.blockState = state;
        this.blockX = wx;
        this.blockY = wy;
        this.blockZ = wz;
        this.basePos.set(wx, wy, wz);
        this.collisionShapeFull = state.isCollisionShapeFullBlock(level, basePos);
        this.outerValidMask = 0;
        this.innerValidMask = 0;
    }

    /**
     * Evaluates Indigo-{@code HYBRID}-aligned smooth AO and light for all 4 vertices of {@code
     * quad}: flush outer faces (and full-collision blocks) sample the outer {@code pos + face}
     * plane; inset sub-block faces (such as {@code dirt_path}, beds, fences, slabs, stairs) sample
     * the inner {@code pos} plane for crisp contact AO while pulling center light from {@code pos +
     * face} whenever the outer neighbor is non-solid, with {@code MC-138211} fixed on both planes.
     *
     * @param quad baked static model quad
     * @param quadEmission per-quad light emission in {@code [0, 15]}
     * @param fullBright whether the quad is emissive / full-bright
     * @return packed {@link BakedQuadLight}
     */
    public BakedQuadLight lightQuadAo(BakedQuad quad, int quadEmission, boolean fullBright) {
        long packed = lightQuadAoPacked(quad, quadEmission, fullBright);
        return new BakedQuadLight((int) (packed >>> 32), (int) packed);
    }

    /**
     * Zero-allocation packed variant returning {@code ((long) shadeWord << 32) | (lightWord &
     * 0xFFFFFFFFL)}.
     */
    public long lightQuadAoPacked(BakedQuad quad, int quadEmission, boolean fullBright) {
        Direction face = quad.direction();
        if (face == null) {
            face = Direction.UP;
        }
        CardinalLighting cardinal = level.cardinalLighting();
        Direction shadeOverride = quad.materialInfo().shadeDirectionOverride();
        float dirShade = cardinal.byFace(shadeOverride != null ? shadeOverride : face);

        boolean flushOuter = true;
        for (int c = 0; c < 4; c++) {
            Vector3fc p = quad.position(c);
            if (faceDepth(face, p.x(), p.y(), p.z()) < 1.0f - FLUSH_EPS) {
                flushOuter = false;
                break;
            }
        }
        boolean useOuterPlane = flushOuter || collisionShapeFull;
        FacePlaneData plane = getOrComputePlane(face, useOuterPlane);

        int shadeWord = 0;
        int lightWord = 0;
        for (int c = 0; c < 4; c++) {
            Vector3fc p = quad.position(c);
            float u = clamp01(faceU(face, p.x(), p.y(), p.z()));
            float v = clamp01(faceV(face, p.x(), p.y(), p.z()));

            float ao = bilerp(plane.ao00, plane.ao10, plane.ao11, plane.ao01, u, v);
            float blk = bilerp(plane.blk00, plane.blk10, plane.blk11, plane.blk01, u, v);
            float sky = bilerp(plane.sky00, plane.sky10, plane.sky11, plane.sky01, u, v);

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
        return (((long) shadeWord) << 32) | (lightWord & 0xFFFFFFFFL);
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
        float cShade = sampleAoShade(cState, basePos);
        // Match vanilla/Indigo center light rule: for inner planes (e.g. dirt_path, farmland),
        // pull center light from pos + face whenever the outer neighbor is not a solid opaque cube.
        int cLight;
        if (!outer) {
            samplePos.set(
                    blockX + face.getStepX(), blockY + face.getStepY(), blockZ + face.getStepZ());
            BlockState outerState = level.getBlockState(samplePos);
            cLight =
                    !outerState.isSolidRender()
                            ? sampleLightCoords(outerState, samplePos)
                            : sampleLightCoords(blockState, basePos);
        } else {
            cLight = sampleLightCoords(cState, basePos);
        }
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
        float shU0 = sampleAoShade(sU0, samplePos);
        boolean lpU0 = sU0.isLightPermeable();
        int lU0 = sampleLightCoords(sU0, samplePos);

        samplePos.set(bx + ux, by + uy, bz + uz);
        BlockState sU1 = level.getBlockState(samplePos);
        float shU1 = sampleAoShade(sU1, samplePos);
        boolean lpU1 = sU1.isLightPermeable();
        int lU1 = sampleLightCoords(sU1, samplePos);

        samplePos.set(bx - vx, by - vy, bz - vz);
        BlockState sV0 = level.getBlockState(samplePos);
        float shV0 = sampleAoShade(sV0, samplePos);
        boolean lpV0 = sV0.isLightPermeable();
        int lV0 = sampleLightCoords(sV0, samplePos);

        samplePos.set(bx + vx, by + vy, bz + vz);
        BlockState sV1 = level.getBlockState(samplePos);
        float shV1 = sampleAoShade(sV1, samplePos);
        boolean lpV1 = sV1.isLightPermeable();
        int lV1 = sampleLightCoords(sV1, samplePos);

        // Corner (0, 0): -u, -v (only occlude diagonal if both edges are actual AO occluders <
        // 0.8).
        float dSh00 = Math.min(shU0, shV0);
        int dL00 = 0;
        if (lpU0 || lpV0 || shU0 >= 0.8f || shV0 >= 0.8f) {
            samplePos.set(bx - ux - vx, by - uy - vy, bz - uz - vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh00 = sampleAoShade(ds, samplePos);
            dL00 = sampleLightCoords(ds, samplePos);
        }
        out.ao00 = (cShade + shU0 + shV0 + dSh00) * 0.25f;
        out.blk00 = smoothBlendBlock(cBlk, cSky, lU0, lV0, dL00);
        out.sky00 = smoothBlendSky(cBlk, cSky, lU0, lV0, dL00);

        // Corner (1, 0): +u, -v
        float dSh10 = Math.min(shU1, shV0);
        int dL10 = 0;
        if (lpU1 || lpV0 || shU1 >= 0.8f || shV0 >= 0.8f) {
            samplePos.set(bx + ux - vx, by + uy - vy, bz + uz - vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh10 = sampleAoShade(ds, samplePos);
            dL10 = sampleLightCoords(ds, samplePos);
        }
        out.ao10 = (cShade + shU1 + shV0 + dSh10) * 0.25f;
        out.blk10 = smoothBlendBlock(cBlk, cSky, lU1, lV0, dL10);
        out.sky10 = smoothBlendSky(cBlk, cSky, lU1, lV0, dL10);

        // Corner (1, 1): +u, +v
        float dSh11 = Math.min(shU1, shV1);
        int dL11 = 0;
        if (lpU1 || lpV1 || shU1 >= 0.8f || shV1 >= 0.8f) {
            samplePos.set(bx + ux + vx, by + uy + vy, bz + uz + vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh11 = sampleAoShade(ds, samplePos);
            dL11 = sampleLightCoords(ds, samplePos);
        }
        out.ao11 = (cShade + shU1 + shV1 + dSh11) * 0.25f;
        out.blk11 = smoothBlendBlock(cBlk, cSky, lU1, lV1, dL11);
        out.sky11 = smoothBlendSky(cBlk, cSky, lU1, lV1, dL11);

        // Corner (0, 1): -u, +v
        float dSh01 = Math.min(shU0, shV1);
        int dL01 = 0;
        if (lpU0 || lpV1 || shU0 >= 0.8f || shV1 >= 0.8f) {
            samplePos.set(bx - ux + vx, by - uy + vy, bz - uz + vz);
            BlockState ds = level.getBlockState(samplePos);
            dSh01 = sampleAoShade(ds, samplePos);
            dL01 = sampleLightCoords(ds, samplePos);
        }
        out.ao01 = (cShade + shU0 + shV1 + dSh01) * 0.25f;
        out.blk01 = smoothBlendBlock(cBlk, cSky, lU0, lV1, dL01);
        out.sky01 = smoothBlendSky(cBlk, cSky, lU0, lV1, dL01);
    }

    /**
     * Uses vanilla shade brightness so solid luminous cubes still cast AO onto neighboring blocks.
     */
    private float sampleAoShade(BlockState state, BlockPos pos) {
        return state.getShadeBrightness(level, pos);
    }

    private int sampleLightCoords(BlockState state, BlockPos pos) {
        return LightCoordsUtil.getLightCoords(
                LightCoordsUtil.BrightnessGetter.DEFAULT, level, state, pos);
    }

    /**
     * Matches Stream 0 {@code evalBSpline3x3SeamlessLight} block-light channel with seamless
     * diagonal fallback.
     */
    static float smoothBlendBlock(float cBlk, float cSky, int l1, int l2, int lDiag) {
        float b1 = LightCoordsUtil.block(l1), s1 = LightCoordsUtil.sky(l1);
        float b2 = LightCoordsUtil.block(l2), s2 = LightCoordsUtil.sky(l2);
        float bd = LightCoordsUtil.block(lDiag), sd = LightCoordsUtil.sky(lDiag);
        if (cSky > 2.0f || cBlk > 2.0f) {
            boolean z1 = (b1 <= 0.0f && s1 <= 0.0f);
            boolean z2 = (b2 <= 0.0f && s2 <= 0.0f);
            if (z1) b1 = cBlk;
            if (z2) b2 = cBlk;
            if (bd <= 0.0f && sd <= 0.0f) {
                bd = (!z1 && z2) ? b1 : ((z1 && !z2) ? b2 : cBlk);
            }
        }
        return (cBlk + b1 + b2 + bd) * 0.25f;
    }

    /**
     * Matches Stream 0 {@code evalBSpline3x3SeamlessLight} sky-light channel with seamless diagonal
     * fallback.
     */
    static float smoothBlendSky(float cBlk, float cSky, int l1, int l2, int lDiag) {
        float b1 = LightCoordsUtil.block(l1), s1 = LightCoordsUtil.sky(l1);
        float b2 = LightCoordsUtil.block(l2), s2 = LightCoordsUtil.sky(l2);
        float sd = LightCoordsUtil.sky(lDiag);
        if (cSky > 2.0f || cBlk > 2.0f) {
            boolean z1 = (b1 <= 0.0f && s1 <= 0.0f);
            boolean z2 = (b2 <= 0.0f && s2 <= 0.0f);
            if (s1 <= 0.0f) s1 = cSky;
            if (s2 <= 0.0f) s2 = cSky;
            if (sd <= 0.0f) {
                sd = (!z1 && z2) ? s1 : ((z1 && !z2) ? s2 : cSky);
            }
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
