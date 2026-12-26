package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.Oct16NormalCodec;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link Oct16NormalCodec}, sidecar-free {@link Stream1QuadList}, and {@link
 * Stream1QuadEncoder#sortBySurvivalOrder}.
 */
final class Oct16NormalCodecAndStream1QuadListTest {

    @Test
    void oct16NormalCodecEncodesCardinalDiagonalNegativeZAndDegenerateVectors() {
        // +Z maps to (0, 0) -> (128, 128)
        int plusZ = Oct16NormalCodec.encodeOct16(0f, 0f, 1f);
        assertEquals(128, Oct16NormalCodec.octX(plusZ));
        assertEquals(128, Oct16NormalCodec.octY(plusZ));

        // +X maps to (+1, 0) -> (255, 128)
        int plusX = Oct16NormalCodec.encodeOct16(1f, 0f, 0f);
        assertEquals(255, Oct16NormalCodec.octX(plusX));
        assertEquals(128, Oct16NormalCodec.octY(plusX));

        // -Y maps to (0, -1) -> (128, 0)
        int minusY = Oct16NormalCodec.encodeOct16(0f, -1f, 0f);
        assertEquals(128, Oct16NormalCodec.octX(minusY));
        assertEquals(0, Oct16NormalCodec.octY(minusY));

        // -Z wraps to outer corner (255, 255)
        int minusZ = Oct16NormalCodec.encodeOct16(0f, 0f, -1f);
        assertEquals(255, Oct16NormalCodec.octX(minusZ));
        assertEquals(255, Oct16NormalCodec.octY(minusZ));

        // Degenerate zero vector returns CENTER_OCT16
        assertEquals(Oct16NormalCodec.CENTER_OCT16, Oct16NormalCodec.encodeOct16(0f, 0f, 0f));

        // Cross product (+X) x (+Y) == (+Z)
        assertEquals(plusZ, Oct16NormalCodec.encodeOct16FromEdges(1f, 0f, 0f, 0f, 1f, 0f));
    }

    @Test
    void stream1QuadListAndSurvivalOrderIntegrationCleanWithoutSidecars() {
        GeneralQuadLayout.GeneralQuad protectedQuad = makeQuad(0f, 1.0f, true, 0xFF);
        GeneralQuadLayout.GeneralQuad clutterQuad = makeQuad(1f, 0.1f, false, 64);

        assertSame(Stream1QuadList.EMPTY, Stream1QuadList.of(List.of()));
        assertSame(Stream1QuadList.EMPTY, Stream1QuadList.builder().build());

        // Unsorted (finite dSurv=64 before always-keep dSurv=255) -> computeSortedBounds reports
        // invalid
        Stream1QuadList unsorted =
                Stream1QuadList.builder().add(clutterQuad).add(protectedQuad).build();
        assertEquals(2, unsorted.size());
        assertFalse(unsorted.computeSortedBounds().valid());

        List<GeneralQuadLayout.GeneralQuad> mutable = new ArrayList<>(unsorted.quads());
        Stream1QuadEncoder.sortBySurvivalOrder(mutable);
        Stream1QuadList sorted = Stream1QuadList.of(mutable);
        assertEquals(2, sorted.size());
        assertEquals(protectedQuad, sorted.quad(0));
        assertEquals(clutterQuad, sorted.quad(1));

        SectionMetaLayout.Stream1Bounds bounds = sorted.computeSortedBounds();
        assertTrue(bounds.valid());
        assertEquals(1, bounds.boundsLow() & 0xFFFF);
        assertEquals(64, (bounds.boundsLow() >>> 16) & 0xFF);
        assertEquals(0, bounds.boundsHigh());
    }

    private static GeneralQuadLayout.GeneralQuad makeQuad(
            float originX, float edgeLen, boolean emissiveProtect, int survivalKey) {
        int meta =
                GeneralQuadLayout.packMeta(
                        GeneralQuadLayout.LAYER_CUTOUT,
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        false,
                        false,
                        false,
                        false,
                        2,
                        false,
                        false,
                        0);
        if (emissiveProtect) {
            meta = GeneralQuadLayout.withEmissiveProtect(meta, true);
        }
        int packedColor = ((survivalKey & 0xFF) << 24) | 0x00FFFFFF;
        return new GeneralQuadLayout.GeneralQuad(
                originX,
                0f,
                0f,
                meta,
                edgeLen,
                0f,
                0f,
                packedColor,
                0f,
                edgeLen,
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
    }
}
