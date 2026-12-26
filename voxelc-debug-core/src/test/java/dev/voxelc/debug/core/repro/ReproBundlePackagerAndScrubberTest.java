package dev.voxelc.debug.core.repro;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red/Green TDD test suite for {@link ReproBundleCodec} and {@link ProprietaryTextureScrubber}:
 * validates compact remapping of sparse ownerSlots/materials/variants/masks, deterministic Hi-Z
 * metadata, {@code SCRUBBED_CI} 100% proprietary RGB erasure preserving exact alpha &amp; 2-bit
 * {@code MacroMaskHeader}, and ZIP archive round-trip fidelity.
 */
final class ReproBundlePackagerAndScrubberTest {

    @TempDir Path tempDir;

    @Test
    void compactsSparseOwnerSlotsMaterialsVariantsMasksAndRoundTripsZip() throws Exception {
        // Build sparse input: ownerSlot=4147, materialId=335 (variantOffset=500, count=2,
        // macroMaskId=9)
        QuadData vq =
                new QuadData(1, 2, 3, 2, 1, QuadDirection.UP, 3, 3, 3, 3, true, 335, false, 7);
        int gqMeta =
                GeneralQuadLayout.LAYER_CUTOUT
                        | (GeneralQuadLayout.ALPHA_CUTOFF_0_5 << 2)
                        | (335 << GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT);
        GeneralQuadLayout.GeneralQuad gq =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        gqMeta,
                        1f,
                        0f,
                        0f,
                        0xFFFFFFFF,
                        0f,
                        1f,
                        0f,
                        0,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0,
                        0);

        MaterialEntryLayout.MaterialEntry mat335 =
                new MaterialEntryLayout.MaterialEntry(
                        500,
                        2,
                        MaterialEntryLayout.TINT_GRASS,
                        MaterialEntryLayout.FLAG_EMISSIVE,
                        0,
                        PackedTextureHandle.blockAtlas(),
                        PackedTextureHandle.alphaNone(),
                        (9 << 16));
        MaterialVariantLayout.MaterialVariant v500 =
                new MaterialVariantLayout.MaterialVariant(
                        0.0f, 0.0f, 0.5f, 0.5f, 0, PackedTextureHandle.blockAtlas());
        MaterialVariantLayout.MaterialVariant v501 =
                new MaterialVariantLayout.MaterialVariant(
                        0.5f, 0.0f, 1.0f, 0.5f, 1, PackedTextureHandle.blockAtlas());

        int[] maskWords = new int[] {0x55550000};
        MacroMaskHeaderLayout.MacroMaskEntry mask9 =
                new MacroMaskHeaderLayout.MacroMaskEntry(
                        new MacroMaskHeaderLayout.MacroMaskHeader(42, 4, 4, 1), maskWords);

        // Proprietary 16x16 texture with distinct RGB values and mixed cutout/translucent alpha
        byte[] proprietaryAtlas = new byte[16 * 16 * 4];
        for (int i = 0; i < 256; i++) {
            proprietaryAtlas[i * 4] = (byte) ((i * 7 + 31) & 0xFF);
            proprietaryAtlas[i * 4 + 1] = (byte) ((i * 13 + 53) & 0xFF);
            proprietaryAtlas[i * 4 + 2] = (byte) ((i * 29 + 97) & 0xFF);
            proprietaryAtlas[i * 4 + 3] = (byte) (i < 128 ? 255 : (i < 192 ? 0 : 128));
        }

        byte[] uFrame = new byte[FrameUniformsLayout.BYTE_SIZE];
        byte[] uShading = new byte[ShadingUniformsLayout.BYTE_SIZE];
        byte[] uSky = new byte[SkyAndCloudUniformsLayout.BYTE_SIZE];
        byte[] lightGrid = new byte[SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION];
        lightGrid[42] = (byte) 0xF8;
        int[] biomePalette = new int[256];
        biomePalette[7] = 0xFF6A7039;

        ReproBundleCodec.RawCaptureInput raw =
                new ReproBundleCodec.RawCaptureInput(
                        "sparse_compact_test",
                        ReproBundle.TextureMode.SCRUBBED_CI,
                        ReproBundle.HiZInitMode.TWO_FRAME_WARMUP,
                        64,
                        64,
                        uFrame,
                        uShading,
                        uSky,
                        List.of(
                                new ReproBundleCodec.RawSectionInput(
                                        4147,
                                        -7,
                                        7,
                                        -4,
                                        SectionMetaLayout.FLAG_ACTIVE,
                                        0,
                                        List.of(vq),
                                        List.of(gq),
                                        lightGrid,
                                        biomePalette)),
                        Map.of(335, mat335),
                        Map.of(500, v500, 501, v501),
                        Map.of(9, mask9),
                        List.of(),
                        proprietaryAtlas,
                        16,
                        16);

        ReproBundle.ReproBundleData compacted = ReproBundleCodec.compactAndBuild(raw);
        assertEquals(ReproBundle.TextureMode.SCRUBBED_CI, compacted.manifest().textureMode());
        assertEquals(ReproBundle.HiZInitMode.TWO_FRAME_WARMUP, compacted.manifest().hiZInitMode());
        assertEquals(1, compacted.sections().size());
        assertEquals(
                0,
                compacted.sections().getFirst().compactedSlot(),
                "Sparse slot 4147 must compact to 0");

        // Verify materialId=335 compacted to index 1 (slot 0 reserved as sentinel) and
        // variantOffset compacted to 0/1
        QuadData remappedVq = compacted.sections().getFirst().voxelQuads().getFirst();
        int newMatId = remappedVq.materialId();
        assertTrue(newMatId >= 0 && newMatId < compacted.materials().size());
        GeneralQuadLayout.GeneralQuad remappedGq =
                compacted.sections().getFirst().generalQuads().getFirst();
        int gqMatId =
                (remappedGq.packedMeta() >>> GeneralQuadLayout.MATERIAL_OR_TEX_SLOT_SHIFT) & 0xFFFF;
        assertEquals(
                newMatId,
                gqMatId,
                "Stream 0 and Stream 1 quads must share the same compacted materialId");

        MaterialEntryLayout.MaterialEntry remappedMat = compacted.materials().get(newMatId);
        assertEquals(2, remappedMat.variantCount());
        assertTrue(
                remappedMat.variantOffset() + remappedMat.variantCount()
                        <= compacted.variants().size());
        int remappedMaskId = (remappedMat.animAndMacroId() >>> 16) & 0xFFFF;
        assertEquals(1, remappedMaskId, "Sparse maskId=9 must compact to 1-based index 1");
        assertEquals(
                0,
                compacted.cutoutMasks().getFirst().header().wordOffset(),
                "Compacted macro mask header wordOffset must be rebased to 0");
        assertArrayEquals(maskWords, compacted.cutoutMasks().getFirst().words());

        // Verify SCRUBBED_CI 100% erases proprietary RGB while preserving exact alpha channel
        assertTrue(
                ProprietaryTextureScrubber.verifyExactAlphaPreserved(
                        proprietaryAtlas, compacted.atlasRgbaBytes()));
        assertFalse(
                Arrays.equals(proprietaryAtlas, compacted.atlasRgbaBytes()),
                "SCRUBBED_CI must erase proprietary RGB texels");

        // Round-trip write & read .voxelc-repro ZIP archive
        Path archive = tempDir.resolve("sparse_compact_test.voxelc-repro");
        ReproBundleCodec.writeArchive(compacted, archive);
        assertTrue(Files.isRegularFile(archive));
        assertTrue(Files.size(archive) < 128_000, "Compacted archive must stay compact");

        ReproBundle.ReproBundleData reloaded = ReproBundleCodec.readArchive(archive);
        assertEquals(compacted.manifest(), reloaded.manifest());
        assertEquals(1, reloaded.sections().size());
        assertEquals(remappedVq, reloaded.sections().getFirst().voxelQuads().getFirst());
        assertArrayEquals(compacted.atlasRgbaBytes(), reloaded.atlasRgbaBytes());
        assertEquals((byte) 0xF8, reloaded.sections().getFirst().lightGrid()[42]);
        assertEquals(
                0,
                remappedMat.animAndMacroId() & 0xFFFF,
                "Compacted repro materials must zero out unserialized animSlot bits");
    }

    @Test
    void rejectsTraversalUnknownEntriesTruncatedCountsAndNegativeDimensions(@TempDir Path tempDir)
            throws Exception {
        // 1. Disallowed entry path traversal in ZIP
        Path badEntryZip = tempDir.resolve("bad_entry.voxelc-repro");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(badEntryZip))) {
            zos.putNextEntry(new ZipEntry("../evil.txt"));
            zos.write("x".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThrows(IOException.class, () -> ReproBundleCodec.readArchive(badEntryZip));

        // 2. Negative / absurd binary element count in materials.bin
        Path badCountZip = tempDir.resolve("bad_count.voxelc-repro");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(badCountZip))) {
            String manifest =
                    """
                    {"formatVersion":1,"label":"bad","textureMode":"SCRUBBED_CI","hiZInitMode":"SINGLE_FRAME_HIZ0",
                    "viewportWidth":16,"viewportHeight":16,"sectionCount":0,"materialCount":1,"variantCount":0,
                    "cutoutMaskCount":0,"dynamicQuadCount":0,"atlasWidth":16,"atlasHeight":16}
                    """;
            writeZip(zos, "manifest.json", manifest.getBytes(StandardCharsets.UTF_8));
            writeZip(zos, "u_frame.bin", new byte[FrameUniformsLayout.BYTE_SIZE]);
            writeZip(zos, "u_shading.bin", new byte[ShadingUniformsLayout.BYTE_SIZE]);
            writeZip(zos, "sections.bin", new byte[] {0, 0, 0, 0});
            // Claim 500_000 materials in a 4-byte entry
            byte[] bogus =
                    ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(500_000).array();
            writeZip(zos, "materials.bin", bogus);
            writeZip(zos, "variants.bin", new byte[] {0, 0, 0, 0});
            writeZip(zos, "cutout_masks.bin", new byte[] {0, 0, 0, 0});
            writeZip(zos, "dynamic_quads.bin", new byte[] {0, 0, 0, 0});
        }
        assertThrows(IOException.class, () -> ReproBundleCodec.readArchive(badCountZip));

        // 3. Negative dimensions in ProprietaryTextureScrubber
        assertThrows(
                IllegalArgumentException.class,
                () -> ProprietaryTextureScrubber.scrubRgba8(new byte[0], -4, 4, 1));
    }

    @Test
    void preservesTranslucentNoZeroAlphaTagWhenRemappingBakedVertexLightStream1Quads(
            @TempDir Path tempDir) throws Exception {
        int meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        false,
                        false,
                        1,
                        true,
                        false,
                        1);
        int packedLight = (0x1234 << 16) | GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG;
        GeneralQuadLayout.GeneralQuad translucentQuad =
                new GeneralQuadLayout.GeneralQuad(
                        0f,
                        0f,
                        0f,
                        meta,
                        1f,
                        0f,
                        0f,
                        0x80FFFFFF,
                        0f,
                        0f,
                        1f,
                        packedLight,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        0xFFFFFFFF,
                        0xFFFFFFFF);
        MaterialEntryLayout.MaterialEntry mat =
                new MaterialEntryLayout.MaterialEntry(
                        0,
                        1,
                        MaterialEntryLayout.TINT_NONE,
                        0,
                        0,
                        PackedTextureHandle.blockAtlas(),
                        PackedTextureHandle.alphaNone(),
                        0);
        MaterialVariantLayout.MaterialVariant var0 =
                new MaterialVariantLayout.MaterialVariant(
                        0f, 0f, 1f, 1f, 0, PackedTextureHandle.blockAtlas());

        ReproBundleCodec.RawCaptureInput raw =
                new ReproBundleCodec.RawCaptureInput(
                        "translucent-tag",
                        ReproBundle.TextureMode.SCRUBBED_CI,
                        ReproBundle.HiZInitMode.SINGLE_FRAME_HIZ0,
                        16,
                        16,
                        new byte[FrameUniformsLayout.BYTE_SIZE],
                        new byte[ShadingUniformsLayout.BYTE_SIZE],
                        new byte[0],
                        List.of(
                                new ReproBundleCodec.RawSectionInput(
                                        0,
                                        0,
                                        0,
                                        0,
                                        0,
                                        0,
                                        0,
                                        List.of(),
                                        List.of(translucentQuad),
                                        new byte[SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION],
                                        new int[256])),
                        Map.of(1, mat),
                        Map.of(0, var0),
                        Map.of(),
                        List.of(),
                        new byte[16 * 16 * 4],
                        16,
                        16);

        Path archive = tempDir.resolve("translucent_tag.voxelc-repro");
        ReproBundle.ReproBundleData compacted = ReproBundleCodec.compactAndBuild(raw);
        ReproBundleCodec.writeArchive(compacted, archive);
        ReproBundle.ReproBundleData reloaded = ReproBundleCodec.readArchive(archive);
        GeneralQuadLayout.GeneralQuad remapped =
                reloaded.sections().getFirst().generalQuads().getFirst();
        assertEquals(
                GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG,
                remapped.packedLight() & 0xFFFF,
                "Translucent Stream 1 quads must preserve TRANSLUCENT_NO_ZERO_ALPHA_TAG in packedLight[15:0]");
    }

    @Test
    void exhaustiveEngineGraphResourceArchiveMappingCoversAllSet0AndMapsSet1ToNull() {
        Set<String> nonNullEntries = new LinkedHashSet<>();
        for (EngineGraphResource res : EngineGraphResource.values()) {
            String entry = ReproBundleCodec.archiveEntryFor(res);
            if (!res.isSet0Global()) {
                assertNull(
                        entry, "Set 1 transient resource must map to null archive entry: " + res);
            } else if (res == EngineGraphResource.LIGHTMAP
                    || res == EngineGraphResource.DYNAMIC_ANIM_FRAMES
                    || res == EngineGraphResource.CLIPMAP_VOLUME_3D
                    || res == EngineGraphResource.CLIPMAP_VOLUME_3D_MAX
                    || res == EngineGraphResource.SECTION_VISIBLE_BITS) {
                assertNull(
                        entry,
                        "Replay-synthesized Set 0 resource must map to null archive entry: " + res);
            } else {
                assertNotNull(entry, "Persisted Set 0 resource must map to a ZIP entry: " + res);
                nonNullEntries.add(entry);
            }
        }
        assertEquals(
                Set.of(
                        "u_frame.bin",
                        "u_shading.bin",
                        "u_sky.bin",
                        "sections.bin",
                        "materials.bin",
                        "variants.bin",
                        "cutout_masks.bin",
                        "dynamic_quads.bin",
                        "atlas_rgba8.bin"),
                nonNullEntries);
    }

    private static void writeZip(ZipOutputStream zos, String name, byte[] data) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }
}
