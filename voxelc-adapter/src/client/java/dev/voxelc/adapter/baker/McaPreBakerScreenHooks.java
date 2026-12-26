package dev.voxelc.adapter.baker;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Function;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.network.chat.Component;

/**
 * Registers non-intrusive {@code "VoxelC Pre-Bake..."} entry buttons on singleplayer {@link
 * PauseScreen} and {@link SelectWorldScreen} via Fabric Screen API v1 (Track {@code U3} {@code
 * FR-5}).
 */
public final class McaPreBakerScreenHooks {

    private McaPreBakerScreenHooks() {}

    /**
     * Registers hooks invoking {@code startAction.apply(selectedWorldFolderIdOrNull)} where {@code
     * null} means the currently running singleplayer world ({@link PauseScreen}) and a non-null
     * string is the selected save folder ID from {@link SelectWorldScreen}.
     */
    public static void register(
            ChildJvmMcaBakerLauncher launcher, Function<String, String> startAction) {
        register(launcher, startAction, _ -> null);
    }

    public static void register(
            ChildJvmMcaBakerLauncher launcher,
            Function<String, String> startAction,
            Function<String, Path> workDirResolver) {
        Objects.requireNonNull(launcher, "launcher");
        Objects.requireNonNull(startAction, "startAction");
        Objects.requireNonNull(workDirResolver, "workDirResolver");
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof PauseScreen && client != null && client.hasSingleplayerServer()) {
                Screens.getWidgets(screen)
                        .add(
                                Button.builder(
                                                Component.literal("VoxelC Pre-Bake"),
                                                _ ->
                                                        client.gui.setScreen(
                                                                new McaPreBakerScreen(
                                                                        screen,
                                                                        launcher,
                                                                        "Active Singleplayer World",
                                                                        workDirResolver.apply(null),
                                                                        () ->
                                                                                startAction.apply(
                                                                                        null),
                                                                        () ->
                                                                                client.gui
                                                                                        .setScreen(
                                                                                                screen))))
                                        .bounds(8, Math.max(8, scaledHeight - 28), 112, 20)
                                        .build());
            } else if (screen instanceof SelectWorldScreen selectScreen && client != null) {
                Screens.getWidgets(screen)
                        .add(
                                Button.builder(
                                                Component.literal("VoxelC Pre-Bake"),
                                                _ -> {
                                                    WorldSelectionList list =
                                                            findWorldSelectionList(selectScreen);
                                                    String selectedWorldId =
                                                            list != null
                                                                    ? list.getSelectedOpt()
                                                                            .map(entry ->
                                                                                    entry.getLevelSummary()
                                                                                            .getLevelId())
                                                                            .orElse(null)
                                                                    : null;
                                                    String targetLabel =
                                                            (selectedWorldId != null
                                                                            && !selectedWorldId
                                                                                    .isBlank())
                                                                    ? "World: " + selectedWorldId
                                                                    : "No World Selected";
                                                    // SelectWorldScreen.removed() closes
                                                    // FaviconTextures on every entry;
                                                    // returning via list.returnToScreen() reloads
                                                    // world icons cleanly (Vanilla pattern).
                                                    Runnable returnAction =
                                                            list != null
                                                                    ? list::returnToScreen
                                                                    : () ->
                                                                            client.gui.setScreen(
                                                                                    selectScreen);
                                                    client.gui.setScreen(
                                                            new McaPreBakerScreen(
                                                                    screen,
                                                                    launcher,
                                                                    targetLabel,
                                                                    workDirResolver.apply(
                                                                            selectedWorldId),
                                                                    () ->
                                                                            startAction.apply(
                                                                                    selectedWorldId),
                                                                    returnAction));
                                                })
                                        .bounds(8, 8, 112, 20)
                                        .build());
            }
        });
    }

    private static WorldSelectionList findWorldSelectionList(SelectWorldScreen screen) {
        for (var child : screen.children()) {
            if (child instanceof WorldSelectionList list) {
                return list;
            }
        }
        return null;
    }
}
