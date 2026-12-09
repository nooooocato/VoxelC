package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.Oct16NormalCodec;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;

/**
 * Package-private static Stream 1 {@link GeneralQuadLayout.GeneralQuad} and
 * {@link StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar} binary encoder for {@link QuadLodBaker}.
 *
 * <p>Handles outward-CCW corner canonicalization, vertical-chain direction hints, octahedral
 * normal encoding, explicit {@code hasBakedVertexLight}/{@code hasLodSidecar} flags, and parallel
 * 8B Micro-LOD V3 sidecar construction.
 */
final class GeneralQuadLodEncoder {

    private GeneralQuadLodEncoder() {
    }

    static void encodeStaticQuadDirect(
            float ox, float oy, float oz,
            float p1x, float p1y, float p1z,
            float p3x, float p3y, float p3z,
            int renderLayer, int alphaCutoffMode, boolean emissive, QuadDirection cardinalHint,
            int packedColor, int cutoutMaskId,
            float uvOx, float uvOy, float uvUx, float uvUy, float uvVx, float uvVy,
            int bakedShadeWord, int bakedLightWord, int materialId,
            int lodProfileId, int lodMeta,
            int verticalRank, int verticalRemaining, int verticalStrandHash,
            boolean encodeVerticalChain,
            Stream1QuadList.Builder out
    ) {
        float euX = p1x - ox, euY = p1y - oy, euZ = p1z - oz;
        float evX = p3x - ox, evY = p3y - oy, evZ = p3z - oz;
        int dirHint = cardinalHint != null
                ? cardinalHint.dir()
                : GeneralQuadLayout.NORMAL_DIR_HINT_OCT16;
        if (encodeVerticalChain && dirHint == GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            QuadDirection verticalDir = resolveDominantVerticalDir(euX, euY, euZ, evX, evY, evZ, null);
            if (verticalDir != null) {
                dirHint = verticalDir.dir();
            }
        }
        if (cardinalHint != null) {
            float nx = euY * evZ - euZ * evY;
            float ny = euZ * evX - euX * evZ;
            float nz = euX * evY - euY * evX;
            float dot = nx * cardinalHint.normalX()
                    + ny * cardinalHint.normalY()
                    + nz * cardinalHint.normalZ();
            if (dot < 0f) {
                float tx = euX, ty = euY, tz = euZ;
                euX = evX; euY = evY; euZ = evZ;
                evX = tx; evY = ty; evZ = tz;
                float tu = uvUx, tv = uvUy;
                uvUx = uvVx; uvUy = uvVy;
                uvVx = tu; uvVy = tv;
                bakedShadeWord = QuadLodBaker.swapCorners1And3(bakedShadeWord);
                bakedLightWord = QuadLodBaker.swapCorners1And3(bakedLightWord);
            }
        }
        int packedLight = (dirHint < GeneralQuadLayout.NORMAL_DIR_HINT_OCT16)
                ? GeneralQuadLayout.packCutoutMaskAndOct16(cutoutMaskId, 128, 128)
                : packOct16FromEdges(cutoutMaskId, euX, euY, euZ, evX, evY, evZ);
        boolean hasBakedVertexLight = bakedShadeWord != 0;
        boolean hasLodSidecar = lodProfileId != GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        int packedMeta = GeneralQuadLayout.packMeta(
                renderLayer, alphaCutoffMode, false, false, false, emissive,
                dirHint, hasBakedVertexLight, false, hasLodSidecar, materialId);
        GeneralQuadLayout.GeneralQuad quad = new GeneralQuadLayout.GeneralQuad(
                ox, oy, oz, packedMeta,
                euX, euY, euZ, packedColor,
                evX, evY, evZ, packedLight,
                uvOx, uvOy, uvUx, uvUy, uvVx, uvVy,
                bakedShadeWord, bakedLightWord);
        int chainMeta = (hasLodSidecar && encodeVerticalChain)
                ? StaticGeneralLodSidecarLayout.packChainMeta(
                        verticalRank, verticalRemaining, GeneralQuadLayout.CHAIN_AXIS_Y, verticalStrandHash)
                : 0;
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar = hasLodSidecar
                ? new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(lodMeta, chainMeta)
                : StaticGeneralLodSidecarLayout.EMPTY;
        out.add(quad, sidecar);
    }

    static QuadDirection resolveDominantVerticalDir(
            float euX, float euY, float euZ,
            float evX, float evY, float evZ,
            QuadDirection hint
    ) {
        if (hint != null) {
            return (hint == QuadDirection.UP || hint == QuadDirection.DOWN) ? null : hint;
        }
        if (Math.abs(euY) <= 0.25f && Math.abs(evY) <= 0.25f) {
            return null;
        }
        float rx = euY * evZ - euZ * evY;
        float ry = euZ * evX - euX * evZ;
        float rz = euX * evY - euY * evX;
        float lenSq = rx * rx + ry * ry + rz * rz;
        if (lenSq < 1e-10f) {
            return null;
        }
        float invLen = (float) (1.0 / Math.sqrt(lenSq));
        float nx = rx * invLen;
        float nz = rz * invLen;
        if (Math.abs(nx) >= 0.9f) {
            return nx > 0f ? QuadDirection.EAST : QuadDirection.WEST;
        }
        if (Math.abs(nz) >= 0.9f) {
            return nz > 0f ? QuadDirection.SOUTH : QuadDirection.NORTH;
        }
        return null;
    }

    private static int packOct16FromEdges(
            int cutoutMaskId, float euX, float euY, float euZ, float evX, float evY, float evZ
    ) {
        int oct16 = Oct16NormalCodec.encodeOct16FromEdges(euX, euY, euZ, evX, evY, evZ);
        return GeneralQuadLayout.packCutoutMaskAndOct16(
                cutoutMaskId, Oct16NormalCodec.octX(oct16), Oct16NormalCodec.octY(oct16));
    }
}
