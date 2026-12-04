package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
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

    static QuadLodBaker.BakedQuadEntry encodeStaticQuad(
            QuadLodBaker.InputQuad mq,
            int lodProfileId,
            int lodMeta,
            int verticalRank,
            int verticalRemaining,
            int verticalStrandHash,
            boolean encodeVerticalChain
    ) {
        float ox = mq.p0x();
        float oy = mq.p0y();
        float oz = mq.p0z();
        float euX = mq.p1x() - ox;
        float euY = mq.p1y() - oy;
        float euZ = mq.p1z() - oz;
        float evX = mq.p3x() - ox;
        float evY = mq.p3y() - oy;
        float evZ = mq.p3z() - oz;
        float uvOx = mq.uvOriginU();
        float uvOy = mq.uvOriginV();
        float uvUx = mq.uvAxisUU();
        float uvUy = mq.uvAxisUV();
        float uvVx = mq.uvAxisVU();
        float uvVy = mq.uvAxisVV();

        int dirHint = mq.cardinalHint() != null
                ? mq.cardinalHint().dir()
                : GeneralQuadLayout.NORMAL_DIR_HINT_OCT16;
        if (encodeVerticalChain && dirHint == GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            QuadDirection verticalDir = resolveDominantVerticalDir(euX, euY, euZ, evX, evY, evZ, null);
            if (verticalDir != null) {
                dirHint = verticalDir.dir();
            }
        }

        int bakedShadeWord = mq.bakedShadeWord();
        int bakedLightWord = mq.bakedLightWord();
        if (mq.cardinalHint() != null) {
            float nx = euY * evZ - euZ * evY;
            float ny = euZ * evX - euX * evZ;
            float nz = euX * evY - euY * evX;
            float dot = nx * mq.cardinalHint().normalX()
                    + ny * mq.cardinalHint().normalY()
                    + nz * mq.cardinalHint().normalZ();
            if (dot < 0f) {
                float tx = euX;
                float ty = euY;
                float tz = euZ;
                euX = evX;
                euY = evY;
                euZ = evZ;
                evX = tx;
                evY = ty;
                evZ = tz;

                float tu = uvUx;
                float tv = uvUy;
                uvUx = uvVx;
                uvUy = uvVy;
                uvVx = tu;
                uvVy = tv;

                bakedShadeWord = QuadLodBaker.swapCorners1And3(bakedShadeWord);
                bakedLightWord = QuadLodBaker.swapCorners1And3(bakedLightWord);
            }
        }

        int packedLight;
        if (dirHint < GeneralQuadLayout.NORMAL_DIR_HINT_OCT16) {
            packedLight = GeneralQuadLayout.packCutoutMaskAndOct16(mq.cutoutMaskId(), 128, 128);
        } else {
            packedLight = packOct16FromEdges(mq.cutoutMaskId(), euX, euY, euZ, evX, evY, evZ);
        }

        boolean hasBakedVertexLight = bakedShadeWord != 0;
        boolean hasLodSidecar = lodProfileId != GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        int packedMeta = GeneralQuadLayout.packMeta(
                mq.renderLayer(),
                mq.alphaCutoffMode(),
                false,
                false,
                false,
                mq.emissive(),
                dirHint,
                hasBakedVertexLight,
                false,
                hasLodSidecar,
                mq.materialId());

        GeneralQuadLayout.GeneralQuad quad = new GeneralQuadLayout.GeneralQuad(
                ox, oy, oz, packedMeta,
                euX, euY, euZ, mq.packedColor(),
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
        return new QuadLodBaker.BakedQuadEntry(quad, sidecar);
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

    private static int encodeOctByte(float val) {
        return Math.clamp(Math.round((val * 0.5f + 0.5f) * 255.0f), 0, 255);
    }

    private static int packOct16FromEdges(
            int cutoutMaskId, float euX, float euY, float euZ, float evX, float evY, float evZ
    ) {
        float rx = euY * evZ - euZ * evY;
        float ry = euZ * evX - euX * evZ;
        float rz = euX * evY - euY * evX;
        float l1 = Math.abs(rx) + Math.abs(ry) + Math.abs(rz);
        if (l1 < 1e-6f) {
            return GeneralQuadLayout.packCutoutMaskAndOct16(cutoutMaskId, 128, 128);
        }
        float ox = rx / l1;
        float oy = ry / l1;
        if (rz < 0f) {
            float tx = (1f - Math.abs(oy)) * (ox >= 0f ? 1f : -1f);
            float ty = (1f - Math.abs(ox)) * (oy >= 0f ? 1f : -1f);
            ox = tx;
            oy = ty;
        }
        return GeneralQuadLayout.packCutoutMaskAndOct16(cutoutMaskId, encodeOctByte(ox), encodeOctByte(oy));
    }
}
