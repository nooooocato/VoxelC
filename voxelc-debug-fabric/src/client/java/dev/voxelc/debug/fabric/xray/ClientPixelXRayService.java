package dev.voxelc.debug.fabric.xray;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.xray.MissingGeometryTracer;
import dev.voxelc.debug.core.xray.PixelXRayAnalyzer;
import dev.voxelc.debug.core.xray.PixelXRayReport;
import dev.voxelc.debug.core.xray.PixelXRaySnapshot;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;

/**
 * Live arbitrary-pixel X-ray inspection service handling {@code /api/inspect/pixel}: performs
 * 2-stage N+3 async GPU readback ({@code VIS_BUFFER} + {@code U_FRAME} + stages, followed by
 * targeted ~7 KiB Arena/Dynamic slice readback for the exact hit {@code primId}), decodes all
 * fields via {@link PixelXRayAnalyzer}, runs long-range CPU raycast parity via
 * {@link CpuPixelRaycastReconciler}, and executes causal tracing via {@link MissingGeometryTracer}.
 */
public final class ClientPixelXRayService {

    private static final String SLICE_U_FRAME = "uFrame";
    private static final String SLICE_SECTION_META = "sectionMeta";
    private static final String SLICE_VOXEL_QUAD = "voxelQuad";
    private static final String SLICE_GENERAL_QUAD = "generalQuad";
    private static final String SLICE_GENERAL_SIDECAR = "generalSidecar";
    private static final String SLICE_DYNAMIC_QUAD = "dynamicQuad";
    private static final String SLICE_LIGHT_GRID = "lightGrid";
    private static final String SLICE_BIOME_PALETTE = "biomePalette";

    private final ClientFramePipeline framePipeline;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;
    private final CrosshairRenderInspector crosshairInspector;
    private final ResourcePackAssetContext assetContext;

    public ClientPixelXRayService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext assetContext) {
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.coordinatorSupplier = Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
        this.crosshairInspector = crosshairInspector;
        this.assetContext = assetContext;
    }

    /** Executes an async arbitrary-pixel X-ray inspection request from {@code /api/inspect/pixel}. */
    public CompletableFuture<String> handleInspectPixel(JsonObject req) {
        int x = req.has("x") ? req.get("x").getAsInt() : -1;
        int y = req.has("y") ? req.get("y").getAsInt() : -1;
        int[] expectedVp = parseExpectedViewport(req);
        double maxDist = req.has("maxDistance")
                ? req.get("maxDistance").getAsDouble()
                : CpuPixelRaycastReconciler.DEFAULT_MAX_DISTANCE;

        FrameContext ctx = framePipeline.frameContext();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = ctx.cameraFrame();
        if (cam == null) {
            return CompletableFuture.completedFuture(errorJson(
                    "CAMERA_FRAME_UNAVAILABLE", "No rendered world camera frame captured yet"));
        }
        int w = cam.viewportWidth();
        int h = cam.viewportHeight();
        if (expectedVp[0] > 0 && expectedVp[1] > 0 && (expectedVp[0] != w || expectedVp[1] != h)) {
            return CompletableFuture.completedFuture(errorJson(
                    "VIEWPORT_MISMATCH",
                    "Expected viewport " + expectedVp[0] + "x" + expectedVp[1] + " but live viewport is " + w + "x" + h));
        }
        if (x < 0 || x >= w || y < 0 || y >= h) {
            return CompletableFuture.completedFuture(errorJson(
                    "COORDINATE_OUT_OF_BOUNDS",
                    "Pixel (" + x + ", " + y + ") out of bounds for viewport " + w + "x" + h));
        }

        float[] fallbackVpMat = new float[16];
        cam.camRelViewProj().get(fallbackVpMat);
        int fallbackSecX = Math.floorDiv((int) Math.floor(cam.camPosX()), 16);
        int fallbackSecY = Math.floorDiv((int) Math.floor(cam.camPosY()), 16);
        int fallbackSecZ = Math.floorDiv((int) Math.floor(cam.camPosZ()), 16);
        float fallbackFracX = (float) (cam.camPosX() - fallbackSecX * 16.0);
        float fallbackFracY = (float) (cam.camPosY() - fallbackSecY * 16.0);
        float fallbackFracZ = (float) (cam.camPosZ() - fallbackSecZ * 16.0);

        // Convert top-left screen pixel Y (0=top, h-1=bottom) to VoxelC/Renderpearl bottom-up GPU row
        int gpuY = h - 1 - y;

        CompletableFuture<CpuPixelRaycastReconciler.CpuRaycastHit> cpuFuture = runCpuRaycastAsync(
                fallbackVpMat, cam.camPosX(), cam.camPosY(), cam.camPosZ(), w, h, x, gpuY, maxDist);

        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return cpuFuture.thenApply(cpuHit -> buildResponseJson(
                    x, y, gpuY, w, h, null, cpuHit, null, "GPU capture coordinator unavailable; CPU raycast only."));
        }

        // Pass A: capture VIS_BUFFER + stages + OCCLUDED_LIST + exact GPU U_FRAME (272B) in one frame.
        CaptureRequest passAReq = CaptureRequest.stageStripWithSlices(
                "xray_p1_" + x + "_" + y, false,
                List.of(new CaptureRequest.BufferSliceSpec(
                        SLICE_U_FRAME, EngineGraphResource.U_FRAME, 0L, FrameUniformsLayout.BYTE_SIZE)));

        return coordinator.armCapture(passAReq).thenCompose(snapA -> {
            int snapGpuY = snapA.height() - 1 - y;
            long[] vis3x3 = extractVisWindow3x3(snapA.visBufferBytes(), snapA.width(), snapA.height(), x, snapGpuY);
            long centerVis = vis3x3[4];
            if (VisBuffer64.isSkyVis(centerVis)) {
                return cpuFuture.thenApply(cpuHit -> finalizeReport(
                        x, y, snapGpuY, expectedVp, snapA, null, vis3x3,
                        fallbackVpMat, fallbackSecX, fallbackSecY, fallbackSecZ,
                        fallbackFracX, fallbackFracY, fallbackFracZ, cpuHit));
            }

            // Pass B: read targeted ~7 KiB GPU Arena / Dynamic slices for the exact hit primId.
            List<CaptureRequest.BufferSliceSpec> slices = buildTargetedArenaSlices(centerVis);
            if (slices.isEmpty()) {
                return cpuFuture.thenApply(cpuHit -> finalizeReport(
                        x, y, snapGpuY, expectedVp, snapA, null, vis3x3,
                        fallbackVpMat, fallbackSecX, fallbackSecY, fallbackSecZ,
                        fallbackFracX, fallbackFracY, fallbackFracZ, cpuHit));
            }
            CaptureRequest passBReq = CaptureRequest.multiSlices(
                    "xray_p2_" + x + "_" + y, "present_transition", slices);
            return coordinator.armCapture(passBReq).thenCombine(cpuFuture, (snapB, cpuHit) -> finalizeReport(
                    x, y, snapGpuY, expectedVp, snapA, snapB, vis3x3,
                    fallbackVpMat, fallbackSecX, fallbackSecY, fallbackSecZ,
                    fallbackFracX, fallbackFracY, fallbackFracZ, cpuHit));
        });
    }

    private List<CaptureRequest.BufferSliceSpec> buildTargetedArenaSlices(long centerVis) {
        int primId = VisBuffer64.unpackPrimId(centerVis);
        int streamType = PrimId.streamType(primId);
        List<CaptureRequest.BufferSliceSpec> slices = new ArrayList<>(6);
        if (streamType == PrimId.STREAM_DYNAMIC_GENERAL_80B) {
            int dynIdx = PrimId.dynamicIndex(primId);
            slices.add(new CaptureRequest.BufferSliceSpec(
                    SLICE_DYNAMIC_QUAD, EngineGraphResource.DYNAMIC_GENERAL_QUADS,
                    (long) dynIdx * GeneralQuadLayout.BYTE_SIZE, GeneralQuadLayout.BYTE_SIZE));
            return slices;
        }
        if (streamType == PrimId.STREAM_STATIC_VOXEL_8B || streamType == PrimId.STREAM_STATIC_GENERAL_80B) {
            int ownerSlot = PrimId.ownerSlot(primId);
            int localIdx = PrimId.localIndex(primId);
            VmaRegionArena.ResidentSection sec = framePipeline.gpuSession().residentSectionAtSlot(ownerSlot);
            slices.add(new CaptureRequest.BufferSliceSpec(
                    SLICE_SECTION_META, EngineGraphResource.SECTION_METAS,
                    (long) ownerSlot * SectionMetaLayout.BYTE_SIZE, SectionMetaLayout.BYTE_SIZE));
            slices.add(new CaptureRequest.BufferSliceSpec(
                    SLICE_LIGHT_GRID, EngineGraphResource.LIGHT_GRID_WORDS,
                    (long) ownerSlot * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION,
                    SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION));
            slices.add(new CaptureRequest.BufferSliceSpec(
                    SLICE_BIOME_PALETTE, EngineGraphResource.BIOME_PALETTES,
                    (long) ownerSlot * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION,
                    SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION));
            if (sec != null) {
                if (streamType == PrimId.STREAM_STATIC_VOXEL_8B && localIdx < sec.voxelQuadCount()) {
                    long globalIdx = sec.voxelQuadOffset() + (long) localIdx;
                    slices.add(new CaptureRequest.BufferSliceSpec(
                            SLICE_VOXEL_QUAD, EngineGraphResource.QUADS,
                            globalIdx * QuadData.BYTE_SIZE, QuadData.BYTE_SIZE));
                } else if (streamType == PrimId.STREAM_STATIC_GENERAL_80B && localIdx < sec.generalQuadCount()) {
                    long globalIdx = sec.generalQuadOffset() + (long) localIdx;
                    slices.add(new CaptureRequest.BufferSliceSpec(
                            SLICE_GENERAL_QUAD, EngineGraphResource.STATIC_GENERAL_QUADS,
                            globalIdx * GeneralQuadLayout.BYTE_SIZE, GeneralQuadLayout.BYTE_SIZE));
                    slices.add(new CaptureRequest.BufferSliceSpec(
                            SLICE_GENERAL_SIDECAR, EngineGraphResource.STATIC_GENERAL_LOD_SIDECARS,
                            globalIdx * StaticGeneralLodSidecarLayout.BYTE_SIZE,
                            StaticGeneralLodSidecarLayout.BYTE_SIZE));
                }
            }
        }
        return slices;
    }

    private String finalizeReport(
            int x, int screenY, int gpuY, int[] expectedVp,
            CaptureSnapshot snapA, CaptureSnapshot snapB, long[] vis3x3,
            float[] fallbackVpMat, int fallbackSecX, int fallbackSecY, int fallbackSecZ,
            float fallbackFracX, float fallbackFracY, float fallbackFracZ,
            CpuPixelRaycastReconciler.CpuRaycastHit cpuHit) {
        float[] vpMat = fallbackVpMat;
        int camSecX = fallbackSecX;
        int camSecY = fallbackSecY;
        int camSecZ = fallbackSecZ;
        float camFracX = fallbackFracX;
        float camFracY = fallbackFracY;
        float camFracZ = fallbackFracZ;

        byte[] uFrameBytes = snapA.extraSlice(SLICE_U_FRAME);
        if (uFrameBytes != null && uFrameBytes.length >= FrameUniformsLayout.BYTE_SIZE) {
            ByteBuffer fb = ByteBuffer.wrap(uFrameBytes).order(ByteOrder.LITTLE_ENDIAN);
            vpMat = new float[16];
            for (int i = 0; i < 16; i++) {
                vpMat[i] = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_REL_VIEW_PROJ + i * 4);
            }
            camSecX = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS);
            camSecY = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 4);
            camSecZ = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 8);
            camFracX = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST);
            camFracY = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 4);
            camFracZ = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 8);
        }

        PixelXRaySnapshot.Builder sb = new PixelXRaySnapshot.Builder(snapA.width(), snapA.height(), vpMat)
                .cameraSection(camSecX, camSecY, camSecZ)
                .cameraFrac(camFracX, camFracY, camFracZ)
                .visWindow3x3(vis3x3);

        for (Map.Entry<CaptureStage, byte[]> e : snapA.stageColors().entrySet()) {
            float[] rgba = sampleStagePixel(e.getValue(), snapA.width(), x, gpuY, snapA.colorPrecision());
            if (rgba != null) {
                sb.stageColor(e.getKey().fileStem(), rgba);
            }
        }

        long centerVis = vis3x3[4];
        if (snapB != null && !VisBuffer64.isSkyVis(centerVis)) {
            populateArenaSlices(sb, centerVis, snapB);
        }

        PixelXRayReport gpuReport = PixelXRayAnalyzer.analyze(sb.build(), x, gpuY, expectedVp[0], expectedVp[1]);

        MissingGeometryTracer.CausalTraceReport traceReport = null;
        if (cpuHit.kind() == CpuPixelRaycastReconciler.HitKind.BLOCK) {
            int assignedSlot = framePipeline.gpuSession().findResidentSectionSlot(
                    cpuHit.sectionX(), cpuHit.sectionY(), cpuHit.sectionZ());
            Set<Integer> occludedSlots = decodeOccludedSlots(
                    snapA.phase1Buffers().get(EngineGraphResource.OCCLUDED_LIST));
            int expectedLayer = parseRenderLayer(cpuHit.renderLayer());
            boolean centerSky = VisBuffer64.isSkyVis(centerVis);
            traceReport = MissingGeometryTracer.trace(new MissingGeometryTracer.TraceInput(
                    x, screenY, x >> 5, gpuY >> 5,
                    cpuHit.sectionX(), cpuHit.sectionY(), cpuHit.sectionZ(),
                    assignedSlot, assignedSlot >= 0,
                    assignedSlot >= 0 ? Set.of(assignedSlot) : Set.of(),
                    occludedSlots,
                    List.of(), List.of(),
                    expectedLayer,
                    gpuReport.cutoutMaskClassification(),
                    0.0f,
                    centerSky,
                    centerSky ? 0.0f : VisBuffer64.unpackRevZ(centerVis),
                    centerSky ? PrimId.EMPTY_PRIM_ID : VisBuffer64.unpackPrimId(centerVis)));
        }
        return buildResponseJson(x, screenY, gpuY, snapA.width(), snapA.height(), gpuReport, cpuHit, traceReport, "");
    }

    private void populateArenaSlices(PixelXRaySnapshot.Builder sb, long centerVis, CaptureSnapshot snapB) {
        int primId = VisBuffer64.unpackPrimId(centerVis);
        int streamType = PrimId.streamType(primId);
        if (streamType == PrimId.STREAM_DYNAMIC_GENERAL_80B) {
            byte[] dynBytes = snapB.extraSlice(SLICE_DYNAMIC_QUAD);
            if (dynBytes != null && dynBytes.length >= GeneralQuadLayout.BYTE_SIZE) {
                sb.dynamicQuad(PrimId.dynamicIndex(primId), decodeGeneralQuad(dynBytes));
            }
            return;
        }
        int ownerSlot = PrimId.ownerSlot(primId);
        int localIdx = PrimId.localIndex(primId);
        byte[] metaBytes = snapB.extraSlice(SLICE_SECTION_META);
        if (metaBytes != null && metaBytes.length >= SectionMetaLayout.BYTE_SIZE) {
            ByteBuffer mb = ByteBuffer.wrap(metaBytes).order(ByteOrder.LITTLE_ENDIAN);
            SectionMetaLayout.SectionMeta sm = SectionMetaLayout.readFrom(mb, 0);
            sb.sectionMeta(ownerSlot, new PixelXRaySnapshot.SectionMetaInfo(
                    sm.sectionX(), sm.sectionY(), sm.sectionZ(),
                    sm.voxelQuadOffset(), sm.voxelQuadCount(),
                    sm.generalQuadOffset(), sm.generalQuadCount(),
                    sm.lodAndFlags(), sm.lightGridSlot(), sm.uniformLightAndReserved()));
            byte[] lightBytes = snapB.extraSlice(SLICE_LIGHT_GRID);
            if (lightBytes != null && lightBytes.length >= SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION
                    && sm.lightGridSlot() >= 0) {
                sb.lightGrid(sm.lightGridSlot(), lightBytes);
            }
        }
        byte[] biomeBytes = snapB.extraSlice(SLICE_BIOME_PALETTE);
        if (biomeBytes != null && biomeBytes.length >= SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION) {
            ByteBuffer bb = ByteBuffer.wrap(biomeBytes).order(ByteOrder.LITTLE_ENDIAN);
            int[] palette = new int[256];
            for (int i = 0; i < 256; i++) {
                palette[i] = bb.getInt(i * 4);
            }
            sb.biomePalette(ownerSlot, palette);
        }

        if (streamType == PrimId.STREAM_STATIC_VOXEL_8B) {
            byte[] qBytes = snapB.extraSlice(SLICE_VOXEL_QUAD);
            if (qBytes != null && qBytes.length >= QuadData.BYTE_SIZE) {
                QuadData q = QuadData.readFrom(ByteBuffer.wrap(qBytes).order(ByteOrder.LITTLE_ENDIAN), 0);
                sb.voxelQuad(ownerSlot, localIdx, q);
                attachMaterialAndVariants(sb, q.materialId());
            }
        } else if (streamType == PrimId.STREAM_STATIC_GENERAL_80B) {
            byte[] gqBytes = snapB.extraSlice(SLICE_GENERAL_QUAD);
            if (gqBytes != null && gqBytes.length >= GeneralQuadLayout.BYTE_SIZE) {
                PixelXRaySnapshot.GeneralQuadInfo gq = decodeGeneralQuad(gqBytes);
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar = null;
                byte[] scBytes = snapB.extraSlice(SLICE_GENERAL_SIDECAR);
                if (scBytes != null && scBytes.length >= StaticGeneralLodSidecarLayout.BYTE_SIZE) {
                    sidecar = StaticGeneralLodSidecarLayout.readFrom(
                            ByteBuffer.wrap(scBytes).order(ByteOrder.LITTLE_ENDIAN), 0);
                }
                sb.staticGeneralQuad(ownerSlot, localIdx, gq, sidecar);
                int matId = (gq.packedMeta() >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT)
                        & GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_MASK;
                attachMaterialAndVariants(sb, matId);
            }
        }
    }

    private void attachMaterialAndVariants(PixelXRaySnapshot.Builder sb, int matId) {
        if (assetContext == null || matId < 0) {
            return;
        }
        MaterialEntryLayout.MaterialEntry entry = assetContext.blockMaterials().entry(matId);
        if (entry == null) {
            return;
        }
        sb.material(matId, entry);
        for (int i = 0; i < entry.variantCount(); i++) {
            int varIdx = entry.variantOffset() + i;
            MaterialVariantLayout.MaterialVariant v = assetContext.blockMaterials().variant(varIdx);
            if (v != null) {
                sb.materialVariant(varIdx, v);
            }
        }
    }

    private static PixelXRaySnapshot.GeneralQuadInfo decodeGeneralQuad(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        GeneralQuadLayout.GeneralQuad gq = GeneralQuadLayout.readFrom(bb, 0);
        return new PixelXRaySnapshot.GeneralQuadInfo(
                gq.originX(), gq.originY(), gq.originZ(),
                gq.edgeUX(), gq.edgeUY(), gq.edgeUZ(),
                gq.edgeVX(), gq.edgeVY(), gq.edgeVZ(),
                gq.uvOriginU(), gq.uvOriginV(),
                gq.uvAxisUU(), gq.uvAxisUV(),
                gq.uvAxisVU(), gq.uvAxisVV(),
                gq.packedMeta(), gq.packedColor(), gq.packedLight(),
                gq.bakedShadeOrAux(), gq.auxFlags());
    }

    private CompletableFuture<CpuPixelRaycastReconciler.CpuRaycastHit> runCpuRaycastAsync(
            float[] camRelVp, double cx, double cy, double cz, int w, int h, int x, int y, double maxDist) {
        Minecraft mc = safeMinecraft();
        if (mc == null) {
            return CompletableFuture.completedFuture(
                    CpuPixelRaycastReconciler.raycastPixel(null, crosshairInspector, assetContext,
                            camRelVp, cx, cy, cz, w, h, x, y, maxDist));
        }
        return mc.submit(() -> CpuPixelRaycastReconciler.raycastPixel(
                mc, crosshairInspector, assetContext, camRelVp, cx, cy, cz, w, h, x, y, maxDist));
    }

    private static long[] extractVisWindow3x3(byte[] visBytes, int w, int h, int cx, int cy) {
        long[] win = new long[9];
        if (visBytes == null || visBytes.length < VisBuffer64.BYTE_SIZE) {
            return win;
        }
        ByteBuffer buf = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        int maxEntries = visBytes.length / VisBuffer64.BYTE_SIZE;
        long tilesX = (w + 31L) >>> 5;
        long tilesY = (h + 31L) >>> 5;
        boolean swizzled = visBytes.length >= tilesX * tilesY * 1024L * VisBuffer64.BYTE_SIZE;
        // Screen-space dy (-1 = up -> gpuY + 1, +1 = down -> gpuY - 1)
        for (int dy = -1; dy <= 1; dy++) {
            int py = Math.clamp(cy - dy, 0, h - 1);
            for (int dx = -1; dx <= 1; dx++) {
                int px = Math.clamp(cx + dx, 0, w - 1);
                int idx = swizzled ? VisBuffer64.tileSubblockIndex(px, py, w) : (py * w + px);
                if (idx >= 0 && idx < maxEntries) {
                    win[(dy + 1) * 3 + (dx + 1)] = buf.getLong(idx * VisBuffer64.BYTE_SIZE);
                }
            }
        }
        return win;
    }

    private static float[] sampleStagePixel(
            byte[] bytes, int w, int x, int y, ComputeOutputTarget.ColorPrecision precision) {
        if (bytes == null) {
            return null;
        }
        int idx = y * w + x;
        if (precision == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F) {
            int off = idx * 8;
            if (off + 8 > bytes.length) {
                return null;
            }
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            return new float[]{
                    Float.float16ToFloat(bb.getShort(off)),
                    Float.float16ToFloat(bb.getShort(off + 2)),
                    Float.float16ToFloat(bb.getShort(off + 4)),
                    Float.float16ToFloat(bb.getShort(off + 6))
            };
        }
        int off = idx * 4;
        if (off + 4 > bytes.length) {
            return null;
        }
        return new float[]{
                (bytes[off] & 0xFF) / 255.0f,
                (bytes[off + 1] & 0xFF) / 255.0f,
                (bytes[off + 2] & 0xFF) / 255.0f,
                (bytes[off + 3] & 0xFF) / 255.0f
        };
    }

    private static Set<Integer> decodeOccludedSlots(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return Set.of();
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = Math.min(bytes.length / 4, 16_384);
        Set<Integer> out = new HashSet<>();
        for (int i = 0; i < count; i++) {
            int slot = bb.getInt(i * 4);
            if (slot >= 0 && slot < PrimId.MAX_RESIDENT_SECTIONS) {
                out.add(slot);
            }
        }
        return out;
    }

    private static int parseRenderLayer(String layer) {
        if ("CUTOUT".equalsIgnoreCase(layer)) {
            return GeneralQuadLayout.LAYER_CUTOUT;
        }
        if ("TRANSLUCENT".equalsIgnoreCase(layer)) {
            return GeneralQuadLayout.LAYER_TRANSLUCENT;
        }
        return GeneralQuadLayout.LAYER_OPAQUE;
    }

    private static int[] parseExpectedViewport(JsonObject req) {
        if (req.has("expectedViewportWidth") && req.has("expectedViewportHeight")) {
            return new int[]{req.get("expectedViewportWidth").getAsInt(), req.get("expectedViewportHeight").getAsInt()};
        }
        if (req.has("expectedViewport") && !req.get("expectedViewport").isJsonNull()) {
            String[] parts = req.get("expectedViewport").getAsString().trim().toLowerCase(Locale.ROOT).split("x");
            if (parts.length == 2) {
                try {
                    return new int[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
                } catch (NumberFormatException _) {
                    // Ignore malformed override
                }
            }
        }
        return new int[]{0, 0};
    }

    private static String buildResponseJson(
            int x, int screenY, int gpuY, int w, int h,
            PixelXRayReport gpu,
            CpuPixelRaycastReconciler.CpuRaycastHit cpu,
            MissingGeometryTracer.CausalTraceReport trace,
            String note) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("pixelX", x);
        out.addProperty("pixelY", screenY);
        out.addProperty("gpuPixelY", gpuY);
        out.addProperty("tileX", x >> 5);
        out.addProperty("tileY", gpuY >> 5);
        out.addProperty("viewportWidth", w);
        out.addProperty("viewportHeight", h);
        if (!note.isEmpty()) {
            out.addProperty("note", note);
        }
        if (gpu != null) {
            JsonObject g = new JsonObject();
            g.addProperty("ok", gpu.ok());
            g.addProperty("errorCode", gpu.errorCode());
            g.addProperty("isSky", gpu.isSky());
            g.addProperty("rawVis64Hex", String.format("0x%016X", gpu.rawVis64()));
            g.addProperty("revZ", gpu.revZ());
            g.addProperty("primId", gpu.primId());
            g.addProperty("streamType", gpu.streamType());
            g.addProperty("ownerSlot", gpu.ownerSlot());
            g.addProperty("localOrDynamicIndex", gpu.localOrDynamicIndex());
            g.addProperty("sectionX", gpu.sectionX());
            g.addProperty("sectionY", gpu.sectionY());
            g.addProperty("sectionZ", gpu.sectionZ());
            g.addProperty("worldX", gpu.worldX());
            g.addProperty("worldY", gpu.worldY());
            g.addProperty("worldZ", gpu.worldZ());
            g.addProperty("planeU", gpu.planeU());
            g.addProperty("planeV", gpu.planeV());
            g.addProperty("texU", gpu.texU());
            g.addProperty("texV", gpu.texV());
            g.addProperty("materialId", gpu.materialId());
            g.addProperty("variantIndex", gpu.variantIndex());
            g.addProperty("tintType", gpu.tintType());
            g.addProperty("biomeTintArgbHex", String.format("0x%08X", gpu.biomeTintArgb()));
            g.addProperty("tierInfo", gpu.tierInfo());
            g.addProperty("blockLight", gpu.blockLight());
            g.addProperty("skyLight", gpu.skyLight());
            g.addProperty("renderLayer", gpu.renderLayer());
            g.addProperty("lodProfileId", gpu.lodProfileId());
            g.addProperty("cutoutMaskClassification", gpu.cutoutMaskClassification().name());
            JsonObject stages = new JsonObject();
            for (Map.Entry<String, float[]> e : gpu.stageColors().entrySet()) {
                JsonArray rgba = new JsonArray();
                for (float c : e.getValue()) {
                    rgba.add(c);
                }
                stages.add(e.getKey(), rgba);
            }
            g.add("stageColors", stages);
            JsonArray nb = new JsonArray();
            for (PixelXRayReport.NeighborSample n : gpu.neighborhood3x3()) {
                JsonObject item = new JsonObject();
                item.addProperty("dx", n.dx());
                item.addProperty("dy", n.dy());
                item.addProperty("isSky", n.isSky());
                item.addProperty("revZ", n.revZ());
                item.addProperty("primId", n.primId());
                nb.add(item);
            }
            g.add("neighborhood3x3", nb);
            out.add("gpu", g);
        }
        if (cpu != null) {
            JsonObject c = new JsonObject();
            c.addProperty("kind", cpu.kind().name());
            c.addProperty("distance", cpu.distance());
            c.addProperty("hitX", cpu.hitX());
            c.addProperty("hitY", cpu.hitY());
            c.addProperty("hitZ", cpu.hitZ());
            c.addProperty("blockX", cpu.blockX());
            c.addProperty("blockY", cpu.blockY());
            c.addProperty("blockZ", cpu.blockZ());
            c.addProperty("sectionX", cpu.sectionX());
            c.addProperty("sectionY", cpu.sectionY());
            c.addProperty("sectionZ", cpu.sectionZ());
            c.addProperty("hitFace", cpu.hitFace());
            c.addProperty("blockState", cpu.blockStateId());
            c.addProperty("streamRoute", cpu.streamRoute());
            c.addProperty("renderLayer", cpu.renderLayer());
            c.addProperty("expectedMaterialId", cpu.expectedMaterialId());
            c.addProperty("entityType", cpu.entityType());
            c.addProperty("entityId", cpu.entityId());
            c.addProperty("inspectorDetails", cpu.inspectorDetails());
            out.add("cpuRaycast", c);
        }
        if (trace != null) {
            JsonObject t = new JsonObject();
            t.addProperty("cause", trace.cause().name());
            t.addProperty("expectedOwnerSlot", trace.expectedOwnerSlot());
            t.addProperty("inSectionOrder", trace.inSectionOrder());
            t.addProperty("inOccludedList", trace.inOccludedList());
            t.addProperty("inPhase1TileBin", trace.inPhase1TileBin());
            t.addProperty("inPhase2TileBin", trace.inPhase2TileBin());
            t.addProperty("explanation", trace.explanation());
            out.add("causalTrace", t);
        }
        StringBuilder md = new StringBuilder();
        if (gpu != null) {
            md.append(gpu.markdownSummary());
        }
        if (trace != null) {
            md.append('\n').append(trace.markdownSummary());
        }
        out.addProperty("markdownSummary", md.toString());
        return out.toString();
    }

    private static String errorJson(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", Objects.requireNonNullElse(message, ""));
        return out.toString();
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }
}
