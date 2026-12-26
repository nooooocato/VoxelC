package dev.voxelc.debug.fabric.repro;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.runOnRenderThreadAsync;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.unwrapMessage;

import com.google.gson.JsonObject;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.FrameContext;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.debug.core.capture.CaptureRequest;
import dev.voxelc.debug.core.capture.CaptureSnapshot;
import dev.voxelc.debug.core.capture.FrameCaptureCoordinator;
import dev.voxelc.debug.core.repro.ReproBundle;
import dev.voxelc.debug.core.repro.ReproBundleCodec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Live {@code .voxelc-repro} bundle exporter handling {@code /api/capture/repro}. Uses two
 * cold-path {@link CaptureRequest#multiSlices} N+3 readbacks to capture exact GPU uniforms and top
 * active resident sections, compacts &amp; scrubs via {@link ReproBundleCodec} + {@link
 * SafeLocalTextureExporter}, and writes a self-contained ZIP archive under {@code
 * build/repro-bundles/}.
 */
public final class ClientReproExportService {

    private static final int DEFAULT_MAX_SECTIONS = 16;
    private static final int HARD_MAX_SECTIONS = 64;
    private static final int MAX_QUADS_PER_SECTION_SLICE = 4_096;
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final Path gameDir;
    private final ClientFramePipeline framePipeline;
    private final Supplier<FrameCaptureCoordinator> coordinatorSupplier;
    private final ResourcePackAssetContext assetContext;

    public ClientReproExportService(
            Path gameDir,
            ClientFramePipeline framePipeline,
            Supplier<FrameCaptureCoordinator> coordinatorSupplier,
            ResourcePackAssetContext assetContext) {
        this.gameDir = gameDir;
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
        this.coordinatorSupplier =
                Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
        this.assetContext = assetContext;
    }

    /** Handles {@code POST /api/capture/repro} asynchronously via N+3 cold-path GPU readback. */
    public CompletableFuture<String> handleExportRepro(JsonObject req) {
        String label =
                sanitizeLabel(
                        req.has("label") && !req.get("label").isJsonNull()
                                ? req.get("label").getAsString()
                                : "live_repro");
        ReproBundle.TextureMode texMode = parseTextureMode(req);
        ReproBundle.HiZInitMode hiZMode = parseHiZMode(req);
        int maxSections =
                req.has("maxSections") && !req.get("maxSections").isJsonNull()
                        ? Math.max(
                                1, Math.min(HARD_MAX_SECTIONS, req.get("maxSections").getAsInt()))
                        : DEFAULT_MAX_SECTIONS;
        Path outPath;
        try {
            String rawOutPath =
                    (req.has("outputPath") && !req.get("outputPath").isJsonNull())
                            ? req.get("outputPath").getAsString()
                            : null;
            outPath = resolveSafeOutputPath(resolveReproBundlesDir(gameDir), rawOutPath, label);
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(
                    errorJson("INVALID_OUTPUT_PATH", ex.getMessage()));
        }

        FrameContext ctx = framePipeline.frameContext();
        RenderpearlCameraExtractor.CapturedCameraFrame cam = ctx.cameraFrame();
        if (cam == null) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "CAMERA_FRAME_UNAVAILABLE",
                            "No rendered world camera frame available for repro export"));
        }
        FrameCaptureCoordinator coordinator = coordinatorSupplier.get();
        if (coordinator == null) {
            return CompletableFuture.completedFuture(
                    errorJson("CAPTURE_UNAVAILABLE", "FrameCaptureCoordinator is not initialized"));
        }

        // Pass 1: read exact U_FRAME, U_SHADING, U_SKY_CLOUD, and SECTION_ORDER prefix
        List<CaptureRequest.BufferSliceSpec> pass1Slices =
                List.of(
                        new CaptureRequest.BufferSliceSpec(
                                "uFrame",
                                EngineGraphResource.U_FRAME,
                                0L,
                                FrameUniformsLayout.BYTE_SIZE),
                        new CaptureRequest.BufferSliceSpec(
                                "uShading",
                                EngineGraphResource.U_SHADING,
                                0L,
                                ShadingUniformsLayout.BYTE_SIZE),
                        new CaptureRequest.BufferSliceSpec(
                                "uSky",
                                EngineGraphResource.U_SKY_CLOUD,
                                0L,
                                SkyAndCloudUniformsLayout.BYTE_SIZE),
                        new CaptureRequest.BufferSliceSpec(
                                "sectionOrder",
                                EngineGraphResource.SECTION_ORDER,
                                0L,
                                maxSections * 4));

        return coordinator
                .armCapture(
                        CaptureRequest.multiSlices(
                                "repro_p1_" + label, "present_transition", pass1Slices))
                .thenCompose(snap1 -> {
                    byte[] uFrame = snap1.extraSlice("uFrame");
                    int activeSlots = 0;
                    if (uFrame != null && uFrame.length >= FrameUniformsLayout.BYTE_SIZE) {
                        activeSlots =
                                ByteBuffer.wrap(uFrame)
                                        .order(ByteOrder.LITTLE_ENDIAN)
                                        .getInt(
                                                FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS
                                                        + 12);
                    }
                    int slotLimit = Math.min(maxSections, Math.max(0, activeSlots));
                    byte[] sectionOrderBytes = snap1.extraSlice("sectionOrder");
                    return runOnRenderThreadAsync(
                                    () -> {
                                        List<Integer> selectedSlots =
                                                selectResidentSlots(sectionOrderBytes, slotLimit);
                                        List<CaptureRequest.BufferSliceSpec> pass2Slices =
                                                buildSectionSlices(selectedSlots);
                                        return new Pass2Plan(selectedSlots, pass2Slices);
                                    })
                            .thenCompose(plan -> {
                                if (plan.slices().isEmpty()) {
                                    return CompletableFuture.completedFuture(
                                            finalizeArchive(
                                                    label, texMode, hiZMode, outPath, snap1, null,
                                                    List.of()));
                                }
                                return coordinator
                                        .armCapture(
                                                CaptureRequest.multiSlices(
                                                        "repro_p2_" + label,
                                                        "present_transition",
                                                        plan.slices()))
                                        .thenApply(snap2 ->
                                                finalizeArchive(
                                                        label,
                                                        texMode,
                                                        hiZMode,
                                                        outPath,
                                                        snap1,
                                                        snap2,
                                                        plan.selectedSlots()));
                            });
                })
                .exceptionally(ex -> errorJson("REPRO_EXPORT_FAILED", unwrapMessage(ex)));
    }

    private record Pass2Plan(
            List<Integer> selectedSlots, List<CaptureRequest.BufferSliceSpec> slices) {}

    private List<Integer> selectResidentSlots(byte[] sectionOrderBytes, int limit) {
        Set<Integer> unique = new LinkedHashSet<>();
        if (sectionOrderBytes != null && limit > 0) {
            ByteBuffer bb = ByteBuffer.wrap(sectionOrderBytes).order(ByteOrder.LITTLE_ENDIAN);
            int entries = Math.min(limit, sectionOrderBytes.length / 4);
            for (int i = 0; i < entries; i++) {
                int slot = bb.getInt(i * 4);
                if (slot >= 0 && framePipeline.gpuSession().residentSectionAtSlot(slot) != null) {
                    unique.add(slot);
                }
            }
        }
        return new ArrayList<>(unique);
    }

    private List<CaptureRequest.BufferSliceSpec> buildSectionSlices(List<Integer> slots) {
        List<CaptureRequest.BufferSliceSpec> slices = new ArrayList<>();
        for (int slot : slots) {
            VmaRegionArena.ResidentSection sec =
                    framePipeline.gpuSession().residentSectionAtSlot(slot);
            if (sec == null) {
                continue;
            }
            SectionMetaLayout.SectionMeta meta = framePipeline.gpuSession().sectionMetaAtSlot(slot);
            slices.add(
                    new CaptureRequest.BufferSliceSpec(
                            "meta_" + slot,
                            EngineGraphResource.SECTION_METAS,
                            (long) slot * SectionMetaLayout.BYTE_SIZE,
                            SectionMetaLayout.BYTE_SIZE));
            int lgSlot = meta != null ? meta.lightGridSlot() : -1;
            if (lgSlot >= 0) {
                slices.add(
                        new CaptureRequest.BufferSliceSpec(
                                "lg_" + slot,
                                EngineGraphResource.LIGHT_GRID_WORDS,
                                (long) lgSlot * SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION,
                                SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION));
            }
            int bpSlot =
                    meta != null
                            ? SectionMetaLayout.unpackBiomePaletteSlot(
                                    meta.uniformLightAndReserved())
                            : SectionMetaLayout.BIOME_PALETTE_SLOT_NONE;
            if (bpSlot >= 0 && bpSlot < SectionMetaLayout.BIOME_PALETTE_SLOT_NONE) {
                slices.add(
                        new CaptureRequest.BufferSliceSpec(
                                "bp_" + slot,
                                EngineGraphResource.BIOME_PALETTES,
                                (long) bpSlot * SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION,
                                SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION));
            }
            int vqCount = Math.min(sec.voxelQuadCount(), MAX_QUADS_PER_SECTION_SLICE);
            if (vqCount > 0) {
                slices.add(
                        new CaptureRequest.BufferSliceSpec(
                                "vq_" + slot,
                                EngineGraphResource.QUADS,
                                (long) sec.voxelQuadOffset() * QuadData.BYTE_SIZE,
                                vqCount * QuadData.BYTE_SIZE));
            }
            int gqCount = Math.min(sec.generalQuadCount(), MAX_QUADS_PER_SECTION_SLICE);
            if (gqCount > 0) {
                slices.add(
                        new CaptureRequest.BufferSliceSpec(
                                "gq_" + slot,
                                EngineGraphResource.STATIC_GENERAL_QUADS,
                                (long) sec.generalQuadOffset() * GeneralQuadLayout.BYTE_SIZE,
                                gqCount * GeneralQuadLayout.BYTE_SIZE));
            }
        }
        return slices;
    }

    private String finalizeArchive(
            String label,
            ReproBundle.TextureMode texMode,
            ReproBundle.HiZInitMode hiZMode,
            Path outPath,
            CaptureSnapshot snap1,
            CaptureSnapshot snap2,
            List<Integer> slots) {
        try {
            List<ReproBundleCodec.RawSectionInput> rawSections = new ArrayList<>();
            Map<Integer, MaterialEntryLayout.MaterialEntry> mats = new LinkedHashMap<>();
            Map<Integer, MaterialVariantLayout.MaterialVariant> vars = new LinkedHashMap<>();
            Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> masks = new LinkedHashMap<>();

            if (snap2 != null) {
                for (int slot : slots) {
                    byte[] metaBytes = snap2.extraSlice("meta_" + slot);
                    if (metaBytes == null || metaBytes.length < SectionMetaLayout.BYTE_SIZE) {
                        continue;
                    }
                    SectionMetaLayout.SectionMeta sm =
                            SectionMetaLayout.readFrom(
                                    ByteBuffer.wrap(metaBytes).order(ByteOrder.LITTLE_ENDIAN), 0);
                    List<QuadData> vqs =
                            decodeVoxelQuads(snap2.extraSlice("vq_" + slot), mats, vars, masks);
                    List<GeneralQuadLayout.GeneralQuad> gqs =
                            decodeGeneralQuads(snap2.extraSlice("gq_" + slot), mats, vars, masks);
                    byte[] lg = snap2.extraSlice("lg_" + slot);
                    int[] bp = decodeBiomePalette(snap2.extraSlice("bp_" + slot));
                    rawSections.add(
                            new ReproBundleCodec.RawSectionInput(
                                    slot,
                                    sm.sectionX(),
                                    sm.sectionY(),
                                    sm.sectionZ(),
                                    sm.lodAndFlags(),
                                    sm.stream1BoundsLow(),
                                    sm.stream1BoundsHigh(),
                                    vqs,
                                    gqs,
                                    lg,
                                    bp));
                }
            }

            SafeLocalTextureExporter.ExportedAtlas atlas =
                    SafeLocalTextureExporter.exportLiveClientAtlas(texMode, label);
            ReproBundle.ReproBundleData compacted =
                    ReproBundleCodec.compactAndBuild(
                            new ReproBundleCodec.RawCaptureInput(
                                    label,
                                    texMode,
                                    hiZMode,
                                    snap1.width(),
                                    snap1.height(),
                                    snap1.extraSlice("uFrame"),
                                    snap1.extraSlice("uShading"),
                                    snap1.extraSlice("uSky"),
                                    rawSections,
                                    mats,
                                    vars,
                                    masks,
                                    List.of(),
                                    atlas.rgbaBytes(),
                                    atlas.width(),
                                    atlas.height()));
            ReproBundleCodec.writeArchive(compacted, outPath);

            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("archivePath", outPath.toAbsolutePath().normalize().toString());
            out.addProperty("bytes", Files.size(outPath));
            out.addProperty("textureMode", compacted.manifest().textureMode().name());
            out.addProperty("textureSource", atlas.source());
            out.addProperty("hiZInitMode", compacted.manifest().hiZInitMode().name());
            out.addProperty("viewportWidth", compacted.manifest().viewportWidth());
            out.addProperty("viewportHeight", compacted.manifest().viewportHeight());
            out.addProperty("sectionCount", compacted.manifest().sectionCount());
            out.addProperty("materialCount", compacted.manifest().materialCount());
            out.addProperty("variantCount", compacted.manifest().variantCount());
            out.addProperty("cutoutMaskCount", compacted.manifest().cutoutMaskCount());
            return out.toString();
        } catch (IOException | RuntimeException ex) {
            return errorJson("REPRO_EXPORT_FAILED", ex.getMessage());
        }
    }

    private List<QuadData> decodeVoxelQuads(
            byte[] bytes,
            Map<Integer, MaterialEntryLayout.MaterialEntry> mats,
            Map<Integer, MaterialVariantLayout.MaterialVariant> vars,
            Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> masks) {
        if (bytes == null || bytes.length < QuadData.BYTE_SIZE) {
            return List.of();
        }
        int count = bytes.length / QuadData.BYTE_SIZE;
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        List<QuadData> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            QuadData q = QuadData.readFrom(bb, i * QuadData.BYTE_SIZE);
            out.add(q);
            collectMaterial(q.materialId(), mats, vars, masks);
        }
        return out;
    }

    private List<GeneralQuadLayout.GeneralQuad> decodeGeneralQuads(
            byte[] bytes,
            Map<Integer, MaterialEntryLayout.MaterialEntry> mats,
            Map<Integer, MaterialVariantLayout.MaterialVariant> vars,
            Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> masks) {
        if (bytes == null || bytes.length < GeneralQuadLayout.BYTE_SIZE) {
            return List.of();
        }
        int count = bytes.length / GeneralQuadLayout.BYTE_SIZE;
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        List<GeneralQuadLayout.GeneralQuad> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            GeneralQuadLayout.GeneralQuad gq =
                    GeneralQuadLayout.readFrom(bb, i * GeneralQuadLayout.BYTE_SIZE);
            out.add(gq);
            int matId = (gq.packedMeta() >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT) & 0xFFFF;
            collectMaterial(matId, mats, vars, masks);
            if ((gq.packedMeta() & GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT) != 0) {
                collectCutoutMask(gq.packedLight() & 0xFFFF, masks);
            }
        }
        return out;
    }

    private static int[] decodeBiomePalette(byte[] bytes) {
        int[] palette = new int[256];
        if (bytes != null && bytes.length >= SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION) {
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 256; i++) {
                palette[i] = bb.getInt(i * 4);
            }
        }
        return palette;
    }

    private void collectMaterial(
            int matId,
            Map<Integer, MaterialEntryLayout.MaterialEntry> mats,
            Map<Integer, MaterialVariantLayout.MaterialVariant> vars,
            Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> masks) {
        if (assetContext == null || matId <= 0 || mats.containsKey(matId)) {
            return;
        }
        MaterialEntryLayout.MaterialEntry entry = assetContext.blockMaterials().entry(matId);
        if (entry == null) {
            return;
        }
        mats.put(matId, entry);
        int macroMaskId = (entry.animAndMacroId() >>> 16) & 0xFFFF;
        collectCutoutMask(macroMaskId, masks);
        for (int i = 0; i < entry.variantCount(); i++) {
            int varIdx = entry.variantOffset() + i;
            if (!vars.containsKey(varIdx)) {
                MaterialVariantLayout.MaterialVariant v =
                        assetContext.blockMaterials().variant(varIdx);
                if (v != null) {
                    vars.put(varIdx, v);
                }
            }
        }
        if (entry.overlayMatId() > 0) {
            collectMaterial(entry.overlayMatId(), mats, vars, masks);
        }
    }

    private void collectCutoutMask(
            int maskId, Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> masks) {
        if (maskId <= 0 || masks.containsKey(maskId)) {
            return;
        }
        MacroMaskRegistry reg = framePipeline.gpuSession().registrySync().macroMaskRegistry();
        if (reg == null || maskId > reg.size()) {
            return;
        }
        try {
            masks.put(maskId, reg.getEntry(maskId));
        } catch (IllegalArgumentException _) {
            // Concurrent resource-pack reload cleared mask table
        }
    }

    /**
     * Resolves {@code rawOutputPath} strictly inside {@code allowedDir} (enforcing the {@code
     * .voxelc-repro} extension and rejecting directory traversal or external roots).
     */
    public static Path resolveSafeOutputPath(Path allowedDir, String rawOutputPath, String label) {
        Path base = Objects.requireNonNull(allowedDir, "allowedDir").toAbsolutePath().normalize();
        if (rawOutputPath != null && !rawOutputPath.isBlank()) {
            String trimmed = rawOutputPath.trim();
            final Path candidate;
            try {
                Path parsed = Path.of(trimmed);
                candidate =
                        parsed.isAbsolute()
                                ? parsed.toAbsolutePath().normalize()
                                : base.resolve(parsed).toAbsolutePath().normalize();
            } catch (InvalidPathException ex) {
                throw new IllegalArgumentException("Invalid repro outputPath: " + trimmed, ex);
            }
            if (!candidate.startsWith(base) || candidate.equals(base)) {
                throw new IllegalArgumentException(
                        "outputPath must reside strictly under " + base + " (got " + trimmed + ")");
            }
            String fileName =
                    candidate.getFileName() != null ? candidate.getFileName().toString() : "";
            if (!fileName.endsWith(".voxelc-repro")) {
                throw new IllegalArgumentException(
                        "outputPath must end with '.voxelc-repro' (got " + fileName + ")");
            }
            return candidate;
        }
        String stamp = TS_FMT.format(Instant.now());
        return base.resolve(sanitizeLabel(label) + "_" + stamp + ".voxelc-repro");
    }

    static Path resolveReproBundlesDir(Path gameDir) {
        Path root =
                gameDir != null
                        ? gameDir.toAbsolutePath().normalize()
                        : Path.of("").toAbsolutePath().normalize();
        // Walk up to repo root if running inside voxelc-adapter/run
        Path repoRoot = root;
        for (int i = 0; i < 4 && repoRoot != null; i++, repoRoot = repoRoot.getParent()) {
            if (Files.isRegularFile(repoRoot.resolve("settings.gradle"))) {
                break;
            }
        }
        Path base =
                (repoRoot != null && Files.isRegularFile(repoRoot.resolve("settings.gradle")))
                        ? repoRoot
                        : root;
        return base.resolve("build").resolve("repro-bundles").toAbsolutePath().normalize();
    }

    private static ReproBundle.TextureMode parseTextureMode(JsonObject req) {
        if (req.has("mode") && !req.get("mode").isJsonNull()) {
            String raw = req.get("mode").getAsString().trim().toUpperCase(Locale.ROOT);
            if ("LOCAL_EXACT".equals(raw)) {
                return ReproBundle.TextureMode.LOCAL_EXACT;
            }
        }
        return ReproBundle.TextureMode.SCRUBBED_CI;
    }

    private static ReproBundle.HiZInitMode parseHiZMode(JsonObject req) {
        if (req.has("hiZMode") && !req.get("hiZMode").isJsonNull()) {
            String raw = req.get("hiZMode").getAsString().trim().toUpperCase(Locale.ROOT);
            if ("TWO_FRAME_WARMUP".equals(raw)) {
                return ReproBundle.HiZInitMode.TWO_FRAME_WARMUP;
            }
        }
        return ReproBundle.HiZInitMode.SINGLE_FRAME_HIZ0;
    }

    private static String sanitizeLabel(String raw) {
        String s = raw == null ? "live_repro" : raw.replaceAll("[^A-Za-z0-9._-]", "_");
        return s.isBlank() ? "live_repro" : s;
    }
}
