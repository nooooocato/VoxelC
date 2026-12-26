package dev.voxelc.debug.fabric.xray;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.CaptureStage;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.xray.PixelXRayAnalyzer;
import dev.voxelc.debug.core.xray.PixelXRayReport;
import dev.voxelc.debug.core.xray.PixelXRaySnapshot;
import dev.voxelc.debug.fabric.support.DebugFabricServiceSupport;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Single-frame batch pixel X-ray helper for {@code POST /api/inspect/pixel} ({@code "pixels":
 * [[x,y], ...]}). Collapses N sequential 2-stage {@code N+3} GPU readbacks (8N frames) into one
 * shared Pass-A capture plus at most one deduplicated Pass-B Arena slice capture (<= 8 frames total
 * regardless of pixel count).
 */
final class PixelXRayBatchHelper {

    static final int MAX_BATCH_PIXELS = 512;

    record PixelCoord(int x, int y) {}

    /**
     * Minimal GPU-session lookup seam allowing pure-Java L0 testing without a live Minecraft/Vulkan
     * runtime.
     */
    interface ArenaMetaLookup {
        int maxResidentSections();

        VmaRegionArena.ResidentSection residentSectionAtSlot(int slot);

        SectionMetaLayout.SectionMeta sectionMetaAtSlot(int slot);

        MacroMaskRegistry macroMaskRegistry();

        static ArenaMetaLookup forPipeline(ClientFramePipeline framePipeline) {
            return new ArenaMetaLookup() {
                @Override
                public int maxResidentSections() {
                    return framePipeline.gpuSession().maxResidentSections();
                }

                @Override
                public VmaRegionArena.ResidentSection residentSectionAtSlot(int slot) {
                    return framePipeline.gpuSession().residentSectionAtSlot(slot);
                }

                @Override
                public SectionMetaLayout.SectionMeta sectionMetaAtSlot(int slot) {
                    return framePipeline.gpuSession().sectionMetaAtSlot(slot);
                }

                @Override
                public MacroMaskRegistry macroMaskRegistry() {
                    return framePipeline.gpuSession().registrySync().macroMaskRegistry();
                }
            };
        }
    }

    private PixelXRayBatchHelper() {}

    static List<PixelCoord> parseBatchCoords(JsonArray arr) {
        if (arr == null || arr.isEmpty()) {
            throw new IllegalArgumentException("Field 'pixels' must be a non-empty array");
        }
        if (arr.size() > MAX_BATCH_PIXELS) {
            throw new IllegalArgumentException(
                    "Field 'pixels' exceeds maximum batch size " + MAX_BATCH_PIXELS);
        }
        List<PixelCoord> coords = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            JsonElement el = arr.get(i);
            if (el != null && el.isJsonArray()) {
                JsonArray pair = el.getAsJsonArray();
                if (pair.size() < 2) {
                    throw new IllegalArgumentException("pixels[" + i + "] array must have [x, y]");
                }
                coords.add(new PixelCoord(pair.get(0).getAsInt(), pair.get(1).getAsInt()));
            } else if (el != null && el.isJsonObject()) {
                JsonObject obj = el.getAsJsonObject();
                if (!obj.has("x") || !obj.has("y")) {
                    throw new IllegalArgumentException(
                            "pixels[" + i + "] object must have 'x' and 'y'");
                }
                coords.add(new PixelCoord(obj.get("x").getAsInt(), obj.get("y").getAsInt()));
            } else {
                throw new IllegalArgumentException(
                        "pixels[" + i + "] must be [x, y] or {\"x\":...,\"y\":...}");
            }
        }
        return List.copyOf(coords);
    }

    static CompletableFuture<String> executeBatch(
            List<PixelCoord> coords,
            int liveW,
            int liveH,
            int[] expectedVp,
            float[] fallbackVpMat,
            int fallbackSecX,
            int fallbackSecY,
            int fallbackSecZ,
            float fallbackFracX,
            float fallbackFracY,
            float fallbackFracZ,
            ClientFramePipeline framePipeline,
            ResourcePackAssetContext assetContext,
            FrameCaptureCoordinator coordinator,
            Supplier<ClientPixelXRayService.TextureDimsSnapshot> textureDimsSupplier,
            Function<Supplier<BatchPassBPlan>, CompletableFuture<BatchPassBPlan>>
                    renderThreadRunner) {
        Function<CaptureRequest, CompletableFuture<CaptureSnapshot>> captureArmer =
                coordinator != null ? coordinator::armCapture : null;
        return executeBatchWithArmer(
                coords,
                liveW,
                liveH,
                expectedVp,
                fallbackVpMat,
                fallbackSecX,
                fallbackSecY,
                fallbackSecZ,
                fallbackFracX,
                fallbackFracY,
                fallbackFracZ,
                ArenaMetaLookup.forPipeline(framePipeline),
                assetContext,
                captureArmer,
                textureDimsSupplier,
                renderThreadRunner);
    }

    static CompletableFuture<String> executeBatchWithArmer(
            List<PixelCoord> coords,
            int liveW,
            int liveH,
            int[] expectedVp,
            float[] fallbackVpMat,
            int fallbackSecX,
            int fallbackSecY,
            int fallbackSecZ,
            float fallbackFracX,
            float fallbackFracY,
            float fallbackFracZ,
            ArenaMetaLookup arenaLookup,
            ResourcePackAssetContext assetContext,
            Function<CaptureRequest, CompletableFuture<CaptureSnapshot>> captureArmer,
            Supplier<ClientPixelXRayService.TextureDimsSnapshot> textureDimsSupplier,
            Function<Supplier<BatchPassBPlan>, CompletableFuture<BatchPassBPlan>>
                    renderThreadRunner) {
        for (PixelCoord c : coords) {
            if (c.x() < 0 || c.x() >= liveW || c.y() < 0 || c.y() >= liveH) {
                return CompletableFuture.completedFuture(
                        DebugFabricServiceSupport.errorJson(
                                "COORDINATE_OUT_OF_BOUNDS",
                                "Pixel ("
                                        + c.x()
                                        + ", "
                                        + c.y()
                                        + ") out of bounds for viewport "
                                        + liveW
                                        + "x"
                                        + liveH));
            }
        }
        if (captureArmer == null) {
            return CompletableFuture.completedFuture(
                    DebugFabricServiceSupport.errorJson(
                            "CAPTURE_COORDINATOR_UNAVAILABLE",
                            "GPU capture coordinator unavailable for batch pixel X-ray"));
        }

        int activeMaxSlots =
                Math.clamp(
                        arenaLookup.maxResidentSections(),
                        PrimId.MAX_RESIDENT_SECTIONS,
                        PrimId.MAX_CLIPMAP_RESIDENT_SECTIONS);
        CaptureRequest passAReq =
                CaptureRequest.stageStripWithSlices(
                        "xray_batch_p1_" + coords.size(),
                        false,
                        List.of(
                                new CaptureRequest.BufferSliceSpec(
                                        ClientPixelXRayService.SLICE_U_FRAME,
                                        EngineGraphResource.U_FRAME,
                                        0L,
                                        FrameUniformsLayout.BYTE_SIZE),
                                new CaptureRequest.BufferSliceSpec(
                                        ClientPixelXRayService.SLICE_SECTION_ORDER,
                                        EngineGraphResource.SECTION_ORDER,
                                        0L,
                                        activeMaxSlots * 4L)));

        return captureArmer
                .apply(passAReq)
                .thenComposeAsync(snapA -> {
                    List<long[]> visWindows = new ArrayList<>(coords.size());
                    boolean anyNonSky = false;
                    for (PixelCoord c : coords) {
                        int snapGpuY = snapA.height() - 1 - c.y();
                        if (c.x() < 0
                                || c.x() >= snapA.width()
                                || snapGpuY < 0
                                || snapGpuY >= snapA.height()) {
                            return CompletableFuture.completedFuture(
                                    DebugFabricServiceSupport.errorJson(
                                            "VIEWPORT_RESIZED_DURING_CAPTURE",
                                            "Pixel ("
                                                    + c.x()
                                                    + ", "
                                                    + c.y()
                                                    + ") out of bounds for captured viewport "
                                                    + snapA.width()
                                                    + "x"
                                                    + snapA.height()));
                        }
                        long[] vis3x3 =
                                ClientPixelXRayService.extractVisWindow3x3(
                                        snapA.visBufferBytes(),
                                        snapA.width(),
                                        snapA.height(),
                                        c.x(),
                                        snapGpuY);
                        visWindows.add(vis3x3);
                        if (!VisBuffer64.isSkyVis(vis3x3[4])) {
                            anyNonSky = true;
                        }
                    }
                    if (!anyNonSky) {
                        return CompletableFuture.completedFuture(
                                buildBatchJson(
                                        coords,
                                        visWindows,
                                        expectedVp,
                                        snapA,
                                        null,
                                        ClientPixelXRayService.TextureDimsSnapshot.EMPTY,
                                        fallbackVpMat,
                                        fallbackSecX,
                                        fallbackSecY,
                                        fallbackSecZ,
                                        fallbackFracX,
                                        fallbackFracY,
                                        fallbackFracZ,
                                        arenaLookup,
                                        assetContext));
                    }
                    return renderThreadRunner
                            .apply(() -> {
                                Map<String, CaptureRequest.BufferSliceSpec> dedup =
                                        new LinkedHashMap<>();
                                for (long[] vis3x3 : visWindows) {
                                    long centerVis = vis3x3[4];
                                    if (!VisBuffer64.isSkyVis(centerVis)) {
                                        collectKeyedArenaSlices(dedup, centerVis, arenaLookup);
                                    }
                                }
                                return new BatchPassBPlan(
                                        List.copyOf(dedup.values()), textureDimsSupplier.get());
                            })
                            .thenCompose(plan -> {
                                if (plan.slices().isEmpty()) {
                                    return CompletableFuture.completedFuture(
                                            buildBatchJson(
                                                    coords,
                                                    visWindows,
                                                    expectedVp,
                                                    snapA,
                                                    null,
                                                    plan.textureDims(),
                                                    fallbackVpMat,
                                                    fallbackSecX,
                                                    fallbackSecY,
                                                    fallbackSecZ,
                                                    fallbackFracX,
                                                    fallbackFracY,
                                                    fallbackFracZ,
                                                    arenaLookup,
                                                    assetContext));
                                }
                                CaptureRequest passBReq =
                                        CaptureRequest.multiSlices(
                                                "xray_batch_p2_" + plan.slices().size(),
                                                "present_transition",
                                                plan.slices());
                                return captureArmer
                                        .apply(passBReq)
                                        .thenApply(snapB ->
                                                buildBatchJson(
                                                        coords,
                                                        visWindows,
                                                        expectedVp,
                                                        snapA,
                                                        snapB,
                                                        plan.textureDims(),
                                                        fallbackVpMat,
                                                        fallbackSecX,
                                                        fallbackSecY,
                                                        fallbackSecZ,
                                                        fallbackFracX,
                                                        fallbackFracY,
                                                        fallbackFracZ,
                                                        arenaLookup,
                                                        assetContext));
                            });
                });
    }

    record BatchPassBPlan(
            List<CaptureRequest.BufferSliceSpec> slices,
            ClientPixelXRayService.TextureDimsSnapshot textureDims) {}

    static void collectKeyedArenaSlices(
            Map<String, CaptureRequest.BufferSliceSpec> out,
            long centerVis,
            ClientFramePipeline framePipeline) {
        collectKeyedArenaSlices(out, centerVis, ArenaMetaLookup.forPipeline(framePipeline));
    }

    static void collectKeyedArenaSlices(
            Map<String, CaptureRequest.BufferSliceSpec> out,
            long centerVis,
            ArenaMetaLookup arenaLookup) {
        long payload40 = VisBuffer64.unpackPayload40(centerVis);
        int streamType = PrimId.streamType40(payload40);
        if (streamType == PrimId.STREAM_DYNAMIC_GENERAL_80B) {
            int dynIdx = PrimId.dynamicIndex40(payload40);
            String key = dynQuadKey(dynIdx);
            out.putIfAbsent(
                    key,
                    new CaptureRequest.BufferSliceSpec(
                            key,
                            EngineGraphResource.DYNAMIC_GENERAL_QUADS,
                            (long) dynIdx * GeneralQuadLayout.BYTE_SIZE,
                            GeneralQuadLayout.BYTE_SIZE));
            return;
        }
        if (streamType == PrimId.STREAM_STATIC_VOXEL_8B
                || streamType == PrimId.STREAM_STATIC_GENERAL_80B) {
            int ownerSlot = PrimId.ownerSlot40(payload40);
            int localIdx = PrimId.localIndex40(payload40);
            VmaRegionArena.ResidentSection sec = arenaLookup.residentSectionAtSlot(ownerSlot);
            SectionMetaLayout.SectionMeta meta = arenaLookup.sectionMetaAtSlot(ownerSlot);
            String mKey = metaKey(ownerSlot);
            out.putIfAbsent(
                    mKey,
                    new CaptureRequest.BufferSliceSpec(
                            mKey,
                            EngineGraphResource.SECTION_METAS,
                            (long) ownerSlot * SectionMetaLayout.BYTE_SIZE,
                            SectionMetaLayout.BYTE_SIZE));
            int lightGridSlot = meta != null ? meta.lightGridSlot() : -1;
            if (lightGridSlot >= 0) {
                String lgKey = lightGridKey(lightGridSlot);
                out.putIfAbsent(
                        lgKey,
                        new CaptureRequest.BufferSliceSpec(
                                lgKey,
                                EngineGraphResource.LIGHT_GRID_WORDS,
                                (long) lightGridSlot
                                        * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION,
                                SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION));
            }
            int biomePaletteSlot =
                    meta != null
                            ? SectionMetaLayout.unpackBiomePaletteSlot(
                                    meta.uniformLightAndReserved())
                            : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
            if (biomePaletteSlot >= 0
                    && biomePaletteSlot < SectionMetaLayout.BIOME_PALETTE_SLOT_NONE) {
                String bpKey = biomePaletteKey(biomePaletteSlot);
                out.putIfAbsent(
                        bpKey,
                        new CaptureRequest.BufferSliceSpec(
                                bpKey,
                                EngineGraphResource.BIOME_PALETTES,
                                (long) biomePaletteSlot
                                        * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION,
                                SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION));
            }
            if (sec != null) {
                if (streamType == PrimId.STREAM_STATIC_VOXEL_8B
                        && localIdx < sec.voxelQuadCount()) {
                    long globalIdx = sec.voxelQuadOffset() + (long) localIdx;
                    String vqKey = voxelQuadKey(ownerSlot, localIdx);
                    out.putIfAbsent(
                            vqKey,
                            new CaptureRequest.BufferSliceSpec(
                                    vqKey,
                                    EngineGraphResource.QUADS,
                                    globalIdx * QuadData.BYTE_SIZE,
                                    QuadData.BYTE_SIZE));
                } else if (streamType == PrimId.STREAM_STATIC_GENERAL_80B
                        && localIdx < sec.generalQuadCount()) {
                    long globalIdx = sec.generalQuadOffset() + (long) localIdx;
                    String gqKey = generalQuadKey(ownerSlot, localIdx);
                    out.putIfAbsent(
                            gqKey,
                            new CaptureRequest.BufferSliceSpec(
                                    gqKey,
                                    EngineGraphResource.STATIC_GENERAL_QUADS,
                                    globalIdx * GeneralQuadLayout.BYTE_SIZE,
                                    GeneralQuadLayout.BYTE_SIZE));
                }
            }
        }
    }

    static void populateKeyedArenaSlices(
            PixelXRaySnapshot.Builder sb,
            long centerVis,
            CaptureSnapshot snapB,
            ClientFramePipeline framePipeline,
            ResourcePackAssetContext assetContext) {
        populateKeyedArenaSlices(
                sb, centerVis, snapB, ArenaMetaLookup.forPipeline(framePipeline), assetContext);
    }

    static void populateKeyedArenaSlices(
            PixelXRaySnapshot.Builder sb,
            long centerVis,
            CaptureSnapshot snapB,
            ArenaMetaLookup arenaLookup,
            ResourcePackAssetContext assetContext) {
        long payload40 = VisBuffer64.unpackPayload40(centerVis);
        int streamType = PrimId.streamType40(payload40);
        if (streamType == PrimId.STREAM_DYNAMIC_GENERAL_80B) {
            int dynIdx = PrimId.dynamicIndex40(payload40);
            byte[] dynBytes = snapB.extraSlice(dynQuadKey(dynIdx));
            if (dynBytes != null && dynBytes.length >= GeneralQuadLayout.BYTE_SIZE) {
                sb.dynamicQuad(dynIdx, ClientPixelXRayService.decodeGeneralQuad(dynBytes));
            }
            return;
        }
        int ownerSlot = PrimId.ownerSlot40(payload40);
        int localIdx = PrimId.localIndex40(payload40);
        byte[] metaBytes = snapB.extraSlice(metaKey(ownerSlot));
        if (metaBytes != null && metaBytes.length >= SectionMetaLayout.BYTE_SIZE) {
            ByteBuffer mb = ByteBuffer.wrap(metaBytes).order(ByteOrder.LITTLE_ENDIAN);
            SectionMetaLayout.SectionMeta sm = SectionMetaLayout.readFrom(mb, 0);
            sb.sectionMeta(
                    ownerSlot,
                    new PixelXRaySnapshot.SectionMetaInfo(
                            sm.sectionX(),
                            sm.sectionY(),
                            sm.sectionZ(),
                            sm.voxelQuadOffset(),
                            sm.voxelQuadCount(),
                            sm.generalQuadOffset(),
                            sm.generalQuadCount(),
                            sm.lodAndFlags(),
                            sm.lightGridSlot(),
                            sm.uniformLightAndReserved()));
            if (sm.lightGridSlot() >= 0) {
                byte[] lightBytes = snapB.extraSlice(lightGridKey(sm.lightGridSlot()));
                if (lightBytes != null
                        && lightBytes.length >= SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION) {
                    sb.lightGrid(sm.lightGridSlot(), lightBytes);
                }
            }
            int bpSlot = SectionMetaLayout.unpackBiomePaletteSlot(sm.uniformLightAndReserved());
            if (bpSlot >= 0 && bpSlot < SectionMetaLayout.BIOME_PALETTE_SLOT_NONE) {
                byte[] biomeBytes = snapB.extraSlice(biomePaletteKey(bpSlot));
                if (biomeBytes != null
                        && biomeBytes.length >= SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION) {
                    ByteBuffer bb = ByteBuffer.wrap(biomeBytes).order(ByteOrder.LITTLE_ENDIAN);
                    int[] palette = new int[256];
                    for (int i = 0; i < 256; i++) {
                        palette[i] = bb.getInt(i * 4);
                    }
                    sb.biomePalette(ownerSlot, palette);
                }
            }
        }
        if (streamType == PrimId.STREAM_STATIC_VOXEL_8B) {
            byte[] qBytes = snapB.extraSlice(voxelQuadKey(ownerSlot, localIdx));
            if (qBytes != null && qBytes.length >= QuadData.BYTE_SIZE) {
                QuadData q =
                        QuadData.readFrom(
                                ByteBuffer.wrap(qBytes).order(ByteOrder.LITTLE_ENDIAN), 0);
                sb.voxelQuad(ownerSlot, localIdx, q);
                attachMaterial(sb, q.materialId(), arenaLookup, assetContext);
            }
        } else if (streamType == PrimId.STREAM_STATIC_GENERAL_80B) {
            byte[] gqBytes = snapB.extraSlice(generalQuadKey(ownerSlot, localIdx));
            if (gqBytes != null && gqBytes.length >= GeneralQuadLayout.BYTE_SIZE) {
                PixelXRaySnapshot.GeneralQuadInfo gq =
                        ClientPixelXRayService.decodeGeneralQuad(gqBytes);
                sb.staticGeneralQuad(ownerSlot, localIdx, gq);
                int matId =
                        (gq.packedMeta() >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT)
                                & GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_MASK;
                attachMaterial(sb, matId, arenaLookup, assetContext);
                if ((gq.packedMeta() & GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT) != 0) {
                    attachCutoutMask(sb, gq.packedLight() & 0xFFFF, arenaLookup);
                }
            }
        }
    }

    private static String buildBatchJson(
            List<PixelCoord> coords,
            List<long[]> visWindows,
            int[] expectedVp,
            CaptureSnapshot snapA,
            CaptureSnapshot snapB,
            ClientPixelXRayService.TextureDimsSnapshot textureDims,
            float[] fallbackVpMat,
            int fallbackSecX,
            int fallbackSecY,
            int fallbackSecZ,
            float fallbackFracX,
            float fallbackFracY,
            float fallbackFracZ,
            ArenaMetaLookup arenaLookup,
            ResourcePackAssetContext assetContext) {
        FrameCameraSlice cam =
                extractFrameCameraSlice(
                        snapA,
                        fallbackVpMat,
                        fallbackSecX,
                        fallbackSecY,
                        fallbackSecZ,
                        fallbackFracX,
                        fallbackFracY,
                        fallbackFracZ);

        JsonObject root = new JsonObject();
        root.addProperty("ok", true);
        root.addProperty("batch", true);
        root.addProperty("captureFrameIndex", snapA.captureFrameIndex());
        root.addProperty("viewportWidth", snapA.width());
        root.addProperty("viewportHeight", snapA.height());
        root.addProperty("count", coords.size());
        JsonArray results = new JsonArray(coords.size());

        for (int i = 0; i < coords.size(); i++) {
            PixelCoord c = coords.get(i);
            int gpuY = snapA.height() - 1 - c.y();
            long[] vis3x3 = visWindows.get(i);
            PixelXRaySnapshot snapshot =
                    buildPixelXRaySnapshot(
                            snapA,
                            snapB,
                            cam,
                            c.x(),
                            gpuY,
                            vis3x3,
                            textureDims,
                            arenaLookup,
                            assetContext);
            PixelXRayReport gpuReport =
                    PixelXRayAnalyzer.analyze(snapshot, c.x(), gpuY, expectedVp[0], expectedVp[1]);
            results.add(
                    PixelXRayJsonFormatter.buildResponseObject(
                            c.x(),
                            c.y(),
                            gpuY,
                            snapA.width(),
                            snapA.height(),
                            gpuReport,
                            null,
                            null,
                            "",
                            null,
                            null));
        }
        root.add("results", results);
        return root.toString();
    }

    private static void attachMaterial(
            PixelXRaySnapshot.Builder sb,
            int matId,
            ArenaMetaLookup arenaLookup,
            ResourcePackAssetContext assetContext) {
        if (assetContext == null || matId < 0) {
            return;
        }
        MaterialEntryLayout.MaterialEntry entry = assetContext.blockMaterials().entry(matId);
        if (entry == null) {
            return;
        }
        sb.material(matId, entry);
        attachCutoutMask(sb, (entry.animAndMacroId() >>> 16) & 0xFFFF, arenaLookup);
        for (int i = 0; i < entry.variantCount(); i++) {
            int varIdx = entry.variantOffset() + i;
            MaterialVariantLayout.MaterialVariant v = assetContext.blockMaterials().variant(varIdx);
            if (v != null) {
                sb.materialVariant(varIdx, v);
            }
        }
    }

    private static void attachCutoutMask(
            PixelXRaySnapshot.Builder sb, int maskId, ArenaMetaLookup arenaLookup) {
        if (maskId <= 0 || arenaLookup == null) {
            return;
        }
        MacroMaskRegistry reg = arenaLookup.macroMaskRegistry();
        if (reg == null || maskId > reg.size()) {
            return;
        }
        try {
            sb.macroMask(maskId, reg.getEntry(maskId));
        } catch (IllegalArgumentException _) {
            // Concurrent resource-pack reload cleared mask table
        }
    }

    /** Camera and active-slot parameters extracted from {@code uFrame} slice or fallbacks. */
    record FrameCameraSlice(
            float[] vpMat,
            int camSecX,
            int camSecY,
            int camSecZ,
            float camFracX,
            float camFracY,
            float camFracZ,
            int activeSectionSlots) {}

    static FrameCameraSlice extractFrameCameraSlice(
            CaptureSnapshot snapA,
            float[] fallbackVpMat,
            int fallbackSecX,
            int fallbackSecY,
            int fallbackSecZ,
            float fallbackFracX,
            float fallbackFracY,
            float fallbackFracZ) {
        float[] vpMat = fallbackVpMat;
        int camSecX = fallbackSecX;
        int camSecY = fallbackSecY;
        int camSecZ = fallbackSecZ;
        float camFracX = fallbackFracX;
        float camFracY = fallbackFracY;
        float camFracZ = fallbackFracZ;
        int activeSectionSlots = 0;

        byte[] uFrameBytes = snapA.extraSlice(ClientPixelXRayService.SLICE_U_FRAME);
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
        return new FrameCameraSlice(
                vpMat, camSecX, camSecY, camSecZ, camFracX, camFracY, camFracZ, activeSectionSlots);
    }

    static PixelXRaySnapshot buildPixelXRaySnapshot(
            CaptureSnapshot snapA,
            CaptureSnapshot snapB,
            FrameCameraSlice cam,
            int x,
            int gpuY,
            long[] vis3x3,
            ClientPixelXRayService.TextureDimsSnapshot textureDims,
            ArenaMetaLookup arenaLookup,
            ResourcePackAssetContext assetContext) {
        PixelXRaySnapshot.Builder sb =
                new PixelXRaySnapshot.Builder(snapA.width(), snapA.height(), cam.vpMat())
                        .cameraSection(cam.camSecX(), cam.camSecY(), cam.camSecZ())
                        .cameraFrac(cam.camFracX(), cam.camFracY(), cam.camFracZ())
                        .visWindow3x3(vis3x3);
        if (textureDims != null) {
            if (textureDims.blockAtlas() != null) {
                sb.blockAtlasDims(textureDims.blockAtlas());
            }
            for (Map.Entry<Integer, PixelXRaySnapshot.TextureDims> e :
                    textureDims.tierAColorPools().entrySet()) {
                sb.tierAColorPoolDims(e.getKey(), e.getValue());
            }
        }
        for (Map.Entry<CaptureStage, byte[]> e : snapA.stageColors().entrySet()) {
            float[] rgba =
                    ClientPixelXRayService.sampleStagePixel(
                            e.getValue(), snapA.width(), x, gpuY, snapA.colorPrecision());
            if (rgba != null) {
                sb.stageColor(e.getKey().fileStem(), rgba);
            }
        }
        long centerVis = vis3x3[4];
        if (snapB != null && !VisBuffer64.isSkyVis(centerVis)) {
            populateKeyedArenaSlices(sb, centerVis, snapB, arenaLookup, assetContext);
        }
        return sb.build();
    }

    private static String metaKey(int slot) {
        return "meta_" + slot;
    }

    private static String lightGridKey(int lgSlot) {
        return "lg_" + lgSlot;
    }

    private static String biomePaletteKey(int bpSlot) {
        return "bp_" + bpSlot;
    }

    private static String voxelQuadKey(int slot, int localIdx) {
        return "vq_" + slot + "_" + localIdx;
    }

    private static String generalQuadKey(int slot, int localIdx) {
        return "gq_" + slot + "_" + localIdx;
    }

    private static String dynQuadKey(int dynIdx) {
        return "dq_" + dynIdx;
    }
}
