package dev.voxelc.debug.fabric;

import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.errorJson;
import static dev.voxelc.debug.fabric.support.DebugFabricServiceSupport.safeMinecraft;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.adapter.render.ShaderReloadPrecheck;
import dev.voxelc.api.automation.AutomationHostBridge;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLVideo;

/**
 * JSON action dispatcher separating HTTP/CLI command parsing and serialization from {@link
 * ClientAutomationController}'s lifecycle and tick state management.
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

    CompletableFuture<String> submitClientCommandAsync(
            String actionName, Supplier<CompletableFuture<String>> task) {
        Objects.requireNonNull(task, "task");
        return actionMutex.submit(
                "cmd:" + Objects.requireNonNullElse(actionName, "client"),
                false,
                StatefulActionMutex.DEFAULT_TIMEOUT_MS,
                () ->
                        "Another VoxelC automation action is running: "
                                + actionMutex.activeActionName(),
                task);
    }

    CompletableFuture<String> dispatch(String action, String requestJson) {
        return dispatch(action, requestJson, StatefulActionMutex.DEFAULT_TIMEOUT_MS);
    }

    CompletableFuture<String> dispatch(String action, String requestJson, long timeoutMs) {
        JsonObject req;
        try {
            req = parseJsonOrThrow(requestJson);
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(errorJson("INVALID_REQUEST", ex.getMessage()));
        }
        String key = action == null ? "" : action;
        return switch (key) {
            case AutomationHostBridge.ACTION_STATUS ->
                    CompletableFuture.completedFuture(host.statusJson());
            case AutomationHostBridge.ACTION_SHUTDOWN -> handleShutdown();
            case AutomationHostBridge.ACTION_WINDOW -> handleWindow(req);
            default -> {
                boolean failIfBusy;
                try {
                    failIfBusy = optionalBoolean(req, "failIfBusy", false);
                } catch (IllegalArgumentException ex) {
                    yield CompletableFuture.completedFuture(
                            errorJson("INVALID_REQUEST", ex.getMessage()));
                }
                yield actionMutex.submit(
                        key,
                        failIfBusy,
                        timeoutMs,
                        () ->
                                errorJson(
                                        "BUSY",
                                        "Another stateful action is running: "
                                                + actionMutex.activeActionName()),
                        () -> dispatchStatefulSafe(key, req));
            }
        };
    }

    private CompletableFuture<String> dispatchStatefulSafe(String action, JsonObject req) {
        try {
            return dispatchStateful(action, req);
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(errorJson("INVALID_REQUEST", ex.getMessage()));
        }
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
            case AutomationHostBridge.ACTION_CAPTURE_PROBE ->
                    host.captureService().handleProbe(req, host);
            case AutomationHostBridge.ACTION_TESTBENCH -> handleTestbench(req);
            case AutomationHostBridge.ACTION_ROLLBACK -> handleRollback();
            case AutomationHostBridge.ACTION_CAPTURE_RUN ->
                    host.captureService().handleCaptureRun(req);
            case AutomationHostBridge.ACTION_CAPTURE_REPRO ->
                    host.reproExportService().handleExportRepro(req);
            case AutomationHostBridge.ACTION_INSPECT_PIXEL ->
                    host.pixelXRayService().handleInspectPixel(req);
            case AutomationHostBridge.ACTION_INSPECT_FRAME_AUDIT ->
                    host.frameVramAuditService().handleFrameAudit(req);
            case AutomationHostBridge.ACTION_INSPECT_COLUMN ->
                    host.lodInspectService().handleInspectColumn(req);
            case AutomationHostBridge.ACTION_INSPECT_LOD_MAP ->
                    host.lodInspectService().handleInspectLodMap(req);
            case AutomationHostBridge.ACTION_INSPECT_XRAY_LATEST ->
                    host.lodInspectService().handleInspectXrayLatest();
            case AutomationHostBridge.ACTION_CONTROL_FREEZE ->
                    runOnClientThreadIfPresent(
                            safeMinecraft(),
                            () ->
                                    host.freeCamController()
                                            .handleControlFreeze(req, safeMinecraft()));
            case AutomationHostBridge.ACTION_CONTROL_FREECAM ->
                    runOnClientThreadIfPresent(
                            safeMinecraft(),
                            () ->
                                    host.freeCamController()
                                            .handleControlFreecam(req, safeMinecraft()));
            case AutomationHostBridge.ACTION_CONTROL_RENDER_FILTER ->
                    CompletableFuture.completedFuture(
                            host.freeCamController().handleControlRenderFilter(req));
            case AutomationHostBridge.ACTION_OFFLINE_INSPECT -> host.handleOfflineInspectAsync(req);
            default ->
                    CompletableFuture.completedFuture(
                            errorJson(
                                    "UNSUPPORTED_ACTION", "Unknown automation action: " + action));
        };
    }

    private CompletableFuture<String> handleWindow(JsonObject req) {
        String op =
                req.has("action") && !req.get("action").isJsonNull()
                        ? req.get("action").getAsString().trim()
                        : "restore";
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.getWindow() == null) {
            return CompletableFuture.completedFuture(
                    errorJson("WINDOW_UNAVAILABLE", "Minecraft Window is unavailable"));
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
                    future.complete(
                            errorJson("UNKNOWN_WINDOW_ACTION", "Unsupported window action: " + op));
                    return;
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("action", op);
                out.addProperty("wasIconified", wasIconified);
                out.addProperty("windowIconified", mc.getWindow().isIconified());
                future.complete(out.toString());
            } catch (RuntimeException t) {
                future.complete(errorJson("WINDOW_RESTORE_FAILED", t.getMessage()));
            }
        });
        return future;
    }

    private CompletableFuture<String> handleShutdown() {
        host.requestGracefulShutdown();
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("shuttingDown", true);
        out.addProperty("pid", ProcessHandle.current().pid());
        out.addProperty("startedAtEpochMs", host.instanceDiscovery().startedAtEpochMs());
        out.addProperty("port", host.instanceDiscovery().boundPort());
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleAwaitSteadyFrame(JsonObject req) {
        host.vvlTracker().pollLogFile();
        int vvlCheckpoint = host.vvlTracker().totalErrorCount();
        int minFrames =
                Math.max(
                        1,
                        optionalInt(
                                req,
                                "minSteadyFrames",
                                SteadyFrameCoordinator.DEFAULT_MIN_STEADY_FRAMES));
        boolean frozen = host.isStreamingFrozen();
        boolean requireVanilla =
                !frozen
                        && optionalBoolean(
                                req, "includeVanillaChunks", !host.isTerrainReadyForTakeover());

        String blocking = host.buildReloadPrecheck().blockingReason();
        if (blocking != null) {
            return CompletableFuture.completedFuture(
                    errorJson("CLIENT_NOT_RENDERING_WORLD", blocking));
        }

        return host.steadyCoordinator()
                .awaitSteadyFrame(minFrames, requireVanilla, frozen)
                .thenApply(outcome -> {
                    host.vvlTracker().pollLogFile();
                    List<String> newVvl = host.vvlTracker().errorsSince(vvlCheckpoint);
                    boolean ok = outcome.ok() && newVvl.isEmpty();
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", ok);
                    out.addProperty("convergedFrameIndex", outcome.convergedFrameIndex());
                    out.addProperty("steadyFramesObserved", outcome.steadyFramesObserved());
                    out.addProperty(
                            "error",
                            !outcome.error().isEmpty()
                                    ? outcome.error()
                                    : (newVvl.isEmpty()
                                            ? ""
                                            : "New VVL errors detected during steady-frame wait"));
                    out.add("newVvlErrors", toJsonArray(newVvl));
                    return out.toString();
                });
    }

    private CompletableFuture<String> handleReloadShaders() {
        host.vvlTracker().pollLogFile();
        int vvlCheckpoint = host.vvlTracker().totalErrorCount();
        ShaderReloadPrecheck precheck = host.buildReloadPrecheck();
        return host.shaderManager()
                .reloadShadersAndAwait(precheck)
                .thenApply(outcome -> {
                    host.vvlTracker().pollLogFile();
                    List<String> newVvl = host.vvlTracker().errorsSince(vvlCheckpoint);
                    boolean ok = outcome.ok() && newVvl.isEmpty();
                    String err =
                            !outcome.lastError().isEmpty()
                                    ? outcome.lastError()
                                    : (newVvl.isEmpty()
                                            ? ""
                                            : "New VVL errors detected during shader hot-reload");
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
        if (optionalBoolean(req, "unlock", false)) {
            return CompletableFuture.completedFuture(
                    actionOutcomeJson(host.puppetController().unlockPose()));
        }
        PoseLockState.PoseSpec pose = parsePoseSpec(req);
        host.steadyCoordinator().markWorldMutated();
        return CompletableFuture.completedFuture(
                actionOutcomeJson(host.puppetController().applyPoseLock(pose)));
    }

    static PoseLockState.PoseSpec parsePoseSpec(JsonObject req) {
        List<String> statusEffects = new ArrayList<>();
        if (req.has("statusEffects") && !req.get("statusEffects").isJsonNull()) {
            if (!req.get("statusEffects").isJsonArray()) {
                throw new IllegalArgumentException("Field 'statusEffects' must be a JSON array");
            }
            for (JsonElement elem : req.getAsJsonArray("statusEffects")) {
                if (elem != null && !elem.isJsonNull()) {
                    statusEffects.add(elem.getAsString());
                }
            }
        }
        Float zoomFactor =
                hasNonNull(req, "zoomFactor")
                        ? optionalPositiveFloatObj(req, "zoomFactor")
                        : optionalPositiveFloatObj(req, "zoom");
        double rawFov = optionalDouble(req, "fov", 70.0);
        int baseFov = Math.clamp((int) Math.round(rawFov), 30, 110);
        Float fovModifier =
                hasNonNull(req, "fovModifier")
                        ? optionalPositiveFloatObj(req, "fovModifier")
                        : (Math.abs(rawFov - baseFov) > 1e-3 && baseFov > 0
                                ? (float) (rawFov / baseFov)
                                : null);
        return new PoseLockState.PoseSpec(
                optionalDouble(req, "x", 0.0),
                optionalDouble(req, "y", 64.0),
                optionalDouble(req, "z", 0.0),
                optionalFloat(req, "yaw", 0.0f),
                optionalFloat(req, "pitch", 0.0f),
                baseFov,
                optionalString(req, "cameraType", "FIRST_PERSON"),
                optionalLongObj(req, "timeOfDay"),
                optionalNullableString(req, "weather"),
                optionalBooleanObj(req, "tickFreeze"),
                optionalFloat(req, "frozenElapsedSeconds", 0.0f),
                optionalNullableString(req, "dimension"),
                optionalNullableString(req, "biome"),
                optionalNullableString(req, "immersion"),
                statusEffects,
                zoomFactor,
                fovModifier);
    }

    private CompletableFuture<String> handleScenario(JsonObject req) {
        String op = optionalNullableString(req, "action");
        if (op == null) {
            op = (req.has("preset") || req.has("id")) ? "apply" : "list";
        }
        if ("list".equalsIgnoreCase(op)) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            JsonArray arr = new JsonArray();
            for (String id : ScenarioPresetCatalog.listIds()) {
                ScenarioPresetCatalog.ScenarioPreset preset =
                        ScenarioPresetCatalog.get(id).orElseThrow();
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
        String presetId = optionalNullableString(req, "preset");
        if (presetId == null) {
            presetId = optionalString(req, "id", "");
        }
        var found = ScenarioPresetCatalog.get(presetId);
        if (found.isEmpty()) {
            return CompletableFuture.completedFuture(
                    errorJson("UNKNOWN_SCENARIO", "Unknown scenario preset: " + presetId));
        }
        ScenarioPresetCatalog.ScenarioPreset preset = found.get();
        PoseLockState.PoseSpec base = preset.pose();
        host.steadyCoordinator().markWorldMutated();
        boolean hasOverrides =
                hasNonNull(req, "x")
                        || hasNonNull(req, "y")
                        || hasNonNull(req, "z")
                        || hasNonNull(req, "yaw")
                        || hasNonNull(req, "pitch");
        WorldPuppetController.ActionOutcome outcome =
                hasOverrides
                        ? host.puppetController()
                                .applyPoseLock(
                                        ScenarioPresetCatalog.withCoordinates(
                                                preset,
                                                optionalDouble(req, "x", base.x()),
                                                optionalDouble(req, "y", base.y()),
                                                optionalDouble(req, "z", base.z()),
                                                optionalFloat(req, "yaw", base.yaw()),
                                                optionalFloat(req, "pitch", base.pitch())))
                        : host.puppetController().applyScenario(preset);
        return CompletableFuture.completedFuture(actionOutcomeJson(outcome));
    }

    private CompletableFuture<String> handleCommand(JsonObject req) {
        String command = optionalString(req, "command", "");
        host.steadyCoordinator().markWorldMutated();
        return CompletableFuture.completedFuture(
                actionOutcomeJson(host.puppetController().executeServerCommand(command)));
    }

    private CompletableFuture<String> handleWorldAction(JsonObject req) {
        String type = optionalString(req, "type", "");
        WorldPuppetController puppet = host.puppetController();
        WorldPuppetController.ActionOutcome outcome =
                switch (type) {
                    case "placeBlock" -> {
                        int x = requireInt(req, "x");
                        int y = requireInt(req, "y");
                        int z = requireInt(req, "z");
                        String block = requireNonBlankString(req, "block");
                        boolean updateNeighbors = optionalBoolean(req, "updateNeighbors", true);
                        host.steadyCoordinator().markWorldMutated();
                        yield puppet.placeBlock(x, y, z, block, updateNeighbors);
                    }
                    case "breakBlock" -> {
                        int x = requireInt(req, "x");
                        int y = requireInt(req, "y");
                        int z = requireInt(req, "z");
                        host.steadyCoordinator().markWorldMutated();
                        yield puppet.breakBlock(x, y, z);
                    }
                    case "equipItem" -> {
                        String item = requireNonBlankString(req, "item");
                        host.steadyCoordinator().markWorldMutated();
                        yield puppet.equipItem(item);
                    }
                    case "spawnTestEntity" -> {
                        String entity = requireNonBlankString(req, "entity");
                        double x = requireDouble(req, "x");
                        double y = requireDouble(req, "y");
                        double z = requireDouble(req, "z");
                        boolean noAi = optionalBoolean(req, "noAi", true);
                        host.steadyCoordinator().markWorldMutated();
                        yield puppet.spawnTestEntity(entity, x, y, z, noAi);
                    }
                    case "attackEntity" -> {
                        String entity = requireNonBlankString(req, "entity");
                        host.steadyCoordinator().markWorldMutated();
                        yield puppet.attackEntity(entity);
                    }
                    default ->
                            WorldPuppetController.ActionOutcome.error(
                                    "UNKNOWN_WORLD_ACTION",
                                    "Unsupported worldAction type: " + type);
                };
        return CompletableFuture.completedFuture(actionOutcomeJson(outcome));
    }

    private CompletableFuture<String> handleBookmarks(JsonObject req) {
        String op = optionalString(req, "action", "list");
        if ("save".equals(op)) {
            String id = optionalString(req, "id", "");
            return host.saveCurrentBookmarkAsync(id)
                    .thenApply(msg -> {
                        JsonObject out = new JsonObject();
                        out.addProperty("ok", !msg.startsWith("Cannot"));
                        out.addProperty("message", msg);
                        return out.toString();
                    });
        }
        if ("goto".equals(op)) {
            String id = optionalString(req, "id", "");
            return host.gotoBookmarkAsync(id)
                    .thenApply(msg -> {
                        JsonObject out = new JsonObject();
                        out.addProperty("ok", msg.startsWith("Locked"));
                        out.addProperty("message", msg);
                        return out.toString();
                    });
        }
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
            case "delete" -> {
                String id = optionalString(req, "id", "");
                out.addProperty("ok", host.bookmarkStore().delete(id));
            }
            default -> {
                out.addProperty("ok", false);
                out.addProperty("error", "Unknown bookmark action: " + op);
            }
        }
        return CompletableFuture.completedFuture(out.toString());
    }

    private CompletableFuture<String> handleTestbench(JsonObject req) {
        String subAction = optionalString(req, "action", "build").trim();
        if ("rollback".equalsIgnoreCase(subAction) || "teardown".equalsIgnoreCase(subAction)) {
            return handleRollback();
        }
        if ("status".equalsIgnoreCase(subAction)) {
            UndoSnapshotJournal journal = host.puppetController().undoJournal();
            List<String> registeredBenchBookmarks =
                    host.bookmarkStore().listIds().stream()
                            .filter(id -> id.startsWith("bench_"))
                            .toList();
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("action", "status");
            out.addProperty("hasPendingUndo", journal.hasPendingUndo());
            out.addProperty("trackedBlocks", journal.trackedBlockCount());
            out.addProperty("trackedEntities", journal.trackedEntityCount());
            out.addProperty("poseLocked", host.puppetController().poseLockState().isLocked());
            out.add("registeredBenchBookmarks", toJsonArray(registeredBenchBookmarks));
            return CompletableFuture.completedFuture(out.toString());
        }
        if (!"build".equalsIgnoreCase(subAction)) {
            return CompletableFuture.completedFuture(
                    errorJson(
                            "UNKNOWN_TESTBENCH_ACTION",
                            "Unsupported testbench action: "
                                    + subAction
                                    + " (expected build|teardown|rollback|status)"));
        }
        int ox = optionalInt(req, "originX", 0);
        int oy = optionalInt(req, "originY", host.defaultTestbenchOriginY());
        int oz = optionalInt(req, "originZ", 0);
        host.steadyCoordinator().markWorldMutated();
        host.isolateTestbenchHorizon();
        RenderTestbenchBuilder.BuildResult res;
        boolean builtOk = false;
        try {
            res = host.testbenchBuilder().buildAt(ox, oy, oz);
            if (res.ok()) {
                builtOk = true;
                host.bookmarkStore().registerPresets(res.bookmarks());
            }
        } finally {
            if (!builtOk) {
                host.restoreTestbenchHorizon();
            }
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
        host.restoreTestbenchHorizon();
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

    private static JsonObject parseJsonOrThrow(String raw) {
        if (raw == null || raw.isBlank()) {
            return new JsonObject();
        }
        try {
            var parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                throw new IllegalArgumentException("Request body must be a JSON object");
            }
            return parsed.getAsJsonObject();
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Malformed JSON request: " + ex.getMessage(), ex);
        }
    }

    private static boolean hasNonNull(JsonObject req, String key) {
        return req.has(key) && !req.get(key).isJsonNull();
    }

    private static int requireInt(JsonObject req, String key) {
        if (!hasNonNull(req, key)) {
            throw new IllegalArgumentException("Missing required integer field '" + key + "'");
        }
        try {
            return req.get(key).getAsInt();
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Field '" + key + "' must be an integer", ex);
        }
    }

    private static double requireDouble(JsonObject req, String key) {
        if (!hasNonNull(req, key)) {
            throw new IllegalArgumentException("Missing required numeric field '" + key + "'");
        }
        try {
            double v = req.get(key).getAsDouble();
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("Field '" + key + "' must be finite");
            }
            return v;
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Field '" + key + "' must be numeric", ex);
        }
    }

    private static String requireNonBlankString(JsonObject req, String key) {
        if (!hasNonNull(req, key)) {
            throw new IllegalArgumentException("Missing required string field '" + key + "'");
        }
        try {
            String s = req.get(key).getAsString();
            if (s == null || s.isBlank()) {
                throw new IllegalArgumentException("Field '" + key + "' must not be blank");
            }
            return s;
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Field '" + key + "' must be a string", ex);
        }
    }

    private static int optionalInt(JsonObject req, String key, int def) {
        if (!hasNonNull(req, key)) {
            return def;
        }
        try {
            return req.get(key).getAsInt();
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Field '" + key + "' must be an integer", ex);
        }
    }

    private static double optionalDouble(JsonObject req, String key, double def) {
        if (!hasNonNull(req, key)) {
            return def;
        }
        try {
            double v = req.get(key).getAsDouble();
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("Field '" + key + "' must be finite");
            }
            return v;
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Field '" + key + "' must be numeric", ex);
        }
    }

    private static float optionalFloat(JsonObject req, String key, float def) {
        double v = optionalDouble(req, key, def);
        return (float) v;
    }

    private static Float optionalPositiveFloatObj(JsonObject req, String key) {
        if (!hasNonNull(req, key)) {
            return null;
        }
        JsonElement el = req.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(
                    "Field '" + key + "' must be a positive finite number");
        }
        double v = el.getAsDouble();
        if (!Double.isFinite(v) || v <= 0.0) {
            throw new IllegalArgumentException(
                    "Field '" + key + "' must be a positive finite number");
        }
        return (float) v;
    }

    private static Long optionalLongObj(JsonObject req, String key) {
        if (!hasNonNull(req, key)) {
            return null;
        }
        try {
            return req.get(key).getAsLong();
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Field '" + key + "' must be a long integer", ex);
        }
    }

    private static boolean optionalBoolean(JsonObject req, String key, boolean def) {
        if (!hasNonNull(req, key)) {
            return def;
        }
        JsonElement el = req.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Field '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }

    private static Boolean optionalBooleanObj(JsonObject req, String key) {
        return hasNonNull(req, key) ? optionalBoolean(req, key, false) : null;
    }

    private static String optionalString(JsonObject req, String key, String def) {
        String s = optionalNullableString(req, key);
        return s != null ? s : def;
    }

    private static String optionalNullableString(JsonObject req, String key) {
        if (!hasNonNull(req, key)) {
            return null;
        }
        JsonElement el = req.get(key);
        if (!el.isJsonPrimitive()) {
            throw new IllegalArgumentException("Field '" + key + "' must be a string");
        }
        return el.getAsString();
    }

    private static CompletableFuture<String> runOnClientThreadIfPresent(
            Minecraft mc, Supplier<String> task) {
        if (mc == null) {
            return CompletableFuture.completedFuture(task.get());
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                future.complete(task.get());
            } catch (RuntimeException ex) {
                future.completeExceptionally(ex);
            }
        });
        return future;
    }
}
