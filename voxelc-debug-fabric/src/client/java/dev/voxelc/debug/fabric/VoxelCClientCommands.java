package dev.voxelc.debug.fabric;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.voxelc.debug.fabric.support.DebugFabricServiceSupport;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * Registers Fabric client commands ({@code /voxelc bookmark|testbench|scenario|rollback})
 * delegating mutating actions through {@link ClientAutomationController}'s {@link
 * StatefulActionMutex} so chat commands never interleave with HTTP/CLI automation.
 */
public final class VoxelCClientCommands {

    private VoxelCClientCommands() {}

    /**
     * Registers the {@code /voxelc} client command tree using {@code controllerSupplier}.
     *
     * @param controllerSupplier supplier returning the active {@link ClientAutomationController}
     */
    public static void register(Supplier<ClientAutomationController> controllerSupplier) {
        Objects.requireNonNull(controllerSupplier, "controllerSupplier");
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, _) ->
                dispatcher.register(
                        ClientCommands.literal("voxelc")
                                .then(
                                        ClientCommands.literal("bookmark")
                                                .then(
                                                        ClientCommands.literal("list")
                                                                .executes(ctx -> {
                                                                    ClientAutomationController
                                                                            ctrl =
                                                                                    controllerSupplier
                                                                                            .get();
                                                                    return reply(
                                                                            ctx.getSource(),
                                                                            ctrl != null
                                                                                    ? "Bookmarks: "
                                                                                            + ctrl.bookmarkStore()
                                                                                                    .listIds()
                                                                                    : "VoxelC automation unavailable");
                                                                }))
                                                .then(
                                                        ClientCommands.literal("save")
                                                                .then(
                                                                        ClientCommands.argument(
                                                                                        "name",
                                                                                        StringArgumentType
                                                                                                .word())
                                                                                .executes(ctx -> {
                                                                                    String name =
                                                                                            StringArgumentType
                                                                                                    .getString(
                                                                                                            ctx,
                                                                                                            "name");
                                                                                    return runSerializedAsync(
                                                                                            ctx
                                                                                                    .getSource(),
                                                                                            controllerSupplier
                                                                                                    .get(),
                                                                                            "bookmark.save",
                                                                                            ctrl ->
                                                                                                    ctrl
                                                                                                            .saveCurrentBookmarkAsync(
                                                                                                                    name));
                                                                                })))
                                                .then(
                                                        ClientCommands.literal("goto")
                                                                .then(
                                                                        ClientCommands.argument(
                                                                                        "name",
                                                                                        StringArgumentType
                                                                                                .word())
                                                                                .executes(ctx -> {
                                                                                    String name =
                                                                                            StringArgumentType
                                                                                                    .getString(
                                                                                                            ctx,
                                                                                                            "name");
                                                                                    return runSerializedAsync(
                                                                                            ctx
                                                                                                    .getSource(),
                                                                                            controllerSupplier
                                                                                                    .get(),
                                                                                            "bookmark.goto",
                                                                                            ctrl ->
                                                                                                    ctrl
                                                                                                            .gotoBookmarkAsync(
                                                                                                                    name));
                                                                                })))
                                                .then(
                                                        ClientCommands.literal("delete")
                                                                .then(
                                                                        ClientCommands.argument(
                                                                                        "name",
                                                                                        StringArgumentType
                                                                                                .word())
                                                                                .executes(ctx -> {
                                                                                    String name =
                                                                                            StringArgumentType
                                                                                                    .getString(
                                                                                                            ctx,
                                                                                                            "name");
                                                                                    return runSerialized(
                                                                                            ctx
                                                                                                    .getSource(),
                                                                                            controllerSupplier
                                                                                                    .get(),
                                                                                            "bookmark.delete",
                                                                                            ctrl ->
                                                                                                    ctrl.bookmarkStore()
                                                                                                                    .delete(
                                                                                                                            name)
                                                                                                            ? "Deleted bookmark: "
                                                                                                                    + name
                                                                                                            : "Bookmark not found: "
                                                                                                                    + name);
                                                                                }))))
                                .then(
                                        ClientCommands.literal("testbench")
                                                .then(
                                                        ClientCommands.literal("build")
                                                                .executes(ctx ->
                                                                        runSerialized(
                                                                                ctx.getSource(),
                                                                                controllerSupplier
                                                                                        .get(),
                                                                                "testbench.build",
                                                                                ClientAutomationController
                                                                                        ::buildDefaultTestbenchSummary)))
                                                .then(
                                                        ClientCommands.literal("teardown")
                                                                .executes(ctx ->
                                                                        runSerialized(
                                                                                ctx.getSource(),
                                                                                controllerSupplier
                                                                                        .get(),
                                                                                "testbench.teardown",
                                                                                ClientAutomationController
                                                                                        ::rollbackSummaryText))))
                                .then(
                                        ClientCommands.literal("scenario")
                                                .executes(ctx ->
                                                        reply(
                                                                ctx.getSource(),
                                                                "Scenarios: "
                                                                        + ScenarioPresetCatalog
                                                                                .listIds()))
                                                .then(
                                                        ClientCommands.argument(
                                                                        "preset",
                                                                        StringArgumentType.word())
                                                                .executes(ctx -> {
                                                                    String preset =
                                                                            StringArgumentType
                                                                                    .getString(
                                                                                            ctx,
                                                                                            "preset");
                                                                    if ("list"
                                                                            .equalsIgnoreCase(
                                                                                    preset)) {
                                                                        return reply(
                                                                                ctx.getSource(),
                                                                                "Scenarios: "
                                                                                        + ScenarioPresetCatalog
                                                                                                .listIds());
                                                                    }
                                                                    return runSerialized(
                                                                            ctx.getSource(),
                                                                            controllerSupplier
                                                                                    .get(),
                                                                            "scenario." + preset,
                                                                            ctrl ->
                                                                                    ctrl
                                                                                            .applyScenarioPreset(
                                                                                                    preset));
                                                                })))
                                .then(
                                        ClientCommands.literal("flight")
                                                .then(
                                                        ClientCommands.literal("record")
                                                                .then(
                                                                        ClientCommands.argument(
                                                                                        "name",
                                                                                        StringArgumentType
                                                                                                .word())
                                                                                .executes(ctx -> {
                                                                                    String name =
                                                                                            StringArgumentType
                                                                                                    .getString(
                                                                                                            ctx,
                                                                                                            "name");
                                                                                    ClientAutomationController
                                                                                            ctrl =
                                                                                                    controllerSupplier
                                                                                                            .get();
                                                                                    if (ctrl
                                                                                            == null) {
                                                                                        return reply(
                                                                                                ctx
                                                                                                        .getSource(),
                                                                                                "VoxelC automation unavailable");
                                                                                    }
                                                                                    return reply(
                                                                                            ctx
                                                                                                    .getSource(),
                                                                                            ctrl.flightRecorder()
                                                                                                    .start(
                                                                                                            name,
                                                                                                            ctrl
                                                                                                                    .activeWorldName(),
                                                                                                            ctrl.bootConfig()
                                                                                                                    .autotestPreset(),
                                                                                                            System
                                                                                                                            .nanoTime()
                                                                                                                    / 1_000_000L));
                                                                                })))
                                                .then(
                                                        ClientCommands.literal("stop")
                                                                .executes(ctx -> {
                                                                    ClientAutomationController
                                                                            ctrl =
                                                                                    controllerSupplier
                                                                                            .get();
                                                                    return reply(
                                                                            ctx.getSource(),
                                                                            ctrl != null
                                                                                    ? ctrl
                                                                                            .stopFlightRecording()
                                                                                    : "VoxelC automation unavailable");
                                                                }))
                                                .then(
                                                        ClientCommands.literal("list")
                                                                .executes(ctx -> {
                                                                    ClientAutomationController
                                                                            ctrl =
                                                                                    controllerSupplier
                                                                                            .get();
                                                                    return reply(
                                                                            ctx.getSource(),
                                                                            ctrl != null
                                                                                    ? ctrl
                                                                                            .listFlightRecordings()
                                                                                    : "VoxelC automation unavailable");
                                                                })))
                                .then(
                                        ClientCommands.literal("rollback")
                                                .executes(ctx ->
                                                        runSerialized(
                                                                ctx.getSource(),
                                                                controllerSupplier.get(),
                                                                "rollback",
                                                                ClientAutomationController
                                                                        ::rollbackSummaryText)))));
    }

    private static int runSerialized(
            FabricClientCommandSource source,
            ClientAutomationController ctrl,
            String actionName,
            Function<ClientAutomationController, String> action) {
        return runSerializedAsync(
                source, ctrl, actionName, c -> CompletableFuture.completedFuture(action.apply(c)));
    }

    private static int runSerializedAsync(
            FabricClientCommandSource source,
            ClientAutomationController ctrl,
            String actionName,
            Function<ClientAutomationController, CompletableFuture<String>> action) {
        if (ctrl == null) {
            return reply(source, "VoxelC automation unavailable");
        }
        Minecraft mc = source.getClient();
        ctrl.runCommandMutationAsync(actionName, () -> action.apply(ctrl))
                .whenComplete((msg, err) -> {
                    String feedback =
                            err != null
                                    ? "Action '"
                                            + actionName
                                            + "' failed: "
                                            + DebugFabricServiceSupport.unwrapMessage(err)
                                    : Objects.requireNonNullElse(msg, "Done");
                    Runnable send =
                            () -> source.sendFeedback(Component.literal("[VoxelC] " + feedback));
                    if (mc != null && !mc.isSameThread()) {
                        mc.execute(send);
                    } else {
                        send.run();
                    }
                });
        return 1;
    }

    private static int reply(FabricClientCommandSource source, String message) {
        source.sendFeedback(Component.literal("[VoxelC] " + message));
        return 1;
    }
}
