package dev.voxelc.debug.fabric;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Registers Fabric client commands ({@code /voxelc bookmark|trace|testbench|rollback}) delegating
 * directly to the instance-scoped {@link ClientAutomationController}.
 */
public final class VoxelCClientCommands {

    private VoxelCClientCommands() {
    }

    /**
     * Registers the {@code /voxelc} client command tree using {@code controllerSupplier}.
     *
     * @param controllerSupplier supplier returning the active {@link ClientAutomationController}
     */
    public static void register(Supplier<ClientAutomationController> controllerSupplier) {
        Objects.requireNonNull(controllerSupplier, "controllerSupplier");
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, _) -> dispatcher.register(
                ClientCommands.literal("voxelc")
                        .then(ClientCommands.literal("bookmark")
                                .then(ClientCommands.literal("list").executes(ctx -> {
                                    ClientAutomationController ctrl = controllerSupplier.get();
                                    return reply(ctx.getSource(), ctrl != null
                                            ? "Bookmarks: " + ctrl.bookmarkStore().listIds()
                                            : "VoxelC automation unavailable");
                                }))
                                .then(ClientCommands.literal("save")
                                        .then(ClientCommands.argument("name", StringArgumentType.word())
                                                .executes(ctx -> {
                                                    ClientAutomationController ctrl = controllerSupplier.get();
                                                    String name = StringArgumentType.getString(ctx, "name");
                                                    return reply(ctx.getSource(), ctrl != null
                                                            ? ctrl.saveCurrentBookmark(ctx.getSource().getClient(), name)
                                                            : "VoxelC automation unavailable");
                                                })))
                                .then(ClientCommands.literal("goto")
                                        .then(ClientCommands.argument("name", StringArgumentType.word())
                                                .executes(ctx -> {
                                                    ClientAutomationController ctrl = controllerSupplier.get();
                                                    String name = StringArgumentType.getString(ctx, "name");
                                                    return reply(ctx.getSource(), ctrl != null
                                                            ? ctrl.gotoBookmark(name)
                                                            : "VoxelC automation unavailable");
                                                })))
                                .then(ClientCommands.literal("delete")
                                        .then(ClientCommands.argument("name", StringArgumentType.word())
                                                .executes(ctx -> {
                                                    ClientAutomationController ctrl = controllerSupplier.get();
                                                    String name = StringArgumentType.getString(ctx, "name");
                                                    boolean deleted = ctrl != null && ctrl.bookmarkStore().delete(name);
                                                    return reply(ctx.getSource(), deleted
                                                            ? "Deleted bookmark: " + name
                                                            : "Bookmark not found: " + name);
                                                }))))
                        .then(ClientCommands.literal("trace")
                                .then(ClientCommands.literal("start")
                                        .then(ClientCommands.argument("name", StringArgumentType.word())
                                                .executes(ctx -> {
                                                    ClientAutomationController ctrl = controllerSupplier.get();
                                                    String name = StringArgumentType.getString(ctx, "name");
                                                    return reply(ctx.getSource(), ctrl != null
                                                            ? ctrl.startTraceRecording(ctx.getSource().getClient(), name)
                                                            : "VoxelC automation unavailable");
                                                })))
                                .then(ClientCommands.literal("stop").executes(ctx -> {
                                    ClientAutomationController ctrl = controllerSupplier.get();
                                    return reply(ctx.getSource(), ctrl != null
                                            ? ctrl.stopTraceRecording()
                                            : "VoxelC automation unavailable");
                                }))
                                .then(ClientCommands.literal("play")
                                        .then(ClientCommands.argument("name", StringArgumentType.word())
                                                .executes(ctx -> {
                                                    ClientAutomationController ctrl = controllerSupplier.get();
                                                    String name = StringArgumentType.getString(ctx, "name");
                                                    return reply(ctx.getSource(), ctrl != null
                                                            ? ctrl.playTrace(name, false)
                                                            : "VoxelC automation unavailable");
                                                })))
                                .then(ClientCommands.literal("step")
                                        .then(ClientCommands.argument("count", IntegerArgumentType.integer(1, 1000))
                                                .executes(ctx -> {
                                                    ClientAutomationController ctrl = controllerSupplier.get();
                                                    int count = IntegerArgumentType.getInteger(ctx, "count");
                                                    return reply(ctx.getSource(), ctrl != null
                                                            ? ctrl.stepTrace(count)
                                                            : "VoxelC automation unavailable");
                                                }))))
                        .then(ClientCommands.literal("testbench")
                                .then(ClientCommands.literal("build").executes(ctx -> {
                                    ClientAutomationController ctrl = controllerSupplier.get();
                                    return reply(ctx.getSource(), ctrl != null
                                            ? ctrl.buildDefaultTestbenchSummary()
                                            : "VoxelC automation unavailable");
                                }))
                                .then(ClientCommands.literal("teardown").executes(ctx -> {
                                    ClientAutomationController ctrl = controllerSupplier.get();
                                    return reply(ctx.getSource(), ctrl != null
                                            ? ctrl.rollbackSummaryText()
                                            : "VoxelC automation unavailable");
                                })))
                        .then(ClientCommands.literal("scenario")
                                .executes(ctx -> reply(
                                        ctx.getSource(),
                                        "Scenarios: " + ScenarioPresetCatalog.listIds()))
                                .then(ClientCommands.argument("preset", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String preset = StringArgumentType.getString(ctx, "preset");
                                            if ("list".equalsIgnoreCase(preset)) {
                                                return reply(ctx.getSource(),
                                                        "Scenarios: " + ScenarioPresetCatalog.listIds());
                                            }
                                            ClientAutomationController ctrl = controllerSupplier.get();
                                            return reply(ctx.getSource(), ctrl != null
                                                    ? ctrl.applyScenarioPreset(preset)
                                                    : "VoxelC automation unavailable");
                                        })))
                        .then(ClientCommands.literal("rollback").executes(ctx -> {
                            ClientAutomationController ctrl = controllerSupplier.get();
                            return reply(ctx.getSource(), ctrl != null
                                    ? ctrl.rollbackSummaryText()
                                    : "VoxelC automation unavailable");
                        }))));
    }

    private static int reply(FabricClientCommandSource source, String message) {
        source.sendFeedback(Component.literal("[VoxelC] " + message));
        return 1;
    }
}
