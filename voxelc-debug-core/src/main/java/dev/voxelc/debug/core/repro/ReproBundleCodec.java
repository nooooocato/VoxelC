package dev.voxelc.debug.core.repro;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Compact remapping builder and ZIP archive codec for {@code .voxelc-repro} headless reproduction
 * bundles. Compacts sparse {@code ownerSlot}, {@code materialId}, {@code variantOffset}, and
 * 1-based {@code macroMaskId} indices into dense 0-based arrays so archives stay lightweight
 * (typically {@code < 128 KiB}) and deterministic.
 */
public final class ReproBundleCodec {

    private static final String ENTRY_MANIFEST = "manifest.json";
    private static final String ENTRY_U_FRAME = "u_frame.bin";
    private static final String ENTRY_U_SHADING = "u_shading.bin";
    private static final String ENTRY_U_SKY = "u_sky.bin";
    private static final String ENTRY_SECTIONS = "sections.bin";
    private static final String ENTRY_MATERIALS = "materials.bin";
    private static final String ENTRY_VARIANTS = "variants.bin";
    private static final String ENTRY_CUTOUT_MASKS = "cutout_masks.bin";
    private static final String ENTRY_DYNAMIC_QUADS = "dynamic_quads.bin";
    private static final String ENTRY_ATLAS_RGBA = "atlas_rgba8.bin";
    private static final Set<String> ALLOWED_ENTRIES = buildAllowedEntries();
    private static final int MAX_ENTRY_BYTES = 64 * 1024 * 1024;
    private static final long MAX_TOTAL_ARCHIVE_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_DIMENSION = 16_384;
    private static final int MAX_ELEMENT_COUNT = 2_000_000;
    private static final int MAX_SECTION_COUNT = 65_536;

    private ReproBundleCodec() {}

    /**
     * Exhaustive {@code default}-free mapping from every {@link EngineGraphResource} to its {@code
     * .voxelc-repro} archive entry name, or {@code null} for Set 1 transient resources and
     * replay-synthesized Set 0 resources ({@link EngineGraphResource#LIGHTMAP}, {@link
     * EngineGraphResource#DYNAMIC_ANIM_FRAMES}). Adding a new {@link EngineGraphResource} causes a
     * compile-time error here until its archive disposition is explicitly specified.
     */
    public static String archiveEntryFor(EngineGraphResource resource) {
        Objects.requireNonNull(resource, "resource");
        return switch (resource) {
            // Set 0 persistent resources persisted in .voxelc-repro archives
            case U_FRAME -> ENTRY_U_FRAME;
            case U_SHADING -> ENTRY_U_SHADING;
            case U_SKY_CLOUD -> ENTRY_U_SKY;
            case SECTION_ORDER,
                    QUADS,
                    STATIC_GENERAL_QUADS,
                    SECTION_METAS,
                    LIGHT_GRID_WORDS,
                    BIOME_PALETTES ->
                    ENTRY_SECTIONS;
            case DYNAMIC_GENERAL_QUADS -> ENTRY_DYNAMIC_QUADS;
            case MACRO_MASK_WORDS, MACRO_MASK_HEADERS -> ENTRY_CUTOUT_MASKS;
            case MATERIALS -> ENTRY_MATERIALS;
            case MATERIAL_VARIANTS -> ENTRY_VARIANTS;
            case BLOCK_ATLAS -> ENTRY_ATLAS_RGBA;
            // Set 0 resources synthesized deterministically on headless replay
            case LIGHTMAP,
                    DYNAMIC_ANIM_FRAMES,
                    CLIPMAP_VOLUME_3D,
                    CLIPMAP_VOLUME_3D_MAX,
                    SECTION_VISIBLE_BITS ->
                    null;
            // Set 1 transient viewport buffers, images, and output/external targets
            case VIS_BUFFER,
                    TILE_COUNTS,
                    TILE_OFFSETS,
                    TILE_CURSORS,
                    TILE_TOTAL_COUNTS,
                    TILE_QUAD_INDICES,
                    ACTIVE_TILE_WORK_LIST,
                    TILE_META,
                    RASTER_QUADS,
                    QUAD_TILE_RECTS,
                    SETUP_COUNT_BUF,
                    INDIRECT_ARGS,
                    OCCLUDED_LIST,
                    OCCLUDED_QUADS,
                    DIAG_COUNTERS,
                    HIZ_PYRAMID,
                    CLOUD_LAYER,
                    OUT_COLOR,
                    OUT_DEPTH,
                    VANILLA_SOLID_COLOR,
                    VANILLA_SOLID_DEPTH ->
                    null;
        };
    }

    private static Set<String> buildAllowedEntries() {
        Set<String> allowed = new LinkedHashSet<>();
        allowed.add(ENTRY_MANIFEST);
        for (EngineGraphResource resource : EngineGraphResource.values()) {
            String entry = archiveEntryFor(resource);
            if (entry != null) {
                allowed.add(entry);
            }
        }
        return Set.copyOf(allowed);
    }

    /** Raw sparse section data captured from a live or synthetic session prior to compaction. */
    public record RawSectionInput(
            int originalOwnerSlot,
            int sectionX,
            int sectionY,
            int sectionZ,
            int lodAndFlags,
            int stream1BoundsLow,
            int stream1BoundsHigh,
            List<QuadData> voxelQuads,
            List<GeneralQuadLayout.GeneralQuad> generalQuads,
            byte[] lightGrid,
            int[] biomePalette) {
        public RawSectionInput(
                int originalOwnerSlot,
                int sectionX,
                int sectionY,
                int sectionZ,
                int lodAndFlags,
                int stream1BoundsLow,
                List<QuadData> voxelQuads,
                List<GeneralQuadLayout.GeneralQuad> generalQuads,
                byte[] lightGrid,
                int[] biomePalette) {
            this(
                    originalOwnerSlot,
                    sectionX,
                    sectionY,
                    sectionZ,
                    lodAndFlags,
                    stream1BoundsLow,
                    0,
                    voxelQuads,
                    generalQuads,
                    lightGrid,
                    biomePalette);
        }
    }

    /** Raw sparse capture payload fed into {@link #compactAndBuild(RawCaptureInput)}. */
    public record RawCaptureInput(
            String label,
            ReproBundle.TextureMode textureMode,
            ReproBundle.HiZInitMode hiZInitMode,
            int viewportWidth,
            int viewportHeight,
            byte[] frameUniforms,
            byte[] shadingUniforms,
            byte[] skyCloudUniforms,
            List<RawSectionInput> sections,
            Map<Integer, MaterialEntryLayout.MaterialEntry> materialsById,
            Map<Integer, MaterialVariantLayout.MaterialVariant> variantsByIndex,
            Map<Integer, MacroMaskHeaderLayout.MacroMaskEntry> cutoutMasksById,
            List<GeneralQuadLayout.GeneralQuad> dynamicQuads,
            byte[] atlasRgbaBytes,
            int atlasWidth,
            int atlasHeight) {}

    /**
     * Compacts sparse section slots, material IDs, variant offsets, and 1-based cutout macro-mask
     * IDs, patches {@code FrameUniforms.activeSectionSlots}, and applies {@link
     * ProprietaryTextureScrubber} when {@code textureMode == SCRUBBED_CI}.
     */
    public static ReproBundle.ReproBundleData compactAndBuild(RawCaptureInput raw) {
        Objects.requireNonNull(raw, "raw");
        Map<Integer, Integer> matRemap = new LinkedHashMap<>();
        Map<Integer, Integer> maskRemap = new LinkedHashMap<>();
        List<MaterialEntryLayout.MaterialEntry> denseMaterials = new ArrayList<>();
        List<MaterialVariantLayout.MaterialVariant> denseVariants = new ArrayList<>();
        List<MacroMaskHeaderLayout.MacroMaskEntry> denseMasks = new ArrayList<>();

        // Slot 0 reserved as default sentinel material
        denseMaterials.add(defaultSentinelMaterial());

        List<ReproBundle.SectionSlice> compactedSections = new ArrayList<>(raw.sections().size());
        for (int slot = 0; slot < raw.sections().size(); slot++) {
            RawSectionInput sec = raw.sections().get(slot);
            List<QuadData> remappedVoxel = new ArrayList<>(sec.voxelQuads().size());
            for (QuadData q : sec.voxelQuads()) {
                int newMat =
                        remapMaterial(
                                q.materialId(),
                                raw,
                                matRemap,
                                maskRemap,
                                denseMaterials,
                                denseVariants,
                                denseMasks);
                remappedVoxel.add(
                        new QuadData(
                                q.x(),
                                q.y(),
                                q.z(),
                                q.width(),
                                q.height(),
                                q.direction(),
                                q.ao0(),
                                q.ao1(),
                                q.ao2(),
                                q.ao3(),
                                q.biomeTint(),
                                newMat,
                                q.centerOccluded(),
                                q.biomeColorIdx(),
                                q.floraSplat(),
                                q.topDrop4(),
                                q.porosityAo2()));
            }
            List<GeneralQuadLayout.GeneralQuad> remappedGeneral =
                    new ArrayList<>(sec.generalQuads().size());
            for (GeneralQuadLayout.GeneralQuad gq : sec.generalQuads()) {
                remappedGeneral.add(
                        remapGeneralQuad(
                                gq,
                                raw,
                                matRemap,
                                maskRemap,
                                denseMaterials,
                                denseVariants,
                                denseMasks));
            }
            byte[] light =
                    (sec.lightGrid() != null
                                    && sec.lightGrid().length
                                            == SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                            ? sec.lightGrid()
                            : new byte[SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION];
            int[] biome =
                    (sec.biomePalette() != null && sec.biomePalette().length == 256)
                            ? sec.biomePalette()
                            : new int[256];
            compactedSections.add(
                    new ReproBundle.SectionSlice(
                            slot,
                            sec.originalOwnerSlot(),
                            sec.sectionX(),
                            sec.sectionY(),
                            sec.sectionZ(),
                            sec.lodAndFlags() | SectionMetaLayout.FLAG_ACTIVE,
                            sec.stream1BoundsLow(),
                            sec.stream1BoundsHigh(),
                            remappedVoxel,
                            remappedGeneral,
                            light,
                            biome));
        }

        List<GeneralQuadLayout.GeneralQuad> remappedDyn =
                new ArrayList<>(raw.dynamicQuads().size());
        for (GeneralQuadLayout.GeneralQuad dq : raw.dynamicQuads()) {
            remappedDyn.add(
                    remapGeneralQuad(
                            dq,
                            raw,
                            matRemap,
                            maskRemap,
                            denseMaterials,
                            denseVariants,
                            denseMasks));
        }

        int atlasW = Math.max(1, raw.atlasWidth());
        int atlasH = Math.max(1, raw.atlasHeight());
        String label = Objects.requireNonNullElse(raw.label(), "repro");
        long expectedAtlasBytes = Math.multiplyExact(Math.multiplyExact((long) atlasW, atlasH), 4L);
        byte[] rawAtlas =
                (raw.atlasRgbaBytes() != null && raw.atlasRgbaBytes().length == expectedAtlasBytes)
                        ? raw.atlasRgbaBytes()
                        : ProprietaryTextureScrubber.proceduralOpaqueAtlas(
                                atlasW, atlasH, label.hashCode());
        byte[] finalAtlas =
                raw.textureMode() == ReproBundle.TextureMode.SCRUBBED_CI
                        ? ProprietaryTextureScrubber.scrubRgba8(
                                rawAtlas, atlasW, atlasH, label.hashCode())
                        : rawAtlas;

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        if (raw.frameUniforms() != null) {
            System.arraycopy(
                    raw.frameUniforms(),
                    0,
                    uFrame,
                    0,
                    Math.min(raw.frameUniforms().length, uFrame.length));
        }
        ByteBuffer.wrap(uFrame)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(
                        FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12,
                        compactedSections.size());

        byte[] uShading = new byte[ShadingUniformsLayout.BYTE_SIZE];
        if (raw.shadingUniforms() != null) {
            System.arraycopy(
                    raw.shadingUniforms(),
                    0,
                    uShading,
                    0,
                    Math.min(raw.shadingUniforms().length, uShading.length));
        }
        byte[] uSky = new byte[SkyAndCloudUniformsLayout.BYTE_SIZE];
        if (raw.skyCloudUniforms() != null) {
            System.arraycopy(
                    raw.skyCloudUniforms(),
                    0,
                    uSky,
                    0,
                    Math.min(raw.skyCloudUniforms().length, uSky.length));
        }

        ReproBundle.Manifest manifest =
                new ReproBundle.Manifest(
                        ReproBundle.FORMAT_VERSION,
                        label,
                        raw.textureMode(),
                        raw.hiZInitMode(),
                        raw.viewportWidth(),
                        raw.viewportHeight(),
                        compactedSections.size(),
                        denseMaterials.size(),
                        denseVariants.size(),
                        denseMasks.size(),
                        remappedDyn.size(),
                        atlasW,
                        atlasH);
        return new ReproBundle.ReproBundleData(
                manifest,
                uFrame,
                uShading,
                uSky,
                compactedSections,
                denseMaterials,
                denseVariants,
                denseMasks,
                remappedDyn,
                finalAtlas);
    }

    /**
     * Writes a compacted {@link ReproBundle.ReproBundleData} to a {@code .voxelc-repro} ZIP
     * archive.
     */
    public static void writeArchive(ReproBundle.ReproBundleData bundle, Path archivePath)
            throws IOException {
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(archivePath, "archivePath");
        if (archivePath.getParent() != null) {
            Files.createDirectories(archivePath.getParent());
        }
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(archivePath))) {
            writeEntry(
                    zos,
                    ENTRY_MANIFEST,
                    serializeManifestJson(bundle.manifest()).getBytes(StandardCharsets.UTF_8));
            writeEntry(zos, ENTRY_U_FRAME, bundle.frameUniforms());
            writeEntry(zos, ENTRY_U_SHADING, bundle.shadingUniforms());
            writeEntry(zos, ENTRY_U_SKY, bundle.skyCloudUniforms());
            writeSectionsEntry(zos, bundle.sections());
            writeMaterialsEntry(zos, bundle.materials());
            writeVariantsEntry(zos, bundle.variants());
            writeCutoutMasksEntry(zos, bundle.cutoutMasks());
            writeGeneralQuadsEntry(zos, ENTRY_DYNAMIC_QUADS, bundle.dynamicQuads());
            writeEntry(zos, ENTRY_ATLAS_RGBA, bundle.atlasRgbaBytes());
        }
    }

    /**
     * Reads and decodes a {@code .voxelc-repro} ZIP archive back into {@link
     * ReproBundle.ReproBundleData}.
     */
    public static ReproBundle.ReproBundleData readArchive(Path archivePath) throws IOException {
        Objects.requireNonNull(archivePath, "archivePath");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        long remainingTotal = MAX_TOTAL_ARCHIVE_BYTES;
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(archivePath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory()
                        || name.contains("..")
                        || name.contains("/")
                        || name.contains("\\")
                        || !ALLOWED_ENTRIES.contains(name)) {
                    throw new IOException(
                            "Disallowed or unknown entry in .voxelc-repro archive: " + name);
                }
                if (entries.containsKey(name)) {
                    throw new IOException("Duplicate entry in .voxelc-repro archive: " + name);
                }
                int limit = (int) Math.min(MAX_ENTRY_BYTES, remainingTotal);
                byte[] data = readBoundedEntry(zis, limit, name);
                remainingTotal -= data.length;
                entries.put(name, data);
                zis.closeEntry();
            }
        }
        byte[] manifestBytes = requireEntry(entries, ENTRY_MANIFEST);
        ReproBundle.Manifest manifest =
                parseManifestJson(new String(manifestBytes, StandardCharsets.UTF_8));
        byte[] uFrame = requireEntry(entries, ENTRY_U_FRAME);
        byte[] uShading = requireEntry(entries, ENTRY_U_SHADING);
        byte[] uSky =
                entries.getOrDefault(ENTRY_U_SKY, new byte[SkyAndCloudUniformsLayout.BYTE_SIZE]);
        List<ReproBundle.SectionSlice> sections =
                readSections(requireEntry(entries, ENTRY_SECTIONS));
        List<MaterialEntryLayout.MaterialEntry> materials =
                readMaterials(requireEntry(entries, ENTRY_MATERIALS));
        List<MaterialVariantLayout.MaterialVariant> variants =
                readVariants(requireEntry(entries, ENTRY_VARIANTS));
        List<MacroMaskHeaderLayout.MacroMaskEntry> masks =
                readCutoutMasks(requireEntry(entries, ENTRY_CUTOUT_MASKS));
        List<GeneralQuadLayout.GeneralQuad> dynQuads =
                readGeneralQuads(requireEntry(entries, ENTRY_DYNAMIC_QUADS));
        byte[] atlas = entries.getOrDefault(ENTRY_ATLAS_RGBA, new byte[0]);
        return new ReproBundle.ReproBundleData(
                manifest, uFrame, uShading, uSky, sections, materials, variants, masks, dynQuads,
                atlas);
    }

    private static byte[] readBoundedEntry(ZipInputStream zis, int maxBytes, String entryName)
            throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = zis.read(buf)) >= 0) {
            if (n == 0) {
                continue;
            }
            if (total + n > maxBytes) {
                throw new IOException(
                        "Entry '"
                                + entryName
                                + "' exceeds uncompressed safety budget ("
                                + maxBytes
                                + " B)");
            }
            baos.write(buf, 0, n);
            total += n;
        }
        return baos.toByteArray();
    }

    private static int remapMaterial(
            int origMatId,
            RawCaptureInput raw,
            Map<Integer, Integer> matRemap,
            Map<Integer, Integer> maskRemap,
            List<MaterialEntryLayout.MaterialEntry> denseMaterials,
            List<MaterialVariantLayout.MaterialVariant> denseVariants,
            List<MacroMaskHeaderLayout.MacroMaskEntry> denseMasks) {
        Integer existing = matRemap.get(origMatId);
        if (existing != null) {
            return existing;
        }
        MaterialEntryLayout.MaterialEntry orig =
                raw.materialsById() != null ? raw.materialsById().get(origMatId) : null;
        if (orig == null) {
            matRemap.put(origMatId, 0);
            return 0;
        }
        int newVarOffset = denseVariants.size();
        int count = Math.max(0, orig.variantCount());
        for (int i = 0; i < count; i++) {
            MaterialVariantLayout.MaterialVariant v =
                    raw.variantsByIndex() != null
                            ? raw.variantsByIndex().get(orig.variantOffset() + i)
                            : null;
            if (v != null) {
                denseVariants.add(
                        new MaterialVariantLayout.MaterialVariant(
                                v.uvMinU(),
                                v.uvMinV(),
                                v.uvMaxU(),
                                v.uvMaxV(),
                                v.uvTransform(),
                                PackedTextureHandle.blockAtlas()));
            } else {
                // Preserve variant slot indexing within [variantOffset, variantOffset +
                // variantCount).
                denseVariants.add(
                        new MaterialVariantLayout.MaterialVariant(
                                0.0f, 0.0f, 1.0f, 1.0f, 0, PackedTextureHandle.blockAtlas()));
            }
        }
        int origMaskId = (orig.animAndMacroId() >>> 16) & 0xFFFF;
        int newMaskId = remapMaskId(origMaskId, raw, maskRemap, denseMasks);
        // Clear low 16-bit animSlot (DYNAMIC_ANIM_FRAME is not serialized in repro bundles) to
        // avoid GPU OOB reads.
        int newAnimAndMacro = (newMaskId & 0xFFFF) << 16;
        int newMatId = denseMaterials.size();
        // Reserve slot before recursive overlayMatId remap to avoid cycles
        matRemap.put(origMatId, newMatId);
        denseMaterials.add(defaultSentinelMaterial());
        int remappedOverlay =
                orig.overlayMatId() > 0
                        ? remapMaterial(
                                orig.overlayMatId(),
                                raw,
                                matRemap,
                                maskRemap,
                                denseMaterials,
                                denseVariants,
                                denseMasks)
                        : 0;
        denseMaterials.set(
                newMatId,
                new MaterialEntryLayout.MaterialEntry(
                        newVarOffset,
                        count,
                        orig.tintType(),
                        orig.flags(),
                        remappedOverlay,
                        PackedTextureHandle.blockAtlas(),
                        PackedTextureHandle.alphaNone(),
                        newAnimAndMacro));
        return newMatId;
    }

    private static GeneralQuadLayout.GeneralQuad remapGeneralQuad(
            GeneralQuadLayout.GeneralQuad gq,
            RawCaptureInput raw,
            Map<Integer, Integer> matRemap,
            Map<Integer, Integer> maskRemap,
            List<MaterialEntryLayout.MaterialEntry> denseMaterials,
            List<MaterialVariantLayout.MaterialVariant> denseVariants,
            List<MacroMaskHeaderLayout.MacroMaskEntry> denseMasks) {
        int meta = gq.packedMeta();
        if ((meta & GeneralQuadLayout.META_IS_CAMERA_RELATIVE) != 0) {
            return gq;
        }
        int origMatId = (meta >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT) & 0xFFFF;
        int newMatId =
                remapMaterial(
                        origMatId,
                        raw,
                        matRemap,
                        maskRemap,
                        denseMaterials,
                        denseVariants,
                        denseMasks);
        int newMeta =
                (meta & 0xFFFF)
                        | ((newMatId & 0xFFFF) << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        int newPackedLight = gq.packedLight();
        if ((meta & 0x3) == GeneralQuadLayout.LAYER_CUTOUT
                && (meta & GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT) != 0) {
            int origQuadMaskId = newPackedLight & 0xFFFF;
            int remappedQuadMaskId = remapMaskId(origQuadMaskId, raw, maskRemap, denseMasks);
            newPackedLight = (newPackedLight & 0xFFFF0000) | (remappedQuadMaskId & 0xFFFF);
        }
        return new GeneralQuadLayout.GeneralQuad(
                gq.originX(),
                gq.originY(),
                gq.originZ(),
                newMeta,
                gq.edgeUX(),
                gq.edgeUY(),
                gq.edgeUZ(),
                gq.packedColor(),
                gq.edgeVX(),
                gq.edgeVY(),
                gq.edgeVZ(),
                newPackedLight,
                gq.uvOriginU(),
                gq.uvOriginV(),
                gq.uvAxisUU(),
                gq.uvAxisUV(),
                gq.uvAxisVU(),
                gq.uvAxisVV(),
                gq.bakedShadeOrAux(),
                gq.auxFlags());
    }

    private static int remapMaskId(
            int origMaskId,
            RawCaptureInput raw,
            Map<Integer, Integer> maskRemap,
            List<MacroMaskHeaderLayout.MacroMaskEntry> denseMasks) {
        if (origMaskId <= 0
                || raw.cutoutMasksById() == null
                || !raw.cutoutMasksById().containsKey(origMaskId)) {
            return 0;
        }
        Integer existingMask = maskRemap.get(origMaskId);
        if (existingMask != null) {
            return existingMask;
        }
        MacroMaskHeaderLayout.MacroMaskEntry src = raw.cutoutMasksById().get(origMaskId);
        int nextWordOffset = 0;
        for (MacroMaskHeaderLayout.MacroMaskEntry e : denseMasks) {
            nextWordOffset += e.wordCount();
        }
        MacroMaskHeaderLayout.MacroMaskHeader rebasedHeader =
                new MacroMaskHeaderLayout.MacroMaskHeader(
                        nextWordOffset,
                        src.header().gridW(),
                        src.header().gridH(),
                        src.header().maxMipThreshold());
        denseMasks.add(new MacroMaskHeaderLayout.MacroMaskEntry(rebasedHeader, src.words()));
        int newMaskId = denseMasks.size(); // 1-based macroMaskId
        maskRemap.put(origMaskId, newMaskId);
        return newMaskId;
    }

    private static MaterialEntryLayout.MaterialEntry defaultSentinelMaterial() {
        return new MaterialEntryLayout.MaterialEntry(
                0,
                0,
                MaterialEntryLayout.TINT_NONE,
                0,
                0,
                PackedTextureHandle.blockAtlas(),
                PackedTextureHandle.alphaNone(),
                0);
    }

    private static void writeEntry(ZipOutputStream zos, String name, byte[] data)
            throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static void writeSectionsEntry(
            ZipOutputStream zos, List<ReproBundle.SectionSlice> sections) throws IOException {
        zos.putNextEntry(new ZipEntry(ENTRY_SECTIONS));
        DataOutputStream dos = new DataOutputStream(zos);
        dos.writeInt(sections.size());
        ByteBuffer gqBuf =
                ByteBuffer.allocate(GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (ReproBundle.SectionSlice s : sections) {
            dos.writeInt(s.compactedSlot());
            dos.writeInt(s.originalOwnerSlot());
            dos.writeInt(s.sectionX());
            dos.writeInt(s.sectionY());
            dos.writeInt(s.sectionZ());
            dos.writeInt(s.lodAndFlags());
            dos.writeInt(s.stream1BoundsLow());
            dos.writeInt(s.stream1BoundsHigh());
            dos.writeInt(s.voxelQuads().size());
            for (QuadData q : s.voxelQuads()) {
                dos.writeInt(q.packWord0());
                dos.writeInt(q.packWord1());
            }
            dos.writeInt(s.generalQuads().size());
            for (GeneralQuadLayout.GeneralQuad gq : s.generalQuads()) {
                GeneralQuadLayout.writeTo(gq, gqBuf, 0);
                dos.write(gqBuf.array());
            }
            byte[] lg = s.lightGrid();
            dos.writeInt(lg.length);
            dos.write(lg);
            int[] bp = s.biomePalette();
            dos.writeInt(bp.length);
            for (int color : bp) {
                dos.writeInt(color);
            }
        }
        dos.flush();
        zos.closeEntry();
    }

    private static List<ReproBundle.SectionSlice> readSections(byte[] bytes) throws IOException {
        ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
        DataInputStream dis = new DataInputStream(bais);
        int count =
                validateCount(dis.readInt(), MAX_SECTION_COUNT, bais.available(), 48L, "sections");
        List<ReproBundle.SectionSlice> out = new ArrayList<>(count);
        byte[] gqRaw = new byte[GeneralQuadLayout.BYTE_SIZE];
        ByteBuffer gqBuf = ByteBuffer.wrap(gqRaw).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            int compactedSlot = dis.readInt();
            int origSlot = dis.readInt();
            int sx = dis.readInt();
            int sy = dis.readInt();
            int sz = dis.readInt();
            int lodAndFlags = dis.readInt();
            int bLow = dis.readInt();
            int bHigh = dis.readInt();
            int vqCount =
                    validateCount(
                            dis.readInt(), MAX_ELEMENT_COUNT, bais.available(), 8L, "voxelQuads");
            List<QuadData> vqs = new ArrayList<>(vqCount);
            for (int j = 0; j < vqCount; j++) {
                vqs.add(QuadData.unpack(dis.readInt(), dis.readInt()));
            }
            int gqCount =
                    validateCount(
                            dis.readInt(),
                            MAX_ELEMENT_COUNT,
                            bais.available(),
                            GeneralQuadLayout.BYTE_SIZE,
                            "generalQuads");
            List<GeneralQuadLayout.GeneralQuad> gqs = new ArrayList<>(gqCount);
            for (int j = 0; j < gqCount; j++) {
                dis.readFully(gqRaw);
                gqs.add(GeneralQuadLayout.readFrom(gqBuf, 0));
            }
            int lgLen =
                    validateCount(
                            dis.readInt(),
                            SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION,
                            bais.available(),
                            1L,
                            "lightGrid");
            byte[] lg = new byte[lgLen];
            dis.readFully(lg);
            int bpLen = validateCount(dis.readInt(), 1024, bais.available(), 4L, "biomePalette");
            int[] bp = new int[bpLen];
            for (int j = 0; j < bpLen; j++) {
                bp[j] = dis.readInt();
            }
            out.add(
                    new ReproBundle.SectionSlice(
                            compactedSlot,
                            origSlot,
                            sx,
                            sy,
                            sz,
                            lodAndFlags,
                            bLow,
                            bHigh,
                            vqs,
                            gqs,
                            lg,
                            bp));
        }
        return out;
    }

    private static int validateCount(
            int count, int maxCap, int remainingBytes, long minElemBytes, String field)
            throws IOException {
        if (count < 0 || count > maxCap || (long) count * minElemBytes > remainingBytes) {
            throw new IOException("Invalid or truncated count for '" + field + "': " + count);
        }
        return count;
    }

    private static int readValidatedBufferCount(byte[] bytes, int elemBytes, String entry)
            throws IOException {
        if (bytes.length < 4) {
            throw new IOException("Truncated .voxelc-repro entry " + entry + " (< 4 bytes)");
        }
        int count = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
        if (count < 0
                || count > MAX_ELEMENT_COUNT
                || 4L + (long) count * elemBytes > bytes.length) {
            throw new IOException("Invalid or truncated element count in " + entry + ": " + count);
        }
        return count;
    }

    private static void writeMaterialsEntry(
            ZipOutputStream zos, List<MaterialEntryLayout.MaterialEntry> mats) throws IOException {
        ByteBuffer buf =
                ByteBuffer.allocate(4 + mats.size() * MaterialEntryLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, mats.size());
        for (int i = 0; i < mats.size(); i++) {
            MaterialEntryLayout.writeTo(mats.get(i), buf, 4 + i * MaterialEntryLayout.BYTE_SIZE);
        }
        writeEntry(zos, ENTRY_MATERIALS, buf.array());
    }

    private static List<MaterialEntryLayout.MaterialEntry> readMaterials(byte[] bytes)
            throws IOException {
        int count = readValidatedBufferCount(bytes, MaterialEntryLayout.BYTE_SIZE, ENTRY_MATERIALS);
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        List<MaterialEntryLayout.MaterialEntry> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(MaterialEntryLayout.readFrom(buf, 4 + i * MaterialEntryLayout.BYTE_SIZE));
        }
        return out;
    }

    private static void writeVariantsEntry(
            ZipOutputStream zos, List<MaterialVariantLayout.MaterialVariant> vars)
            throws IOException {
        ByteBuffer buf =
                ByteBuffer.allocate(4 + vars.size() * MaterialVariantLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, vars.size());
        for (int i = 0; i < vars.size(); i++) {
            MaterialVariantLayout.writeTo(
                    vars.get(i), buf, 4 + i * MaterialVariantLayout.BYTE_SIZE);
        }
        writeEntry(zos, ENTRY_VARIANTS, buf.array());
    }

    private static List<MaterialVariantLayout.MaterialVariant> readVariants(byte[] bytes)
            throws IOException {
        int count =
                readValidatedBufferCount(bytes, MaterialVariantLayout.BYTE_SIZE, ENTRY_VARIANTS);
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        List<MaterialVariantLayout.MaterialVariant> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(MaterialVariantLayout.readFrom(buf, 4 + i * MaterialVariantLayout.BYTE_SIZE));
        }
        return out;
    }

    private static void writeCutoutMasksEntry(
            ZipOutputStream zos, List<MacroMaskHeaderLayout.MacroMaskEntry> masks)
            throws IOException {
        int totalBytes = 4;
        for (MacroMaskHeaderLayout.MacroMaskEntry m : masks) {
            totalBytes += MacroMaskHeaderLayout.BYTE_SIZE + 4 + m.wordCount() * 4;
        }
        ByteBuffer buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, masks.size());
        int cursor = 4;
        for (MacroMaskHeaderLayout.MacroMaskEntry m : masks) {
            MacroMaskHeaderLayout.writeTo(m.header(), buf, cursor);
            cursor += MacroMaskHeaderLayout.BYTE_SIZE;
            int[] words = m.words();
            buf.putInt(cursor, words.length);
            cursor += 4;
            for (int w : words) {
                buf.putInt(cursor, w);
                cursor += 4;
            }
        }
        writeEntry(zos, ENTRY_CUTOUT_MASKS, buf.array());
    }

    private static List<MacroMaskHeaderLayout.MacroMaskEntry> readCutoutMasks(byte[] bytes)
            throws IOException {
        int count =
                readValidatedBufferCount(
                        bytes, MacroMaskHeaderLayout.BYTE_SIZE + 4, ENTRY_CUTOUT_MASKS);
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        List<MacroMaskHeaderLayout.MacroMaskEntry> out = new ArrayList<>(count);
        int cursor = 4;
        for (int i = 0; i < count; i++) {
            if (cursor + MacroMaskHeaderLayout.BYTE_SIZE + 4 > bytes.length) {
                throw new IOException("Truncated macro mask header in " + ENTRY_CUTOUT_MASKS);
            }
            MacroMaskHeaderLayout.MacroMaskHeader header =
                    MacroMaskHeaderLayout.readFrom(buf, cursor);
            cursor += MacroMaskHeaderLayout.BYTE_SIZE;
            int wordCount = buf.getInt(cursor);
            cursor += 4;
            if (wordCount != header.wordCount()
                    || wordCount < 0
                    || cursor + (long) wordCount * 4L > bytes.length) {
                throw new IOException(
                        "Invalid macro mask wordCount in " + ENTRY_CUTOUT_MASKS + ": " + wordCount);
            }
            int[] words = new int[wordCount];
            for (int w = 0; w < wordCount; w++) {
                words[w] = buf.getInt(cursor);
                cursor += 4;
            }
            out.add(new MacroMaskHeaderLayout.MacroMaskEntry(header, words));
        }
        return out;
    }

    private static void writeGeneralQuadsEntry(
            ZipOutputStream zos, String name, List<GeneralQuadLayout.GeneralQuad> quads)
            throws IOException {
        ByteBuffer buf =
                ByteBuffer.allocate(4 + quads.size() * GeneralQuadLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, quads.size());
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.writeTo(quads.get(i), buf, 4 + i * GeneralQuadLayout.BYTE_SIZE);
        }
        writeEntry(zos, name, buf.array());
    }

    private static List<GeneralQuadLayout.GeneralQuad> readGeneralQuads(byte[] bytes)
            throws IOException {
        int count =
                readValidatedBufferCount(bytes, GeneralQuadLayout.BYTE_SIZE, ENTRY_DYNAMIC_QUADS);
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        List<GeneralQuadLayout.GeneralQuad> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(GeneralQuadLayout.readFrom(buf, 4 + i * GeneralQuadLayout.BYTE_SIZE));
        }
        return out;
    }

    private static byte[] requireEntry(Map<String, byte[]> map, String name) throws IOException {
        byte[] data = map.get(name);
        if (data == null) {
            throw new IOException("Corrupt .voxelc-repro archive: missing entry " + name);
        }
        return data;
    }

    private static String serializeManifestJson(ReproBundle.Manifest m) {
        return """
        {
          "formatVersion": %d,
          "label": "%s",
          "textureMode": "%s",
          "hiZInitMode": "%s",
          "viewportWidth": %d,
          "viewportHeight": %d,
          "sectionCount": %d,
          "materialCount": %d,
          "variantCount": %d,
          "cutoutMaskCount": %d,
          "dynamicQuadCount": %d,
          "atlasWidth": %d,
          "atlasHeight": %d
        }
        """
                .formatted(
                        m.formatVersion(),
                        escapeJsonString(m.label()),
                        m.textureMode().name(),
                        m.hiZInitMode().name(),
                        m.viewportWidth(),
                        m.viewportHeight(),
                        m.sectionCount(),
                        m.materialCount(),
                        m.variantCount(),
                        m.cutoutMaskCount(),
                        m.dynamicQuadCount(),
                        m.atlasWidth(),
                        m.atlasHeight());
    }

    private static ReproBundle.Manifest parseManifestJson(String json) throws IOException {
        int version = jsonInt(json, "formatVersion", -1);
        if (version != ReproBundle.FORMAT_VERSION) {
            throw new IOException("Unsupported .voxelc-repro formatVersion: " + version);
        }
        int vpW = jsonInt(json, "viewportWidth", 0);
        int vpH = jsonInt(json, "viewportHeight", 0);
        int atlasW = jsonInt(json, "atlasWidth", 0);
        int atlasH = jsonInt(json, "atlasHeight", 0);
        if (vpW <= 0
                || vpH <= 0
                || vpW > MAX_DIMENSION
                || vpH > MAX_DIMENSION
                || atlasW <= 0
                || atlasH <= 0
                || atlasW > MAX_DIMENSION
                || atlasH > MAX_DIMENSION) {
            throw new IOException(
                    "Invalid manifest dimensions: viewport="
                            + vpW
                            + "x"
                            + vpH
                            + ", atlas="
                            + atlasW
                            + "x"
                            + atlasH);
        }
        ReproBundle.TextureMode textureMode;
        ReproBundle.HiZInitMode hiZMode;
        try {
            textureMode =
                    ReproBundle.TextureMode.valueOf(jsonString(json, "textureMode", "SCRUBBED_CI"));
            hiZMode =
                    ReproBundle.HiZInitMode.valueOf(
                            jsonString(json, "hiZInitMode", "SINGLE_FRAME_HIZ0"));
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid manifest enum value: " + ex.getMessage(), ex);
        }
        return new ReproBundle.Manifest(
                version,
                jsonString(json, "label", "repro"),
                textureMode,
                hiZMode,
                vpW,
                vpH,
                Math.max(0, jsonInt(json, "sectionCount", 0)),
                Math.max(0, jsonInt(json, "materialCount", 0)),
                Math.max(0, jsonInt(json, "variantCount", 0)),
                Math.max(0, jsonInt(json, "cutoutMaskCount", 0)),
                Math.max(0, jsonInt(json, "dynamicQuadCount", 0)),
                atlasW,
                atlasH);
    }

    private static int jsonInt(String json, String key, int def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        if (!m.find()) {
            return def;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException _) {
            return def;
        }
    }

    private static String jsonString(String json, String key, String def) {
        Matcher m =
                Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? unescapeJsonString(m.group(1)) : def;
    }

    private static String escapeJsonString(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String unescapeJsonString(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                switch (next) {
                    case '\\' -> sb.append('\\');
                    case '"' -> sb.append('"');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 < raw.length()) {
                            try {
                                sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException _) {
                                sb.append("\\u");
                            }
                        }
                    }
                    default -> sb.append(next);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
