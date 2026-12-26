package dev.voxelc.debug.fabric;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.core.streaming.StreamingFreezeState;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.debug.core.control.InspectionFreeCamState;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

/**
 * Dev-only coordinator for player-anchored Detached Inspection FreeCam, Streaming Freeze, and
 * orthogonal {@link RenderDebugFilter} controls ({@code FR-1}, {@code FR-2}, {@code FR-5}).
 */
public final class InspectionFreeCamController {

    private record FilterPreset(String label, RenderDebugFilter filter) {}

    private static final List<FilterPreset> CYCLE_PRESETS =
            List.of(
                    new FilterPreset("ALL", RenderDebugFilter.ALL),
                    new FilterPreset("L0", RenderDebugFilter.onlyLod(0)),
                    new FilterPreset("L1", RenderDebugFilter.onlyLod(1)),
                    new FilterPreset("L0|L1", RenderDebugFilter.pairwiseLod(0, 1)),
                    new FilterPreset("L1|L2", RenderDebugFilter.pairwiseLod(1, 2)),
                    new FilterPreset("L2|L3", RenderDebugFilter.pairwiseLod(2, 3)));

    private final VoxelCControlController controlController;
    private final ClientFramePipeline framePipeline;
    private final InspectionFreeCamState state = new InspectionFreeCamState();
    private long lastRenderNanos;
    private int presetIndex;

    public InspectionFreeCamController(
            VoxelCControlController controlController, ClientFramePipeline framePipeline) {
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.framePipeline = Objects.requireNonNull(framePipeline, "framePipeline");
    }

    public InspectionFreeCamState state() {
        return state;
    }

    public boolean isActive() {
        return state.isActive();
    }

    /**
     * Captures the active player anchor, Streaming Freeze, Detached FreeCam pose, and {@link
     * RenderDebugFilter} for 1:1 WYSIWYG {@code F6} bookmark persistence.
     */
    BookmarkStore.InspectionState captureBookmarkInspectionState(Minecraft mc) {
        LocalPlayer p = mc.player;
        return captureBookmarkInspectionState(
                p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
    }

    BookmarkStore.InspectionState captureBookmarkInspectionState(
            double playerX, double playerY, double playerZ, float playerYaw, float playerPitch) {
        boolean fromFreeCam = state.isActive();
        boolean streamingFrozen = controlController.streamingFreezeState().isFrozen();
        double ax = fromFreeCam ? state.anchorX() : playerX;
        double ay = fromFreeCam ? state.anchorY() : playerY;
        double az = fromFreeCam ? state.anchorZ() : playerZ;
        PoseLockState.PoseSpec anchorPose =
                PoseLockState.PoseSpec.simple(ax, ay, az, playerYaw, playerPitch);
        BookmarkStore.FreeCamPose freecamPose =
                fromFreeCam
                        ? new BookmarkStore.FreeCamPose(
                                state.x(),
                                state.y(),
                                state.z(),
                                state.yaw(),
                                state.pitch(),
                                state.speed())
                        : null;
        return new BookmarkStore.InspectionState(
                anchorPose,
                streamingFrozen,
                fromFreeCam,
                freecamPose,
                BookmarkStore.RenderFilterSpec.fromFilter(controlController.renderDebugFilter()));
    }

    /**
     * Disables FreeCam and unfreezes streaming prior to locking a bookmark's player anchor pose.
     */
    void prepareForBookmarkGoto() {
        state.disable();
        controlController.streamingFreezeState().unfreeze(framePipeline.frameIndex());
    }

    /**
     * Applies only the saved {@link RenderDebugFilter} (used while waiting for anchor chunks before
     * freezing).
     */
    void applyBookmarkRenderFilter(BookmarkStore.InspectionState ins) {
        RenderDebugFilter filter =
                (ins != null && ins.renderDebugFilter() != null)
                        ? ins.renderDebugFilter().toFilter()
                        : RenderDebugFilter.ALL;
        controlController.setRenderDebugFilter(filter);
        presetIndex = findPresetIndex(filter);
    }

    /**
     * Restores saved Streaming Freeze, Detached FreeCam pose, and {@link RenderDebugFilter} after
     * the player entity is safely anchored, or resets {@link RenderDebugFilter#ALL} for legacy
     * bookmarks.
     */
    void applyBookmarkInspectionState(
            BookmarkStore.InspectionState ins, PoseLockState.PoseSpec fallbackPose) {
        if (ins == null) {
            controlController.setRenderDebugFilter(RenderDebugFilter.ALL);
            presetIndex = 0;
            return;
        }
        PoseLockState.PoseSpec anchor = ins.playerAnchorPose();
        if (ins.streamingFrozen()) {
            controlController
                    .streamingFreezeState()
                    .freeze(anchor.x(), anchor.y(), anchor.z(), framePipeline.frameIndex());
        }
        if (ins.freecamEnabled()) {
            BookmarkStore.FreeCamPose fc = ins.freecamPose();
            if (fc != null) {
                state.enable(
                        anchor.x(),
                        anchor.y(),
                        anchor.z(),
                        fc.x(),
                        fc.y(),
                        fc.z(),
                        fc.yaw(),
                        fc.pitch());
                state.setSpeed(fc.speed());
            } else {
                state.enable(
                        anchor.x(),
                        anchor.y(),
                        anchor.z(),
                        fallbackPose.x(),
                        fallbackPose.y() + 1.62,
                        fallbackPose.z(),
                        fallbackPose.yaw(),
                        fallbackPose.pitch());
            }
            lastRenderNanos = System.nanoTime();
        }
        applyBookmarkRenderFilter(ins);
    }

    private static int findPresetIndex(RenderDebugFilter filter) {
        for (int i = 0; i < CYCLE_PRESETS.size(); i++) {
            if (CYCLE_PRESETS.get(i).filter().equals(filter)) {
                return i;
            }
        }
        return 0;
    }

    /**
     * Resolves the current bookmark pose: uses the detached FreeCam eye position (converted to
     * player feet Y) and look angles when FreeCam is active, otherwise falls back to {@code
     * mc.player}.
     */
    PoseLockState.PoseSpec resolveBookmarkPose(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (state.isActive()) {
            double eyeOffset = p.getEyeY() - p.getY();
            return PoseLockState.PoseSpec.simple(
                    state.x(), state.y() - eyeOffset, state.z(), state.yaw(), state.pitch());
        }
        return PoseLockState.PoseSpec.simple(
                p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
    }

    /**
     * Advances FreeCam WASD + Space/Shift motion once per render frame using live keyboard state.
     */
    public void onRenderFrame(Minecraft mc) {
        long now = System.nanoTime();
        if (!state.isActive() || mc == null || mc.player == null || mc.level == null) {
            lastRenderNanos = now;
            return;
        }
        double dtSec =
                lastRenderNanos > 0L
                        ? Math.clamp((now - lastRenderNanos) / 1_000_000_000.0, 0.0, 0.1)
                        : (1.0 / 60.0);
        lastRenderNanos = now;
        if ((mc.gui != null && mc.gui.screen() != null) || mc.options == null) {
            return;
        }
        float forward =
                (mc.options.keyUp.isDown() ? 1.0f : 0.0f)
                        - (mc.options.keyDown.isDown() ? 1.0f : 0.0f);
        float strafe =
                (mc.options.keyRight.isDown() ? 1.0f : 0.0f)
                        - (mc.options.keyLeft.isDown() ? 1.0f : 0.0f);
        float vertical =
                (mc.options.keyJump.isDown() ? 1.0f : 0.0f)
                        - (mc.options.keyShift.isDown() ? 1.0f : 0.0f);
        state.stepMovement(forward, strafe, vertical, dtSec);
    }

    /** Toggles both Streaming Freeze and Detached Inspection FreeCam together (hotkey workflow). */
    public void toggleFreezeAndFreeCam(Minecraft mc) {
        StreamingFreezeState freeze = controlController.streamingFreezeState();
        if (freeze.isFrozen() || state.isActive()) {
            state.disable();
            freeze.unfreeze(framePipeline.frameIndex());
            notifyPlayer(mc, "[VoxelC] Freeze + FreeCam OFF (reconciling rings)");
            return;
        }
        enableFreezeAndFreeCamAtPlayer(mc);
        notifyPlayer(
                mc,
                String.format(
                        Locale.ROOT,
                        "[VoxelC] Freeze + FreeCam ON @ (%.1f, %.1f, %.1f) speed=%.0f b/s",
                        state.x(),
                        state.y(),
                        state.z(),
                        state.speed()));
    }

    /**
     * Cycles {@code ALL -> L0 -> L1 -> L0|L1 -> L1|L2 -> L2|L3} (or backwards when {@code
     * reverse}).
     */
    public void cycleLodMaskPreset(Minecraft mc, boolean reverse) {
        int n = CYCLE_PRESETS.size();
        presetIndex = reverse ? ((presetIndex - 1 + n) % n) : ((presetIndex + 1) % n);
        FilterPreset chosen = CYCLE_PRESETS.get(presetIndex);
        controlController.setRenderDebugFilter(chosen.filter());
        notifyPlayer(mc, "[VoxelC] LOD Mask: " + chosen.label());
    }

    /** Handles {@code /api/control/freeze} requests and status queries. */
    public String handleControlFreeze(JsonObject req, Minecraft mc) {
        StreamingFreezeState freeze = controlController.streamingFreezeState();
        Boolean requestedFrozen = optionalBooleanNullable(req, "frozen");
        String action =
                req.has("action") && !req.get("action").isJsonNull()
                        ? req.get("action").getAsString().trim().toLowerCase(Locale.ROOT)
                        : "";
        boolean withFreecam =
                req.has("withFreecam")
                        && !req.get("withFreecam").isJsonNull()
                        && req.get("withFreecam").getAsBoolean();

        if ("toggle".equals(action)) {
            requestedFrozen = !freeze.isFrozen();
        } else if ("freeze".equals(action)) {
            requestedFrozen = Boolean.TRUE;
        } else if ("unfreeze".equals(action)) {
            requestedFrozen = Boolean.FALSE;
        } else if (!action.isEmpty() && !"status".equals(action)) {
            throw new IllegalArgumentException("Unsupported freeze action: " + action);
        }

        if (Boolean.TRUE.equals(requestedFrozen)) {
            double[] origin = resolveFreezeOrigin(req, mc);
            freeze.freeze(origin[0], origin[1], origin[2], framePipeline.frameIndex());
            if (withFreecam) {
                enableFreeCamAt(mc, origin[0], origin[1], origin[2]);
            }
        } else if (Boolean.FALSE.equals(requestedFrozen)) {
            if (withFreecam) {
                // Disable FreeCam strictly BEFORE unfreezing streaming so the first post-unfreeze
                // render frame never evaluates retention eviction at the detached FreeCam pose.
                state.disable();
            }
            freeze.unfreeze(framePipeline.frameIndex());
        }
        return freezeStatusJson(freeze);
    }

    /**
     * Handles {@code /api/control/freecam} requests (enable, disable, teleport pose, speed,
     * return).
     */
    public String handleControlFreecam(JsonObject req, Minecraft mc) {
        Boolean enabled = optionalBooleanNullable(req, "enabled");
        if (Boolean.TRUE.equals(enabled)) {
            if (!state.isActive()) {
                double[] anchor = resolvePlayerAnchor(mc);
                state.enable(
                        anchor[0],
                        anchor[1],
                        anchor[2],
                        anchor[0],
                        anchor[3],
                        anchor[2],
                        (float) anchor[4],
                        (float) anchor[5]);
                lastRenderNanos = System.nanoTime();
            }
        } else if (Boolean.FALSE.equals(enabled)) {
            state.disable();
        }
        if (req.has("returnToOrigin")
                && !req.get("returnToOrigin").isJsonNull()
                && req.get("returnToOrigin").getAsBoolean()) {
            state.returnToOrigin();
        }
        if (req.has("speed") && !req.get("speed").isJsonNull()) {
            state.setSpeed(req.get("speed").getAsDouble());
        }
        boolean hasPoseCoords =
                req.has("x") || req.has("y") || req.has("z") || req.has("yaw") || req.has("pitch");
        if (hasPoseCoords) {
            if (!state.isActive() && !Boolean.FALSE.equals(enabled)) {
                double[] anchor = resolvePlayerAnchor(mc);
                state.enable(
                        anchor[0],
                        anchor[1],
                        anchor[2],
                        anchor[0],
                        anchor[3],
                        anchor[2],
                        (float) anchor[4],
                        (float) anchor[5]);
                lastRenderNanos = System.nanoTime();
            }
            double nextX =
                    req.has("x") && !req.get("x").isJsonNull()
                            ? req.get("x").getAsDouble()
                            : state.x();
            double nextY =
                    req.has("y") && !req.get("y").isJsonNull()
                            ? req.get("y").getAsDouble()
                            : state.y();
            double nextZ =
                    req.has("z") && !req.get("z").isJsonNull()
                            ? req.get("z").getAsDouble()
                            : state.z();
            float nextYaw =
                    req.has("yaw") && !req.get("yaw").isJsonNull()
                            ? req.get("yaw").getAsFloat()
                            : state.yaw();
            float nextPitch =
                    req.has("pitch") && !req.get("pitch").isJsonNull()
                            ? req.get("pitch").getAsFloat()
                            : state.pitch();
            state.setPose(nextX, nextY, nextZ, nextYaw, nextPitch);
        }
        return freecamStatusJson();
    }

    /** Handles {@code /api/control/render-filter} mutations and status queries. */
    public String handleControlRenderFilter(JsonObject req) {
        RenderDebugFilter current = controlController.renderDebugFilter();
        if (req.has("reset") && !req.get("reset").isJsonNull() && req.get("reset").getAsBoolean()) {
            current = RenderDebugFilter.ALL;
            presetIndex = 0;
        }
        if (req.has("preset") && !req.get("preset").isJsonNull()) {
            String preset = req.get("preset").getAsString().trim().toUpperCase(Locale.ROOT);
            current = parseFilterPreset(preset);
        }
        if (req.has("lodMask5") && !req.get("lodMask5").isJsonNull()) {
            int rawMask = req.get("lodMask5").getAsInt();
            if (rawMask < 0 || rawMask > RenderDebugFilter.ALL_LOD_MASK) {
                throw new IllegalArgumentException("lodMask5 must be in [0, 31], got " + rawMask);
            }
            current = current.withLodMask5(rawMask);
        }
        boolean fine1m =
                req.has("allowLod1Fine1m") && !req.get("allowLod1Fine1m").isJsonNull()
                        ? req.get("allowLod1Fine1m").getAsBoolean()
                        : current.allowLod1Fine1m();
        boolean coarse2m =
                req.has("allowLod1Coarse2m") && !req.get("allowLod1Coarse2m").isJsonNull()
                        ? req.get("allowLod1Coarse2m").getAsBoolean()
                        : current.allowLod1Coarse2m();
        current = current.withLod1SubFilters(fine1m, coarse2m);

        boolean stream0 =
                req.has("allowStream0Voxel") && !req.get("allowStream0Voxel").isJsonNull()
                        ? req.get("allowStream0Voxel").getAsBoolean()
                        : current.allowStream0Voxel();
        boolean stream1 =
                req.has("allowStream1General") && !req.get("allowStream1General").isJsonNull()
                        ? req.get("allowStream1General").getAsBoolean()
                        : current.allowStream1General();
        current = current.withStreamFilters(stream0, stream1);

        controlController.setRenderDebugFilter(current);
        return renderFilterStatusJson(current);
    }

    public static RenderDebugFilter parseFilterPreset(String preset) {
        return switch (preset) {
            case "ALL" -> RenderDebugFilter.ALL;
            case "L0", "LOD0" -> RenderDebugFilter.onlyLod(0);
            case "L1", "LOD1" -> RenderDebugFilter.onlyLod(1);
            case "L2", "LOD2" -> RenderDebugFilter.onlyLod(2);
            case "L3", "LOD3" -> RenderDebugFilter.onlyLod(3);
            case "L4", "LOD4" -> RenderDebugFilter.onlyLod(4);
            case "L0|L1" -> RenderDebugFilter.pairwiseLod(0, 1);
            case "L1|L2" -> RenderDebugFilter.pairwiseLod(1, 2);
            case "L2|L3" -> RenderDebugFilter.pairwiseLod(2, 3);
            case "L3|L4" -> RenderDebugFilter.pairwiseLod(3, 4);
            default ->
                    throw new IllegalArgumentException("Unknown render-filter preset: " + preset);
        };
    }

    public void disable() {
        state.disable();
    }

    private void enableFreezeAndFreeCamAtPlayer(Minecraft mc) {
        double[] anchor = resolvePlayerAnchor(mc);
        controlController
                .streamingFreezeState()
                .freeze(anchor[0], anchor[1], anchor[2], framePipeline.frameIndex());
        state.enable(
                anchor[0],
                anchor[1],
                anchor[2],
                anchor[0],
                anchor[3],
                anchor[2],
                (float) anchor[4],
                (float) anchor[5]);
        lastRenderNanos = System.nanoTime();
    }

    private void enableFreeCamAt(Minecraft mc, double ax, double ay, double az) {
        double[] anchor = resolvePlayerAnchor(mc);
        state.enable(ax, ay, az, ax, ay + 1.62, az, (float) anchor[4], (float) anchor[5]);
        lastRenderNanos = System.nanoTime();
    }

    private double[] resolveFreezeOrigin(JsonObject req, Minecraft mc) {
        if (req.has("x") && req.has("y") && req.has("z")) {
            double x = req.get("x").getAsDouble();
            double y = req.get("y").getAsDouble();
            double z = req.get("z").getAsDouble();
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                throw new IllegalArgumentException("Freeze origin coordinates must be finite");
            }
            return new double[] {x, y, z};
        }
        double[] anchor = resolvePlayerAnchor(mc);
        return new double[] {anchor[0], anchor[1], anchor[2]};
    }

    private static double[] resolvePlayerAnchor(Minecraft mc) {
        if (mc != null && mc.player != null) {
            LocalPlayer p = mc.player;
            return new double[] {
                p.getX(), p.getY(), p.getZ(), p.getEyeY(), p.getYRot(), p.getXRot()
            };
        }
        return new double[] {0.0, 64.0, 0.0, 65.62, 0.0, 0.0};
    }

    private static Boolean optionalBooleanNullable(JsonObject req, String key) {
        if (req == null || !req.has(key) || req.get(key).isJsonNull()) {
            return null;
        }
        var el = req.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Field '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }

    private String freezeStatusJson(StreamingFreezeState freeze) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("frozen", freeze.isFrozen());
        out.addProperty("mode", freeze.mode().name());
        out.addProperty("deferredUnloads", freeze.deferredUnloadCount());
        JsonArray origin = new JsonArray();
        origin.add(freeze.originX());
        origin.add(freeze.originY());
        origin.add(freeze.originZ());
        out.add("origin", origin);
        return out.toString();
    }

    private String freecamStatusJson() {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("enabled", state.isActive());
        out.addProperty("x", state.x());
        out.addProperty("y", state.y());
        out.addProperty("z", state.z());
        out.addProperty("yaw", state.yaw());
        out.addProperty("pitch", state.pitch());
        out.addProperty("speed", state.speed());
        JsonArray anchor = new JsonArray();
        anchor.add(state.anchorX());
        anchor.add(state.anchorY());
        anchor.add(state.anchorZ());
        out.add("anchor", anchor);
        return out.toString();
    }

    private String renderFilterStatusJson(RenderDebugFilter filter) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("lodMask5", filter.lodMask5());
        JsonArray lods = new JsonArray();
        for (int i = 0; i <= 4; i++) {
            lods.add(filter.allowsLod(i));
        }
        out.add("lods", lods);
        out.addProperty("allowLod1Fine1m", filter.allowLod1Fine1m());
        out.addProperty("allowLod1Coarse2m", filter.allowLod1Coarse2m());
        out.addProperty("allowStream0Voxel", filter.allowStream0Voxel());
        out.addProperty("allowStream1General", filter.allowStream1General());
        out.addProperty("isAll", filter.isAll());
        out.addProperty("preset", matchingPresetName(filter));
        return out.toString();
    }

    private static String matchingPresetName(RenderDebugFilter filter) {
        for (FilterPreset p : CYCLE_PRESETS) {
            if (p.filter().equals(filter)) {
                return p.label();
            }
        }
        return "CUSTOM";
    }

    private static void notifyPlayer(Minecraft mc, String msg) {
        if (mc != null && mc.player != null) {
            mc.player.sendOverlayMessage(Component.literal(msg));
        }
    }
}
