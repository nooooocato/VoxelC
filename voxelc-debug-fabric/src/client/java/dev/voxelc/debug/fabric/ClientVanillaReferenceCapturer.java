package dev.voxelc.debug.fabric;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.adapter.backend.vulkan.VanillaDepthTransferBridge;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.api.DebugViewMode;
import java.awt.image.BufferedImage;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/**
 * Captures live pure-Vanilla color references by temporarily switching {@link DebugViewMode#OFF},
 * waiting for dual-pipeline convergence (all short-circuited sections drained, {@code setupRender}
 * discovery grace window elapsed, {@code SectionRenderDispatcher} queue drained, and
 * {@code hasRenderedAllSections()}), invoking {@link Screenshot#takeScreenshot}, and restoring the
 * prior {@link DebugViewMode}.
 */
final class ClientVanillaReferenceCapturer {

    private final VoxelCControlController controlController;
    private final SteadyFrameCoordinator steadyCoordinator;

    ClientVanillaReferenceCapturer(
            VoxelCControlController controlController,
            SteadyFrameCoordinator steadyCoordinator) {
        this.controlController = Objects.requireNonNull(controlController, "controlController");
        this.steadyCoordinator = Objects.requireNonNull(steadyCoordinator, "steadyCoordinator");
    }

    CompletableFuture<BufferedImage> captureLiveVanillaColorReferenceAsync(int minFrames) {
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.gameRenderer == null || mc.gameRenderer.mainRenderTarget() == null) {
            return CompletableFuture.completedFuture(null);
        }
        DebugViewMode prevMode = controlController.viewMode();
        CompletableFuture<Void> switched = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                if (prevMode != DebugViewMode.OFF) {
                    controlController.setViewMode(DebugViewMode.OFF);
                }
                steadyCoordinator.markWorldMutated();
                switched.complete(null);
            } catch (Throwable t) {
                switched.completeExceptionally(t);
            }
        });
        return switched
                .thenComposeAsync(_ -> steadyCoordinator.awaitSteadyFrame(Math.max(4, minFrames), true))
                // Intentionally synchronous thenCompose: awaitSteadyFrame completes on the Render
                // thread inside onEndWorldRender (after world+hand, BEFORE 2D HUD/hotbar/crosshair),
                // so Screenshot.takeScreenshot captures pure world+hand matching VoxelC OUT_COLOR!
                .thenCompose(outcome -> {
                    if (!outcome.ok()) {
                        mc.execute(() -> restoreMode(prevMode));
                        return CompletableFuture.failedFuture(
                                new IllegalStateException("Vanilla steady frame wait failed: " + outcome.error()));
                    }
                    CompletableFuture<BufferedImage> imgFuture = new CompletableFuture<>();
                    mc.execute(() -> {
                        try {
                            RenderTarget target = mc.gameRenderer.mainRenderTarget();
                            if (target == null) {
                                restoreMode(prevMode);
                                imgFuture.complete(null);
                                return;
                            }
                            Screenshot.takeScreenshot(target, nativeImage -> {
                                try (nativeImage) {
                                    imgFuture.complete(nativeImageToBufferedImage(nativeImage));
                                } catch (Throwable t) {
                                    imgFuture.completeExceptionally(t);
                                } finally {
                                    mc.execute(() -> restoreMode(prevMode));
                                }
                            });
                        } catch (Throwable t) {
                            restoreMode(prevMode);
                            imgFuture.completeExceptionally(t);
                        }
                    });
                    return imgFuture;
                })
                .whenComplete((_, err) -> {
                    if (err != null) {
                        mc.execute(() -> restoreMode(prevMode));
                    }
                });
    }

    VanillaDepthTransferBridge.DepthTransferAvailability probeLiveVanillaDepth() {
        try {
            Minecraft mc = Minecraft.getInstance();
            RenderTarget mainTarget = (mc != null && mc.gameRenderer != null)
                    ? mc.gameRenderer.mainRenderTarget()
                    : null;
            return VanillaDepthTransferBridge.probeMainTarget(mainTarget);
        } catch (Throwable t) {
            return VanillaDepthTransferBridge.DepthTransferAvailability.unavailable(
                    "Minecraft RenderTarget unavailable in current environment: " + t.getMessage());
        }
    }

    private void restoreMode(DebugViewMode prevMode) {
        if (controlController.viewMode() != prevMode) {
            controlController.setViewMode(prevMode);
            steadyCoordinator.markWorldMutated();
        }
    }

    private static BufferedImage nativeImageToBufferedImage(NativeImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                out.setRGB(x, y, img.getPixel(x, y));
            }
        }
        return out;
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }
}
