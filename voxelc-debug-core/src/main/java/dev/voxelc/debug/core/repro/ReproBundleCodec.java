package dev.voxelc.debug.core.repro;

import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.MaterialVariantLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Compact remapping builder and ZIP archive codec for {@code .voxelc-repro} headless reproduction
 * bundles. Compacts sparse {@code ownerSlot}, {@code materialId}, {@code variantOffset}, and 1-based
 * {@code macroMaskId} indices into dense 0-based arrays so archives stay lightweight (typically
 * {@code < 128 KiB}) and deterministic.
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

    private ReproBundleCodec() {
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
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> generalSidecars,
            byte[] lightGrid,
            int[] biomePalette
    ) {
        public RawSectionInput(
                int originalOwnerSlot,
                int sectionX,
                int sectionY,
                int sectionZ,
                int lodAndFlags,
                int stream1BoundsLow,
                List<QuadData> voxelQuads,
                List<GeneralQuadLayout.GeneralQuad> generalQuads,
                List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> generalSidecars,
                byte[] lightGrid,
                int[] biomePalette) {
            this(originalOwnerSlot, sectionX, sectionY, sectionZ, lodAndFlags, stream1BoundsLow, 0,
                    voxelQuads, generalQuads, generalSidecars, lightGrid, biomePalette);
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
            Map<Integer, CutoutAlphaMaskLayout.CutoutAlphaMask> cutoutMasksById,
            List<GeneralQuadLayout.GeneralQuad> dynamicQuads,
            byte[] atlasRgbaBytes,
            int atlasWidth,
            int atlasHeight
    ) {
    }

    /**
     * Compacts sparse section slots, material IDs, variant offsets, and 1-based cutout macro-mask
     * IDs, patches {@code FrameUniforms.activeSectionSlots}, and applies
     * {@link ProprietaryTextureScrubber} when {@code textureMode == SCRUBBED_CI}.
     */
    public static ReproBundle.ReproBundleData compactAndBuild(RawCaptureInput raw) {
        Objects.requireNonNull(raw, "raw");
        Map<Integer, Integer> matRemap = new LinkedHashMap<>();
        Map<Integer, Integer> maskRemap = new LinkedHashMap<>();
        List<MaterialEntryLayout.MaterialEntry> denseMaterials = new ArrayList<>();
        List<MaterialVariantLayout.MaterialVariant> denseVariants = new ArrayList<>();
        List<CutoutAlphaMaskLayout.CutoutAlphaMask> denseMasks = new ArrayList<>();

        // Slot 0 reserved as default sentinel material
        denseMaterials.add(defaultSentinelMaterial());

        List<ReproBundle.SectionSlice> compactedSections = new ArrayList<>(raw.sections().size());
        for (int slot = 0; slot < raw.sections().size(); slot++) {
            RawSectionInput sec = raw.sections().get(slot);
            List<QuadData> remappedVoxel = new ArrayList<>(sec.voxelQuads().size());
            for (QuadData q : sec.voxelQuads()) {
                int newMat = remapMaterial(q.materialId(), raw, matRemap, maskRemap,
                        denseMaterials, denseVariants, denseMasks);
                remappedVoxel.add(new QuadData(
                        q.x(), q.y(), q.z(), q.width(), q.height(), q.direction(),
                        q.ao0(), q.ao1(), q.ao2(), q.ao3(),
                        q.biomeTint(), newMat, q.centerOccluded(), q.biomeColorIdx()));
            }
            List<GeneralQuadLayout.GeneralQuad> remappedGeneral = new ArrayList<>(sec.generalQuads().size());
            for (GeneralQuadLayout.GeneralQuad gq : sec.generalQuads()) {
                remappedGeneral.add(remapGeneralQuad(gq, raw, matRemap, maskRemap,
                        denseMaterials, denseVariants, denseMasks));
            }
            byte[] light = (sec.lightGrid() != null && sec.lightGrid().length == SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                    ? sec.lightGrid() : new byte[SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION];
            int[] biome = (sec.biomePalette() != null && sec.biomePalette().length == 256)
                    ? sec.biomePalette() : new int[256];
            compactedSections.add(new ReproBundle.SectionSlice(
                    slot, sec.originalOwnerSlot(),
                    sec.sectionX(), sec.sectionY(), sec.sectionZ(),
                    sec.lodAndFlags() | SectionMetaLayout.FLAG_ACTIVE,
                    sec.stream1BoundsLow(), sec.stream1BoundsHigh(),
                    remappedVoxel, remappedGeneral, sec.generalSidecars(), light, biome));
        }

        List<GeneralQuadLayout.GeneralQuad> remappedDyn = new ArrayList<>(raw.dynamicQuads().size());
        for (GeneralQuadLayout.GeneralQuad dq : raw.dynamicQuads()) {
            remappedDyn.add(remapGeneralQuad(dq, raw, matRemap, maskRemap,
                    denseMaterials, denseVariants, denseMasks));
        }

        int atlasW = Math.max(1, raw.atlasWidth());
        int atlasH = Math.max(1, raw.atlasHeight());
        byte[] rawAtlas = (raw.atlasRgbaBytes() != null && raw.atlasRgbaBytes().length == atlasW * atlasH * 4)
                ? raw.atlasRgbaBytes()
                : ProprietaryTextureScrubber.proceduralOpaqueAtlas(atlasW, atlasH, raw.label().hashCode());
        byte[] finalAtlas = raw.textureMode() == ReproBundle.TextureMode.SCRUBBED_CI
                ? ProprietaryTextureScrubber.scrubRgba8(rawAtlas, atlasW, atlasH, raw.label().hashCode())
                : rawAtlas;

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        if (raw.frameUniforms() != null) {
            System.arraycopy(raw.frameUniforms(), 0, uFrame, 0, Math.min(raw.frameUniforms().length, uFrame.length));
        }
        ByteBuffer.wrap(uFrame).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 12, compactedSections.size());

        byte[] uShading = new byte[ShadingUniformsLayout.BYTE_SIZE];
        if (raw.shadingUniforms() != null) {
            System.arraycopy(raw.shadingUniforms(), 0, uShading, 0, Math.min(raw.shadingUniforms().length, uShading.length));
        }
        byte[] uSky = new byte[SkyAndCloudUniformsLayout.BYTE_SIZE];
        if (raw.skyCloudUniforms() != null) {
            System.arraycopy(raw.skyCloudUniforms(), 0, uSky, 0, Math.min(raw.skyCloudUniforms().length, uSky.length));
        }

        ReproBundle.Manifest manifest = new ReproBundle.Manifest(
                ReproBundle.FORMAT_VERSION,
                raw.label(),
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
                manifest, uFrame, uShading, uSky, compactedSections,
                denseMaterials, denseVariants, denseMasks, remappedDyn, finalAtlas);
    }

    /** Writes a compacted {@link ReproBundle.ReproBundleData} to a {@code .voxelc-repro} ZIP archive. */
    public static void writeArchive(ReproBundle.ReproBundleData bundle, Path archivePath) throws IOException {
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(archivePath, "archivePath");
        if (archivePath.getParent() != null) {
            Files.createDirectories(archivePath.getParent());
        }
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(archivePath))) {
            writeEntry(zos, ENTRY_MANIFEST, serializeManifestJson(bundle.manifest()).getBytes(StandardCharsets.UTF_8));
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

    /** Reads and decodes a {@code .voxelc-repro} ZIP archive back into {@link ReproBundle.ReproBundleData}. */
    public static ReproBundle.ReproBundleData readArchive(Path archivePath) throws IOException {
        Objects.requireNonNull(archivePath, "archivePath");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(archivePath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.put(entry.getName(), zis.readAllBytes());
                zis.closeEntry();
            }
        }
        byte[] manifestBytes = requireEntry(entries, ENTRY_MANIFEST);
        ReproBundle.Manifest manifest = parseManifestJson(new String(manifestBytes, StandardCharsets.UTF_8));
        byte[] uFrame = requireEntry(entries, ENTRY_U_FRAME);
        byte[] uShading = requireEntry(entries, ENTRY_U_SHADING);
        byte[] uSky = entries.getOrDefault(ENTRY_U_SKY, new byte[SkyAndCloudUniformsLayout.BYTE_SIZE]);
        List<ReproBundle.SectionSlice> sections = readSections(requireEntry(entries, ENTRY_SECTIONS));
        List<MaterialEntryLayout.MaterialEntry> materials = readMaterials(requireEntry(entries, ENTRY_MATERIALS));
        List<MaterialVariantLayout.MaterialVariant> variants = readVariants(requireEntry(entries, ENTRY_VARIANTS));
        List<CutoutAlphaMaskLayout.CutoutAlphaMask> masks = readCutoutMasks(requireEntry(entries, ENTRY_CUTOUT_MASKS));
        List<GeneralQuadLayout.GeneralQuad> dynQuads = readGeneralQuads(requireEntry(entries, ENTRY_DYNAMIC_QUADS));
        byte[] atlas = entries.getOrDefault(ENTRY_ATLAS_RGBA, new byte[0]);
        return new ReproBundle.ReproBundleData(
                manifest, uFrame, uShading, uSky, sections, materials, variants, masks, dynQuads, atlas);
    }

    private static int remapMaterial(
            int origMatId,
            RawCaptureInput raw,
            Map<Integer, Integer> matRemap,
            Map<Integer, Integer> maskRemap,
            List<MaterialEntryLayout.MaterialEntry> denseMaterials,
            List<MaterialVariantLayout.MaterialVariant> denseVariants,
            List<CutoutAlphaMaskLayout.CutoutAlphaMask> denseMasks) {
        Integer existing = matRemap.get(origMatId);
        if (existing != null) {
            return existing;
        }
        MaterialEntryLayout.MaterialEntry orig = raw.materialsById() != null
                ? raw.materialsById().get(origMatId) : null;
        if (orig == null) {
            matRemap.put(origMatId, 0);
            return 0;
        }
        int newVarOffset = denseVariants.size();
        int count = Math.max(0, orig.variantCount());
        int copied = 0;
        for (int i = 0; i < count; i++) {
            MaterialVariantLayout.MaterialVariant v = raw.variantsByIndex() != null
                    ? raw.variantsByIndex().get(orig.variantOffset() + i) : null;
            if (v != null) {
                denseVariants.add(new MaterialVariantLayout.MaterialVariant(
                        v.uvMinU(), v.uvMinV(), v.uvMaxU(), v.uvMaxV(),
                        v.uvTransform(), PackedTextureHandle.blockAtlas()));
                copied++;
            }
        }
        int origMaskId = (orig.animAndMacroId() >>> 16) & 0xFFFF;
        int newMaskId = 0;
        if (origMaskId > 0 && raw.cutoutMasksById() != null && raw.cutoutMasksById().containsKey(origMaskId)) {
            Integer existingMask = maskRemap.get(origMaskId);
            if (existingMask != null) {
                newMaskId = existingMask;
            } else {
                denseMasks.add(raw.cutoutMasksById().get(origMaskId));
                newMaskId = denseMasks.size(); // 1-based macroMaskId
                maskRemap.put(origMaskId, newMaskId);
            }
        }
        int newAnimAndMacro = (orig.animAndMacroId() & 0xFFFF) | ((newMaskId & 0xFFFF) << 16);
        int newMatId = denseMaterials.size();
        // Reserve slot before recursive overlayMatId remap to avoid cycles
        matRemap.put(origMatId, newMatId);
        denseMaterials.add(defaultSentinelMaterial());
        int remappedOverlay = orig.overlayMatId() > 0
                ? remapMaterial(orig.overlayMatId(), raw, matRemap, maskRemap, denseMaterials, denseVariants, denseMasks)
                : 0;
        denseMaterials.set(newMatId, new MaterialEntryLayout.MaterialEntry(
                newVarOffset, copied, orig.tintType(), orig.flags(), remappedOverlay,
                PackedTextureHandle.blockAtlas(), PackedTextureHandle.alphaNone(), newAnimAndMacro));
        return newMatId;
    }

    private static GeneralQuadLayout.GeneralQuad remapGeneralQuad(
            GeneralQuadLayout.GeneralQuad gq,
            RawCaptureInput raw,
            Map<Integer, Integer> matRemap,
            Map<Integer, Integer> maskRemap,
            List<MaterialEntryLayout.MaterialEntry> denseMaterials,
            List<MaterialVariantLayout.MaterialVariant> denseVariants,
            List<CutoutAlphaMaskLayout.CutoutAlphaMask> denseMasks) {
        int meta = gq.packedMeta();
        if ((meta & GeneralQuadLayout.META_IS_CAMERA_RELATIVE) != 0) {
            return gq;
        }
        int origMatId = (meta >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT) & 0xFFFF;
        int newMatId = remapMaterial(origMatId, raw, matRemap, maskRemap,
                denseMaterials, denseVariants, denseMasks);
        int newMeta = (meta & 0xFFFF) | ((newMatId & 0xFFFF) << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        return new GeneralQuadLayout.GeneralQuad(
                gq.originX(), gq.originY(), gq.originZ(), newMeta,
                gq.edgeUX(), gq.edgeUY(), gq.edgeUZ(), gq.packedColor(),
                gq.edgeVX(), gq.edgeVY(), gq.edgeVZ(), gq.packedLight(),
                gq.uvOriginU(), gq.uvOriginV(), gq.uvAxisUU(), gq.uvAxisUV(),
                gq.uvAxisVU(), gq.uvAxisVV(), gq.bakedShadeOrAux(), gq.auxFlags());
    }

    private static MaterialEntryLayout.MaterialEntry defaultSentinelMaterial() {
        return new MaterialEntryLayout.MaterialEntry(
                0, 0, MaterialEntryLayout.TINT_NONE, 0, 0,
                PackedTextureHandle.blockAtlas(), PackedTextureHandle.alphaNone(), 0);
    }

    private static void writeEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static void writeSectionsEntry(ZipOutputStream zos, List<ReproBundle.SectionSlice> sections) throws IOException {
        zos.putNextEntry(new ZipEntry(ENTRY_SECTIONS));
        DataOutputStream dos = new DataOutputStream(zos);
        dos.writeInt(sections.size());
        ByteBuffer gqBuf = ByteBuffer.allocate(GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer scBuf = ByteBuffer.allocate(StaticGeneralLodSidecarLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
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
            dos.writeInt(s.generalSidecars().size());
            for (StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc : s.generalSidecars()) {
                StaticGeneralLodSidecarLayout.writeTo(sc, scBuf, 0);
                dos.write(scBuf.array());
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
        DataInputStream dis = new DataInputStream(new java.io.ByteArrayInputStream(bytes));
        int count = dis.readInt();
        List<ReproBundle.SectionSlice> out = new ArrayList<>(count);
        byte[] gqRaw = new byte[GeneralQuadLayout.BYTE_SIZE];
        ByteBuffer gqBuf = ByteBuffer.wrap(gqRaw).order(ByteOrder.LITTLE_ENDIAN);
        byte[] scRaw = new byte[StaticGeneralLodSidecarLayout.BYTE_SIZE];
        ByteBuffer scBuf = ByteBuffer.wrap(scRaw).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            int compactedSlot = dis.readInt();
            int origSlot = dis.readInt();
            int sx = dis.readInt();
            int sy = dis.readInt();
            int sz = dis.readInt();
            int lodAndFlags = dis.readInt();
            int bLow = dis.readInt();
            int bHigh = dis.readInt();
            int vqCount = dis.readInt();
            List<QuadData> vqs = new ArrayList<>(vqCount);
            for (int j = 0; j < vqCount; j++) {
                vqs.add(QuadData.unpack(dis.readInt(), dis.readInt()));
            }
            int gqCount = dis.readInt();
            List<GeneralQuadLayout.GeneralQuad> gqs = new ArrayList<>(gqCount);
            for (int j = 0; j < gqCount; j++) {
                dis.readFully(gqRaw);
                gqs.add(GeneralQuadLayout.readFrom(gqBuf, 0));
            }
            int scCount = dis.readInt();
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> scs = new ArrayList<>(scCount);
            for (int j = 0; j < scCount; j++) {
                dis.readFully(scRaw);
                scs.add(StaticGeneralLodSidecarLayout.readFrom(scBuf, 0));
            }
            int lgLen = dis.readInt();
            byte[] lg = new byte[lgLen];
            dis.readFully(lg);
            int bpLen = dis.readInt();
            int[] bp = new int[bpLen];
            for (int j = 0; j < bpLen; j++) {
                bp[j] = dis.readInt();
            }
            out.add(new ReproBundle.SectionSlice(
                    compactedSlot, origSlot, sx, sy, sz, lodAndFlags, bLow, bHigh, vqs, gqs, scs, lg, bp));
        }
        return out;
    }

    private static void writeMaterialsEntry(ZipOutputStream zos, List<MaterialEntryLayout.MaterialEntry> mats) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(4 + mats.size() * MaterialEntryLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, mats.size());
        for (int i = 0; i < mats.size(); i++) {
            MaterialEntryLayout.writeTo(mats.get(i), buf, 4 + i * MaterialEntryLayout.BYTE_SIZE);
        }
        writeEntry(zos, ENTRY_MATERIALS, buf.array());
    }

    private static List<MaterialEntryLayout.MaterialEntry> readMaterials(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = buf.getInt(0);
        List<MaterialEntryLayout.MaterialEntry> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(MaterialEntryLayout.readFrom(buf, 4 + i * MaterialEntryLayout.BYTE_SIZE));
        }
        return out;
    }

    private static void writeVariantsEntry(ZipOutputStream zos, List<MaterialVariantLayout.MaterialVariant> vars) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(4 + vars.size() * MaterialVariantLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, vars.size());
        for (int i = 0; i < vars.size(); i++) {
            MaterialVariantLayout.writeTo(vars.get(i), buf, 4 + i * MaterialVariantLayout.BYTE_SIZE);
        }
        writeEntry(zos, ENTRY_VARIANTS, buf.array());
    }

    private static List<MaterialVariantLayout.MaterialVariant> readVariants(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = buf.getInt(0);
        List<MaterialVariantLayout.MaterialVariant> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(MaterialVariantLayout.readFrom(buf, 4 + i * MaterialVariantLayout.BYTE_SIZE));
        }
        return out;
    }

    private static void writeCutoutMasksEntry(ZipOutputStream zos, List<CutoutAlphaMaskLayout.CutoutAlphaMask> masks) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(4 + masks.size() * CutoutAlphaMaskLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, masks.size());
        for (int i = 0; i < masks.size(); i++) {
            CutoutAlphaMaskLayout.writeTo(masks.get(i), buf, 4 + i * CutoutAlphaMaskLayout.BYTE_SIZE);
        }
        writeEntry(zos, ENTRY_CUTOUT_MASKS, buf.array());
    }

    private static List<CutoutAlphaMaskLayout.CutoutAlphaMask> readCutoutMasks(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = buf.getInt(0);
        List<CutoutAlphaMaskLayout.CutoutAlphaMask> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(CutoutAlphaMaskLayout.readFrom(buf, 4 + i * CutoutAlphaMaskLayout.BYTE_SIZE));
        }
        return out;
    }

    private static void writeGeneralQuadsEntry(
            ZipOutputStream zos, String name, List<GeneralQuadLayout.GeneralQuad> quads) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(4 + quads.size() * GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, quads.size());
        for (int i = 0; i < quads.size(); i++) {
            GeneralQuadLayout.writeTo(quads.get(i), buf, 4 + i * GeneralQuadLayout.BYTE_SIZE);
        }
        writeEntry(zos, name, buf.array());
    }

    private static List<GeneralQuadLayout.GeneralQuad> readGeneralQuads(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = buf.getInt(0);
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
        String safeLabel = m.label().replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\n"
                + "  \"formatVersion\": " + m.formatVersion() + ",\n"
                + "  \"label\": \"" + safeLabel + "\",\n"
                + "  \"textureMode\": \"" + m.textureMode().name() + "\",\n"
                + "  \"hiZInitMode\": \"" + m.hiZInitMode().name() + "\",\n"
                + "  \"viewportWidth\": " + m.viewportWidth() + ",\n"
                + "  \"viewportHeight\": " + m.viewportHeight() + ",\n"
                + "  \"sectionCount\": " + m.sectionCount() + ",\n"
                + "  \"materialCount\": " + m.materialCount() + ",\n"
                + "  \"variantCount\": " + m.variantCount() + ",\n"
                + "  \"cutoutMaskCount\": " + m.cutoutMaskCount() + ",\n"
                + "  \"dynamicQuadCount\": " + m.dynamicQuadCount() + ",\n"
                + "  \"atlasWidth\": " + m.atlasWidth() + ",\n"
                + "  \"atlasHeight\": " + m.atlasHeight() + "\n"
                + "}\n";
    }

    private static ReproBundle.Manifest parseManifestJson(String json) {
        return new ReproBundle.Manifest(
                jsonInt(json, "formatVersion", ReproBundle.FORMAT_VERSION),
                jsonString(json, "label", "repro"),
                ReproBundle.TextureMode.valueOf(jsonString(json, "textureMode", "SCRUBBED_CI")),
                ReproBundle.HiZInitMode.valueOf(jsonString(json, "hiZInitMode", "SINGLE_FRAME_HIZ0")),
                jsonInt(json, "viewportWidth", 64),
                jsonInt(json, "viewportHeight", 64),
                jsonInt(json, "sectionCount", 0),
                jsonInt(json, "materialCount", 0),
                jsonInt(json, "variantCount", 0),
                jsonInt(json, "cutoutMaskCount", 0),
                jsonInt(json, "dynamicQuadCount", 0),
                jsonInt(json, "atlasWidth", 16),
                jsonInt(json, "atlasHeight", 16));
    }

    private static int jsonInt(String json, String key, int def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : def;
    }

    private static String jsonString(String json, String key, String def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : def;
    }
}
