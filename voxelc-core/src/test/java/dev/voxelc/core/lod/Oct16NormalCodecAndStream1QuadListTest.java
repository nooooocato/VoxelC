package dev.voxelc.core.lod;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.Oct16NormalCodec;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link Oct16NormalCodec} and {@link Stream1QuadList} integration with
 * {@link QuadLodBaker}, {@link HorizontalChainLodBaker}, and {@link SectionMetaLayout#computeSortedBounds}.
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
    void stream1QuadListEnforcesLockstepSizeInvariantAndIntegratesWithBakersAndBounds() {
        GeneralQuadLayout.GeneralQuad protectedQuad = makeQuad(0f, false);
        GeneralQuadLayout.GeneralQuad clutterQuad = makeQuad(1f, true);
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar clutterSidecar =
                new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(
                        StaticGeneralLodSidecarLayout.packLodMeta(
                                GeneralQuadLayout.CUTOUT_LOD_CLUTTER, 0, 0, 1, false, false, true),
                        0);

        // Lockstep mismatch MUST throw IllegalArgumentException
        assertThrows(IllegalArgumentException.class,
                () -> Stream1QuadList.of(List.of(protectedQuad, clutterQuad), List.of(clutterSidecar)));

        assertSame(Stream1QuadList.EMPTY, Stream1QuadList.of(List.of(), List.of()));
        assertSame(Stream1QuadList.EMPTY, Stream1QuadList.builder().build());

        // Builder assembles lockstep quads + sidecars in unsorted order (clutter before protected)
        Stream1QuadList unsorted = Stream1QuadList.builder()
                .add(clutterQuad, clutterSidecar)
                .addWithoutSidecar(protectedQuad)
                .build();
        assertEquals(2, unsorted.size());
        assertFalse(SectionMetaLayout.computeSortedBounds(unsorted, SectionMetaLayout::stream1SurvivalBucket).valid());

        // Survival sort via QuadLodBaker reorders both quads AND sidecars in lockstep
        CompiledLodTable table = LodRuleCompiler.compile(
                LodGlobalTuning.DEFAULTS,
                Set.of(),
                Map.of(),
                List.of(new LodRuleSpec(
                        "clutter_plant", true,
                        LodRuleSpec.MatchCriteria.EMPTY.withModelPrototypes(Set.of(ModelPrototype.CROSS)),
                        LodProfileLayout.ACTION_FAR_CULL,
                        0, 0, 0, 96, 0, 0, null, 0, 0, 0,
                        LodProfileLayout.PLANE_COLLAPSE_NONE, false, Set.of())));
        int clutterSlot = table.resolveSlot(new CompiledLodTable.MatchInput(
                "minecraft:short_grass", Set.of(), ModelPrototype.CROSS, "CUTOUT", false, false, 0));
        StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar slotSidecar =
                new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(
                        StaticGeneralLodSidecarLayout.packLodMeta(clutterSlot, 0, 0, 1, false, false, true), 0);
        Stream1QuadList unsortedForTable = Stream1QuadList.builder()
                .add(clutterQuad, slotSidecar)
                .addWithoutSidecar(protectedQuad)
                .build();
        Stream1QuadList sorted = QuadLodBaker.sortStream1BySurvivalOrder(unsortedForTable, table);
        assertEquals(2, sorted.size());
        assertEquals(protectedQuad, sorted.quad(0));
        assertEquals(StaticGeneralLodSidecarLayout.EMPTY, sorted.sidecar(0));
        assertEquals(clutterQuad, sorted.quad(1));
        assertEquals(slotSidecar, sorted.sidecar(1));

        SectionMetaLayout.Stream1Bounds bounds =
                SectionMetaLayout.computeSortedBounds(sorted, table::survivalBucket);
        assertTrue(bounds.valid());
        assertEquals(1, bounds.boundsLow() & 0xFFFF);
        assertEquals(2, (bounds.boundsLow() >>> 16) & 0xFFFF);

        // Horizontal chain bake via Stream1QuadList overload preserves lockstep size
        Stream1QuadList chained = QuadLodBaker.bakeHorizontalChains(sorted, new int[]{11, 22}, table);
        assertEquals(sorted.size(), chained.size());
        assertEquals(sorted.quads(), chained.quads());
    }

    private static GeneralQuadLayout.GeneralQuad makeQuad(float originX, boolean hasSidecar) {
        int meta = GeneralQuadLayout.packMeta(
                GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                false, false, false, false, 2, false, false, hasSidecar, 0);
        return new GeneralQuadLayout.GeneralQuad(
                originX, 0f, 0f, meta,
                1f, 0f, 0f, -1,
                0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f,
                0, 0);
    }
}
