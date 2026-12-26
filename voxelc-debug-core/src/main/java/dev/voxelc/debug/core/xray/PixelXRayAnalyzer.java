package dev.voxelc.debug.core.xray;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Zero-intrusion forward GPU pixel decoder for {@code /api/inspect/pixel}: unpacks GPU pixel {@code
 * (gpuX, gpuY)} {@code VisBuffer64} + {@code 3x3} window (matching {@code camRelViewProj} clip Y;
 * call {@link #analyzeTopLeft} when passing top-left screen coordinates for OpenGL/Renderpearl Y-up
 * projection matrices), reconstructs hit world coordinates and UV using the exact GPU inverse
 * screen homography from {@code quad_math.slang}, and resolves Arena/Dynamic geometry,
 * Material/Variant/Tier handles, {@code MacroMaskHeader} 2-bit cell, {@code LightGrid}, and {@code
 * BiomePalette}.
 */
public final class PixelXRayAnalyzer {

    private PixelXRayAnalyzer() {}

    /**
     * Convenience wrapper converting top-left screen coordinates {@code (screenX, screenY)} to
     * bottom-up GPU coordinates {@code gpuY = height - 1 - screenY} before calling {@link
     * #analyze}.
     */
    public static PixelXRayReport analyzeTopLeft(
            PixelXRaySnapshot snapshot,
            int screenX,
            int screenY,
            int expectedViewportW,
            int expectedViewportH) {
        Objects.requireNonNull(snapshot, "snapshot");
        int gpuY = GpuScreenHomographyMath.screenYToGpuY(screenY, snapshot.viewportHeight());
        return analyze(snapshot, screenX, gpuY, expectedViewportW, expectedViewportH);
    }

    /**
     * Analyzes GPU pixel {@code (gpuX, gpuY)} matching {@code snapshot.camRelViewProj()} clip Y,
     * optionally asserting {@code expectedViewportW x expectedViewportH} when positive.
     */
    public static PixelXRayReport analyze(
            PixelXRaySnapshot snapshot,
            int gpuX,
            int gpuY,
            int expectedViewportW,
            int expectedViewportH) {
        Objects.requireNonNull(snapshot, "snapshot");
        int x = gpuX;
        int y = gpuY;
        int w = snapshot.viewportWidth();
        int h = snapshot.viewportHeight();
        if (expectedViewportW > 0
                && expectedViewportH > 0
                && (expectedViewportW != w || expectedViewportH != h)) {
            return PixelXRayReport.error(
                    "VIEWPORT_MISMATCH",
                    "Expected viewport "
                            + expectedViewportW
                            + "x"
                            + expectedViewportH
                            + " but captured frame is "
                            + w
                            + "x"
                            + h,
                    x,
                    y,
                    w,
                    h);
        }
        if (x < 0 || x >= w || y < 0 || y >= h) {
            return PixelXRayReport.error(
                    "COORDINATE_OUT_OF_BOUNDS",
                    "Pixel (" + x + ", " + y + ") out of bounds for viewport " + w + "x" + h,
                    x,
                    y,
                    w,
                    h);
        }

        long[] win = snapshot.visWindow3x3();
        List<PixelXRayReport.NeighborSample> neighbors = decodeNeighborhood(win);
        long centerVis = win[4];
        if (VisBuffer64.isSkyVis(centerVis)) {
            String md =
                    String.format(
                            Locale.ROOT,
                            "### Pixel X-Ray (%d, %d) Tile (%d, %d)\n- **VisBuffer64**: `SKY / EMPTY` (`0x%016X`)\n",
                            x,
                            y,
                            x >> 5,
                            y >> 5,
                            centerVis);
            return new PixelXRayReport(
                    true,
                    "",
                    "",
                    x,
                    y,
                    x >> 5,
                    y >> 5,
                    w,
                    h,
                    true,
                    centerVis,
                    0.0f,
                    PrimId.EMPTY_VIS_PAYLOAD_40,
                    PrimId.STREAM_RESERVED,
                    -1,
                    -1,
                    0,
                    0,
                    0,
                    0.0,
                    0.0,
                    0.0,
                    0f,
                    0f,
                    0f,
                    0f,
                    0f,
                    0f,
                    0f,
                    0f,
                    -1,
                    -1,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    -1,
                    -1,
                    MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                    "SKY",
                    neighbors,
                    snapshot.stageColors(),
                    PixelXRayReport.LodProbe.NONE,
                    md);
        }

        float revZ = VisBuffer64.unpackRevZ(centerVis);
        long payload40 = VisBuffer64.unpackPayload40(centerVis);
        int streamType = PrimId.streamType40(payload40);
        return switch (streamType) {
            case PrimId.STREAM_STATIC_VOXEL_8B ->
                    analyzeStream0Voxel(snapshot, x, y, centerVis, revZ, payload40, neighbors);
            case PrimId.STREAM_STATIC_GENERAL_80B ->
                    analyzeStream1General(snapshot, x, y, centerVis, revZ, payload40, neighbors);
            case PrimId.STREAM_DYNAMIC_GENERAL_80B ->
                    analyzeStream2Dynamic(snapshot, x, y, centerVis, revZ, payload40, neighbors);
            default ->
                    PixelXRayReport.error(
                            "INVALID_STREAM_TYPE",
                            "Reserved streamType="
                                    + streamType
                                    + " in payload40=0x"
                                    + Long.toHexString(payload40),
                            x,
                            y,
                            w,
                            h);
        };
    }

    private static PixelXRayReport analyzeStream0Voxel(
            PixelXRaySnapshot snap,
            int x,
            int y,
            long centerVis,
            float revZ,
            long payload40,
            List<PixelXRayReport.NeighborSample> neighbors) {
        int ownerSlot = PrimId.ownerSlot40(payload40);
        int localIdx = PrimId.localIndex40(payload40);
        PixelXRaySnapshot.SectionMetaInfo meta = snap.sectionMeta(ownerSlot);
        QuadData q = snap.voxelQuad(ownerSlot, localIdx);
        if (meta == null || q == null) {
            return partialMissingSliceReport(
                    "Missing SectionMeta/QuadData for Stream 0 ownerSlot="
                            + ownerSlot
                            + " localIdx="
                            + localIdx,
                    x,
                    y,
                    snap,
                    centerVis,
                    revZ,
                    payload40,
                    PrimId.STREAM_STATIC_VOXEL_8B,
                    ownerSlot,
                    localIdx,
                    neighbors);
        }

        GpuScreenHomographyMath.PlaneBasis basis =
                GpuScreenHomographyMath.buildPlaneBasis(q.direction());
        int sectionLod = SectionMetaLayout.unpackLod(meta.lodAndFlags());
        boolean fine1mCells = SectionMetaLayout.isFine1mCells(meta.lodAndFlags());
        int cellShift = fine1mCells ? 0 : sectionLod;
        float lodScale = (float) (1 << cellShift);
        float secOx = (meta.secX() - snap.camSecX()) * 16.0f - snap.camFracX();
        float secOy = (meta.secY() - snap.camSecY()) * 16.0f - snap.camFracY();
        float secOz = (meta.secZ() - snap.camSecZ()) * 16.0f - snap.camFracZ();

        float dropMeters =
                (float)
                        QuadData.macroTopDropMeters(
                                sectionLod, fine1mCells, q.topDrop4(), q.centerOccluded());
        float qox = secOx + (q.x() + basis.ox()) * lodScale;
        float qoy =
                secOy
                        + (q.y() + basis.oy()) * lodScale
                        - (q.direction() == QuadDirection.UP ? dropMeters : 0.0f);
        float qoz = secOz + (q.z() + basis.oz()) * lodScale;
        float sizeYMeters = q.height() * lodScale;
        if (q.direction() != QuadDirection.UP
                && q.direction() != QuadDirection.DOWN
                && dropMeters > 0.0f) {
            sizeYMeters = Math.max(0.125f, sizeYMeters - dropMeters);
        }
        float eux = basis.ux() * (q.width() * lodScale);
        float euy = basis.uy() * (q.width() * lodScale);
        float euz = basis.uz() * (q.width() * lodScale);
        float evx = basis.vx() * sizeYMeters;
        float evy = basis.vy() * sizeYMeters;
        float evz = basis.vz() * sizeYMeters;

        GpuScreenHomographyMath.InvHomography invH =
                GpuScreenHomographyMath.computeInvScreenHomography(
                        qox,
                        qoy,
                        qoz,
                        eux,
                        euy,
                        euz,
                        evx,
                        evy,
                        evz,
                        snap.camRelViewProj(),
                        snap.viewportWidth(),
                        snap.viewportHeight());
        GpuScreenHomographyMath.SolvedUv solved =
                GpuScreenHomographyMath.solveScreenToPlaneUv(invH, x + 0.5f, y + 0.5f);

        float camRelX = qox + eux * solved.u() + evx * solved.v();
        float camRelY = qoy + euy * solved.u() + evy * solved.v();
        float camRelZ = qoz + euz * solved.u() + evz * solved.v();
        double camWorldX = snap.camSecX() * 16.0 + snap.camFracX();
        double camWorldY = snap.camSecY() * 16.0 + snap.camFracY();
        double camWorldZ = snap.camSecZ() * 16.0 + snap.camFracZ();
        double worldX = camWorldX + camRelX;
        double worldY = camWorldY + camRelY;
        double worldZ = camWorldZ + camRelZ;

        float tiledU = Math.clamp(solved.u(), 0.0f, 1.0f) * q.width();
        float tiledV = Math.clamp(solved.v(), 0.0f, 1.0f) * q.height();
        float cellU = Math.min((float) Math.floor(tiledU), Math.max(0.0f, q.width() - 1.0f));
        float cellV = Math.min((float) Math.floor(tiledV), Math.max(0.0f, q.height() - 1.0f));
        float fracU = Math.clamp(tiledU - cellU, 0.0f, 1.0f);
        float fracV = Math.clamp(tiledV - cellV, 0.0f, 1.0f);
        float stU = basis.stOffsetU() + basis.stSignU() * fracU;
        float stV = basis.stOffsetV() + basis.stSignV() * fracV;

        int localVoxX = (int) (q.x() + basis.ux() * cellU + basis.vx() * cellV);
        int localVoxY = (int) (q.y() + basis.uy() * cellU + basis.vy() * cellV);
        int localVoxZ = (int) (q.z() + basis.uz() * cellU + basis.vz() * cellV);
        int worldVoxX = meta.secX() * 16 + (localVoxX << cellShift);
        int worldVoxY = meta.secY() * 16 + (localVoxY << cellShift);
        int worldVoxZ = meta.secZ() * 16 + (localVoxZ << cellShift);

        MaterialEntryLayout.MaterialEntry mat = snap.material(q.materialId());
        int varIdx =
                mat != null
                        ? GpuScreenHomographyMath.selectVariantIndex(
                                mat.variantOffset(),
                                mat.variantCount(),
                                worldVoxX,
                                worldVoxY,
                                worldVoxZ)
                        : -1;
        MaterialVariantLayout.MaterialVariant variant =
                varIdx >= 0 ? snap.materialVariant(varIdx) : null;
        float texU = stU;
        float texV = stV;
        String tierInfo = "UNKNOWN";
        PixelXRayReport.LodProbe lodProbe =
                new PixelXRayReport.LodProbe(Float.NaN, 0, 0, 0, "NONE", sectionLod);
        float dstDxU = basis.stSignU() * solved.duDx() * q.width();
        float dstDxV = basis.stSignV() * solved.dvDx() * q.height();
        float dstDyU = basis.stSignU() * solved.duDy() * q.width();
        float dstDyV = basis.stSignV() * solved.dvDy() * q.height();
        if (variant != null) {
            float[] d4 = GpuScreenHomographyMath.applyD4Uv(stU, stV, variant.uvTransform());
            float uvSpanU = variant.uvMaxU() - variant.uvMinU();
            float uvSpanV = variant.uvMaxV() - variant.uvMinV();
            texU = variant.uvMinU() + d4[0] * uvSpanU;
            texV = variant.uvMinV() + d4[1] * uvSpanV;
            PackedTextureHandle handle = variant.colorTexHandle();
            tierInfo = describeTextureHandle(handle);
            float[] d4Dx =
                    GpuScreenHomographyMath.applyD4UvDeriv(dstDxU, dstDxV, variant.uvTransform());
            float[] d4Dy =
                    GpuScreenHomographyMath.applyD4UvDeriv(dstDyU, dstDyV, variant.uvTransform());
            PixelXRaySnapshot.TextureDims dims = resolveTextureDims(snap, handle);
            if (dims != null) {
                float sx = (handle == null || handle.isTierB()) ? uvSpanU : 1.0f;
                float sy = (handle == null || handle.isTierB()) ? uvSpanV : 1.0f;
                lodProbe =
                        PixelXRayReport.LodProbe.compute(
                                d4Dx[0] * sx,
                                d4Dx[1] * sy,
                                d4Dy[0] * sx,
                                d4Dy[1] * sy,
                                dims.width(),
                                dims.height(),
                                dims.mipCount(),
                                sectionLod);
            }
        } else if (mat != null) {
            tierInfo = describeTextureHandle(mat.colorTexHandle());
        }

        int[] light =
                sectionLod > 0
                        ? new int[] {
                            (q.ao0() & 0x3) | ((q.ao1() & 0x3) << 2),
                            (q.ao2() & 0x3) | ((q.ao3() & 0x3) << 2)
                        }
                        : resolveSectionLight(
                                snap,
                                meta,
                                localVoxX + (int) basis.nx(),
                                localVoxY + (int) basis.ny(),
                                localVoxZ + (int) basis.nz());
        int biomeArgb = 0;
        int[] palette = snap.biomePalette(ownerSlot);
        if (q.biomeTint() && palette != null && q.biomeColorIdx() < palette.length) {
            biomeArgb = palette[q.biomeColorIdx()];
        }

        String md =
                buildMarkdown(
                        "STREAM_0_VOXEL",
                        x,
                        y,
                        revZ,
                        payload40,
                        ownerSlot,
                        localIdx,
                        meta.secX(),
                        meta.secY(),
                        meta.secZ(),
                        worldX,
                        worldY,
                        worldZ,
                        solved.u(),
                        solved.v(),
                        texU,
                        texV,
                        q.materialId(),
                        tierInfo,
                        light[0],
                        light[1],
                        0,
                        0,
                        MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                        -1,
                        -1,
                        lodProbe);

        return new PixelXRayReport(
                true,
                "",
                "",
                x,
                y,
                x >> 5,
                y >> 5,
                snap.viewportWidth(),
                snap.viewportHeight(),
                false,
                centerVis,
                revZ,
                payload40,
                PrimId.STREAM_STATIC_VOXEL_8B,
                ownerSlot,
                localIdx,
                meta.secX(),
                meta.secY(),
                meta.secZ(),
                worldX,
                worldY,
                worldZ,
                solved.u(),
                solved.v(),
                texU,
                texV,
                solved.duDx(),
                solved.dvDx(),
                solved.duDy(),
                solved.dvDy(),
                q.materialId(),
                varIdx,
                mat != null ? mat.tintType() : 0,
                biomeArgb,
                light[0],
                light[1],
                GeneralQuadLayout.LAYER_OPAQUE,
                0,
                0,
                -1,
                -1,
                MacroMaskHeaderLayout.MaskClassification.OPAQUE,
                tierInfo,
                neighbors,
                snap.stageColors(),
                lodProbe,
                md);
    }

    private static PixelXRayReport analyzeStream1General(
            PixelXRaySnapshot snap,
            int x,
            int y,
            long centerVis,
            float revZ,
            long payload40,
            List<PixelXRayReport.NeighborSample> neighbors) {
        int ownerSlot = PrimId.ownerSlot40(payload40);
        int localIdx = PrimId.localIndex40(payload40);
        PixelXRaySnapshot.SectionMetaInfo meta = snap.sectionMeta(ownerSlot);
        PixelXRaySnapshot.GeneralQuadInfo gq = snap.staticGeneralQuad(ownerSlot, localIdx);
        if (meta == null || gq == null) {
            return partialMissingSliceReport(
                    "Missing SectionMeta/GeneralQuad for Stream 1 ownerSlot="
                            + ownerSlot
                            + " localIdx="
                            + localIdx,
                    x,
                    y,
                    snap,
                    centerVis,
                    revZ,
                    payload40,
                    PrimId.STREAM_STATIC_GENERAL_80B,
                    ownerSlot,
                    localIdx,
                    neighbors);
        }
        float secOx = (meta.secX() - snap.camSecX()) * 16.0f - snap.camFracX();
        float secOy = (meta.secY() - snap.camSecY()) * 16.0f - snap.camFracY();
        float secOz = (meta.secZ() - snap.camSecZ()) * 16.0f - snap.camFracZ();
        float ox = secOx + gq.ox();
        float oy = secOy + gq.oy();
        float oz = secOz + gq.oz();

        GpuScreenHomographyMath.InvHomography invH =
                GpuScreenHomographyMath.computeInvScreenHomography(
                        ox,
                        oy,
                        oz,
                        gq.ux(),
                        gq.uy(),
                        gq.uz(),
                        gq.vx(),
                        gq.vy(),
                        gq.vz(),
                        snap.camRelViewProj(),
                        snap.viewportWidth(),
                        snap.viewportHeight());
        GpuScreenHomographyMath.SolvedUv solved =
                GpuScreenHomographyMath.solveScreenToPlaneUv(invH, x + 0.5f, y + 0.5f);

        float camRelX = ox + gq.ux() * solved.u() + gq.vx() * solved.v();
        float camRelY = oy + gq.uy() * solved.u() + gq.vy() * solved.v();
        float camRelZ = oz + gq.uz() * solved.u() + gq.vz() * solved.v();
        double worldX = snap.camSecX() * 16.0 + snap.camFracX() + camRelX;
        double worldY = snap.camSecY() * 16.0 + snap.camFracY() + camRelY;
        double worldZ = snap.camSecZ() * 16.0 + snap.camFracZ() + camRelZ;

        float texU = gq.uvOx() + gq.uvUx() * solved.u() + gq.uvVx() * solved.v();
        float texV = gq.uvOy() + gq.uvUy() * solved.u() + gq.uvVy() * solved.v();

        int matId =
                (gq.packedMeta() >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT)
                        & GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_MASK;
        int renderLayer = gq.packedMeta() & 0x3;
        boolean hasBakedLight =
                (gq.packedMeta() & GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT) != 0;
        MaterialEntryLayout.MaterialEntry mat = snap.material(matId);
        String tierInfo = mat != null ? describeTextureHandle(mat.colorTexHandle()) : "UNKNOWN";

        int maskId =
                hasBakedLight
                        ? (gq.packedLight() & 0xFFFF)
                        : (mat != null ? ((mat.animAndMacroId() >>> 16) & 0xFFFF) : 0);
        GpuScreenHomographyMath.CutoutMaskSample maskSample =
                maskId > 0
                        ? GpuScreenHomographyMath.sampleMacroMask(
                                snap.cutoutMask(maskId), solved.u(), solved.v())
                        : new GpuScreenHomographyMath.CutoutMaskSample(
                                -1, -1, -1, MacroMaskHeaderLayout.MaskClassification.INDETERMINATE);

        int lodProfileId = 0;

        float spanU = 1.0f;
        float spanV = 1.0f;
        boolean useSmoothLightGrid =
                (gq.packedMeta() & GeneralQuadLayout.META_USE_SMOOTH_LIGHT_GRID) != 0;
        if (useSmoothLightGrid && (gq.bakedShadeOrAux() & 0xFFFF) != 0) {
            spanU *= (gq.bakedShadeOrAux() & 0xFF);
            spanV *= ((gq.bakedShadeOrAux() >>> 8) & 0xFF);
        }
        float evalDuDx = solved.duDx() * spanU;
        float evalDvDx = solved.dvDx() * spanV;
        float evalDuDy = solved.duDy() * spanU;
        float evalDvDy = solved.dvDy() * spanV;
        int sectionLod = SectionMetaLayout.unpackLod(meta.lodAndFlags());
        PixelXRayReport.LodProbe lodProbe =
                computeGeneralLodProbe(
                        snap,
                        gq,
                        evalDuDx,
                        evalDvDx,
                        evalDuDy,
                        evalDvDy,
                        mat != null ? mat.colorTexHandle() : null,
                        sectionLod);

        int[] light;
        if (hasBakedLight || useSmoothLightGrid) {
            int localX = (int) Math.floor(gq.ox() + gq.ux() * solved.u() + gq.vx() * solved.v());
            int localY = (int) Math.floor(gq.oy() + gq.uy() * solved.u() + gq.vy() * solved.v());
            int localZ = (int) Math.floor(gq.oz() + gq.uz() * solved.u() + gq.vz() * solved.v());
            light = resolveSectionLight(snap, meta, localX, localY, localZ);
        } else {
            // Matches general_shading.slang:435-438 flat packedLight [7:0]=block, [15:8]=sky
            light = new int[] {gq.packedLight() & 0xFF, (gq.packedLight() >>> 8) & 0xFF};
        }

        String md =
                buildMarkdown(
                        "STREAM_1_STATIC_GENERAL",
                        x,
                        y,
                        revZ,
                        payload40,
                        ownerSlot,
                        localIdx,
                        meta.secX(),
                        meta.secY(),
                        meta.secZ(),
                        worldX,
                        worldY,
                        worldZ,
                        solved.u(),
                        solved.v(),
                        texU,
                        texV,
                        matId,
                        tierInfo,
                        light[0],
                        light[1],
                        renderLayer,
                        lodProfileId,
                        maskSample.classification(),
                        maskSample.tx(),
                        maskSample.ty(),
                        lodProbe);

        return new PixelXRayReport(
                true,
                "",
                "",
                x,
                y,
                x >> 5,
                y >> 5,
                snap.viewportWidth(),
                snap.viewportHeight(),
                false,
                centerVis,
                revZ,
                payload40,
                PrimId.STREAM_STATIC_GENERAL_80B,
                ownerSlot,
                localIdx,
                meta.secX(),
                meta.secY(),
                meta.secZ(),
                worldX,
                worldY,
                worldZ,
                solved.u(),
                solved.v(),
                texU,
                texV,
                solved.duDx(),
                solved.dvDx(),
                solved.duDy(),
                solved.dvDy(),
                matId,
                -1,
                mat != null ? mat.tintType() : 0,
                gq.packedColor(),
                light[0],
                light[1],
                renderLayer,
                lodProfileId,
                maskId,
                maskSample.tx(),
                maskSample.ty(),
                maskSample.classification(),
                tierInfo,
                neighbors,
                snap.stageColors(),
                lodProbe,
                md);
    }

    private static PixelXRayReport analyzeStream2Dynamic(
            PixelXRaySnapshot snap,
            int x,
            int y,
            long centerVis,
            float revZ,
            long payload40,
            List<PixelXRayReport.NeighborSample> neighbors) {
        int dynIdx = PrimId.dynamicIndex40(payload40);
        PixelXRaySnapshot.GeneralQuadInfo gq = snap.dynamicQuad(dynIdx);
        if (gq == null) {
            return partialMissingSliceReport(
                    "Missing DynamicQuad for Stream 2 dynamicIndex=" + dynIdx,
                    x,
                    y,
                    snap,
                    centerVis,
                    revZ,
                    payload40,
                    PrimId.STREAM_DYNAMIC_GENERAL_80B,
                    -1,
                    dynIdx,
                    neighbors);
        }
        GpuScreenHomographyMath.InvHomography invH =
                GpuScreenHomographyMath.computeInvScreenHomography(
                        gq.ox(),
                        gq.oy(),
                        gq.oz(),
                        gq.ux(),
                        gq.uy(),
                        gq.uz(),
                        gq.vx(),
                        gq.vy(),
                        gq.vz(),
                        snap.camRelViewProj(),
                        snap.viewportWidth(),
                        snap.viewportHeight());
        GpuScreenHomographyMath.SolvedUv solved =
                GpuScreenHomographyMath.solveScreenToPlaneUv(invH, x + 0.5f, y + 0.5f);

        float camRelX = gq.ox() + gq.ux() * solved.u() + gq.vx() * solved.v();
        float camRelY = gq.oy() + gq.uy() * solved.u() + gq.vy() * solved.v();
        float camRelZ = gq.oz() + gq.uz() * solved.u() + gq.vz() * solved.v();
        double worldX = snap.camSecX() * 16.0 + snap.camFracX() + camRelX;
        double worldY = snap.camSecY() * 16.0 + snap.camFracY() + camRelY;
        double worldZ = snap.camSecZ() * 16.0 + snap.camFracZ() + camRelZ;

        float texU = gq.uvOx() + gq.uvUx() * solved.u() + gq.uvVx() * solved.v();
        float texV = gq.uvOy() + gq.uvUy() * solved.u() + gq.uvVy() * solved.v();
        int bindlessSlot =
                (gq.packedMeta() >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT)
                        & GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_MASK;
        int renderLayer = gq.packedMeta() & 0x3;
        // Matches general_shading.slang:378-381 dynamic packedLight [7:0]=block, [15:8]=sky
        int blockLight = gq.packedLight() & 0xFF;
        int skyLight = (gq.packedLight() >>> 8) & 0xFF;
        String tierInfo = "TIER_B(bindlessSlot=" + bindlessSlot + ")";
        PixelXRayReport.LodProbe lodProbe =
                computeGeneralLodProbe(
                        snap,
                        gq,
                        solved.duDx(),
                        solved.dvDx(),
                        solved.duDy(),
                        solved.dvDy(),
                        PackedTextureHandle.tierB(bindlessSlot),
                        -1);

        String md =
                buildMarkdown(
                        "STREAM_2_DYNAMIC",
                        x,
                        y,
                        revZ,
                        payload40,
                        -1,
                        dynIdx,
                        0,
                        0,
                        0,
                        worldX,
                        worldY,
                        worldZ,
                        solved.u(),
                        solved.v(),
                        texU,
                        texV,
                        -1,
                        tierInfo,
                        blockLight,
                        skyLight,
                        renderLayer,
                        0,
                        MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                        -1,
                        -1,
                        lodProbe);

        return new PixelXRayReport(
                true,
                "",
                "",
                x,
                y,
                x >> 5,
                y >> 5,
                snap.viewportWidth(),
                snap.viewportHeight(),
                false,
                centerVis,
                revZ,
                payload40,
                PrimId.STREAM_DYNAMIC_GENERAL_80B,
                -1,
                dynIdx,
                0,
                0,
                0,
                worldX,
                worldY,
                worldZ,
                solved.u(),
                solved.v(),
                texU,
                texV,
                solved.duDx(),
                solved.dvDx(),
                solved.duDy(),
                solved.dvDy(),
                -1,
                -1,
                0,
                gq.packedColor(),
                blockLight,
                skyLight,
                renderLayer,
                0,
                0,
                -1,
                -1,
                MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                tierInfo,
                neighbors,
                snap.stageColors(),
                lodProbe,
                md);
    }

    private static PixelXRayReport partialMissingSliceReport(
            String msg,
            int x,
            int y,
            PixelXRaySnapshot snap,
            long centerVis,
            float revZ,
            long payload40,
            int streamType,
            int ownerSlot,
            int idx,
            List<PixelXRayReport.NeighborSample> neighbors) {
        return new PixelXRayReport(
                false,
                "ARENA_SLICE_MISSING",
                msg,
                x,
                y,
                x >> 5,
                y >> 5,
                snap.viewportWidth(),
                snap.viewportHeight(),
                false,
                centerVis,
                revZ,
                payload40,
                streamType,
                ownerSlot,
                idx,
                0,
                0,
                0,
                0.0,
                0.0,
                0.0,
                0f,
                0f,
                0f,
                0f,
                0f,
                0f,
                0f,
                0f,
                -1,
                -1,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                -1,
                -1,
                MacroMaskHeaderLayout.MaskClassification.INDETERMINATE,
                "",
                neighbors,
                snap.stageColors(),
                PixelXRayReport.LodProbe.NONE,
                "### Pixel X-Ray Partial (ARENA_SLICE_MISSING)\n- " + msg);
    }

    private static int[] resolveSectionLight(
            PixelXRaySnapshot snap,
            PixelXRaySnapshot.SectionMetaInfo meta,
            int lx,
            int ly,
            int lz) {
        boolean uniform =
                (meta.lodAndFlags() & SectionMetaLayout.FLAG_UNIFORM_LIGHT) != 0
                        || meta.lightGridSlot() == -1;
        if (uniform) {
            int packed = meta.uniformLightAndReserved() & 0xFF;
            return new int[] {packed & 0xF, (packed >>> 4) & 0xF};
        }
        return GpuScreenHomographyMath.sampleLightGrid(
                snap.lightGrid(meta.lightGridSlot()), lx, ly, lz);
    }

    private static List<PixelXRayReport.NeighborSample> decodeNeighborhood(long[] win) {
        List<PixelXRayReport.NeighborSample> out = new ArrayList<>(9);
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                long packed = win[(dy + 1) * 3 + (dx + 1)];
                boolean sky = VisBuffer64.isSkyVis(packed);
                long pid = sky ? PrimId.EMPTY_VIS_PAYLOAD_40 : VisBuffer64.unpackPayload40(packed);
                int st = sky ? PrimId.STREAM_RESERVED : PrimId.streamType40(pid);
                int slot =
                        (st == PrimId.STREAM_STATIC_VOXEL_8B
                                        || st == PrimId.STREAM_STATIC_GENERAL_80B)
                                ? PrimId.ownerSlot40(pid)
                                : -1;
                int idx =
                        sky
                                ? -1
                                : (st == PrimId.STREAM_DYNAMIC_GENERAL_80B
                                        ? PrimId.dynamicIndex40(pid)
                                        : PrimId.localIndex40(pid));
                out.add(
                        new PixelXRayReport.NeighborSample(
                                dx,
                                dy,
                                sky,
                                sky ? 0.0f : VisBuffer64.unpackRevZ(packed),
                                pid,
                                st,
                                slot,
                                idx));
            }
        }
        return out;
    }

    private static String describeTextureHandle(PackedTextureHandle handle) {
        if (handle == null) {
            return "NONE";
        }
        if (handle.isTierB()) {
            return "TIER_B(bindlessSlot=" + handle.tierBBindlessSlot() + ")";
        }
        return "TIER_A(pool=" + handle.tierAPoolId() + ",layer=" + handle.tierABaseLayer() + ")";
    }

    private static PixelXRaySnapshot.TextureDims resolveTextureDims(
            PixelXRaySnapshot snap, PackedTextureHandle handle) {
        if (handle == null) {
            return null;
        }
        if (handle.isTierB()) {
            int slot = handle.tierBBindlessSlot();
            return slot == 0 ? snap.blockAtlasDims() : snap.bindlessTex2DDims(slot);
        }
        return snap.tierAColorPoolDims(handle.tierAPoolId());
    }

    private static PixelXRayReport.LodProbe computeGeneralLodProbe(
            PixelXRaySnapshot snap,
            PixelXRaySnapshot.GeneralQuadInfo gq,
            float duDx,
            float dvDx,
            float duDy,
            float dvDy,
            PackedTextureHandle handle,
            int clipmapLod) {
        PixelXRaySnapshot.TextureDims dims = resolveTextureDims(snap, handle);
        if (dims == null) {
            return clipmapLod >= 0
                    ? new PixelXRayReport.LodProbe(Float.NaN, 0, 0, 0, "NONE", clipmapLod)
                    : PixelXRayReport.LodProbe.NONE;
        }
        if (handle != null && !handle.isTierB()) {
            return PixelXRayReport.LodProbe.compute(
                    duDx,
                    dvDx,
                    duDy,
                    dvDy,
                    dims.width(),
                    dims.height(),
                    dims.mipCount(),
                    clipmapLod);
        }
        float dtexDxU = gq.uvUx() * duDx + gq.uvVx() * dvDx;
        float dtexDxV = gq.uvUy() * duDx + gq.uvVy() * dvDx;
        float dtexDyU = gq.uvUx() * duDy + gq.uvVx() * dvDy;
        float dtexDyV = gq.uvUy() * duDy + gq.uvVy() * dvDy;
        return PixelXRayReport.LodProbe.compute(
                dtexDxU,
                dtexDxV,
                dtexDyU,
                dtexDyV,
                dims.width(),
                dims.height(),
                dims.mipCount(),
                clipmapLod);
    }

    private static String buildMarkdown(
            String streamName,
            int x,
            int y,
            float revZ,
            long payload40,
            int ownerSlot,
            int idx,
            int secX,
            int secY,
            int secZ,
            double wx,
            double wy,
            double wz,
            float pu,
            float pv,
            float tu,
            float tv,
            int matId,
            String tierInfo,
            int blockLight,
            int skyLight,
            int renderLayer,
            int lodProfileId,
            MacroMaskHeaderLayout.MaskClassification maskClass,
            int maskTx,
            int maskTy,
            PixelXRayReport.LodProbe lodProbe) {
        String lodLine =
                (lodProbe != null && Float.isFinite(lodProbe.computedMipLod()))
                        ? String.format(
                                Locale.ROOT,
                                "lod=%.3f | band=`%s` | tex=`%dx%d` mips=%d | clipmapLod=%d",
                                lodProbe.computedMipLod(),
                                lodProbe.mipBand(),
                                lodProbe.texelWidth(),
                                lodProbe.texelHeight(),
                                lodProbe.mipCount(),
                                lodProbe.clipmapLod())
                        : "NONE (clipmapLod="
                                + (lodProbe != null ? lodProbe.clipmapLod() : -1)
                                + ")";
        return String.format(
                Locale.ROOT,
                """
                ### Pixel X-Ray (%d, %d) Tile (%d, %d)
                - **Stream**: `%s` | `payload40=0x%010X` | `ownerSlot=%d` | `index=%d` | `revZ=%.6f`
                - **World**: `(%.3f, %.3f, %.3f)` | Section `(%d, %d, %d)`
                - **UV**: plane=`(%.4f, %.4f)` tex=`(%.4f, %.4f)`
                - **Material**: `matId=%d` | `%s` | `layer=%d` | `lodProfile=%d`
                - **LodProbe**: %s
                - **Light**: `block=%d`, `sky=%d` | **CutoutMask**: `%s` cell=`(%d, %d)`
                """,
                x,
                y,
                x >> 5,
                y >> 5,
                streamName,
                payload40,
                ownerSlot,
                idx,
                revZ,
                wx,
                wy,
                wz,
                secX,
                secY,
                secZ,
                pu,
                pv,
                tu,
                tv,
                matId,
                tierInfo,
                renderLayer,
                lodProfileId,
                lodLine,
                blockLight,
                skyLight,
                maskClass,
                maskTx,
                maskTy);
    }
}
