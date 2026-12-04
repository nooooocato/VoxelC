package dev.voxelc.core.layout;

import dev.voxelc.api.contract.PackedTextureHandle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MaterialAndMaskLayoutsTest {

    @Test
    void materialEntryLayout32BytesWithCutoutMaskIdAtOffset28() {
        assertEquals(32, MaterialEntryLayout.BYTE_SIZE);
        assertEquals(16, MaterialEntryLayout.ALIGNMENT);
        assertEquals(65_536, MaterialEntryLayout.MAX_ENTRIES);
        assertEquals(0, MaterialEntryLayout.OFFSET_VARIANT_OFFSET);
        assertEquals(4, MaterialEntryLayout.OFFSET_VARIANT_COUNT);
        assertEquals(8, MaterialEntryLayout.OFFSET_TINT_TYPE);
        assertEquals(12, MaterialEntryLayout.OFFSET_FLAGS);
        assertEquals(16, MaterialEntryLayout.OFFSET_OVERLAY_MAT_ID);
        assertEquals(20, MaterialEntryLayout.OFFSET_COLOR_TEX_HANDLE);
        assertEquals(24, MaterialEntryLayout.OFFSET_ALPHA_TEX_HANDLE);
        assertEquals(28, MaterialEntryLayout.OFFSET_ANIM_AND_MACRO_ID);

        int flags = MaterialEntryLayout.packFlags(true, true, GeneralQuadLayout.ALPHA_CUTOFF_0_5, 0x3A);
        assertTrue(MaterialEntryLayout.isEmissive(flags));
        assertTrue(MaterialEntryLayout.isDoubleSided(flags));
        assertEquals(GeneralQuadLayout.ALPHA_CUTOFF_0_5, MaterialEntryLayout.alphaCutoffMode(flags));
        assertEquals(0x3A, MaterialEntryLayout.pbrMaterialClass(flags));
        assertEquals(0, MaterialEntryLayout.lightEmission(flags));

        int litFlags = MaterialEntryLayout.packFlags(false, false, GeneralQuadLayout.ALPHA_CUTOFF_NONE, 0x12, 9);
        assertEquals(9, MaterialEntryLayout.lightEmission(litFlags));
        assertEquals(0x12, MaterialEntryLayout.pbrMaterialClass(litFlags));

        PackedTextureHandle colorHandle = PackedTextureHandle.tierA(7, 1234);
        assertFalse(colorHandle.isTierB());
        assertEquals(7, colorHandle.tierAPoolId());
        assertEquals(1234, colorHandle.tierABaseLayer());
        assertEquals(colorHandle.wireBits(), MaterialEntryLayout.packTierAHandle(7, 1234));

        PackedTextureHandle alphaHandle = PackedTextureHandle.tierB(42);
        assertTrue(alphaHandle.isTierB());
        assertEquals(42, alphaHandle.tierBBindlessSlot());
        assertEquals(alphaHandle.wireBits(), MaterialEntryLayout.packTierBHandle(42));

        int animAndMacro = MaterialEntryLayout.packAnimAndMacroId(5, 17);
        assertEquals(5, MaterialEntryLayout.animSlot(animAndMacro));
        assertEquals(17, MaterialEntryLayout.macroMaskId(animAndMacro));

        MaterialEntryLayout.MaterialEntry entry = new MaterialEntryLayout.MaterialEntry(
                100, 4, MaterialEntryLayout.TINT_GRASS_SIDE, flags, 200, colorHandle, alphaHandle, animAndMacro
        );
        ByteBuffer buf = ByteBuffer.allocate(MaterialEntryLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        MaterialEntryLayout.writeTo(entry, buf, 0);
        assertEquals(colorHandle.wireBits(), buf.getInt(20));
        assertEquals(alphaHandle.wireBits(), buf.getInt(24));
        assertEquals(animAndMacro, buf.getInt(28));
        assertEquals(entry, MaterialEntryLayout.readFrom(buf, 0));

        assertThrows(IllegalArgumentException.class, () -> new MaterialEntryLayout.MaterialEntry(
                0, 1, 0, 0, 0, PackedTextureHandle.alphaNone(), PackedTextureHandle.alphaNone(), 0));
    }

    @Test
    void materialVariantLayout24BytesExactStride() {
        assertEquals(24, MaterialVariantLayout.BYTE_SIZE);
        assertEquals(8, MaterialVariantLayout.ALIGNMENT);
        assertEquals(262_144, MaterialVariantLayout.MAX_VARIANTS);
        assertEquals(0, MaterialVariantLayout.OFFSET_UV_MIN);
        assertEquals(8, MaterialVariantLayout.OFFSET_UV_MAX);
        assertEquals(16, MaterialVariantLayout.OFFSET_UV_TRANSFORM);
        assertEquals(20, MaterialVariantLayout.OFFSET_COLOR_TEX_HANDLE);

        int xform = MaterialVariantLayout.packUvTransform(3, true, true);
        assertEquals(3, MaterialVariantLayout.rot90(xform));
        assertTrue(MaterialVariantLayout.flipU(xform));
        assertTrue(MaterialVariantLayout.flipV(xform));

        PackedTextureHandle variantHandle = PackedTextureHandle.tierA(3, 99);
        MaterialVariantLayout.MaterialVariant variant = new MaterialVariantLayout.MaterialVariant(
                0.0625f, 0.125f, 0.125f, 0.1875f, xform, variantHandle
        );
        ByteBuffer buf = ByteBuffer.allocate(MaterialVariantLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        MaterialVariantLayout.writeTo(variant, buf, 0);
        assertEquals(xform, buf.getInt(16));
        assertEquals(variantHandle.wireBits(), buf.getInt(20));
        assertEquals(variant, MaterialVariantLayout.readFrom(buf, 0));

        assertThrows(IllegalArgumentException.class, () -> new MaterialVariantLayout.MaterialVariant(
                0f, 0f, 1f, 1f, 0, PackedTextureHandle.alphaNone()));
    }

    @Test
    void dynamicAnimFrameLayout32BytesAndSlotIndexing() {
        assertEquals(32, DynamicAnimFrameLayout.BYTE_SIZE);
        assertEquals(8, DynamicAnimFrameLayout.ALIGNMENT);
        assertEquals(0, DynamicAnimFrameLayout.OFFSET_UV_OFFSET_A);
        assertEquals(8, DynamicAnimFrameLayout.OFFSET_UV_OFFSET_B);
        assertEquals(16, DynamicAnimFrameLayout.OFFSET_UV_SIZE);
        assertEquals(24, DynamicAnimFrameLayout.OFFSET_BLEND_FACTOR);
        assertEquals(28, DynamicAnimFrameLayout.OFFSET_FLAGS);

        assertEquals(0, DynamicAnimFrameLayout.ssboIndexForAnimSlot(1));
        assertThrows(IllegalArgumentException.class, () -> DynamicAnimFrameLayout.ssboIndexForAnimSlot(0));

        int flags = DynamicAnimFrameLayout.FLAG_INTERPOLATE_ENABLED | DynamicAnimFrameLayout.FLAG_LAB_PBR_SYNC;
        DynamicAnimFrameLayout.DynamicAnimFrame frame = new DynamicAnimFrameLayout.DynamicAnimFrame(
                0.0f, 0.0625f, 0.0f, 0.125f, 0.0625f, 0.0625f, 0.5f, flags
        );
        assertFalse(frame.isLayerMode());
        ByteBuffer buf = ByteBuffer.allocate(DynamicAnimFrameLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        DynamicAnimFrameLayout.writeTo(frame, buf, 0);
        assertEquals(0.5f, buf.getFloat(24));
        assertEquals(flags, buf.getInt(28));
        assertEquals(frame, DynamicAnimFrameLayout.readFrom(buf, 0));

        DynamicAnimFrameLayout.DynamicAnimFrame layerFrame =
                DynamicAnimFrameLayout.DynamicAnimFrame.ofLayerMode(3, 4, 0.75f, true, false);
        assertTrue(layerFrame.isLayerMode());
        assertEquals(3, layerFrame.layerOffsetA());
        assertEquals(4, layerFrame.layerOffsetB());
        DynamicAnimFrameLayout.writeTo(layerFrame, buf, 0);
        assertEquals(3, buf.getInt(DynamicAnimFrameLayout.OFFSET_UV_OFFSET_A));
        assertEquals(4, buf.getInt(DynamicAnimFrameLayout.OFFSET_UV_OFFSET_B));
        DynamicAnimFrameLayout.DynamicAnimFrame decodedLayer = DynamicAnimFrameLayout.readFrom(buf, 0);
        assertEquals(layerFrame, decodedLayer);
        assertEquals(3, decodedLayer.layerOffsetA());
        assertEquals(4, decodedLayer.layerOffsetB());

        // Verify subnormal integer bit patterns (1 .. 0x007F_FFFF) are stored as raw int bits, never float-typed components.
        assertEquals(int.class, DynamicAnimFrameLayout.DynamicAnimFrame.class.getRecordComponents()[0].getType(),
                "DynamicAnimFrame offset components must be raw int bits to avoid IEEE-754 subnormal FTZ");
        DynamicAnimFrameLayout.DynamicAnimFrame maxSubnormal =
                DynamicAnimFrameLayout.DynamicAnimFrame.ofLayerMode(1, 0x007F_FFFF, 0.5f, true, false);
        DynamicAnimFrameLayout.writeTo(maxSubnormal, buf, 0);
        assertEquals(1, buf.getInt(0));
        assertEquals(0x007F_FFFF, buf.getInt(8));
        assertEquals(maxSubnormal, DynamicAnimFrameLayout.readFrom(buf, 0));
    }

    @Test
    void macroMaskHeaderLayout16BytesRoundTrip() {
        assertEquals(16, MacroMaskHeaderLayout.BYTE_SIZE);
        assertEquals(4, MacroMaskHeaderLayout.ALIGNMENT);
        assertEquals(0, MacroMaskHeaderLayout.OFFSET_WORD_OFFSET);
        assertEquals(4, MacroMaskHeaderLayout.OFFSET_GRID_W);
        assertEquals(8, MacroMaskHeaderLayout.OFFSET_GRID_H);
        assertEquals(12, MacroMaskHeaderLayout.OFFSET_MAX_MIP_THRESHOLD);

        MacroMaskHeaderLayout.MacroMaskHeader header = new MacroMaskHeaderLayout.MacroMaskHeader(128, 8, 8, 1);
        ByteBuffer buf = ByteBuffer.allocate(MacroMaskHeaderLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        MacroMaskHeaderLayout.writeTo(header, buf, 0);
        assertEquals(128, buf.getInt(0));
        assertEquals(8, buf.getInt(4));
        assertEquals(8, buf.getInt(8));
        assertEquals(1, buf.getInt(12));
        assertEquals(header, MacroMaskHeaderLayout.readFrom(buf, 0));
    }

    @Test
    void cutoutAlphaMask64BytesBitIndexingAndConservativeClassification() {
        assertEquals(64, CutoutAlphaMaskLayout.BYTE_SIZE);
        assertEquals(4, CutoutAlphaMaskLayout.ALIGNMENT);
        assertEquals(4_096, CutoutAlphaMaskLayout.MAX_MASKS);
        assertEquals(0, CutoutAlphaMaskLayout.OFFSET_OPAQUE_BITS);
        assertEquals(32, CutoutAlphaMaskLayout.OFFSET_EMPTY_BITS);

        assertEquals(0, CutoutAlphaMaskLayout.bitIndex(0, 0));
        assertEquals(15, CutoutAlphaMaskLayout.bitIndex(15, 0));
        assertEquals(16, CutoutAlphaMaskLayout.bitIndex(0, 1));
        assertEquals(255, CutoutAlphaMaskLayout.bitIndex(15, 15));

        int[] opaque = new int[8];
        int[] empty = new int[8];
        // Cell (3, 0) -> bit 3 -> word 0, bit 3: OPAQUE
        opaque[0] |= 1 << 3;
        // Cell (5, 2) -> bit 37 -> word 1, bit 5: EMPTY
        empty[1] |= 1 << 5;
        // Cell (15, 15) -> bit 255 -> word 7, bit 31: OPAQUE
        opaque[7] |= 1 << 31;

        CutoutAlphaMaskLayout.CutoutAlphaMask mask = new CutoutAlphaMaskLayout.CutoutAlphaMask(opaque, empty);
        assertEquals(CutoutAlphaMaskLayout.MaskClassification.OPAQUE, mask.classifyCell(3, 0));
        assertEquals(CutoutAlphaMaskLayout.MaskClassification.EMPTY, mask.classifyCell(5, 2));
        assertEquals(CutoutAlphaMaskLayout.MaskClassification.OPAQUE, mask.classifyCell(15, 15));
        assertEquals(CutoutAlphaMaskLayout.MaskClassification.INDETERMINATE, mask.classifyCell(0, 0));
        assertFalse(mask.isFullHitRate());

        ByteBuffer buf = ByteBuffer.allocate(CutoutAlphaMaskLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        CutoutAlphaMaskLayout.writeTo(mask, buf, 0);
        assertEquals(1 << 3, buf.getInt(0));
        assertEquals(1 << 31, buf.getInt(28));
        assertEquals(1 << 5, buf.getInt(36));
        assertEquals(mask, CutoutAlphaMaskLayout.readFrom(buf, 0));

        // Overlap between opaqueBits and emptyBits must be rejected
        int[] badEmpty = new int[8];
        badEmpty[0] = 1 << 3;
        assertThrows(IllegalArgumentException.class,
                () -> new CutoutAlphaMaskLayout.CutoutAlphaMask(opaque, badEmpty));

        // Vanilla 16x16 full hit-rate check: opaque | empty == all 1s
        int[] vanillaOpaque = new int[8];
        int[] vanillaEmpty = new int[8];
        for (int i = 0; i < 8; i++) {
            vanillaOpaque[i] = 0x55555555;
            vanillaEmpty[i] = 0xAAAAAAAA;
        }
        CutoutAlphaMaskLayout.CutoutAlphaMask vanillaMask =
                new CutoutAlphaMaskLayout.CutoutAlphaMask(vanillaOpaque, vanillaEmpty);
        assertTrue(vanillaMask.isFullHitRate());
        assertEquals(0.5f, vanillaMask.opaqueRatio(), 1e-6f);

        // Empty mask -> 0.0, full-opaque mask -> 1.0
        int[] allZero = new int[8];
        int[] allOnes = new int[8];
        java.util.Arrays.fill(allOnes, -1);
        assertEquals(0.0f, new CutoutAlphaMaskLayout.CutoutAlphaMask(allZero, allOnes).opaqueRatio(), 1e-6f);
        assertEquals(1.0f, new CutoutAlphaMaskLayout.CutoutAlphaMask(allOnes, allZero).opaqueRatio(), 1e-6f);
    }

    @Test
    void cutoutAlphaMaskRegistryExposesOpaqueRatioInO1() {
        dev.voxelc.core.material.CutoutAlphaMaskRegistry registry =
                new dev.voxelc.core.material.CutoutAlphaMaskRegistry();
        assertEquals(0.0f, registry.opaqueRatio(0), 1e-6f);
        assertEquals(0.0f, registry.opaqueRatio(99), 1e-6f);

        // High-fill leaf mask: 160 / 256 = 0.625 >= 0.55
        byte[] leafAlpha = new byte[256];
        for (int i = 0; i < 160; i++) {
            leafAlpha[i] = (byte) 0xFF;
        }
        int leafId = registry.registerOrGet("minecraft:block/oak_leaves", GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                16, 16, leafAlpha, false);
        assertTrue(leafId > 0);
        assertEquals(160f / 256f, registry.opaqueRatio(leafId), 1e-6f);
        assertTrue(registry.opaqueRatio(leafId) >= 0.55f);

        // Low-fill glass/bars mask: 40 / 256 = 0.15625 < 0.55
        byte[] glassAlpha = new byte[256];
        for (int i = 0; i < 40; i++) {
            glassAlpha[i] = (byte) 0xFF;
        }
        int glassId = registry.registerOrGet("minecraft:block/glass", GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                16, 16, glassAlpha, false);
        assertTrue(glassId > 0);
        assertEquals(40f / 256f, registry.opaqueRatio(glassId), 1e-6f);
        assertTrue(registry.opaqueRatio(glassId) < 0.55f);
    }
}
