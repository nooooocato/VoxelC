package dev.voxelc.adapter.baker;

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
 * Registers non-intrusive {@code "VoxelC Pre-Bake..."} entry buttons on singleplayer
 * {@link PauseScreen} and {@link SelectWorldScreen} via Fabric Screen API v1 (Track {@code U3}
 * {@code FR-5}).
 */
public final class McaPreBakerScreenHooks {

    private McaPreBakerScreenHooks() {
    }

    /**
     * Registers hooks invoking {@code startAction.apply(selectedWorldFolderIdOrNull)} where
     * {@code null} means the currently running singleplayer world ({@link PauseScreen}) and a
     * non-null string is the selected save folder ID from {@link SelectWorldScreen}.
     */
    public static void register(ChildJvmMcaBakerLauncher launcher, Function<String, String> startAction) {
        Objects.requireNonNull(launcher, "launcher");
        Objects.requireNonNull(startAction, "startAction");
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof PauseScreen && client != null && client.hasSingleplayerServer()) {
                Screens.getWidgets(screen).add(Button.builder(
                                Component.literal("VoxelC Pre-Bake"),
                                _ -> client.gui.setScreen(new McaPreBakerScreen(
                                        screen, launcher, "Active Singleplayer World",
                                        () -> startAction.apply(null))))
                        .bounds(8, Math.max(8, scaledHeight - 28), 112, 20)
                        .build());
            } else if (screen instanceof SelectWorldScreen selectScreen && client != null) {
                Screens.getWidgets(screen).add(Button.builder(
                                Component.literal("VoxelC Pre-Bake"),
                                _ -> {
                                    String selectedWorldId = resolveSelectedWorldFolderId(selectScreen);
                                    String targetLabel = (selectedWorldId != null && !selectedWorldId.isBlank())
                                            ? "World: " + selectedWorldId
                                            : "No World Selected";
                                    client.gui.setScreen(new McaPreBakerScreen(
                                            screen, launcher, targetLabel,
                                            () -> startAction.apply(selectedWorldId)));
                                })
                        .bounds(8, 8, 112, 20)
                        .build());
            }
        });
    }

    private static String resolveSelectedWorldFolderId(SelectWorldScreen screen) {
        for (var child : screen.children()) {
            if (child instanceof WorldSelectionList list) {
                return list.getSelectedOpt()
                        .map(entry -> entry.getLevelSummary().getLevelId())
                        .orElse(null);
            }
        }
        return null;
    }
}
