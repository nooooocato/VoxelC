package dev.voxelc.debug.core.lod;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.lod.control.PyramidResidencyCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure read-only 4-layer LOD / Quadtree / VRAM / RAM+Disk / Vanilla column profiler, SKY-ray DDA
 * diagnostic, and compact 2D top-down {@code lod-map} snapshotter ({@code FR-3}).
 */
public final class QuadtreeTelemetrySnapshotter {

    /** Maximum grid columns per axis for {@code /api/inspect/lod-map} to keep JSON bounded. */
    public static final int MAX_MAP_RADIUS_CHUNKS = 48;

    private static final int DEFAULT_RING_COUNT = 5;

    private QuadtreeTelemetrySnapshotter() {}

    /**
     * Single node along the {@code L4 -> L3 -> L2} quadtree descent for chunk column {@code (cx,
     * cz)}.
     */
    public record QuadtreeNodeStep(
            int level,
            int tx,
            int tz,
            String state,
            int residentSlots,
            boolean needsLod1Reconcile,
            boolean needsSuperNodeRefresh,
            boolean needsStream1Rehydrate,
            boolean usedTierBCardUv,
            boolean zoomBoosted) {}

    /** Resident GPU VRAM section slot intersecting chunk column {@code (cx, cz)}. */
    public record VramSectionEntry(
            int ownerSlot,
            int lod,
            int nodeShift,
            int sx,
            int sy,
            int sz,
            boolean active,
            boolean fine1m,
            int voxelQuadCount,
            int generalQuadCount,
            boolean uniformLight,
            int uniformSkyLight,
            int uniformBlockLight) {}

    /** Per-section entry decoded or metadata-queried from RAM/Disk {@code pyramid_v5}. */
    public record RamDiskSectionEntry(
            int sy,
            int bestLod,
            int lodMask,
            boolean fine1m,
            double surfaceTopY,
            double waterTopY,
            int uniformSkyLight) {}

    /** Aggregate RAM/Disk {@code .vclod5} residency for chunk column {@code (cx, cz)}. */
    public record RamDiskLayerState(
            boolean ramResident,
            boolean ramLod1Present,
            boolean diskPersisted,
            boolean dirty,
            boolean rollupPending,
            List<RamDiskSectionEntry> ramSections) {
        public static final RamDiskLayerState EMPTY =
                new RamDiskLayerState(false, false, false, false, false, List.of());

        public RamDiskLayerState {
            ramSections = ramSections != null ? List.copyOf(ramSections) : List.of();
        }
    }

    /** Per-section Vanilla client chunk & residency telemetry for chunk column {@code (cx, cz)}. */
    public record VanillaSectionEntry(
            int sy,
            boolean onlyAir,
            String residencyState,
            int skyLightCenter,
            double topSurfaceY,
            double topWaterY) {}

    /** Aggregate Vanilla client chunk state for {@code (cx, cz)}. */
    public record VanillaLayerState(
            boolean liveLoaded,
            boolean lightReady,
            int minSy,
            int maxSy,
            List<VanillaSectionEntry> sections) {
        public static final VanillaLayerState UNLOADED =
                new VanillaLayerState(false, false, -4, 19, List.of());

        public VanillaLayerState {
            sections = sections != null ? List.copyOf(sections) : List.of();
        }
    }

    /**
     * Aligned vertical row joining Vanilla, VRAM, and RAM/Disk telemetry for section {@code sy}.
     */
    public record VerticalSectionRow(
            int sy,
            Integer vramSlot,
            Integer vramLod,
            Boolean vramFine1m,
            Integer voxelQuads,
            Integer generalQuads,
            Integer ramBestLod,
            Integer ramLodMask,
            Boolean ramFine1m,
            Boolean vanillaLoaded,
            Boolean vanillaOnlyAir,
            String vanillaResidencyState,
            Integer vanillaSkyLight) {}

    /** Full 4-layer profile for chunk column {@code (cx, cz)}. */
    public record ColumnProfile(
            int cx,
            int cz,
            int desiredLod,
            int actualLod,
            boolean overlapsLod0,
            boolean needsLod1Reconcile,
            boolean staleLod0,
            boolean dirty,
            boolean emptyColumn,
            List<QuadtreeNodeStep> quadtreePath,
            String leafTileState,
            List<VerticalSectionRow> verticalStack,
            Map<Integer, Double> surfaceTopYByLod,
            Map<Integer, Double> waterTopYByLod,
            VanillaLayerState vanilla,
            RamDiskLayerState ramDisk,
            List<VramSectionEntry> vramSections) {}

    /** Single step along a camera-to-sky ray traversal over XZ chunk columns. */
    public record TraversedColumnStep(
            int cx,
            int cz,
            double minRayY,
            double maxRayY,
            double distBlocks,
            int desiredLod,
            int actualLod,
            String leafTileState,
            boolean needsLod1Reconcile,
            boolean overlapsLod0,
            int vramSectionCount,
            boolean ramPresent,
            boolean diskPresent,
            boolean vanillaLive,
            String issue) {}

    /** Causal diagnosis when {@code /api/inspect/pixel} hits SKY. */
    public record SkyRayColumnDiagnostic(
            String diagnosis,
            int firstFailingCx,
            int firstFailingCz,
            String failingLayer,
            List<TraversedColumnStep> traversedColumns) {}

    /** Read-only telemetry source decoupling live MC/Vulkan state from unit-testable snapshots. */
    public interface TelemetryWorldView {
        List<PyramidResidencyCache.NodeSnapshot> collectColumnResidencyPath(int cx, int cz);

        List<PyramidResidencyCache.NodeSnapshot> collectAllResidentNodes();

        List<VramSectionEntry> collectColumnVramSections(int cx, int cz);

        RamDiskLayerState readColumnRamDiskState(int cx, int cz);

        VanillaLayerState readColumnVanillaState(int cx, int cz);

        boolean overlapsLod0(int cx, int cz);

        int maxActiveLod();
    }

    /**
     * Computes desired baseline-FOV LOD {@code [0..maxActiveLod]} from horizontal distance and
     * {@code R0..R4}.
     */
    public static int computeDesiredLod(
            double camX, double camZ, int cx, int cz, float[] ringRadiiBlocks, int maxActiveLod) {
        double colCenterX = (cx * 16.0) + 8.0;
        double colCenterZ = (cz * 16.0) + 8.0;
        double horizDist = Math.hypot(colCenterX - camX, colCenterZ - camZ);
        return LodParameterSolver.selectBaseLod(
                horizDist, ringRadiiBlocks, Math.clamp(maxActiveLod, 0, 4));
    }

    /** Traces the nested-monotone residency path covering chunk column {@code (cx, cz)}. */
    public static List<QuadtreeNodeStep> traceQuadtreePath(
            TelemetryWorldView world, int cx, int cz) {
        Objects.requireNonNull(world, "world");
        List<PyramidResidencyCache.NodeSnapshot> nodes = world.collectColumnResidencyPath(cx, cz);
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        List<QuadtreeNodeStep> path = new ArrayList<>(nodes.size());
        for (PyramidResidencyCache.NodeSnapshot snap : nodes) {
            path.add(toNodeStep(snap));
        }
        return path;
    }

    /** Assembles full 4-layer profile for chunk column {@code (cx, cz)}. */
    public static ColumnProfile assembleColumnProfile(
            int cx,
            int cz,
            double ringCenterX,
            double ringCenterZ,
            float[] ringRadiiBlocks,
            TelemetryWorldView world) {
        Objects.requireNonNull(world, "world");
        List<QuadtreeNodeStep> path = traceQuadtreePath(world, cx, cz);
        QuadtreeNodeStep leaf = path.isEmpty() ? null : path.getLast();
        String leafState = leaf != null ? leaf.state() : "NO_ROOT_TILE";
        boolean needsReconcile = leaf != null && leaf.needsLod1Reconcile();
        boolean overlapsLod0 = world.overlapsLod0(cx, cz);

        List<VramSectionEntry> vram = world.collectColumnVramSections(cx, cz);
        RamDiskLayerState ramDisk = world.readColumnRamDiskState(cx, cz);
        VanillaLayerState vanilla = world.readColumnVanillaState(cx, cz);

        int desiredLod =
                computeDesiredLod(
                        ringCenterX, ringCenterZ, cx, cz, ringRadiiBlocks, world.maxActiveLod());
        int actualLod = resolveActualLod(vram, leaf);
        boolean staleLod0 = desiredLod > 0 && actualLod == 0;
        boolean emptyColumn =
                vram.isEmpty()
                        && !ramDisk.ramResident()
                        && !ramDisk.diskPersisted()
                        && (!vanilla.liveLoaded() || allVanillaAir(vanilla));

        List<VerticalSectionRow> verticalStack = joinVerticalRows(vram, ramDisk, vanilla);
        Map<Integer, Double> surfaceTopByLod = new LinkedHashMap<>();
        Map<Integer, Double> waterTopByLod = new LinkedHashMap<>();
        populateElevationComparison(vanilla, ramDisk, surfaceTopByLod, waterTopByLod);

        return new ColumnProfile(
                cx,
                cz,
                desiredLod,
                actualLod,
                overlapsLod0,
                needsReconcile,
                staleLod0,
                ramDisk.dirty(),
                emptyColumn,
                path,
                leafState,
                verticalStack,
                surfaceTopByLod,
                waterTopByLod,
                vanilla,
                ramDisk,
                vram);
    }

    /**
     * Traverses the view ray through XZ columns with 2D DDA to pinpoint why a pixel rendered SKY.
     */
    public static SkyRayColumnDiagnostic diagnoseSkyRay(
            double camX,
            double camY,
            double camZ,
            double rayDx,
            double rayDy,
            double rayDz,
            double maxDistanceBlocks,
            float[] ringRadiiBlocks,
            TelemetryWorldView world) {
        Objects.requireNonNull(world, "world");
        double horizLen = Math.hypot(rayDx, rayDz);
        double reach = Math.max(16.0, Math.min(maxDistanceBlocks, 4096.0));
        if (horizLen < 1e-6) {
            return new SkyRayColumnDiagnostic(
                    "VERTICAL_RAY",
                    Math.floorDiv((int) Math.floor(camX), 16),
                    Math.floorDiv((int) Math.floor(camZ), 16),
                    "NONE",
                    List.of());
        }

        List<TraversedColumnStep> steps = new ArrayList<>();
        int cx = Math.floorDiv((int) Math.floor(camX), 16);
        int cz = Math.floorDiv((int) Math.floor(camZ), 16);
        int stepX = rayDx >= 0.0 ? 1 : -1;
        int stepZ = rayDz >= 0.0 ? 1 : -1;
        double tDeltaX = Math.abs(rayDx) > 1e-9 ? 16.0 / Math.abs(rayDx) : Double.POSITIVE_INFINITY;
        double tDeltaZ = Math.abs(rayDz) > 1e-9 ? 16.0 / Math.abs(rayDz) : Double.POSITIVE_INFINITY;
        double nextBoundaryX = stepX > 0 ? (cx + 1) * 16.0 : cx * 16.0;
        double nextBoundaryZ = stepZ > 0 ? (cz + 1) * 16.0 : cz * 16.0;
        double tMaxX =
                Math.abs(rayDx) > 1e-9 ? (nextBoundaryX - camX) / rayDx : Double.POSITIVE_INFINITY;
        double tMaxZ =
                Math.abs(rayDz) > 1e-9 ? (nextBoundaryZ - camZ) / rayDz : Double.POSITIVE_INFINITY;

        double tPrev = 0.0;
        String firstDiagnosis = "NO_FAILURE_DETECTED";
        int firstCx = cx;
        int firstCz = cz;
        String firstLayer = "NONE";
        boolean foundFailure = false;

        for (int iter = 0; iter < 128 && tPrev < reach; iter++) {
            double tNext = Math.min(Math.min(tMaxX, tMaxZ), reach);
            double y0 = camY + rayDy * tPrev;
            double y1 = camY + rayDy * tNext;
            double minRayY = Math.min(y0, y1);
            double maxRayY = Math.max(y0, y1);
            if (minRayY > 320.0 && rayDy >= 0.0) {
                break;
            }
            if (maxRayY >= -64.0 && minRayY <= 320.0) {
                ColumnProfile col =
                        assembleColumnProfile(cx, cz, camX, camZ, ringRadiiBlocks, world);
                String issue = classifyColumnIssueForRay(col, minRayY, maxRayY);
                steps.add(
                        new TraversedColumnStep(
                                cx,
                                cz,
                                round2(minRayY),
                                round2(maxRayY),
                                round2(tNext),
                                col.desiredLod(),
                                col.actualLod(),
                                col.leafTileState(),
                                col.needsLod1Reconcile(),
                                col.overlapsLod0(),
                                col.vramSections().size(),
                                col.ramDisk().ramResident(),
                                col.ramDisk().diskPersisted(),
                                col.vanilla().liveLoaded(),
                                issue));
                if (!foundFailure && !"OK".equals(issue)) {
                    foundFailure = true;
                    firstDiagnosis = issue;
                    firstCx = cx;
                    firstCz = cz;
                    firstLayer = mapIssueToLayer(issue);
                }
            }
            tPrev = tNext;
            if (tMaxX <= tMaxZ) {
                tMaxX += tDeltaX;
                cx += stepX;
            } else {
                tMaxZ += tDeltaZ;
                cz += stepZ;
            }
        }
        return new SkyRayColumnDiagnostic(firstDiagnosis, firstCx, firstCz, firstLayer, steps);
    }

    /** Builds {@code lodContext} JSON object appended onto {@code /api/inspect/pixel} responses. */
    public static JsonObject buildLodContextJson(
            int cx,
            int cz,
            double ringCenterX,
            double ringCenterZ,
            float[] ringRadiiBlocks,
            TelemetryWorldView world,
            SkyRayColumnDiagnostic skyDiag) {
        ColumnProfile col =
                assembleColumnProfile(cx, cz, ringCenterX, ringCenterZ, ringRadiiBlocks, world);
        JsonObject out = buildColumnProfileObject(col);
        if (skyDiag != null) {
            JsonObject skyObj = new JsonObject();
            skyObj.addProperty("diagnosis", skyDiag.diagnosis());
            skyObj.addProperty("firstFailingCx", skyDiag.firstFailingCx());
            skyObj.addProperty("firstFailingCz", skyDiag.firstFailingCz());
            skyObj.addProperty("failingLayer", skyDiag.failingLayer());
            JsonArray arr = new JsonArray();
            int cap = Math.min(24, skyDiag.traversedColumns().size());
            for (int i = 0; i < cap; i++) {
                TraversedColumnStep s = skyDiag.traversedColumns().get(i);
                JsonObject item = new JsonObject();
                item.addProperty("cx", s.cx());
                item.addProperty("cz", s.cz());
                item.addProperty("minRayY", s.minRayY());
                item.addProperty("maxRayY", s.maxRayY());
                item.addProperty("dist", s.distBlocks());
                item.addProperty("desiredLod", s.desiredLod());
                item.addProperty("actualLod", s.actualLod());
                item.addProperty("tileState", s.leafTileState());
                item.addProperty("vramSections", s.vramSectionCount());
                item.addProperty("ramPresent", s.ramPresent());
                item.addProperty("diskPresent", s.diskPresent());
                item.addProperty("vanillaLive", s.vanillaLive());
                item.addProperty("issue", s.issue());
                arr.add(item);
            }
            skyObj.add("traversedColumns", arr);
            out.add("skyRayDiagnosis", skyObj);
        }
        return out;
    }

    /**
     * Builds a full 4-layer {@link ColumnProfile} {@link JsonObject} (shared by HTTP and crosshair
     * broadcast).
     */
    public static JsonObject toColumnProfileJsonObject(ColumnProfile col) {
        JsonObject root = buildColumnProfileObject(col);
        root.addProperty("ok", true);
        return root;
    }

    /** Serializes a 4-layer {@link ColumnProfile} to full JSON for {@code /api/inspect/column}. */
    public static String toColumnProfileJson(ColumnProfile col) {
        return toColumnProfileJsonObject(col).toString();
    }

    /** Builds compact top-down quadtree + column LOD map JSON for {@code /api/inspect/lod-map}. */
    public static String buildLodMapJson(
            int centerCx,
            int centerCz,
            int radiusChunks,
            double ringCenterX,
            double ringCenterZ,
            boolean frozen,
            boolean freeCamActive,
            double camX,
            double camY,
            double camZ,
            float[] ringRadiiBlocks,
            double r0XzBlocks,
            TelemetryWorldView world) {
        Objects.requireNonNull(world, "world");
        int radius = Math.clamp(radiusChunks, 1, MAX_MAP_RADIUS_CHUNKS);
        JsonObject root = new JsonObject();
        root.addProperty("ok", true);
        root.addProperty("centerCx", centerCx);
        root.addProperty("centerCz", centerCz);
        root.addProperty("radiusChunks", radius);
        root.addProperty("frozen", frozen);
        root.addProperty("freeCamActive", freeCamActive);
        root.addProperty("ringCenterX", round2(ringCenterX));
        root.addProperty("ringCenterZ", round2(ringCenterZ));
        root.addProperty("camX", round2(camX));
        root.addProperty("camY", round2(camY));
        root.addProperty("camZ", round2(camZ));
        root.addProperty("r0XzBlocks", round2(r0XzBlocks));

        JsonArray rings = new JsonArray();
        for (int i = 0; i < DEFAULT_RING_COUNT; i++) {
            float val =
                    (ringRadiiBlocks != null && i < ringRadiiBlocks.length)
                            ? ringRadiiBlocks[i]
                            : 0.0f;
            rings.add(round2(val));
        }
        root.add("ringRadii", rings);

        int minCx = centerCx - radius;
        int maxCx = centerCx + radius;
        int minCz = centerCz - radius;
        int maxCz = centerCz + radius;
        JsonArray tilesArr = new JsonArray();
        collectIntersectingActiveNodes(
                world.collectAllResidentNodes(), minCx, maxCx, minCz, maxCz, tilesArr);
        root.add("tiles", tilesArr);

        JsonArray colsArr = new JsonArray();
        int maxLod = world.maxActiveLod();
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                List<QuadtreeNodeStep> path = traceQuadtreePath(world, cx, cz);
                QuadtreeNodeStep leaf = path.isEmpty() ? null : path.getLast();
                List<VramSectionEntry> vram = world.collectColumnVramSections(cx, cz);
                RamDiskLayerState ramDisk = world.readColumnRamDiskState(cx, cz);
                int desired =
                        computeDesiredLod(
                                ringCenterX, ringCenterZ, cx, cz, ringRadiiBlocks, maxLod);
                int actual = resolveActualLod(vram, leaf);
                boolean fine1m = hasAnyFine1m(vram, ramDisk);
                boolean empty =
                        vram.isEmpty() && !ramDisk.ramResident() && !ramDisk.diskPersisted();

                JsonObject cObj = new JsonObject();
                cObj.addProperty("cx", cx);
                cObj.addProperty("cz", cz);
                cObj.addProperty("desiredLod", desired);
                cObj.addProperty("actualLod", actual);
                cObj.addProperty("fine1m", fine1m);
                cObj.addProperty("dirty", ramDisk.dirty());
                cObj.addProperty("empty", empty);
                cObj.addProperty("staleLod0", desired > 0 && actual == 0);
                cObj.addProperty("tileState", leaf != null ? leaf.state() : "NO_ROOT_TILE");
                colsArr.add(cObj);
            }
        }
        root.add("columns", colsArr);
        return root.toString();
    }

    /**
     * Formats a single compact chat line summarizing 4-layer X-Ray findings at {@code (cx, cz)}.
     */
    public static String formatCrosshairXRaySummary(ColumnProfile col, Integer targetSy) {
        if (col == null) {
            return "unavailable";
        }
        int sy =
                targetSy != null
                        ? targetSy
                        : (!col.verticalStack().isEmpty()
                                ? col.verticalStack().getFirst().sy()
                                : 0);
        VerticalSectionRow matched = null;
        for (VerticalSectionRow row : col.verticalStack()) {
            if (row.sy() == sy) {
                matched = row;
                break;
            }
        }
        String slotStr =
                matched != null && matched.vramSlot() != null
                        ? String.valueOf(matched.vramSlot())
                        : "none";
        boolean fine =
                (matched != null && Boolean.TRUE.equals(matched.vramFine1m()))
                        || (matched != null && Boolean.TRUE.equals(matched.ramFine1m()));
        String skyStr =
                matched != null && matched.vanillaSkyLight() != null
                        ? String.valueOf(matched.vanillaSkyLight())
                        : "-";
        return String.format(
                Locale.ROOT,
                "cx=%d cz=%d sy=%d desired=L%d actual=%s tile=%s vramSlot=%s fine1m=%s ram=%s disk=%s dirty=%s sky=%s",
                col.cx(),
                col.cz(),
                sy,
                col.desiredLod(),
                col.actualLod() >= 0 ? ("L" + col.actualLod()) : "NONE",
                col.leafTileState(),
                slotStr,
                fine,
                col.ramDisk().ramResident(),
                col.ramDisk().diskPersisted(),
                col.dirty(),
                skyStr);
    }

    private static JsonObject buildColumnProfileObject(ColumnProfile col) {
        JsonObject out = new JsonObject();
        out.addProperty("cx", col.cx());
        out.addProperty("cz", col.cz());
        out.addProperty("desiredLod", col.desiredLod());
        out.addProperty("actualLod", col.actualLod());
        out.addProperty("overlapsLod0", col.overlapsLod0());
        out.addProperty("needsLod1Reconcile", col.needsLod1Reconcile());
        out.addProperty("staleLod0", col.staleLod0());
        out.addProperty("dirty", col.dirty());
        out.addProperty("emptyColumn", col.emptyColumn());
        out.addProperty("leafTileState", col.leafTileState());

        JsonArray pathArr = new JsonArray();
        for (QuadtreeNodeStep step : col.quadtreePath()) {
            JsonObject p = new JsonObject();
            p.addProperty("level", step.level());
            p.addProperty("tx", step.tx());
            p.addProperty("tz", step.tz());
            p.addProperty("state", step.state());
            p.addProperty("residentSlots", step.residentSlots());
            p.addProperty("needsLod1Reconcile", step.needsLod1Reconcile());
            p.addProperty("needsSuperNodeRefresh", step.needsSuperNodeRefresh());
            p.addProperty("needsStream1Rehydrate", step.needsStream1Rehydrate());
            p.addProperty("usedTierBCardUv", step.usedTierBCardUv());
            p.addProperty("zoomBoosted", step.zoomBoosted());
            pathArr.add(p);
        }
        out.add("quadtreePath", pathArr);

        JsonObject vanObj = new JsonObject();
        vanObj.addProperty("liveLoaded", col.vanilla().liveLoaded());
        vanObj.addProperty("lightReady", col.vanilla().lightReady());
        vanObj.addProperty("minSy", col.vanilla().minSy());
        vanObj.addProperty("maxSy", col.vanilla().maxSy());
        out.add("vanilla", vanObj);

        JsonObject rdObj = new JsonObject();
        rdObj.addProperty("ramResident", col.ramDisk().ramResident());
        rdObj.addProperty("ramLod1Present", col.ramDisk().ramLod1Present());
        rdObj.addProperty("diskPersisted", col.ramDisk().diskPersisted());
        rdObj.addProperty("dirty", col.ramDisk().dirty());
        rdObj.addProperty("rollupPending", col.ramDisk().rollupPending());
        out.add("ramDisk", rdObj);

        JsonObject surfObj = new JsonObject();
        for (Map.Entry<Integer, Double> e : col.surfaceTopYByLod().entrySet()) {
            surfObj.addProperty("L" + e.getKey(), round2(e.getValue()));
        }
        out.add("surfaceTopYByLod", surfObj);

        JsonObject waterObj = new JsonObject();
        for (Map.Entry<Integer, Double> e : col.waterTopYByLod().entrySet()) {
            waterObj.addProperty("L" + e.getKey(), round3(e.getValue()));
        }
        out.add("waterTopYByLod", waterObj);

        JsonArray stackArr = new JsonArray();
        boolean anyFine1m = false;
        for (VerticalSectionRow row : col.verticalStack()) {
            JsonObject r = new JsonObject();
            r.addProperty("sy", row.sy());
            if (row.vramSlot() != null) {
                r.addProperty("vramSlot", row.vramSlot());
            }
            if (row.vramLod() != null) {
                r.addProperty("vramLod", row.vramLod());
            }
            if (row.vramFine1m() != null) {
                r.addProperty("vramFine1m", row.vramFine1m());
                if (row.vramFine1m()) {
                    anyFine1m = true;
                }
            }
            if (row.voxelQuads() != null) {
                r.addProperty("voxelQuads", row.voxelQuads());
            }
            if (row.generalQuads() != null) {
                r.addProperty("generalQuads", row.generalQuads());
            }
            if (row.ramBestLod() != null) {
                r.addProperty("ramBestLod", row.ramBestLod());
            }
            if (row.ramLodMask() != null) {
                r.addProperty("ramLodMask", row.ramLodMask());
            }
            if (row.ramFine1m() != null) {
                r.addProperty("ramFine1m", row.ramFine1m());
                if (row.ramFine1m()) {
                    anyFine1m = true;
                }
            }
            if (row.vanillaLoaded() != null) {
                r.addProperty("vanillaLoaded", row.vanillaLoaded());
            }
            if (row.vanillaOnlyAir() != null) {
                r.addProperty("vanillaOnlyAir", row.vanillaOnlyAir());
            }
            if (row.vanillaResidencyState() != null) {
                r.addProperty("vanillaResidency", row.vanillaResidencyState());
            }
            if (row.vanillaSkyLight() != null) {
                r.addProperty("vanillaSkyLight", row.vanillaSkyLight());
            }
            stackArr.add(r);
        }
        out.addProperty("fine1m", anyFine1m);
        out.add("verticalStack", stackArr);
        return out;
    }

    private static void collectIntersectingActiveNodes(
            List<PyramidResidencyCache.NodeSnapshot> nodes,
            int minCx,
            int maxCx,
            int minCz,
            int maxCz,
            JsonArray out) {
        if (nodes == null || nodes.isEmpty()) {
            return;
        }
        for (PyramidResidencyCache.NodeSnapshot snap : nodes) {
            if (snap.state() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            long key = snap.canonicalSpatialKey();
            int shift = snap.nodeShift();
            int spanChunks = 1 << shift;
            int ox = PackedNodeKey.originSectionX(key);
            int oz = PackedNodeKey.originSectionZ(key);
            if (ox + spanChunks - 1 < minCx
                    || ox > maxCx
                    || oz + spanChunks - 1 < minCz
                    || oz > maxCz) {
                continue;
            }
            JsonObject t = new JsonObject();
            t.addProperty("level", snap.lodLevel());
            t.addProperty("tx", Math.floorDiv(ox, spanChunks));
            t.addProperty("tz", Math.floorDiv(oz, spanChunks));
            t.addProperty("state", mapNodeStateName(snap));
            t.addProperty("slots", 1);
            t.addProperty("needsLod1Reconcile", false);
            t.addProperty("usedTierBCardUv", false);
            t.addProperty("derivedChild", snap.derivedChild());
            t.addProperty("tier", snap.tier().name());
            out.add(t);
        }
    }

    private static List<VerticalSectionRow> joinVerticalRows(
            List<VramSectionEntry> vram, RamDiskLayerState ramDisk, VanillaLayerState vanilla) {
        Set<Integer> sys = new TreeSet<>(Comparator.reverseOrder());
        Map<Integer, VramSectionEntry> vramBySy = new LinkedHashMap<>();
        for (VramSectionEntry v : vram) {
            sys.add(v.sy());
            vramBySy.putIfAbsent(v.sy(), v);
        }
        Map<Integer, RamDiskSectionEntry> ramBySy = new LinkedHashMap<>();
        for (RamDiskSectionEntry r : ramDisk.ramSections()) {
            sys.add(r.sy());
            ramBySy.putIfAbsent(r.sy(), r);
        }
        Map<Integer, VanillaSectionEntry> vanBySy = new LinkedHashMap<>();
        for (VanillaSectionEntry vs : vanilla.sections()) {
            sys.add(vs.sy());
            vanBySy.putIfAbsent(vs.sy(), vs);
        }
        List<VerticalSectionRow> rows = new ArrayList<>(sys.size());
        for (int sy : sys) {
            VramSectionEntry v = vramBySy.get(sy);
            RamDiskSectionEntry r = ramBySy.get(sy);
            VanillaSectionEntry vs = vanBySy.get(sy);
            rows.add(
                    new VerticalSectionRow(
                            sy,
                            v != null ? v.ownerSlot() : null,
                            v != null ? v.lod() : null,
                            v != null ? v.fine1m() : null,
                            v != null ? v.voxelQuadCount() : null,
                            v != null ? v.generalQuadCount() : null,
                            r != null ? r.bestLod() : null,
                            r != null ? r.lodMask() : null,
                            r != null ? r.fine1m() : null,
                            vs != null ? vanilla.liveLoaded() : null,
                            vs != null ? vs.onlyAir() : null,
                            vs != null ? vs.residencyState() : null,
                            vs != null ? vs.skyLightCenter() : null));
        }
        return rows;
    }

    private static void populateElevationComparison(
            VanillaLayerState vanilla,
            RamDiskLayerState ramDisk,
            Map<Integer, Double> surfaceOut,
            Map<Integer, Double> waterOut) {
        for (VanillaSectionEntry vs : vanilla.sections()) {
            if (Double.isFinite(vs.topSurfaceY())) {
                surfaceOut.merge(0, vs.topSurfaceY(), Math::max);
            }
            if (Double.isFinite(vs.topWaterY())) {
                waterOut.merge(0, vs.topWaterY(), Math::max);
            }
        }
        for (RamDiskSectionEntry rs : ramDisk.ramSections()) {
            if (Double.isFinite(rs.surfaceTopY())) {
                surfaceOut.merge(rs.bestLod(), rs.surfaceTopY(), Math::max);
            }
            if (Double.isFinite(rs.waterTopY())) {
                waterOut.merge(rs.bestLod(), rs.waterTopY(), Math::max);
            }
        }
    }

    private static int resolveActualLod(List<VramSectionEntry> vram, QuadtreeNodeStep leaf) {
        int best = Integer.MAX_VALUE;
        for (VramSectionEntry v : vram) {
            if (v.active() && v.lod() < best) {
                best = v.lod();
            }
        }
        if (best != Integer.MAX_VALUE) {
            return best;
        }
        if (leaf == null) {
            return -1;
        }
        return switch (leaf.state()) {
            case "RESIDENT_LOD1", "ACTIVE_L1_1M", "ACTIVE_L1_2M" -> 1;
            case "RESIDENT_SUPER", "ACTIVE_SUPER" -> leaf.level();
            default -> -1;
        };
    }

    private static boolean hasAnyFine1m(List<VramSectionEntry> vram, RamDiskLayerState ramDisk) {
        for (VramSectionEntry v : vram) {
            if (v.fine1m()) {
                return true;
            }
        }
        for (RamDiskSectionEntry r : ramDisk.ramSections()) {
            if (r.fine1m()) {
                return true;
            }
        }
        return false;
    }

    private static boolean allVanillaAir(VanillaLayerState vanilla) {
        for (VanillaSectionEntry s : vanilla.sections()) {
            if (!s.onlyAir()) {
                return false;
            }
        }
        return true;
    }

    private static String classifyColumnIssueForRay(
            ColumnProfile col, double minRayY, double maxRayY) {
        if (col.desiredLod() == 0) {
            if (!col.vanilla().liveLoaded()) {
                return "MISSING_VANILLA_LIVE";
            }
            if (col.vramSections().isEmpty()) {
                return "MISSING_VRAM_RESIDENT";
            }
            return "OK";
        }
        String leaf = col.leafTileState();
        if ("NO_ROOT_TILE".equals(leaf) || "UNLOADED".equals(leaf)) {
            return col.ramDisk().diskPersisted() ? "TILE_UNLOADED" : "MISSING_DISK_AND_TILE";
        }
        if ("EMPTY".equals(leaf)) {
            return "TILE_EMPTY";
        }
        if ("COARSEN_DRAINING".equals(leaf)) {
            return "TILE_COARSEN_DRAINING";
        }
        if (col.needsLod1Reconcile() && col.vramSections().isEmpty()) {
            return "NEEDS_LOD1_RECONCILE";
        }
        if (col.vramSections().isEmpty() && minRayY <= 128.0 && maxRayY >= -64.0) {
            return col.ramDisk().ramResident()
                    ? "RAM_PRESENT_VRAM_MISSING"
                    : "MISSING_VRAM_RESIDENT";
        }
        return "OK";
    }

    private static String mapIssueToLayer(String issue) {
        return switch (issue) {
            case "MISSING_VANILLA_LIVE" -> "VANILLA_LIVE";
            case "TILE_UNLOADED", "TILE_EMPTY", "TILE_COARSEN_DRAINING", "NEEDS_LOD1_RECONCILE" ->
                    "QUADTREE";
            case "MISSING_DISK_AND_TILE" -> "DISK_PYRAMID_V5";
            case "RAM_PRESENT_VRAM_MISSING", "MISSING_VRAM_RESIDENT" -> "GPU_VRAM_ARENA";
            default -> "NONE";
        };
    }

    private static QuadtreeNodeStep toNodeStep(PyramidResidencyCache.NodeSnapshot snap) {
        long key = snap.canonicalSpatialKey();
        int shift = snap.nodeShift();
        int span = 1 << shift;
        int tx = Math.floorDiv(PackedNodeKey.originSectionX(key), span);
        int tz = Math.floorDiv(PackedNodeKey.originSectionZ(key), span);
        return new QuadtreeNodeStep(
                snap.lodLevel(),
                tx,
                tz,
                mapNodeStateName(snap),
                snap.state() == PyramidResidencyCache.NodeResidencyState.ACTIVE ? 1 : 0,
                false,
                false,
                false,
                false,
                snap.zoomBoosted());
    }

    private static String mapNodeStateName(PyramidResidencyCache.NodeSnapshot snap) {
        if (snap.state() == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
            return snap.hiddenByL0() ? "DORMANT_HIDDEN_L0" : "DORMANT_HIDDEN";
        }
        if (snap.state() == PyramidResidencyCache.NodeResidencyState.RETIRING_QUARANTINE) {
            return "RETIRING_QUARANTINE";
        }
        return switch (snap.tier()) {
            case L1_1M -> "ACTIVE_L1_1M";
            case L1_2M -> "ACTIVE_L1_2M";
            case SUPER -> "ACTIVE_SUPER";
            case L0_LIVE -> "ACTIVE_L0";
        };
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
