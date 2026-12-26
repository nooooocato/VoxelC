package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import org.junit.jupiter.api.Test;

/**
 * L0 verification for FM-1a strict {@code CUBE_GLASS} predicate, same-state {@code 0 m} inner-wall
 * culling, distinct-color {@code ~50 m} finite {@code u8 dSurv} interface survival, outer keep,
 * unloaded-chunk border guard, and Way-A {@code packedMeta[15]} solid-alpha encoding.
 */
final class StrictCubeGlassTest {

    @Test
    void fm1aStrictCubeGlassRejectsSlabsTrapdoorsFarmlandMudAndNonGlassBlocks() {
        // True full-cube stained/clear glass / ice / slime / honey: accepted
        assertTrue(Stream1BskRules.isStrictCubeGlass(true, true, false, false, false, false));

        // Partial collision shapes (slabs, trapdoors, farmland, mud, panes): REJECTED
        assertFalse(
                Stream1BskRules.isStrictCubeGlass(true, false, false, false, false, false),
                "Non-full collision blocks (slabs/trapdoors/farmland/panes) must NEVER classify as CUBE_GLASS");
        // Missing GLASS_SHELL flag (e.g. farmland/mud/solid cubes): REJECTED
        assertFalse(Stream1BskRules.isStrictCubeGlass(false, true, false, false, false, false));
        // Solid opaque / fluid / volumetric canopy / block entity: REJECTED
        assertFalse(Stream1BskRules.isStrictCubeGlass(true, true, true, false, false, false));
        assertFalse(Stream1BskRules.isStrictCubeGlass(true, true, false, true, false, false));
        assertFalse(Stream1BskRules.isStrictCubeGlass(true, true, false, false, true, false));
        assertFalse(Stream1BskRules.isStrictCubeGlass(true, true, false, false, false, true));
    }

    @Test
    void sameStateCullsAtZeroMetersDistinctColorGetsFinite50mAndOuterOrUnloadedKeepsAlways() {
        int clearGlassState = 101;
        int blueGlassState = 102;

        assertEquals(
                Stream1BskRules.GlassFaceDecision.SAME_STATE_STATIC_CULL,
                Stream1BskRules.classifyStrictGlassFace(
                        clearGlassState, clearGlassState, true, false, false),
                "Same-BlockState glass inner wall must statically cull at 0 m");

        assertEquals(
                Stream1BskRules.GlassFaceDecision.SAME_STATE_STATIC_CULL,
                Stream1BskRules.classifyStrictGlassFace(clearGlassState, 1, false, true, false),
                "Glass face pressed against full solid opaque cube must statically cull at 0 m");

        assertEquals(
                Stream1BskRules.GlassFaceDecision.DISTINCT_INNER_FINITE,
                Stream1BskRules.classifyStrictGlassFace(
                        clearGlassState, blueGlassState, true, false, false),
                "Distinct-color stained glass cardinal interface must receive finite ~50 m u8 dSurv");

        assertEquals(
                Stream1BskRules.GlassFaceDecision.OUTER_KEEP,
                Stream1BskRules.classifyStrictGlassFace(clearGlassState, 0, false, false, false),
                "Outer specular shell facing air must remain always-keep");

        assertEquals(
                Stream1BskRules.GlassFaceDecision.OUTER_KEEP,
                Stream1BskRules.classifyStrictGlassFace(
                        clearGlassState, clearGlassState, true, false, true),
                "Border facing an unloaded neighbor chunk must conservatively keep outer shell");

        // Unloaded chunk border helper check
        int missingEastMask = 0x3F & ~(1 << QuadDirection.EAST.dir());
        assertTrue(
                Stream1BskRules.isBorderFacingUnloadedNeighbor(
                        QuadDirection.EAST, 15, 4, 4, missingEastMask));
        assertFalse(
                Stream1BskRules.isBorderFacingUnloadedNeighbor(
                        QuadDirection.EAST, 14, 4, 4, missingEastMask));
        assertFalse(
                Stream1BskRules.isBorderFacingUnloadedNeighbor(QuadDirection.EAST, 15, 4, 4, 0x3F));
    }

    @Test
    void wayASolidAlphaAndFiniteDistinctGlassSurvivalKeyEncodeInto80BGeneralQuad() {
        assertTrue(
                Stream1BskRules.isWayASolidAlphaTranslucent(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        true));
        assertFalse(
                Stream1BskRules.isWayASolidAlphaTranslucent(
                        GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.ALPHA_CUTOFF_0_5, true));
        assertFalse(
                Stream1BskRules.isWayASolidAlphaTranslucent(
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                        false));

        Stream1InputQuadBuffer buf = new Stream1InputQuadBuffer(16);
        // Quad 0: distinct-color glass inner interface (~50 m)
        buf.add(
                1f,
                0f,
                0f,
                1f,
                1f,
                0f,
                1f,
                0f,
                1f,
                GeneralQuadLayout.LAYER_TRANSLUCENT,
                false,
                QuadDirection.EAST,
                0x80FFFFFF,
                0,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);
        // Quad 1: outer glass specular face (always keep)
        buf.add(
                0f,
                0f,
                0f,
                0f,
                1f,
                0f,
                0f,
                0f,
                1f,
                GeneralQuadLayout.LAYER_TRANSLUCENT,
                false,
                QuadDirection.WEST,
                0x80FFFFFF,
                0,
                0f,
                0f,
                1f,
                0f,
                0f,
                1f,
                0xFFFFFFFF,
                0xF0F0F0F0,
                0);

        int distinctKey =
                BskSurvivalCodec.encodeMeters(Stream1LodConfig.DEFAULTS.distinctGlassInnerMeters());
        int[] keys = {distinctKey, BskSurvivalCodec.KEY_ALWAYS_KEEP};
        Stream1QuadList.Builder out = Stream1QuadList.builder();
        Stream1QuadEncoder.encodeCellQuadsWithKeysInto(
                buf, null, keys, 2, false, false, true, out, 64);

        Stream1QuadList built = out.build();
        assertEquals(2, built.size());

        GeneralQuadLayout.GeneralQuad inner = built.quad(0);
        GeneralQuadLayout.GeneralQuad outer = built.quad(1);
        float decodedInnerMeters = BskSurvivalCodec.decodeMeters(BskSurvivalCodec.unpackKey(inner));
        assertTrue(
                decodedInnerMeters >= 48.0f && decodedInnerMeters <= 52.0f,
                "Distinct-color glass inner interface must decode within ~48-52 m, got "
                        + decodedInnerMeters);
        assertEquals(BskSurvivalCodec.KEY_ALWAYS_KEEP, BskSurvivalCodec.unpackKey(outer));
        assertTrue(
                GeneralQuadLayout.isTranslucentSolidAlpha(inner.packedMeta()),
                "Way-A solid-alpha translucent glass must set layer-scoped packedMeta[15]");
        assertTrue(GeneralQuadLayout.isTranslucentSolidAlpha(outer.packedMeta()));
        assertFalse(
                GeneralQuadLayout.hasShellPorosityAo(inner.packedMeta()),
                "Layer-scoped packedMeta[15] on LAYER_TRANSLUCENT must NOT alias Shell-1 LAYER_OPAQUE porosity AO");
    }
}
