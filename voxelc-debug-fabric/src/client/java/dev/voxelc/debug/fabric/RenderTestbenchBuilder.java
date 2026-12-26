package dev.voxelc.debug.fabric;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Data-driven deterministic 5-station Render Testbench generator covering Stream 0 AO/Lighting,
 * Stream 1 Cutout/Micro-LOD, 4-Layer Translucency &amp; Fluids, Two-Phase Hi-Z Occlusion, and
 * Stream 2 Dynamic Entities/BlockEntities/First-Person Hand.
 *
 * <p>Force-loads target chunks, engages server tick-freeze before placing fluids (with {@code
 * updateNeighbors=false}), and journals every mutation into {@link UndoSnapshotJournal} for
 * one-command idempotent teardown.
 */
public final class RenderTestbenchBuilder {

    /** Inclusive relative axis-aligned bounding box of a testbench station. */
    public record RelativeBounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        /**
         * @return {@code true} if this box intersects {@code other}.
         */
        public boolean intersects(RelativeBounds other) {
            return this.minX <= other.maxX
                    && this.maxX >= other.minX
                    && this.minY <= other.maxY
                    && this.maxY >= other.minY
                    && this.minZ <= other.maxZ
                    && this.maxZ >= other.minZ;
        }
    }

    /** Relative block placement inside a station blueprint. */
    public record BlockPlacement(
            int dx, int dy, int dz, String blockSpec, boolean updateNeighbors) {}

    /** Relative entity spawn inside a station blueprint. */
    public record EntityPlacement(double dx, double dy, double dz, String entityId, boolean noAi) {}

    /** Preset bookmark pose relative to the testbench origin. */
    public record PresetBookmark(
            String id, String description, PoseLockState.PoseSpec pose, String heldItemSpec) {}

    /** Complete specification for one testbench station. */
    public record StationSpec(
            String bookmarkId,
            String description,
            RelativeBounds bounds,
            double camDx,
            double camDy,
            double camDz,
            float camYaw,
            float camPitch,
            String heldItemSpec,
            List<BlockPlacement> blocks,
            List<EntityPlacement> entities) {}

    /** Immutable 5-station blueprint. */
    public record Blueprint(List<StationSpec> stations) {}

    /** Result of constructing the testbench in-world. */
    public record BuildResult(
            boolean ok,
            String error,
            int originX,
            int originY,
            int originZ,
            int placedBlocks,
            int spawnedEntities,
            List<PresetBookmark> bookmarks) {
        /** Normalizes nullable fields. */
        public BuildResult {
            error = Objects.requireNonNullElse(error, "");
            bookmarks = bookmarks != null ? List.copyOf(bookmarks) : List.of();
        }
    }

    private final WorldPuppetController puppet;

    /**
     * Creates a testbench builder operating through {@code puppet}.
     *
     * @param puppet server-authoritative world puppet controller
     */
    public RenderTestbenchBuilder(WorldPuppetController puppet) {
        this.puppet = Objects.requireNonNull(puppet, "puppet");
    }

    /**
     * Builds the canonical deterministic 5-station blueprint with strictly disjoint bounding boxes.
     *
     * @return immutable 5-station blueprint
     */
    public static Blueprint createDefaultBlueprint() {
        return new Blueprint(
                List.of(
                        buildStation1AoDarkroom(),
                        buildStation2CutoutLod(),
                        buildStation3TranslucentLayers(),
                        buildStation4HiZOcclusion(),
                        buildStation5DynamicHand()));
    }

    /**
     * Force-loads all required chunks, engages tick-freeze, constructs all 5 stations relative to
     * {@code (originX, originY, originZ)} inside {@link UndoSnapshotJournal}, and returns the 5
     * world-space {@link PresetBookmark} entries.
     *
     * @param originX world origin X
     * @param originY world origin Y
     * @param originZ world origin Z
     * @return build result with preset bookmarks
     */
    public BuildResult buildAt(int originX, int originY, int originZ) {
        Blueprint blueprint = createDefaultBlueprint();

        // 1. Engage tick-freeze BEFORE placing any blocks or fluids
        WorldPuppetController.ActionOutcome freezeRes = puppet.setTickFrozen(true);
        if (!freezeRes.ok()) {
            return new BuildResult(
                    false, freezeRes.message(), originX, originY, originZ, 0, 0, List.of());
        }

        // 2. Force-load every chunk overlapped by the 5 stations
        Set<Long> forcedChunkKeys = new LinkedHashSet<>();
        for (StationSpec station : blueprint.stations()) {
            RelativeBounds b = station.bounds();
            int minCx = Math.floorDiv(originX + b.minX(), 16);
            int maxCx = Math.floorDiv(originX + b.maxX(), 16);
            int minCz = Math.floorDiv(originZ + b.minZ(), 16);
            int maxCz = Math.floorDiv(originZ + b.maxZ(), 16);
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    long packed = (((long) cx) << 32) ^ (cz & 0xFFFFFFFFL);
                    if (forcedChunkKeys.add(packed)) {
                        puppet.forceLoadChunk(cx, cz);
                    }
                }
            }
        }

        // 3. Place all blocks & spawn NoAI entities through WorldPuppetController (recorded in
        // UndoSnapshotJournal)
        int placedBlocks = 0;
        int spawnedEntities = 0;
        List<PresetBookmark> bookmarks = new ArrayList<>(blueprint.stations().size());
        for (StationSpec station : blueprint.stations()) {
            for (BlockPlacement bp : station.blocks()) {
                WorldPuppetController.ActionOutcome res =
                        puppet.placeBlock(
                                originX + bp.dx(),
                                originY + bp.dy(),
                                originZ + bp.dz(),
                                bp.blockSpec(),
                                bp.updateNeighbors());
                if (!res.ok()) {
                    puppet.rollbackAll();
                    return new BuildResult(
                            false, res.message(), originX, originY, originZ, 0, 0, List.of());
                }
                placedBlocks++;
            }
            for (EntityPlacement ep : station.entities()) {
                WorldPuppetController.ActionOutcome res =
                        puppet.spawnTestEntity(
                                ep.entityId(),
                                originX + ep.dx(),
                                originY + ep.dy(),
                                originZ + ep.dz(),
                                ep.noAi());
                if (!res.ok()) {
                    puppet.rollbackAll();
                    return new BuildResult(
                            false,
                            "Failed spawning testbench entity "
                                    + ep.entityId()
                                    + ": "
                                    + res.message(),
                            originX,
                            originY,
                            originZ,
                            0,
                            0,
                            List.of());
                }
                spawnedEntities++;
            }
            PoseLockState.PoseSpec pose =
                    new PoseLockState.PoseSpec(
                            originX + station.camDx(),
                            originY + station.camDy(),
                            originZ + station.camDz(),
                            station.camYaw(),
                            station.camPitch(),
                            70,
                            "FIRST_PERSON",
                            6_000L,
                            "clear",
                            true,
                            0.0f);
            bookmarks.add(
                    new PresetBookmark(
                            station.bookmarkId(),
                            station.description(),
                            pose,
                            station.heldItemSpec()));
        }

        return new BuildResult(
                true, "", originX, originY, originZ, placedBlocks, spawnedEntities, bookmarks);
    }

    private static StationSpec buildStation1AoDarkroom() {
        List<BlockPlacement> blocks = new ArrayList<>();
        // Floor (y=0) & enclosed darkroom walls/ceiling (x=0..12, y=0..6, z=4..14)
        for (int x = 0; x <= 12; x++) {
            for (int z = 0; z <= 14; z++) {
                blocks.add(
                        solid(
                                x,
                                0,
                                z,
                                (x + z) % 2 == 0
                                        ? "minecraft:smooth_stone"
                                        : "minecraft:stone_bricks"));
            }
        }
        // Back wall, side walls, and solid ceiling covering z=4..14 for 0..15 light ramp
        for (int y = 1; y <= 6; y++) {
            for (int x = 0; x <= 12; x++) {
                blocks.add(solid(x, y, 14, "minecraft:stone_bricks"));
            }
            for (int z = 4; z <= 14; z++) {
                blocks.add(solid(0, y, z, "minecraft:stone_bricks"));
                blocks.add(solid(12, y, z, "minecraft:stone_bricks"));
            }
        }
        for (int x = 0; x <= 12; x++) {
            for (int z = 4; z <= 14; z++) {
                blocks.add(solid(x, 6, z, "minecraft:stone"));
            }
        }
        // Inner/outer AO step corners, stairs & slabs
        blocks.add(solid(2, 1, 8, "minecraft:quartz_block"));
        blocks.add(solid(2, 2, 8, "minecraft:quartz_block"));
        blocks.add(solid(3, 1, 8, "minecraft:oak_stairs[facing=west]"));
        blocks.add(solid(4, 1, 8, "minecraft:stone_brick_slab[type=bottom]"));
        blocks.add(solid(5, 1, 8, "minecraft:stone_brick_slab[type=top]"));
        // Single light source in far right darkroom corner for 0..15 blocklight gradient
        blocks.add(solid(11, 1, 13, "minecraft:sea_lantern"));

        return new StationSpec(
                "bench_stream0_ao_light",
                "Stream 0 greedy solid quads, stairs/slabs, AO corners & enclosed 0..15 darkroom light ramp",
                new RelativeBounds(0, 0, 0, 12, 6, 14),
                6.5,
                2.2,
                1.5,
                0.0f,
                5.0f,
                "",
                List.copyOf(blocks),
                List.of());
    }

    private static StationSpec buildStation2CutoutLod() {
        int ox = 20;
        List<BlockPlacement> blocks = new ArrayList<>();
        for (int x = ox; x <= ox + 12; x++) {
            for (int z = 0; z <= 12; z++) {
                blocks.add(solid(x, 0, z, "minecraft:grass_block"));
            }
        }
        // Overhang beam at y=5 for vertical chains and spore blossom
        for (int x = ox + 1; x <= ox + 11; x++) {
            blocks.add(solid(x, 5, 8, "minecraft:oak_log[axis=x]"));
        }
        // Stretched vertical chains
        for (int y = 1; y <= 4; y++) {
            blocks.add(solid(ox + 2, y, 8, "minecraft:chain[axis=y]"));
            blocks.add(solid(ox + 3, y, 8, "minecraft:chain[axis=y]"));
        }
        // Stretched horizontal chains
        for (int x = ox + 4; x <= ox + 7; x++) {
            blocks.add(solid(x, 3, 8, "minecraft:chain[axis=x]"));
        }
        // Biome-tinted foliage, flowers, glass panes, fence, torch, spore blossom
        blocks.add(solid(ox + 2, 1, 6, "minecraft:short_grass"));
        blocks.add(solid(ox + 3, 1, 6, "minecraft:poppy"));
        blocks.add(solid(ox + 4, 1, 6, "minecraft:dandelion"));
        blocks.add(solid(ox + 5, 1, 6, "minecraft:oak_leaves[persistent=true]"));
        blocks.add(solid(ox + 6, 1, 6, "minecraft:oak_leaves[persistent=true]"));
        blocks.add(solid(ox + 6, 2, 6, "minecraft:oak_leaves[persistent=true]"));
        blocks.add(solid(ox + 8, 1, 7, "minecraft:glass_pane"));
        blocks.add(solid(ox + 9, 1, 7, "minecraft:oak_fence"));
        blocks.add(solid(ox + 10, 1, 7, "minecraft:torch"));
        blocks.add(solid(ox + 9, 4, 8, "minecraft:spore_blossom"));

        return new StationSpec(
                "bench_stream1_cutout_lod",
                "Stream 1 stretched vertical/horizontal chains, biome-tinted foliage, panes, fences, torches & spore blossom",
                new RelativeBounds(ox, 0, 0, ox + 12, 6, 12),
                ox + 6.5,
                2.2,
                1.5,
                0.0f,
                5.0f,
                "",
                List.copyOf(blocks),
                List.of());
    }

    private static StationSpec buildStation3TranslucentLayers() {
        int ox = 40;
        List<BlockPlacement> blocks = new ArrayList<>();
        // Floor
        for (int x = ox; x <= ox + 12; x++) {
            for (int z = 0; z <= 14; z++) {
                blocks.add(solid(x, 0, z, "minecraft:prismarine_bricks"));
            }
        }
        // Contained water column basin (placed frozen with updateNeighbors=false)
        for (int y = 1; y <= 3; y++) {
            blocks.add(new BlockPlacement(ox + 3, y, 10, "minecraft:water[level=0]", false));
            blocks.add(new BlockPlacement(ox + 4, y, 10, "minecraft:water[level=4]", false));
        }
        // 4 sequential layers of overlapping stained glass panes along +Z
        String[] glassLayers = {
            "minecraft:red_stained_glass_pane",
            "minecraft:green_stained_glass_pane",
            "minecraft:blue_stained_glass_pane",
            "minecraft:yellow_stained_glass_pane"
        };
        for (int layer = 0; layer < glassLayers.length; layer++) {
            int z = 5 + layer * 2;
            for (int x = ox + 6; x <= ox + 10; x++) {
                for (int y = 1; y <= 3; y++) {
                    blocks.add(solid(x, y, z, glassLayers[layer]));
                }
            }
        }

        return new StationSpec(
                "bench_translucent_layers",
                "Frozen still/flowing water columns over solid floor + 4-layer overlapping stained glass K-buffer stress",
                new RelativeBounds(ox, 0, 0, ox + 12, 5, 14),
                ox + 6.5,
                2.2,
                1.5,
                0.0f,
                5.0f,
                "",
                List.copyOf(blocks),
                List.of());
    }

    private static StationSpec buildStation4HiZOcclusion() {
        int ox = 60;
        List<BlockPlacement> blocks = new ArrayList<>();
        for (int x = ox; x <= ox + 12; x++) {
            for (int z = 0; z <= 14; z++) {
                blocks.add(solid(x, 0, z, "minecraft:deepslate_bricks"));
            }
        }
        // Thick solid occluder wall (z=5..7, y=1..6) with two 1-block peepholes
        for (int x = ox + 1; x <= ox + 11; x++) {
            for (int y = 1; y <= 6; y++) {
                for (int z = 5; z <= 7; z++) {
                    boolean peephole = (x == ox + 4 && y == 2) || (x == ox + 8 && y == 3);
                    if (!peephole) {
                        blocks.add(solid(x, y, z, "minecraft:polished_deepslate"));
                    }
                }
            }
        }
        // High-contrast hidden target towers behind wall (z=11..13)
        for (int y = 1; y <= 5; y++) {
            blocks.add(solid(ox + 4, y, 12, "minecraft:gold_block"));
            blocks.add(solid(ox + 8, y, 12, "minecraft:emerald_block"));
            blocks.add(solid(ox + 6, y, 13, "minecraft:red_wool"));
        }

        return new StationSpec(
                "bench_hiz_occlusion",
                "Thick solid occluder wall with 1-block peepholes and hidden towers exercising Two-Phase Hi-Z culling",
                new RelativeBounds(ox, 0, 0, ox + 12, 7, 14),
                ox + 6.5,
                2.5,
                1.5,
                0.0f,
                3.0f,
                "",
                List.copyOf(blocks),
                List.of());
    }

    private static StationSpec buildStation5DynamicHand() {
        int ox = 80;
        List<BlockPlacement> blocks = new ArrayList<>();
        for (int x = ox; x <= ox + 12; x++) {
            for (int z = 0; z <= 12; z++) {
                blocks.add(solid(x, 0, z, "minecraft:oak_planks"));
            }
        }
        // Dynamic BlockEntities: chest, standing sign, standing banner
        blocks.add(solid(ox + 3, 1, 7, "minecraft:chest[facing=north]"));
        blocks.add(solid(ox + 5, 1, 7, "minecraft:oak_sign[rotation=8]"));
        blocks.add(solid(ox + 7, 1, 7, "minecraft:white_banner[rotation=8]"));

        List<EntityPlacement> entities =
                List.of(
                        new EntityPlacement(ox + 4.5, 1.0, 9.5, "minecraft:villager", true),
                        new EntityPlacement(ox + 8.5, 1.0, 9.5, "minecraft:armor_stand", true));

        return new StationSpec(
                "bench_stream2_dynamic_hand",
                "Stream 2 NoAI entities, chest/sign/banner BlockEntities & equipped held item for first-person hand",
                new RelativeBounds(ox, 0, 0, ox + 12, 5, 12),
                ox + 6.5,
                2.2,
                1.5,
                0.0f,
                5.0f,
                "minecraft:diamond_sword",
                List.copyOf(blocks),
                entities);
    }

    private static BlockPlacement solid(int dx, int dy, int dz, String spec) {
        return new BlockPlacement(dx, dy, dz, spec, false);
    }
}
