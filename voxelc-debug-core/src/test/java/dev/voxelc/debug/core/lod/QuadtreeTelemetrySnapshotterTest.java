package dev.voxelc.debug.core.lod;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.lod.QuadtreeTileNode;
import dev.voxelc.core.lod.QuadtreeTileNode.TileState;
import dev.voxelc.core.lod.VclodCodec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 unit tests for {@link QuadtreeTelemetrySnapshotter}: L4->L2 quadtree path tracing,
 * 4-layer column profile assembly, SKY-ray DDA failure pinpointing, and compact {@code lod-map} JSON.
 */
final class QuadtreeTelemetrySnapshotterTest {

    private static float[] defaultRingRadii() {
        // R0=192m, R1=512m, R2=1024m, R3=2048m, R4=4096m
        return new float[]{192.0f, 512.0f, 1024.0f, 2048.0f, 4096.0f};
    }

    private static QuadtreeTileNode buildTestQuadtree(int targetCx, int targetCz) {
        int pageX = Math.floorDiv(targetCx, 16);
        int pageZ = Math.floorDiv(targetCz, 16);
        QuadtreeTileNode root = new QuadtreeTileNode(pageX, pageZ, 4, pageX, pageZ);
        root.subdivide(false);
        int l3Tx = Math.floorDiv(targetCx, 8);
        int l3Tz = Math.floorDiv(targetCz, 8);
        for (QuadtreeTileNode c3 : root.children) {
            if (c3.tx == l3Tx && c3.tz == l3Tz) {
                c3.subdivide(true);
                int l2Tx = Math.floorDiv(targetCx, 4);
                int l2Tz = Math.floorDiv(targetCz, 4);
                for (QuadtreeTileNode c2 : c3.children) {
                    if (c2.tx == l2Tx && c2.tz == l2Tz) {
                        c2.state = TileState.RESIDENT_LOD1;
                        c2.residentSlotCount = 6;
                        c2.needsLod1Reconcile = true;
                        c2.usedTierBCardUv = true;
                    } else {
                        c2.state = TileState.RESIDENT_SUPER;
                        c2.residentSlotCount = 2;
                    }
                }
            } else {
                c3.state = TileState.RESIDENT_SUPER;
                c3.residentSlotCount = 1;
            }
        }
        return root;
    }

    private static final class FakeWorldView implements QuadtreeTelemetrySnapshotter.TelemetryWorldView {
        final Map<Long, QuadtreeTileNode> roots = new HashMap<>();
        final Map<Long, List<QuadtreeTelemetrySnapshotter.VramSectionEntry>> vramByCol = new HashMap<>();
        final Map<Long, QuadtreeTelemetrySnapshotter.RamDiskLayerState> ramDiskByCol = new HashMap<>();
        final Map<Long, QuadtreeTelemetrySnapshotter.VanillaLayerState> vanillaByCol = new HashMap<>();
        final Map<Long, Boolean> lod0Overlaps = new HashMap<>();
        int maxLod = 4;

        private static long colKey(int cx, int cz) {
            return (((long) cx) << 32) ^ (cz & 0xFFFF_FFFFL);
        }

        private static long pageKey(int px, int pz) {
            return (((long) px) << 32) ^ (pz & 0xFFFF_FFFFL);
        }

        void putRoot(QuadtreeTileNode root) {
            roots.put(pageKey(root.pageX, root.pageZ), root);
        }

        @Override
        public QuadtreeTileNode rootTileAtPage(int pageX, int pageZ) {
            return roots.get(pageKey(pageX, pageZ));
        }

        @Override
        public void forEachRootTile(Consumer<QuadtreeTileNode> consumer) {
            for (QuadtreeTileNode root : roots.values()) {
                consumer.accept(root);
            }
        }

        @Override
        public List<QuadtreeTelemetrySnapshotter.VramSectionEntry> collectColumnVramSections(int cx, int cz) {
            return vramByCol.getOrDefault(colKey(cx, cz), List.of());
        }

        @Override
        public QuadtreeTelemetrySnapshotter.RamDiskLayerState readColumnRamDiskState(int cx, int cz) {
            return ramDiskByCol.getOrDefault(colKey(cx, cz),
                    QuadtreeTelemetrySnapshotter.RamDiskLayerState.EMPTY);
        }

        @Override
        public QuadtreeTelemetrySnapshotter.VanillaLayerState readColumnVanillaState(int cx, int cz) {
            return vanillaByCol.getOrDefault(colKey(cx, cz),
                    QuadtreeTelemetrySnapshotter.VanillaLayerState.UNLOADED);
        }

        @Override
        public boolean overlapsLod0(int cx, int cz) {
            return lod0Overlaps.getOrDefault(colKey(cx, cz), false);
        }

        @Override
        public int maxActiveLod() {
            return maxLod;
        }
    }

    @Test
    void traceAndColumnProfileAssembleFourLayersCleanly() {
        int cx = 18;
        int cz = -5;
        FakeWorldView world = new FakeWorldView();
        world.putRoot(buildTestQuadtree(cx, cz));
        world.lod0Overlaps.put(FakeWorldView.colKey(cx, cz), true);
        world.vramByCol.put(FakeWorldView.colKey(cx, cz), List.of(
                new QuadtreeTelemetrySnapshotter.VramSectionEntry(42, 1, 0, cx, 4, cz, true, true, 128, 12, true, 15, 0),
                new QuadtreeTelemetrySnapshotter.VramSectionEntry(43, 0, 0, cx, 3, cz, true, false, 240, 0, false, 15, 2)
        ));
        world.ramDiskByCol.put(FakeWorldView.colKey(cx, cz), new QuadtreeTelemetrySnapshotter.RamDiskLayerState(
                true, true, true, true, false,
                List.of(
                        new QuadtreeTelemetrySnapshotter.RamDiskSectionEntry(4, 1, 0b0010, true, 72.0, 62.888, 15),
                        new QuadtreeTelemetrySnapshotter.RamDiskSectionEntry(3, 1, 0b0110, false, 63.0, 62.888, 15)
                )));
        world.vanillaByCol.put(FakeWorldView.colKey(cx, cz), new QuadtreeTelemetrySnapshotter.VanillaLayerState(
                true, true, -4, 19,
                List.of(new QuadtreeTelemetrySnapshotter.VanillaSectionEntry(4, false, "RESIDENT", 15, 72.0, Double.NaN))));

        QuadtreeTelemetrySnapshotter.ColumnProfile profile = QuadtreeTelemetrySnapshotter.assembleColumnProfile(
                cx, cz, 0.0, 0.0, defaultRingRadii(), world);

        assertEquals(3, profile.quadtreePath().size(), "Expect L4 -> L3 -> L2 path");
        assertEquals("RESIDENT_LOD1", profile.leafTileState());
        assertTrue(profile.needsLod1Reconcile());
        assertTrue(profile.overlapsLod0());
        assertTrue(profile.dirty());
        assertEquals(1, profile.desiredLod(), "Distance ~300m lies inside R1=512m (>R0=192m)");
        assertEquals(0, profile.actualLod(), "VRAM min slot LOD present is 0 (stale LOD0 overlap check)");
        assertTrue(profile.staleLod0(), "LOD0 slot outside R0 must flag staleLod0");

        String json = QuadtreeTelemetrySnapshotter.toColumnProfileJson(profile);
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        assertTrue(obj.get("ok").getAsBoolean());
        assertEquals("RESIDENT_LOD1", obj.get("leafTileState").getAsString());
        assertTrue(obj.getAsJsonArray("quadtreePath").size() == 3);
        assertTrue(obj.getAsJsonArray("verticalStack").size() >= 2);

        String chatSummary = QuadtreeTelemetrySnapshotter.formatCrosshairXRaySummary(profile, 4);
        assertTrue(chatSummary.contains("cx=" + cx) && chatSummary.contains("cz=" + cz), chatSummary);
        assertTrue(chatSummary.contains("fine1m"), chatSummary);
    }

    @Test
    void skyRayDiagnosisPinpointsMissingLayerInTraversedColumn() {
        FakeWorldView world = new FakeWorldView();
        // Column at cx=2, cz=0 is inside R0 (dist ~32m) and missing both Vanilla and VRAM
        // Column at cx=14, cz=0 (dist ~224m, inside R1) has an EMPTY quadtree leaf
        int pX = Math.floorDiv(14, 16);
        int pZ = Math.floorDiv(0, 16);
        QuadtreeTileNode root = new QuadtreeTileNode(pX, pZ, 4, pX, pZ);
        root.state = TileState.EMPTY;
        world.putRoot(root);

        // Vanilla loaded near camera (cx=0,1), missing at cx=2
        for (int cx = 0; cx <= 1; cx++) {
            world.vanillaByCol.put(FakeWorldView.colKey(cx, 0), new QuadtreeTelemetrySnapshotter.VanillaLayerState(
                    true, true, -4, 19, List.of()));
            world.vramByCol.put(FakeWorldView.colKey(cx, 0), List.of(
                    new QuadtreeTelemetrySnapshotter.VramSectionEntry(cx + 1, 0, 0, cx, 4, 0, true, false, 64, 0, true, 15, 0)));
        }

        QuadtreeTelemetrySnapshotter.SkyRayColumnDiagnostic diag = QuadtreeTelemetrySnapshotter.diagnoseSkyRay(
                8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 320.0, defaultRingRadii(), world);
        assertEquals(2, diag.firstFailingCx());
        assertEquals(0, diag.firstFailingCz());
        assertEquals("MISSING_VANILLA_LIVE", diag.diagnosis());
        assertFalse(diag.traversedColumns().isEmpty());

        // Populate cx=2..12 (dist <= R0=192m) so ray advances cleanly to cx=13 (dist=208m > R0), where tile is EMPTY
        for (int cx = 2; cx <= 12; cx++) {
            world.vanillaByCol.put(FakeWorldView.colKey(cx, 0), new QuadtreeTelemetrySnapshotter.VanillaLayerState(
                    true, true, -4, 19, List.of()));
            world.vramByCol.put(FakeWorldView.colKey(cx, 0), List.of(
                    new QuadtreeTelemetrySnapshotter.VramSectionEntry(cx + 1, 0, 0, cx, 4, 0, true, false, 64, 0, true, 15, 0)));
        }
        QuadtreeTelemetrySnapshotter.SkyRayColumnDiagnostic horizonDiag = QuadtreeTelemetrySnapshotter.diagnoseSkyRay(
                8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 320.0, defaultRingRadii(), world);
        assertEquals(13, horizonDiag.firstFailingCx(), "Should pinpoint first post-R0 column cx=13: " + horizonDiag);
        assertEquals("TILE_EMPTY", horizonDiag.diagnosis());
    }

    @Test
    void compactLodMapJsonIncludesRingsTilesAndColumns() {
        FakeWorldView world = new FakeWorldView();
        world.putRoot(buildTestQuadtree(18, -5));
        world.vramByCol.put(FakeWorldView.colKey(18, -5), List.of(
                new QuadtreeTelemetrySnapshotter.VramSectionEntry(77, 1, 0, 18, 4, -5, true, true, 90, 4, false, 15, 0)));

        String json = QuadtreeTelemetrySnapshotter.buildLodMapJson(
                18, -5, 2, 0.5, 0.5, true, true, 288.0, 100.0, -72.0,
                defaultRingRadii(), 192.0, world);
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        assertTrue(root.get("ok").getAsBoolean());
        assertTrue(root.get("frozen").getAsBoolean());
        assertTrue(root.get("freeCamActive").getAsBoolean());
        assertEquals(5, root.getAsJsonArray("ringRadii").size());
        JsonArray tiles = root.getAsJsonArray("tiles");
        assertTrue(tiles.size() >= 1);
        JsonArray cols = root.getAsJsonArray("columns");
        assertEquals(25, cols.size(), "(2*2+1)^2 = 25 columns expected");

        JsonObject target = null;
        for (int i = 0; i < cols.size(); i++) {
            JsonObject c = cols.get(i).getAsJsonObject();
            if (c.get("cx").getAsInt() == 18 && c.get("cz").getAsInt() == -5) {
                target = c;
                break;
            }
        }
        assertNotNull(target);
        assertEquals(1, target.get("actualLod").getAsInt());
        assertEquals(1, target.get("desiredLod").getAsInt());
        assertTrue(target.get("fine1m").getAsBoolean());
    }

    @Test
    void macroElevationExtractorDecodesTerrainAndFluidInsetAccurately() {
        long key = PackedNodeKey.packLod0(4, 3, -2); // worldY base = 48.0
        int terrainW0 = QuadData.packWord0Raw(0, 7, 0, 1, 1, QuadDirection.UP.dir(), 0, false);
        int terrainW1 = QuadData.packWord1Raw(1, false, false, 0, 0);
        // LOD 1-2m: cellScale = 2.0, qy=7 -> (7+1)*2 = 16 -> topY = 48 + 16 - 0.1121111 = 63.887889
        int waterW0 = QuadData.packWord0Raw(1, 7, 1, 1, 1, QuadDirection.UP.dir(), 0, false);
        int waterW1 = QuadData.packWord1Raw(2, true, false, 0, 0);
        VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                key, (byte) 1, (short) 0x7F, (byte) 0xF0,
                new int[]{terrainW0, terrainW1, waterW0, waterW1},
                new int[0], new int[0], (byte) 0, new byte[0], false);

        MacroElevationExtractor.ElevationSummary elev = MacroElevationExtractor.extractFromRegionEntry(entry, 4, -2);
        assertEquals(64.0, elev.topSurfaceY(), 1e-4);
        assertEquals(64.0 - QuadData.FLUID_SURFACE_INSET_METERS, elev.topWaterY(), 1e-4);
        assertTrue(elev.anyMacroFluidInset());
    }
}
