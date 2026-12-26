package dev.voxelc.debug.core.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.PyramidResidencyCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for {@link QuadtreeTelemetrySnapshotter} migrated onto {@link
 * PyramidResidencyCache}: nested-monotone path tracing, 4-layer column profile assembly, SKY-ray
 * DDA failure pinpointing, and compact {@code lod-map} JSON.
 */
final class QuadtreeTelemetrySnapshotterTest {

    private static float[] defaultRingRadii() {
        // R0=192m, R1=512m, R2=1024m, R3=2048m, R4=4096m
        return new float[] {192.0f, 512.0f, 1024.0f, 2048.0f, 4096.0f};
    }

    private static List<PyramidResidencyCache.NodeSnapshot> buildTestResidencyPath(
            int targetCx, int targetCz) {
        long rootCanon = PackedNodeKey.fromSection(4, targetCx, 4, targetCz);
        long rootTiered = PackedNodeKey.withTier(rootCanon, ResidencyTier.SUPER);
        long midCanon = PackedNodeKey.fromSection(2, targetCx, 4, targetCz);
        long midTiered = PackedNodeKey.withTier(midCanon, ResidencyTier.SUPER);
        long leafCanon = PackedNodeKey.packLod0(targetCx, 4, targetCz);
        long leafTiered = PackedNodeKey.withTier(leafCanon, ResidencyTier.L1_1M);
        return List.of(
                new PyramidResidencyCache.NodeSnapshot(
                        rootTiered,
                        rootCanon,
                        ResidencyTier.SUPER,
                        4,
                        4,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false,
                        false,
                        PyramidResidencyCache.NO_PARENT,
                        1,
                        64,
                        0),
                new PyramidResidencyCache.NodeSnapshot(
                        midTiered,
                        midCanon,
                        ResidencyTier.SUPER,
                        2,
                        2,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false,
                        false,
                        rootTiered,
                        1,
                        96,
                        4),
                new PyramidResidencyCache.NodeSnapshot(
                        leafTiered,
                        leafCanon,
                        ResidencyTier.L1_1M,
                        1,
                        0,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        true,
                        false,
                        midTiered,
                        0,
                        128,
                        12));
    }

    private static final class FakeWorldView
            implements QuadtreeTelemetrySnapshotter.TelemetryWorldView {
        final List<PyramidResidencyCache.NodeSnapshot> allNodes = new ArrayList<>();
        final Map<Long, List<PyramidResidencyCache.NodeSnapshot>> pathByCol = new HashMap<>();
        final Map<Long, List<QuadtreeTelemetrySnapshotter.VramSectionEntry>> vramByCol =
                new HashMap<>();
        final Map<Long, QuadtreeTelemetrySnapshotter.RamDiskLayerState> ramDiskByCol =
                new HashMap<>();
        final Map<Long, QuadtreeTelemetrySnapshotter.VanillaLayerState> vanillaByCol =
                new HashMap<>();
        final Map<Long, Boolean> lod0Overlaps = new HashMap<>();
        int maxLod = 4;

        private static long colKey(int cx, int cz) {
            return (((long) cx) << 32) ^ (cz & 0xFFFF_FFFFL);
        }

        void putPath(int cx, int cz, List<PyramidResidencyCache.NodeSnapshot> path) {
            pathByCol.put(colKey(cx, cz), path);
            allNodes.addAll(path);
        }

        @Override
        public List<PyramidResidencyCache.NodeSnapshot> collectColumnResidencyPath(int cx, int cz) {
            return pathByCol.getOrDefault(colKey(cx, cz), List.of());
        }

        @Override
        public List<PyramidResidencyCache.NodeSnapshot> collectAllResidentNodes() {
            return allNodes;
        }

        @Override
        public List<QuadtreeTelemetrySnapshotter.VramSectionEntry> collectColumnVramSections(
                int cx, int cz) {
            return vramByCol.getOrDefault(colKey(cx, cz), List.of());
        }

        @Override
        public QuadtreeTelemetrySnapshotter.RamDiskLayerState readColumnRamDiskState(
                int cx, int cz) {
            return ramDiskByCol.getOrDefault(
                    colKey(cx, cz), QuadtreeTelemetrySnapshotter.RamDiskLayerState.EMPTY);
        }

        @Override
        public QuadtreeTelemetrySnapshotter.VanillaLayerState readColumnVanillaState(
                int cx, int cz) {
            return vanillaByCol.getOrDefault(
                    colKey(cx, cz), QuadtreeTelemetrySnapshotter.VanillaLayerState.UNLOADED);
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
        world.putPath(cx, cz, buildTestResidencyPath(cx, cz));
        world.lod0Overlaps.put(FakeWorldView.colKey(cx, cz), true);
        world.vramByCol.put(
                FakeWorldView.colKey(cx, cz),
                List.of(
                        new QuadtreeTelemetrySnapshotter.VramSectionEntry(
                                42, 1, 0, cx, 4, cz, true, true, 128, 12, true, 15, 0),
                        new QuadtreeTelemetrySnapshotter.VramSectionEntry(
                                43, 0, 0, cx, 3, cz, true, false, 240, 0, false, 15, 2)));
        world.ramDiskByCol.put(
                FakeWorldView.colKey(cx, cz),
                new QuadtreeTelemetrySnapshotter.RamDiskLayerState(
                        true,
                        true,
                        true,
                        true,
                        false,
                        List.of(
                                new QuadtreeTelemetrySnapshotter.RamDiskSectionEntry(
                                        4, 1, 0b0010, true, 72.0, 62.888, 15),
                                new QuadtreeTelemetrySnapshotter.RamDiskSectionEntry(
                                        3, 1, 0b0110, false, 63.0, 62.888, 15))));
        world.vanillaByCol.put(
                FakeWorldView.colKey(cx, cz),
                new QuadtreeTelemetrySnapshotter.VanillaLayerState(
                        true,
                        true,
                        -4,
                        19,
                        List.of(
                                new QuadtreeTelemetrySnapshotter.VanillaSectionEntry(
                                        4, false, "RESIDENT", 15, 72.0, Double.NaN))));

        QuadtreeTelemetrySnapshotter.ColumnProfile profile =
                QuadtreeTelemetrySnapshotter.assembleColumnProfile(
                        cx, cz, 0.0, 0.0, defaultRingRadii(), world);

        assertEquals(
                3, profile.quadtreePath().size(), "Expect L4 -> L2 -> L1_1M nested-monotone path");
        assertEquals("ACTIVE_L1_1M", profile.leafTileState());
        assertTrue(profile.overlapsLod0());
        assertTrue(profile.dirty());
        assertEquals(1, profile.desiredLod(), "Distance ~300m lies inside R1=512m (>R0=192m)");
        assertEquals(
                0,
                profile.actualLod(),
                "VRAM min slot LOD present is 0 (stale LOD0 overlap check)");
        assertTrue(profile.staleLod0(), "LOD0 slot outside R0 must flag staleLod0");

        String json = QuadtreeTelemetrySnapshotter.toColumnProfileJson(profile);
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        assertTrue(obj.get("ok").getAsBoolean());
        assertEquals("ACTIVE_L1_1M", obj.get("leafTileState").getAsString());
        assertEquals(3, obj.getAsJsonArray("quadtreePath").size());
        assertTrue(obj.getAsJsonArray("verticalStack").size() >= 2);

        String chatSummary = QuadtreeTelemetrySnapshotter.formatCrosshairXRaySummary(profile, 4);
        assertTrue(
                chatSummary.contains("cx=" + cx) && chatSummary.contains("cz=" + cz), chatSummary);
        assertTrue(chatSummary.contains("fine1m"), chatSummary);
    }

    @Test
    void skyRayDiagnosisPinpointsMissingLayerInTraversedColumn() {
        FakeWorldView world = new FakeWorldView();

        for (int cx = 0; cx <= 1; cx++) {
            world.vanillaByCol.put(
                    FakeWorldView.colKey(cx, 0),
                    new QuadtreeTelemetrySnapshotter.VanillaLayerState(
                            true, true, -4, 19, List.of()));
            world.vramByCol.put(
                    FakeWorldView.colKey(cx, 0),
                    List.of(
                            new QuadtreeTelemetrySnapshotter.VramSectionEntry(
                                    cx + 1, 0, 0, cx, 4, 0, true, false, 64, 0, true, 15, 0)));
        }

        QuadtreeTelemetrySnapshotter.SkyRayColumnDiagnostic diag =
                QuadtreeTelemetrySnapshotter.diagnoseSkyRay(
                        8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 320.0, defaultRingRadii(), world);
        assertEquals(2, diag.firstFailingCx());
        assertEquals(0, diag.firstFailingCz());
        assertEquals("MISSING_VANILLA_LIVE", diag.diagnosis());
        assertFalse(diag.traversedColumns().isEmpty());

        for (int cx = 2; cx <= 12; cx++) {
            world.vanillaByCol.put(
                    FakeWorldView.colKey(cx, 0),
                    new QuadtreeTelemetrySnapshotter.VanillaLayerState(
                            true, true, -4, 19, List.of()));
            world.vramByCol.put(
                    FakeWorldView.colKey(cx, 0),
                    List.of(
                            new QuadtreeTelemetrySnapshotter.VramSectionEntry(
                                    cx + 1, 0, 0, cx, 4, 0, true, false, 64, 0, true, 15, 0)));
        }
        QuadtreeTelemetrySnapshotter.SkyRayColumnDiagnostic horizonDiag =
                QuadtreeTelemetrySnapshotter.diagnoseSkyRay(
                        8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 320.0, defaultRingRadii(), world);
        assertEquals(
                13,
                horizonDiag.firstFailingCx(),
                "Should pinpoint first post-R0 column cx=13: " + horizonDiag);
        assertEquals("MISSING_DISK_AND_TILE", horizonDiag.diagnosis());
    }

    @Test
    void compactLodMapJsonIncludesRingsTilesAndColumns() {
        FakeWorldView world = new FakeWorldView();
        world.putPath(18, -5, buildTestResidencyPath(18, -5));
        world.vramByCol.put(
                FakeWorldView.colKey(18, -5),
                List.of(
                        new QuadtreeTelemetrySnapshotter.VramSectionEntry(
                                77, 1, 0, 18, 4, -5, true, true, 90, 4, false, 15, 0)));

        String json =
                QuadtreeTelemetrySnapshotter.buildLodMapJson(
                        18,
                        -5,
                        2,
                        0.5,
                        0.5,
                        true,
                        true,
                        288.0,
                        100.0,
                        -72.0,
                        defaultRingRadii(),
                        192.0,
                        world);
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
        int waterW0 = QuadData.packWord0Raw(1, 7, 1, 1, 1, QuadDirection.UP.dir(), 0, false);
        int waterW1 = QuadData.packWord1Raw(2, true, false, 0, 0);
        VclodCodec.RegionEntry entry =
                new VclodCodec.RegionEntry(
                        key,
                        (byte) 1,
                        (short) 0x7F,
                        (byte) 0xF0,
                        new int[] {terrainW0, terrainW1, waterW0, waterW1},
                        new int[0],
                        new int[0],
                        (byte) 0,
                        new byte[0],
                        false);

        MacroElevationExtractor.ElevationSummary elev =
                MacroElevationExtractor.extractFromRegionEntry(entry, 4, -2);
        assertEquals(64.0, elev.topSurfaceY(), 1e-4);
        assertEquals(64.0 - QuadData.FLUID_SURFACE_INSET_METERS, elev.topWaterY(), 1e-4);
        assertTrue(elev.anyMacroFluidInset());
    }
}
