package dev.voxelc.adapter;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.api.host.HostClientPort;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;

/**
 * Minecraft 26.3 implementation of {@link HostClientPort}, deriving viewport dimensions exclusively
 * from {@code mainRenderTarget.width / height} and reporting {@code 0x0} whenever the host window
 * is iconified ({@code Window.isIconified()}) so VoxelC never clamps minimized windows to {@code
 * 1x1}.
 */
public final class MinecraftHostClientPort implements HostClientPort {

    private final BooleanSupplier iconifiedSupplier;
    private final IntSupplier mainTargetWidthSupplier;
    private final IntSupplier mainTargetHeightSupplier;
    private final Supplier<Optional<Path>> gameDirSupplier;
    private final Consumer<float[]> projectionConsumer;
    private final Supplier<List<String>> debugLinesSupplier;

    /**
     * Creates a live Minecraft 26.3 {@link HostClientPort} reading directly from {@link Minecraft}.
     */
    public static MinecraftHostClientPort createLive(
            Consumer<float[]> projectionConsumer, Supplier<List<String>> debugLinesSupplier) {
        return new MinecraftHostClientPort(
                () -> {
                    Minecraft mc = Minecraft.getInstance();
                    return mc != null && mc.getWindow() != null && mc.getWindow().isIconified();
                },
                () -> {
                    RenderTarget target = resolveMainTarget();
                    return target != null ? Math.max(0, target.width) : 0;
                },
                () -> {
                    RenderTarget target = resolveMainTarget();
                    return target != null ? Math.max(0, target.height) : 0;
                },
                () -> {
                    try {
                        Minecraft mc = Minecraft.getInstance();
                        return (mc != null && mc.gameDirectory != null)
                                ? Optional.of(mc.gameDirectory.toPath())
                                : Optional.empty();
                    } catch (Throwable _) {
                        return Optional.empty();
                    }
                },
                projectionConsumer,
                debugLinesSupplier);
    }

    /** Creates an injectable {@link MinecraftHostClientPort} for headless unit testing. */
    public MinecraftHostClientPort(
            BooleanSupplier iconifiedSupplier,
            IntSupplier mainTargetWidthSupplier,
            IntSupplier mainTargetHeightSupplier,
            Supplier<Optional<Path>> gameDirSupplier,
            Consumer<float[]> projectionConsumer,
            Supplier<List<String>> debugLinesSupplier) {
        this.iconifiedSupplier = Objects.requireNonNull(iconifiedSupplier, "iconifiedSupplier");
        this.mainTargetWidthSupplier =
                Objects.requireNonNull(mainTargetWidthSupplier, "mainTargetWidthSupplier");
        this.mainTargetHeightSupplier =
                Objects.requireNonNull(mainTargetHeightSupplier, "mainTargetHeightSupplier");
        this.gameDirSupplier = Objects.requireNonNull(gameDirSupplier, "gameDirSupplier");
        this.projectionConsumer = Objects.requireNonNull(projectionConsumer, "projectionConsumer");
        this.debugLinesSupplier = Objects.requireNonNull(debugLinesSupplier, "debugLinesSupplier");
    }

    private static RenderTarget resolveMainTarget() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return (mc != null && mc.gameRenderer != null)
                    ? mc.gameRenderer.mainRenderTarget()
                    : null;
        } catch (Throwable _) {
            return null;
        }
    }

    @Override
    public int viewportWidth() {
        if (isWindowIconified()) {
            return 0;
        }
        return Math.max(0, mainTargetWidthSupplier.getAsInt());
    }

    @Override
    public int viewportHeight() {
        if (isWindowIconified()) {
            return 0;
        }
        return Math.max(0, mainTargetHeightSupplier.getAsInt());
    }

    @Override
    public boolean isWindowIconified() {
        return iconifiedSupplier.getAsBoolean();
    }

    @Override
    public Optional<Path> gameDirectory() {
        return gameDirSupplier.get();
    }

    @Override
    public void onLevelProjectionCaptured(float[] columnMajor16) {
        if (columnMajor16 != null && columnMajor16.length == 16) {
            projectionConsumer.accept(columnMajor16);
        }
    }

    @Override
    public List<String> buildDebugOverlayLines() {
        return debugLinesSupplier.get();
    }
}
