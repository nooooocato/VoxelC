package dev.voxelc.debug.fabric;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.render.ShaderReloadPrecheck;
import dev.voxelc.api.automation.AutomationHostBridge;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLVideo;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * JSON action dispatcher separating HTTP/CLI command parsing and serialization from
 * {@link ClientAutomationController}'s lifecycle and tick state management.
 */
final class AutomationActionDispatcher {

    private final ClientAutomationController host;
    private final StatefulActionMutex actionMutex = new StatefulActionMutex();

    AutomationActionDispatcher(ClientAutomationController host) {
        this.host = Objects.requireNonNull(host, "host");
    }

    boolean isBusy() {
        return actionMutex.isBusy();
    }

    String activeActionName() {
        return actionMutex.activeActionName();
    }

    CompletableFuture<String> dispatch(String action, String requestJson) {
        JsonObject req = parseJsonOrEmpty(requestJson);
        String key = action == null ? "" : action;
        return switch (key) {
            case AutomationHostBridge.ACTION_STATUS -> CompletableFuture.completedFuture(host.statusJson());
            case AutomationHostBridge.ACTION_SHUTDOWN -> handleShutdown();
            case AutomationHostBridge.ACTION_WINDOW -> handleWindow(req);
            default -> {
                boolean failIfBusy = req.has("failIfBusy") && req.get("failIfBusy").getAsBoolean();
                yield actionMutex.submit(
                        key,
                        failIfBusy,
                        () -> errorResponse("BUSY", "Another stateful action is running: " + actionMutex.activeActionName()),
                        () -> dispatchStateful(key, req));
            }
        };
    }

    private CompletableFuture<String> dispatchStateful(String action, JsonObject req) {
        return switch (action) {
            case AutomationHostBridge.ACTION_AWAIT_STEADY_FRAME -> handleAwaitSteadyFrame(req);
            case AutomationHostBridge.ACTION_RELOAD_SHADERS -> handleReloadShaders();
            case AutomationHostBridge.ACTION_POSE -> handlePose(req);
            case AutomationHostBridge.ACTION_SCENARIO -> handleScenario(req);
            case AutomationHostBridge.ACTION_COMMAND -> handleCommand(req);
            case AutomationHostBridge.ACTION_WORLD_ACTION -> handleWorldAction(req);
            case AutomationHostBridge.ACTION_BOOKMARKS -> handleBookmarks(req);
            case AutomationHostBridge.ACTION_TRACES -> handleTraces(req);
            case AutomationHostBridge.ACTION_TESTBENCH -> handleTestbench(req);
            case AutomationHostBridge.ACTION_ROLLBACK -> handleRollback();
            case AutomationHostBridge.ACTION_CAPTURE_RUN -> host.captureService().handleCaptureRun(req);
            case AutomationHostBridge.ACTION_CAPTURE_REPRO -> host.reproExportService().handleExportRepro(req);
            case AutomationHostBridge.ACTION_INSPECT_PIXEL -> host.pixelXRayService().handleInspectPixel(req);
            default -> CompletableFuture.completedFuture(
                    errorResponse("UNSUPPORTED_ACTION", "Unknown automation action: " + action));
        };
    }

    private CompletableFuture<String> handleWindow(JsonObject req) {
        String op = req.has("action") && !req.get("action").isJsonNull()
                ? req.get("action").getAsString().trim() : "restore";
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.getWindow() == null) {
            return CompletableFuture.completedFuture(errorResponse("WINDOW_UNAVAILABLE", "Minecraft Window is unavailable"));
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                long handle = mc.getWindow().handle();
                boolean wasIconified = mc.getWindow().isIconified();
                if ("restore".equalsIgnoreCase(op) || "unminimize".equalsIgnoreCase(op)) {
                    SDLVideo.SDL_RestoreWindow(handle);
                    SDLVideo.SDL_RaiseWindow(handle);
                } else if ("raise".equalsIgnoreCase(op)) {
                    SDLVideo.SDL_RaiseWindow(handle);
                } else {
                    future.complete(errorResponse("UNKNOWN_WINDOW_ACTION", "Unsupported window action: " + op));
                    return;
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("action", op);
                out.addProperty("wasIconified", wasIconified);
                out.addProperty("windowIconified", mc.getWindow().isIconified());
                future.complete(out.toString());
            } catch (Throwable t) {
                future.complete(errorResponse("WINDOW_RESTORE_FAILED", t.getMessage()));
            }
        });
        return future;
    }

    private CompletableFuture<String> handleShutdown() {
        host.requestGracefulShutdown();
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("shuttingDown", true);
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleAwaitSteadyFrame(JsonObject req) {
        host.vvlTracker().pollLogFile();
        int vvlCheckpoint = host.vvlTracker().totalErrorCount();
        int minFrames = req.has("minSteadyFrames")
                ? Math.max(1, req.get("minSteadyFrames").getAsInt())
                : SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES;
        boolean requireVanilla = req.has("includeVanillaChunks")
                ? req.get("includeVanillaChunks").getAsBoolean()
                : !host.isTerrainReadyForTakeover();

        String blocking = host.buildReloadPrecheck().blockingReason();
        if (blocking != null) {
            return CompletableFuture.completedFuture(errorResponse("CLIENT_NOT_RENDERING_WORLD", blocking));
        }

        return host.steadyCoordinator().awaitSteadyFrame(minFrames, requireVanilla).thenApply(outcome -> {
            host.vvlTracker().pollLogFile();
            List<String> newVvl = host.vvlTracker().errorsSince(vvlCheckpoint);
            boolean ok = outcome.ok() && newVvl.isEmpty();
            JsonObject out = new JsonObject();
            out.addProperty("ok", ok);
            out.addProperty("convergedFrameIndex", outcome.convergedFrameIndex());
            out.addProperty("steadyFramesObserved", outcome.steadyFramesObserved());
            out.addProperty("error", !outcome.error().isEmpty()
                    ? outcome.error()
                    : (newVvl.isEmpty() ? "" : "New VVL errors detected during steady-frame wait"));
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        });
    }

    private CompletableFuture<String> handleReloadShaders() {
        host.vvlTracker().pollLogFile();
        int vvlCheckpoint = host.vvlTracker().totalErrorCount();
        ShaderReloadPrecheck precheck = host.buildReloadPrecheck();
        return host.shaderManager().reloadShadersAndAwait(precheck).thenApply(outcome -> {
            host.vvlTracker().pollLogFile();
            List<String> newVvl = host.vvlTracker().errorsSince(vvlCheckpoint);
            boolean ok = outcome.ok() && newVvl.isEmpty();
            String err = !outcome.lastError().isEmpty()
                    ? outcome.lastError()
                    : (newVvl.isEmpty() ? "" : "New VVL errors detected during shader hot-reload");
            JsonObject out = new JsonObject();
            out.addProperty("ok", ok);
            out.addProperty("shaderRecompileCount", outcome.shaderRecompileCount());
            out.addProperty("reloadAttemptCount", outcome.reloadAttemptCount());
            out.addProperty("compileDurationMs", outcome.compileDurationMs());
            out.addProperty("lastError", err);
            out.addProperty("refreshedIsaPassCount", outcome.refreshedIsaPassCount());
            out.add("newVvlErrors", toJsonArray(newVvl));
            return out.toString();
        });
    }

    private CompletableFuture<String> handlePose(JsonObject req) {
        if (req.has("unlock") && req.get("unlock").getAsBoolean()) {
            return CompletableFuture.completedFuture(actionOutcomeJson(host.puppetController().unlockPose()));
        }
        List<String> statusEffects = new ArrayList<>();
        if (req.has("statusEffects") && req.get("statusEffects").isJsonArray()) {
            for (JsonElement elem : req.getAsJsonArray("statusEffects")) {
                if (elem != null && !elem.isJsonNull()) {
                    statusEffects.add(elem.getAsString());
                }
            }
        }
        PoseLockState.PoseSpec pose = new PoseLockState.PoseSpec(
                req.has("x") ? req.get("x").getAsDouble() : 0.0,
                req.has("y") ? req.get("y").getAsDouble() : 64.0,
                req.has("z") ? req.get("z").getAsDouble() : 0.0,
                req.has("yaw") ? req.get("yaw").getAsFloat() : 0.0f,
                req.has("pitch") ? req.get("pitch").getAsFloat() : 0.0f,
                req.has("fov") && !req.get("fov").isJsonNull() ? req.get("fov").getAsInt() : 70,
                req.has("cameraType") && !req.get("cameraType").isJsonNull()
                        ? req.get("cameraType").getAsString() : "FIRST_PERSON",
                req.has("timeOfDay") && !req.get("timeOfDay").isJsonNull() ? req.get("timeOfDay").getAsLong() : null,
                req.has("weather") && !req.get("weather").isJsonNull() ? req.get("weather").getAsString() : null,
                req.has("tickFreeze") && !req.get("tickFreeze").isJsonNull() ? req.get("tickFreeze").getAsBoolean() : null,
                req.has("frozenElapsedSeconds") && !req.get("frozenElapsedSeconds").isJsonNull()
                        ? req.get("frozenElapsedSeconds").getAsFloat() : 0.0f,
                req.has("dimension") && !req.get("dimension").isJsonNull() ? req.get("dimension").getAsString() : null,
                req.has("biome") && !req.get("biome").isJsonNull() ? req.get("biome").getAsString() : null,
                req.has("immersion") && !req.get("immersion").isJsonNull() ? req.get("immersion").getAsString() : null,
                statusEffects);
        host.steadyCoordinator().markWorldMutated();
        return CompletableFuture.completedFuture(actionOutcomeJson(host.puppetController().applyPoseLock(pose)));
    }

    private CompletableFuture<String> handleScenario(JsonObject req) {
        String op = req.has("action") && !req.get("action").isJsonNull()
                ? req.get("action").getAsString()
                : (req.has("preset") || req.has("id") ? "apply" : "list");
        if ("list".equalsIgnoreCase(op)) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            JsonArray arr = new JsonArray();
            for (String id : ScenarioPresetCatalog.listIds()) {
                ScenarioPresetCatalog.ScenarioPreset preset = ScenarioPresetCatalog.get(id).orElseThrow();
                JsonObject item = new JsonObject();
                item.addProperty("id", preset.id());
                item.addProperty("description", preset.description());
                item.addProperty("dimension", preset.pose().dimension());
                item.addProperty("biome", preset.pose().biome());
                item.addProperty("weather", preset.pose().weather());
                item.addProperty("timeOfDay", preset.pose().timeOfDay());
                item.addProperty("immersion", preset.pose().immersion());
                arr.add(item);
            }
            out.add("scenarios", arr);
            return CompletableFuture.completedFuture(out.toString());
        }
        String presetId = req.has("preset") && !req.get("preset").isJsonNull()
                ? req.get("preset").getAsString()
                : (req.has("id") && !req.get("id").isJsonNull() ? req.get("id").getAsString() : "");
        var found = ScenarioPresetCatalog.get(presetId);
        if (found.isEmpty()) {
            return CompletableFuture.completedFuture(errorResponse(
                    "UNKNOWN_SCENARIO", "Unknown scenario preset: " + presetId));
        }
        ScenarioPresetCatalog.ScenarioPreset preset = found.get();
        PoseLockState.PoseSpec base = preset.pose();
        host.steadyCoordinator().markWorldMutated();
        WorldPuppetController.ActionOutcome outcome = (req.has("x") || req.has("y") || req.has("z")
                || req.has("yaw") || req.has("pitch"))
                ? host.puppetController().applyPoseLock(ScenarioPresetCatalog.withCoordinates(
                        preset,
                        req.has("x") ? req.get("x").getAsDouble() : base.x(),
                        req.has("y") ? req.get("y").getAsDouble() : base.y(),
                        req.has("z") ? req.get("z").getAsDouble() : base.z(),
                        req.has("yaw") ? req.get("yaw").getAsFloat() : base.yaw(),
                        req.has("pitch") ? req.get("pitch").getAsFloat() : base.pitch()))
                : host.puppetController().applyScenario(preset);
        return CompletableFuture.completedFuture(actionOutcomeJson(outcome));
    }

    private CompletableFuture<String> handleCommand(JsonObject req) {
        String command = req.has("command") ? req.get("command").getAsString() : "";
        host.steadyCoordinator().markWorldMutated();
        return CompletableFuture.completedFuture(
                actionOutcomeJson(host.puppetController().executeServerCommand(command)));
    }

    private CompletableFuture<String> handleWorldAction(JsonObject req) {
        String type = req.has("type") ? req.get("type").getAsString() : "";
        host.steadyCoordinator().markWorldMutated();
        WorldPuppetController puppet = host.puppetController();
        WorldPuppetController.ActionOutcome outcome = switch (type) {
            case "placeBlock" -> puppet.placeBlock(
                    req.get("x").getAsInt(), req.get("y").getAsInt(), req.get("z").getAsInt(),
                    req.get("block").getAsString(),
                    !req.has("updateNeighbors") || req.get("updateNeighbors").getAsBoolean());
            case "breakBlock" -> puppet.breakBlock(
                    req.get("x").getAsInt(), req.get("y").getAsInt(), req.get("z").getAsInt());
            case "equipItem" -> puppet.equipItem(req.get("item").getAsString());
            case "spawnTestEntity" -> puppet.spawnTestEntity(
                    req.get("entity").getAsString(),
                    req.get("x").getAsDouble(), req.get("y").getAsDouble(), req.get("z").getAsDouble(),
                    !req.has("noAi") || req.get("noAi").getAsBoolean());
            case "attackEntity" -> puppet.attackEntity(req.get("entity").getAsString());
            default -> WorldPuppetController.ActionOutcome.error(
                    "UNKNOWN_WORLD_ACTION", "Unsupported worldAction type: " + type);
        };
        return CompletableFuture.completedFuture(actionOutcomeJson(outcome));
    }

    private CompletableFuture<String> handleBookmarks(JsonObject req) {
        String op = req.has("action") ? req.get("action").getAsString() : "list";
        JsonObject out = new JsonObject();
        switch (op) {
            case "list" -> {
                out.addProperty("ok", true);
                JsonArray arr = new JsonArray();
                for (BookmarkStore.SceneBookmark bm : host.bookmarkStore().listAll()) {
                    arr.add(BookmarkStore.toJson(bm));
                }
                out.add("bookmarks", arr);
            }
            case "save" -> {
                String id = req.has("id") ? req.get("id").getAsString() : "";
                String msg = host.saveCurrentBookmark(safeMinecraft(), id);
                out.addProperty("ok", !msg.startsWith("Cannot"));
                out.addProperty("message", msg);
            }
            case "goto" -> {
                String id = req.has("id") ? req.get("id").getAsString() : "";
                String msg = host.gotoBookmark(id);
                out.addProperty("ok", msg.startsWith("Locked"));
                out.addProperty("message", msg);
            }
            case "delete" -> {
                String id = req.has("id") ? req.get("id").getAsString() : "";
                out.addProperty("ok", host.bookmarkStore().delete(id));
            }
            default -> {
                out.addProperty("ok", false);
                out.addProperty("error", "Unknown bookmark action: " + op);
            }
        }
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleTraces(JsonObject req) {
        String op = req.has("action") ? req.get("action").getAsString() : "list";
        JsonObject out = new JsonObject();
        switch (op) {
            case "list" -> {
                out.addProperty("ok", true);
                out.add("traces", toJsonArray(host.listSavedTraces()));
                out.addProperty("mode", host.tracePlayer().mode().name());
            }
            case "start" -> {
                String name = req.has("name") ? req.get("name").getAsString() : "trace";
                String msg = host.startTraceRecording(safeMinecraft(), name);
                out.addProperty("ok", msg.startsWith("Started"));
                out.addProperty("message", msg);
            }
            case "stop" -> {
                String msg = host.stopTraceRecording();
                out.addProperty("ok", msg.startsWith("Saved"));
                out.addProperty("message", msg);
            }
            case "play" -> {
                String name = req.has("name") ? req.get("name").getAsString() : "";
                boolean stepped = req.has("stepped") && req.get("stepped").getAsBoolean();
                String msg = host.playTrace(name, stepped);
                out.addProperty("ok", !msg.startsWith("Failed") && !msg.startsWith("Traces"));
                out.addProperty("message", msg);
            }
            case "step" -> {
                int count = req.has("count") ? Math.max(1, req.get("count").getAsInt()) : 1;
                out.addProperty("ok", true);
                out.addProperty("message", host.stepTrace(count));
            }
            case "pause" -> {
                host.tracePlayer().pause();
                out.addProperty("ok", true);
            }
            case "resume" -> {
                host.tracePlayer().resumeFullSpeed();
                out.addProperty("ok", true);
            }
            default -> {
                out.addProperty("ok", false);
                out.addProperty("error", "Unknown trace action: " + op);
            }
        }
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleTestbench(JsonObject req) {
        String subAction = req.has("action") ? req.get("action").getAsString() : "build";
        if ("rollback".equalsIgnoreCase(subAction) || "teardown".equalsIgnoreCase(subAction)) {
            return handleRollback();
        }
        int ox = req.has("originX") ? req.get("originX").getAsInt() : 0;
        int oy = req.has("originY") ? req.get("originY").getAsInt() : -60;
        int oz = req.has("originZ") ? req.get("originZ").getAsInt() : 0;
        host.steadyCoordinator().markWorldMutated();
        RenderTestbenchBuilder.BuildResult res = host.testbenchBuilder().buildAt(ox, oy, oz);
        if (res.ok()) {
            host.bookmarkStore().registerPresets(res.bookmarks());
        }
        JsonObject out = new JsonObject();
        out.addProperty("ok", res.ok());
        out.addProperty("error", res.error());
        out.addProperty("originX", res.originX());
        out.addProperty("originY", res.originY());
        out.addProperty("originZ", res.originZ());
        out.addProperty("placedBlocks", res.placedBlocks());
        out.addProperty("spawnedEntities", res.spawnedEntities());
        JsonArray bms = new JsonArray();
        for (RenderTestbenchBuilder.PresetBookmark bm : res.bookmarks()) {
            JsonObject item = new JsonObject();
            item.addProperty("id", bm.id());
            item.addProperty("description", bm.description());
            item.addProperty("heldItem", bm.heldItemSpec());
            bms.add(item);
        }
        out.add("bookmarks", bms);
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleRollback() {
        host.steadyCoordinator().markWorldMutated();
        WorldPuppetController.RollbackOutcome res = host.puppetController().rollbackAll();
        JsonObject out = new JsonObject();
        out.addProperty("ok", res.ok());
        out.addProperty("error", res.error());
        out.addProperty("restoredBlocks", res.summary().restoredBlocks());
        out.addProperty("removedEntities", res.summary().removedEntities());
        out.addProperty("restoredInventorySlots", res.summary().restoredInventorySlots());
        out.addProperty("restoredConfigKeys", res.summary().restoredConfigKeys());
        out.addProperty("restoredPlayer", res.summary().restoredPlayer());
        out.addProperty("restoredWorldEnv", res.summary().restoredWorldEnv());
        out.addProperty("restoredBiomes", res.summary().restoredBiomes());
        out.addProperty("restoredStatusEffects", res.summary().restoredStatusEffects());
        return CompletableFuture.completedFuture(out.toString());
    }

    static JsonArray toJsonArray(List<String> items) {
        JsonArray arr = new JsonArray();
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }

    private static String actionOutcomeJson(WorldPuppetController.ActionOutcome outcome) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", outcome.ok());
        out.addProperty("errorCode", outcome.errorCode());
        out.addProperty("message", outcome.message());
        return out.toString();
    }

    private static JsonObject parseJsonOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            return new JsonObject();
        }
        try {
            var parsed = JsonParser.parseString(raw);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException _) {
            return new JsonObject();
        }
    }

    private static String errorResponse(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", Objects.requireNonNullElse(message, ""));
        return out.toString();
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }
}
