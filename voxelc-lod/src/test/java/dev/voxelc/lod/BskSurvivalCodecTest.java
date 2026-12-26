package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.AllocationAssertions;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L0 &amp; L2 tests for {@link BskSurvivalCodec}: logarithmic {@code u8 dSurv} round-trip across
 * {@code packedColor.A} (non-translucent) and {@code packedLight[31:24]} (cardinal translucent),
 * {@code O(n + 256)} descending counting sort, {@code SectionMeta.reserved.x} packing, and {@code 0
 * B} steady-state heap allocation.
 */
final class BskSurvivalCodecTest {

    @Test
    void logarithmicSurvivalKeyRoundTripsMonotonicallyAcrossFullRange() {
        assertEquals(BskSurvivalCodec.KEY_CULLED, BskSurvivalCodec.encodeMeters(0.0f));
        assertEquals(BskSurvivalCodec.KEY_CULLED, BskSurvivalCodec.encodeMeters(-5.0f));
        assertEquals(
                BskSurvivalCodec.KEY_ALWAYS_KEEP,
                BskSurvivalCodec.encodeMeters(Float.POSITIVE_INFINITY));
        assertEquals(0.0f, BskSurvivalCodec.decodeMeters(0), 1e-6f);
        assertEquals(Float.POSITIVE_INFINITY, BskSurvivalCodec.decodeMeters(255));

        float prev = 0.0f;
        for (int k = 1; k <= 254; k++) {
            float d = BskSurvivalCodec.decodeMeters(k);
            assertTrue(d > prev, "Decoded survival meters must be strictly increasing at key=" + k);
            prev = d;
        }
        assertEquals(512.0f, BskSurvivalCodec.decodeMeters(254), 1e-3f);

        for (float d :
                new float[] {4.0f, 16.0f, 32.0f, 48.0f, 52.0f, 80.0f, 128.0f, 192.0f, 384.0f}) {
            int k = BskSurvivalCodec.encodeMeters(d);
            float decoded = BskSurvivalCodec.decodeMeters(k);
            assertTrue(
                    Math.abs(decoded - d) / d <= 0.02f,
                    "Logarithmic step error > 2% for d="
                            + d
                            + " (key="
                            + k
                            + ", decoded="
                            + decoded
                            + ")");
        }
    }

    @Test
    void
            packsKeyIntoPackedColorAlphaForNonTranslucentAndPackedLightTopByteForCardinalTranslucent() {
        int opaqueMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_OPAQUE,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        false,
                        false,
                        0,
                        true,
                        false,
                        7);
        int cutoutMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        true,
                        false,
                        9);
        int cardinalTransMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        false,
                        false,
                        2,
                        true,
                        false,
                        11);
        int octTransMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false,
                        false,
                        false,
                        false,
                        GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                        true,
                        false,
                        11);

        int key50 = BskSurvivalCodec.encodeMeters(50.0f);
        GeneralQuadLayout.GeneralQuad opaqueQ =
                BskSurvivalCodec.withKey(makeQuad(opaqueMeta, 0xFF112233, 0x80800005), 180);
        assertEquals(180, BskSurvivalCodec.unpackKey(opaqueQ));
        assertEquals(0x112233, opaqueQ.packedColor() & 0x00FFFFFF);
        assertEquals(0x80800005, opaqueQ.packedLight());

        GeneralQuadLayout.GeneralQuad cutoutQ =
                BskSurvivalCodec.withKey(makeQuad(cutoutMeta, 0xFF445566, 0xABCD0012), 140);
        assertEquals(140, BskSurvivalCodec.unpackKey(cutoutQ));
        assertEquals(0x445566, cutoutQ.packedColor() & 0x00FFFFFF);
        assertEquals(
                0xABCD0012,
                cutoutQ.packedLight(),
                "Non-translucent oct16 normal must remain untouched");

        GeneralQuadLayout.GeneralQuad cardinalTransQ =
                BskSurvivalCodec.withKey(
                        makeQuad(cardinalTransMeta, 0x99778899, 0xFF800001), key50);
        assertEquals(key50, BskSurvivalCodec.unpackKey(cardinalTransQ));
        assertEquals(
                0x99778899,
                cardinalTransQ.packedColor(),
                "Cardinal translucent vertex alpha in packedColor.A must stay untouched");
        assertEquals(0x00800001, cardinalTransQ.packedLight() & 0x00FFFFFF);

        GeneralQuadLayout.GeneralQuad octTransQ =
                BskSurvivalCodec.withKey(makeQuad(octTransMeta, 0x88AABBCC, 0x12340001), key50);
        assertEquals(
                BskSurvivalCodec.KEY_ALWAYS_KEEP,
                BskSurvivalCodec.unpackKey(octTransQ),
                "Non-cardinal translucent quads must stay always-keep without corrupting oct16 or alpha");
        assertEquals(0x88AABBCC, octTransQ.packedColor());
        assertEquals(0x12340001, octTransQ.packedLight());
    }

    @Test
    void countingSortOrdersDescendingAndPacksSectionMetaReservedX() {
        int cutoutMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        0,
                        true,
                        false,
                        1);
        int cardinalTransMeta =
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
                        2);

        List<GeneralQuadLayout.GeneralQuad> quads =
                new ArrayList<>(
                        List.of(
                                BskSurvivalCodec.withKey(makeQuad(cutoutMeta, 0xFF000001, 0), 80),
                                BskSurvivalCodec.withKey(makeQuad(cutoutMeta, 0xFF000002, 0), 255),
                                BskSurvivalCodec.withKey(
                                        makeQuad(cardinalTransMeta, 0x80000003, 0xFF000001), 160),
                                BskSurvivalCodec.withKey(makeQuad(cutoutMeta, 0xFF000004, 0), 254),
                                BskSurvivalCodec.withKey(makeQuad(cutoutMeta, 0xFF000005, 0), 255),
                                BskSurvivalCodec.withKey(makeQuad(cutoutMeta, 0xFF000006, 0), 80)));

        assertFalse(
                BskSurvivalCodec.computeBounds(quads).valid(),
                "Unsorted list must report invalid bounds");
        SectionMetaLayout.Stream1Bounds bounds = BskSurvivalCodec.sortDescendingInPlace(quads);
        assertTrue(bounds.valid());
        assertEquals(2, BskSurvivalCodec.unpackAlwaysCount(bounds.boundsLow()));
        assertEquals(254, BskSurvivalCodec.unpackMaxFiniteKey(bounds.boundsLow()));
        assertEquals(0, bounds.boundsHigh());

        int[] expectedKeys = {255, 255, 254, 160, 80, 80};
        for (int i = 0; i < expectedKeys.length; i++) {
            assertEquals(expectedKeys[i], BskSurvivalCodec.unpackKey(quads.get(i)), "index=" + i);
        }
        // Stability preserved within equal keys
        assertEquals(0x000002, quads.get(0).packedColor() & 0x00FFFFFF);
        assertEquals(0x000005, quads.get(1).packedColor() & 0x00FFFFFF);
        assertEquals(0x000001, quads.get(4).packedColor() & 0x00FFFFFF);
        assertEquals(0x000006, quads.get(5).packedColor() & 0x00FFFFFF);
        assertEquals(bounds, SectionMetaLayout.computeSortedBounds(quads));
    }

    @Test
    @Tag("integration")
    void countingSortAllocatesZeroHeapBytesInSteadyState() {
        int cutoutMeta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        0,
                        true,
                        false,
                        1);
        List<GeneralQuadLayout.GeneralQuad> template = new ArrayList<>(256);
        for (int i = 0; i < 256; i++) {
            int key = (i % 5 == 0) ? 255 : (1 + ((i * 73) % 254));
            template.add(BskSurvivalCodec.withKey(makeQuad(cutoutMeta, 0xFF112233, 0), key));
        }
        List<GeneralQuadLayout.GeneralQuad> work = new ArrayList<>(template);
        AllocationAssertions.assertZeroAllocations(
                200,
                50,
                () -> {
                    for (int i = 0; i < 256; i++) {
                        work.set(i, template.get(i));
                    }
                    BskSurvivalCodec.sortDescendingInPlacePacked(work);
                },
                "BskSurvivalCodec O(n+256) descending counting sort");
    }

    private static GeneralQuadLayout.GeneralQuad makeQuad(int meta, int color, int light) {
        return new GeneralQuadLayout.GeneralQuad(
                0f,
                0f,
                0f,
                meta,
                1f,
                0f,
                0f,
                color,
                0f,
                1f,
                0f,
                light,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0);
    }
}
