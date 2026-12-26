package dev.voxelc.adapter.baker;

import dev.voxelc.lod.baker.HeadlessMcaBakerMain;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Pause-menu and world-select UI screen for launching, monitoring, resuming, and cancelling the
 * isolated headless child-JVM {@code .mca} pre-baker (Track {@code U3} {@code FR-5}).
 */
public final class McaPreBakerScreen extends Screen {

    private final Screen parent;
    private final ChildJvmMcaBakerLauncher launcher;
    private final String targetWorldLabel;
    private final Path targetWorkStateDir;
    private final Supplier<String> startAction;
    private final Runnable returnToParentAction;
    private Button startResumeButton;
    private Button cancelButton;
    private Button threadsButton;
    private String statusMessage = "";

    public McaPreBakerScreen(
            Screen parent,
            ChildJvmMcaBakerLauncher launcher,
            String targetWorldLabel,
            Supplier<String> startAction,
            Runnable returnToParentAction) {
        this(parent, launcher, targetWorldLabel, null, startAction, returnToParentAction);
    }

    public McaPreBakerScreen(
            Screen parent,
            ChildJvmMcaBakerLauncher launcher,
            String targetWorldLabel,
            Path targetWorkStateDir,
            Supplier<String> startAction,
            Runnable returnToParentAction) {
        super(Component.literal("VoxelC Offline .mca Pre-Baker"));
        this.parent = parent;
        this.launcher = Objects.requireNonNull(launcher, "launcher");
        this.targetWorldLabel = targetWorldLabel != null ? targetWorldLabel : "";
        this.targetWorkStateDir =
                targetWorkStateDir != null ? targetWorkStateDir.toAbsolutePath().normalize() : null;
        this.startAction = Objects.requireNonNull(startAction, "startAction");
        this.returnToParentAction = returnToParentAction;
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int baseY = this.height / 2 + 12;

        this.threadsButton =
                addRenderableWidget(
                        Button.builder(
                                        Component.literal(
                                                "Threads: " + launcher.configuredThreads()),
                                        _ -> {
                                            int next = launcher.configuredThreads() + 1;
                                            if (next > HeadlessMcaBakerMain.MAX_THREADS) {
                                                next = 1;
                                            }
                                            launcher.setConfiguredThreads(next);
                                            refreshButtonStates();
                                        })
                                .bounds(centerX - 105, baseY, 210, 20)
                                .build());

        this.startResumeButton =
                addRenderableWidget(
                        Button.builder(
                                        Component.literal("Start / Resume Pre-Bake"),
                                        _ -> {
                                            this.statusMessage = startAction.get();
                                            refreshButtonStates();
                                        })
                                .bounds(centerX - 105, baseY + 26, 210, 20)
                                .build());

        this.cancelButton =
                addRenderableWidget(
                        Button.builder(
                                        Component.literal("Cancel Pre-Bake"),
                                        _ -> {
                                            launcher.cancel();
                                            this.statusMessage = "Cancellation requested.";
                                            refreshButtonStates();
                                        })
                                .bounds(centerX - 105, baseY + 52, 210, 20)
                                .build());

        addRenderableWidget(
                Button.builder(Component.literal("Done"), _ -> onClose())
                        .bounds(centerX - 105, baseY + 82, 210, 20)
                        .build());
        refreshButtonStates();
    }

    @Override
    public void tick() {
        super.tick();
        refreshButtonStates();
    }

    private void refreshButtonStates() {
        ChildJvmMcaBakerLauncher.LauncherStatus st =
                launcher.pollStatusForWorkDir(targetWorkStateDir);
        boolean anotherRunning = launcher.isAnotherWorldRunning(targetWorkStateDir);
        boolean anyRunning = st.running() || anotherRunning;
        if (this.threadsButton != null) {
            this.threadsButton.setMessage(
                    Component.literal(
                            "Worker Threads: " + launcher.configuredThreads() + " (MIN_PRIORITY)"));
            this.threadsButton.active = !anyRunning;
        }
        if (this.startResumeButton != null) {
            this.startResumeButton.active = !anyRunning;
            this.startResumeButton.setMessage(
                    Component.literal(
                            st.completedRegions() > 0 && !anyRunning
                                    ? "Resume Pre-Bake"
                                    : "Start Pre-Bake"));
        }
        if (this.cancelButton != null) {
            this.cancelButton.active = anyRunning;
            this.cancelButton.setMessage(
                    Component.literal(
                            anotherRunning ? "Cancel Other World's Pre-Bake" : "Cancel Pre-Bake"));
        }
    }

    @Override
    public void extractRenderState(
            GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int top = this.height / 2 - 92;
        graphics.centeredText(this.font, this.title, cx, top, 0xFFFFFFFF);
        if (!targetWorldLabel.isEmpty()) {
            graphics.centeredText(this.font, targetWorldLabel, cx, top + 12, 0xFF90CAF9);
        }

        ChildJvmMcaBakerLauncher.LauncherStatus st =
                launcher.pollStatusForWorkDir(targetWorkStateDir);
        boolean anotherRunning = launcher.isAnotherWorldRunning(targetWorkStateDir);
        String modeLine = String.format(Locale.ROOT, "Mode: %s | State: %s", st.mode(), st.state());
        graphics.centeredText(this.font, modeLine, cx, top + 24, 0xFFCCCCCC);

        int barW = 220;
        int barH = 12;
        int barX = cx - barW / 2;
        int barY = top + 40;
        graphics.fill(barX - 1, barY - 1, barX + barW + 1, barY + barH + 1, 0xFF666666);
        graphics.fill(barX, barY, barX + barW, barY + barH, 0xFF1A1A1A);
        int fillW = Math.round(barW * st.progressFraction());
        if (fillW > 0) {
            graphics.fill(barX, barY, barX + fillW, barY + barH, 0xFF4CAF50);
        }

        String statsLine =
                String.format(
                        Locale.ROOT,
                        "Regions: %d / %d (resumed=%d, activeSkipped=%d) | Chunks: %d",
                        st.completedRegions(),
                        st.totalRegions(),
                        st.skippedResumedRegions(),
                        st.skippedActiveRegions(),
                        st.decodedChunks());
        graphics.centeredText(this.font, statsLine, cx, barY + 18, 0xFFE0E0E0);

        String subLine =
                String.format(
                        Locale.ROOT,
                        "Inbox batches: %d | Legacy skipped: %d | Corrupt survived: %d",
                        st.writtenInboxFiles(),
                        st.skippedLegacyChunks(),
                        st.skippedCorruptChunks());
        graphics.centeredText(this.font, subLine, cx, barY + 32, 0xFFAAAAAA);

        String note =
                !statusMessage.isEmpty()
                        ? statusMessage
                        : (anotherRunning
                                ? "Another world's pre-bake is running in the background."
                                : st.lastError());
        if (note != null && !note.isEmpty()) {
            graphics.centeredText(this.font, note, cx, barY + 48, 0xFFFFD54F);
        }
    }

    @Override
    public void onClose() {
        if (this.returnToParentAction != null) {
            this.returnToParentAction.run();
        } else if (this.minecraft != null) {
            this.minecraft.gui.setScreen(this.parent);
        }
    }
}
