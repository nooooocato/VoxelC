package dev.voxelc.debug.fabric.xray;

import com.google.gson.JsonObject;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;

/**
 * Live arbitrary-pixel X-ray inspection service handling {@code /api/inspect/pixel}: performs
 * 2-stage N+3 async GPU readback ({@code VIS_BUFFER} + {@code U_FRAME} + {@code SECTION_ORDER} +
 * stages, followed by targeted ~7 KiB Arena/Dynamic slice readback for the exact hit {@code primId}),
 * decodes all fields via {@link PixelXRayAnalyzer}, runs long-range CPU raycast parity via
 * {@link CpuPixelRaycastReconciler}, and executes causal tracing via {@link MissingGeometryTracer}.
 */
public final class ClientPixelXRayService {

    private static final String SLICE_U_FRAME = "uFrame";
    private static final String SLICE_SECTION_ORDER = "sectionOrder";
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
    private final CaptureDirectoryManager captureDirectoryManager;

    public ClientPixelXRayService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext assetContext) {
        this(framePipeline, coordinatorSupplier, crosshairInspector, assetContext, null);
    }

    public ClientPixelXRayService(
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            CrosshairRenderInspector crosshairInspector,
            ResourcePackAssetContext assetContext,
            CaptureDirectoryManager captureDirectoryManager) {
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.coordinatorSupplier = Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
        this.crosshairInspector = crosshairInspector;
        this.assetContext = assetContext;
        this.captureDirectoryManager = captureDirectoryManager;
    }

    /** Executes an async arbitrary-pixel X-ray inspection request from {@code /api/inspect/pixel}. */
    public CompletableFuture<String> handleInspectPixel(JsonObject req) {
        boolean center = req.has("center") && req.get("center").getAsBoolean();
        boolean exportPatch = req.has("patch") && req.get("patch").getAsBoolean();
        int rawX = req.has("x") && !req.get("x").isJsonNull() ? req.get("x").getAsInt() : -1;
        int rawY = req.has("y") && !req.get("y").isJsonNull() ? req.get("y").getAsInt() : -1;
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
        int x = (center || (rawX < 0 && rawY < 0)) ? (w / 2) : rawX;
        int y = (center || (rawX < 0 && rawY < 0)) ? (h / 2) : rawY;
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
            return cpuFuture.thenApply(cpuHit -> PixelXRayJsonFormatter.buildResponseJson(
                    x, y, gpuY, w, h, null, cpuHit, null,
                    "GPU capture coordinator unavailable; CPU raycast only.", null));
        }

        // Pass A: capture VIS_BUFFER + stages + OCCLUDED_LIST + exact GPU U_FRAME (336B) + SECTION_ORDER.
        int activeMaxSlots = Math.clamp(
                framePipeline.gpuSession().maxResidentSections(),
                PrimId.MAX_RESIDENT_SECTIONS,
                PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
        CaptureRequest passAReq = CaptureRequest.stageStripWithSlices(
                "xray_p1_" + x + "_" + y, false,
                List.of(
                        new CaptureRequest.BufferSliceSpec(
                                SLICE_U_FRAME, EngineGraphResource.U_FRAME, 0L, FrameUniformsLayout.BYTE_SIZE),
                        new CaptureRequest.BufferSliceSpec(
                                SLICE_SECTION_ORDER, EngineGraphResource.SECTION_ORDER, 0L,
                                activeMaxSlots * 4)));

        return coordinator.armCapture(passAReq).thenComposeAsync(snapA -> {
            int snapGpuY = snapA.height() - 1 - y;
            if (x < 0 || x >= snapA.width() || snapGpuY < 0 || snapGpuY >= snapA.height()) {
                return CompletableFuture.completedFuture(errorJson(
                        "VIEWPORT_RESIZED_DURING_CAPTURE",
                        "Pixel (" + x + ", " + y + ") out of bounds for captured viewport "
                                + snapA.width() + "x" + snapA.height()));
            }
            long[] vis3x3 = extractVisWindow3x3(snapA.visBufferBytes(), snapA.width(), snapA.height(), x, snapGpuY);
            long centerVis = vis3x3[4];
            if (VisBuffer64.isSkyVis(centerVis)) {
                return cpuFuture.thenCompose(cpuHit -> resolveAssignedSlotAsync(cpuHit)
                        .thenApply(assignedSlot -> finalizeReport(
                                x, y, snapGpuY, expectedVp, snapA, null, vis3x3, assignedSlot, TextureDimsSnapshot.EMPTY,
                                fallbackVpMat, fallbackSecX, fallbackSecY, fallbackSecZ,
                                fallbackFracX, fallbackFracY, fallbackFracZ, cpuHit, exportPatch)));
            }

            // Pass B: marshal ArenaResidentTracker + texture dimension lookup onto render thread, then read ~7 KiB GPU slices.
            return runOnRenderThreadAsync(() -> new TargetedPassBPlan(
                    buildTargetedArenaSlices(centerVis), captureTextureDimsSnapshot()))
                    .thenCompose(plan -> {
                        if (plan.slices().isEmpty()) {
                            return cpuFuture.thenCompose(cpuHit -> resolveAssignedSlotAsync(cpuHit)
                                    .thenApply(assignedSlot -> finalizeReport(
                                            x, y, snapGpuY, expectedVp, snapA, null, vis3x3, assignedSlot, plan.textureDims(),
                                            fallbackVpMat, fallbackSecX, fallbackSecY, fallbackSecZ,
                                            fallbackFracX, fallbackFracY, fallbackFracZ, cpuHit, exportPatch)));
                        }
                        CaptureRequest passBReq = CaptureRequest.multiSlices(
                                "xray_p2_" + x + "_" + y, "present_transition", plan.slices());
                        return coordinator.armCapture(passBReq).thenCombine(cpuFuture, PassBAndCpu::new)
                                .thenCompose(pair -> resolveAssignedSlotAsync(pair.cpuHit())
                                        .thenApply(assignedSlot -> finalizeReport(
                                                x, y, snapGpuY, expectedVp, snapA, pair.snapB(), vis3x3, assignedSlot, plan.textureDims(),
                                                fallbackVpMat, fallbackSecX, fallbackSecY, fallbackSecZ,
                                                fallbackFracX, fallbackFracY, fallbackFracZ, pair.cpuHit(), exportPatch)));
                    });
        }).exceptionally(ex -> errorJson("XRAY_FAILED", unwrapMessage(ex)));
    }

    private record PassBAndCpu(CaptureSnapshot snapB, CpuPixelRaycastReconciler.CpuRaycastHit cpuHit) {
    }

    private record TargetedPassBPlan(
            List<CaptureRequest.BufferSliceSpec> slices,
            TextureDimsSnapshot textureDims) {
    }

    private record TextureDimsSnapshot(
            PixelXRaySnapshot.TextureDims blockAtlas,
            Map<Integer, PixelXRaySnapshot.TextureDims> tierAColorPools) {
        static final TextureDimsSnapshot EMPTY = new TextureDimsSnapshot(null, Map.of());
    }

    private TextureDimsSnapshot captureTextureDimsSnapshot() {
        PixelXRaySnapshot.TextureDims atlasDims = null;
        Minecraft mc = safeMinecraft();
        if (mc != null && mc.getTextureManager() != null) {
            try {
                AbstractTexture atlas = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
                GpuTexture gpuTex = atlas != null ? atlas.getTexture() : null;
                if (gpuTex != null && gpuTex.getWidth(0) > 0 && gpuTex.getHeight(0) > 0 && gpuTex.getMipLevels() > 0) {
                    atlasDims = new PixelXRaySnapshot.TextureDims(
                            gpuTex.getWidth(0), gpuTex.getHeight(0), gpuTex.getMipLevels());
                }
            } catch (Throwable _) {
                // Keep null atlasDims if texture manager is mid-reload
            }
        }
        Map<Integer, PixelXRaySnapshot.TextureDims> pools = new LinkedHashMap<>();
        Map<Integer, int[]> rawPools = framePipeline.gpuSession().snapshotTierAColorPoolDimensions();
        for (Map.Entry<Integer, int[]> e : rawPools.entrySet()) {
            int[] d = e.getValue();
            if (d != null && d.length >= 3 && d[0] > 0 && d[1] > 0 && d[2] > 0) {
                pools.put(e.getKey(), new PixelXRaySnapshot.TextureDims(d[0], d[1], d[2]));
            }
        }
        return new TextureDimsSnapshot(atlasDims, Map.copyOf(pools));
    }

    private CompletableFuture<Integer> resolveAssignedSlotAsync(CpuPixelRaycastReconciler.CpuRaycastHit cpuHit) {
        if (cpuHit == null || cpuHit.kind() != CpuPixelRaycastReconciler.HitKind.BLOCK) {
            return CompletableFuture.completedFuture(-1);
        }
        return runOnRenderThreadAsync(() -> framePipeline.gpuSession().findResidentSectionSlot(
                cpuHit.sectionX(), cpuHit.sectionY(), cpuHit.sectionZ()));
    }

    private List<CaptureRequest.BufferSliceSpec> buildTargetedArenaSlices(long centerVis) {
        long payload40 = VisBuffer64.unpackPayload40(centerVis);
        int streamType = PrimId.streamType40(payload40);
        List<CaptureRequest.BufferSliceSpec> slices = new ArrayList<>(6);
        if (streamType == PrimId.STREAM_DYNAMIC_GENERAL_80B) {
            int dynIdx = PrimId.dynamicIndex40(payload40);
            slices.add(new CaptureRequest.BufferSliceSpec(
                    SLICE_DYNAMIC_QUAD, EngineGraphResource.DYNAMIC_GENERAL_QUADS,
                    (long) dynIdx * GeneralQuadLayout.BYTE_SIZE, GeneralQuadLayout.BYTE_SIZE));
            return slices;
        }
        if (streamType == PrimId.STREAM_STATIC_VOXEL_8B || streamType == PrimId.STREAM_STATIC_GENERAL_80B) {
            int ownerSlot = PrimId.ownerSlot40(payload40);
            int localIdx = PrimId.localIndex40(payload40);
            VmaRegionArena.ResidentSection sec = framePipeline.gpuSession().residentSectionAtSlot(ownerSlot);
            SectionMetaLayout.SectionMeta meta = framePipeline.gpuSession().sectionMetaAtSlot(ownerSlot);
            slices.add(new CaptureRequest.BufferSliceSpec(
                    SLICE_SECTION_META, EngineGraphResource.SECTION_METAS,
                    (long) ownerSlot * SectionMetaLayout.BYTE_SIZE, SectionMetaLayout.BYTE_SIZE));
            int lightGridSlot = meta != null ? meta.lightGridSlot() : -1;
            if (lightGridSlot >= 0) {
                slices.add(new CaptureRequest.BufferSliceSpec(
                        SLICE_LIGHT_GRID, EngineGraphResource.LIGHT_GRID_WORDS,
                        (long) lightGridSlot * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION,
                        SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION));
            }
            int biomePaletteSlot = meta != null
                    ? SectionMetaLayout.unpackBiomePaletteSlot(meta.uniformLightAndReserved())
                    : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
            if (biomePaletteSlot >= 0 && biomePaletteSlot < SectionMetaLayout.BIOME_PALETTE_SLOT_NONE) {
                slices.add(new CaptureRequest.BufferSliceSpec(
                        SLICE_BIOME_PALETTE, EngineGraphResource.BIOME_PALETTES,
                        (long) biomePaletteSlot * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION,
                        SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION));
            }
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
            CaptureSnapshot snapA, CaptureSnapshot snapB, long[] vis3x3, int assignedSlot,
            TextureDimsSnapshot textureDims,
            float[] fallbackVpMat, int fallbackSecX, int fallbackSecY, int fallbackSecZ,
            float fallbackFracX, float fallbackFracY, float fallbackFracZ,
            CpuPixelRaycastReconciler.CpuRaycastHit cpuHit,
            boolean exportPatch) {
        float[] vpMat = fallbackVpMat;
        int camSecX = fallbackSecX;
        int camSecY = fallbackSecY;
        int camSecZ = fallbackSecZ;
        float camFracX = fallbackFracX;
        float camFracY = fallbackFracY;
        float camFracZ = fallbackFracZ;
        int activeSectionSlots = 0;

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
            activeSectionSlots = fb.getInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12);
            camFracX = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST);
            camFracY = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 4);
            camFracZ = fb.getFloat(FrameUniformsLayout.OFFSET_CAM_FRAC_AND_MAX_DIST + 8);
        }

        PixelXRaySnapshot.Builder sb = new PixelXRaySnapshot.Builder(snapA.width(), snapA.height(), vpMat)
                .cameraSection(camSecX, camSecY, camSecZ)
                .cameraFrac(camFracX, camFracY, camFracZ)
                .visWindow3x3(vis3x3);
        if (textureDims != null) {
            if (textureDims.blockAtlas() != null) {
                sb.blockAtlasDims(textureDims.blockAtlas());
            }
            for (Map.Entry<Integer, PixelXRaySnapshot.TextureDims> e : textureDims.tierAColorPools().entrySet()) {
                sb.tierAColorPoolDims(e.getKey(), e.getValue());
            }
        }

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
            byte[] secOrderBytes = snapA.extraSlice(SLICE_SECTION_ORDER);
            Set<Integer> submittedSlots = secOrderBytes != null
                    ? decodeSlotSet(secOrderBytes, activeSectionSlots > 0 ? activeSectionSlots : PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS)
                    : (assignedSlot >= 0 ? Set.of(assignedSlot) : Set.of());
            Set<Integer> occludedSlots = decodeSlotSet(
                    snapA.phase1Buffers().get(EngineGraphResource.OCCLUDED_LIST), PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
            int expectedLayer = parseRenderLayer(cpuHit.renderLayer());
            boolean centerSky = VisBuffer64.isSkyVis(centerVis);
            float expectedRevZ = projectExpectedRevZ(
                    vpMat, camSecX, camSecY, camSecZ, camFracX, camFracY, camFracZ,
                    cpuHit.hitX(), cpuHit.hitY(), cpuHit.hitZ());
            traceReport = MissingGeometryTracer.trace(new MissingGeometryTracer.TraceInput(
                    x, screenY, x >> 5, gpuY >> 5,
                    cpuHit.sectionX(), cpuHit.sectionY(), cpuHit.sectionZ(),
                    assignedSlot, assignedSlot >= 0,
                    submittedSlots,
                    occludedSlots,
                    List.of(), List.of(),
                    expectedLayer,
                    gpuReport.cutoutMaskClassification(),
                    expectedRevZ,
                    centerSky,
                    centerSky ? 0.0f : VisBuffer64.unpackRevZ(centerVis),
                    centerSky ? PrimId.EMPTY_VIS_PAYLOAD_40 : VisBuffer64.unpackPayload40(centerVis)));
        }
        Path patchPath = exportPatch
                ? PixelXRayJsonFormatter.writeContextPatch(snapA, x, screenY, captureDirectoryManager)
                : null;
        return PixelXRayJsonFormatter.buildResponseJson(
                x, screenY, gpuY, snapA.width(), snapA.height(), gpuReport, cpuHit, traceReport, "", patchPath);
    }

    private void populateArenaSlices(PixelXRaySnapshot.Builder sb, long centerVis, CaptureSnapshot snapB) {
        long payload40 = VisBuffer64.unpackPayload40(centerVis);
        int streamType = PrimId.streamType40(payload40);
        if (streamType == PrimId.STREAM_DYNAMIC_GENERAL_80B) {
            byte[] dynBytes = snapB.extraSlice(SLICE_DYNAMIC_QUAD);
            if (dynBytes != null && dynBytes.length >= GeneralQuadLayout.BYTE_SIZE) {
                sb.dynamicQuad(PrimId.dynamicIndex40(payload40), decodeGeneralQuad(dynBytes));
            }
            return;
        }
        int ownerSlot = PrimId.ownerSlot40(payload40);
        int localIdx = PrimId.localIndex40(payload40);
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
                if ((gq.packedMeta() & GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT) != 0) {
                    attachCutoutMask(sb, gq.packedLight() & 0xFFFF);
                }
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
        attachCutoutMask(sb, (entry.animAndMacroId() >>> 16) & 0xFFFF);
        for (int i = 0; i < entry.variantCount(); i++) {
            int varIdx = entry.variantOffset() + i;
            MaterialVariantLayout.MaterialVariant v = assetContext.blockMaterials().variant(varIdx);
            if (v != null) {
                sb.materialVariant(varIdx, v);
            }
        }
    }

    private void attachCutoutMask(PixelXRaySnapshot.Builder sb, int maskId) {
        if (maskId <= 0) {
            return;
        }
        MacroMaskRegistry reg = framePipeline.gpuSession().registrySync().macroMaskRegistry();
        if (reg == null || maskId > reg.size()) {
            return;
        }
        try {
            sb.macroMask(maskId, reg.getEntry(maskId));
        } catch (IllegalArgumentException _) {
            // Concurrent resource-pack reload cleared mask table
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

    private static Set<Integer> decodeSlotSet(byte[] bytes, int maxEntries) {
        if (bytes == null || bytes.length < 4 || maxEntries <= 0) {
            return Set.of();
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = Math.min(bytes.length / 4, Math.min(maxEntries, PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS));
        Set<Integer> out = new HashSet<>();
        for (int i = 0; i < count; i++) {
            int slot = bb.getInt(i * 4);
            if (slot >= 0 && slot < PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS) {
                out.add(slot);
            }
        }
        return out;
    }

    private static float projectExpectedRevZ(
            float[] vpMat,
            int camSecX, int camSecY, int camSecZ,
            float camFracX, float camFracY, float camFracZ,
            double worldX, double worldY, double worldZ) {
        if (vpMat == null || vpMat.length < 16) {
            return 0.0f;
        }
        float rx = (float) (worldX - (camSecX * 16.0 + camFracX));
        float ry = (float) (worldY - (camSecY * 16.0 + camFracY));
        float rz = (float) (worldZ - (camSecZ * 16.0 + camFracZ));
        float clipZ = vpMat[2] * rx + vpMat[6] * ry + vpMat[10] * rz + vpMat[14];
        float clipW = vpMat[3] * rx + vpMat[7] * ry + vpMat[11] * rz + vpMat[15];
        if (!Float.isFinite(clipW) || clipW <= 1e-6f) {
            return 0.0f;
        }
        return Math.clamp(clipZ / clipW, 0.0f, 1.0f);
    }

    private static <T> CompletableFuture<T> runOnRenderThreadAsync(Supplier<T> task) {
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.isSameThread()) {
            return CompletableFuture.completedFuture(task.get());
        }
        return mc.submit(task);
    }

    private static String unwrapMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur != null && cur.getMessage() != null ? cur.getMessage() : String.valueOf(cur);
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
