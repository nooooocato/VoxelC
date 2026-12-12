package dev.voxelc.adapter.baker;

import java.util.Objects;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.Component;

/**
 * Registers non-intrusive {@code "VoxelC Pre-Bake..."} entry buttons on singleplayer
 * {@link PauseScreen} and {@link SelectWorldScreen} via Fabric Screen API v1 (Track {@code U3}
 * {@code FR-5}).
 */
public final class McaPreBakerScreenHooks {

    private McaPreBakerScreenHooks() {
    }

    public static void register(ChildJvmMcaBakerLauncher launcher, Supplier<String> startAction) {
        Objects.requireNonNull(launcher, "launcher");
        Objects.requireNonNull(startAction, "startAction");
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof PauseScreen && client != null && client.hasSingleplayerServer()) {
                Screens.getWidgets(screen).add(Button.builder(
                                Component.literal("VoxelC Pre-Bake"),
                                _ -> client.gui.setScreen(new McaPreBakerScreen(screen, launcher, startAction)))
                        .bounds(8, Math.max(8, scaledHeight - 28), 112, 20)
                        .build());
            } else if (screen instanceof SelectWorldScreen && client != null) {
                Screens.getWidgets(screen).add(Button.builder(
                                Component.literal("VoxelC Pre-Bake"),
                                _ -> client.gui.setScreen(new McaPreBakerScreen(screen, launcher, startAction)))
                        .bounds(8, 8, 112, 20)
                        .build());
            }
        });
    }
}
