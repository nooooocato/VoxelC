package dev.voxelc.adapter.debug;

import java.util.ServiceLoader;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkDevice;

/**
 * Optional dev-only debug harness extension discovered via {@link ServiceLoader} when {@code
 * voxelc-debug-fabric} is loaded alongside VoxelC. Production release builds ship without any
 * provider and bind {@link #NO_OP} for strict zero-allocation overhead.
 */
public interface VoxelCDebugExtension extends AutoCloseable {

    /** Zero-allocation no-op extension active in production release builds. */
    VoxelCDebugExtension NO_OP = new VoxelCDebugExtension() {};

    /**
     * Discovers the first {@link VoxelCDebugExtension} provider on classpath, or returns {@link
     * #NO_OP}.
     */
    static VoxelCDebugExtension discoverOrNoOp() {
        for (VoxelCDebugExtension ext :
                ServiceLoader.load(
                        VoxelCDebugExtension.class, VoxelCDebugExtension.class.getClassLoader())) {
            if (ext != null) {
                return ext;
            }
        }
        return NO_OP;
    }

    /** Attaches the extension to VoxelC's live adapter infrastructure. */
    default void attach(VoxelCDebugRuntimeContext context) {}

    /** Called at the end of each Minecraft client tick. */
    default void onClientTick(Minecraft client, boolean shiftHeld) {}

    /**
     * Called at the end of each Minecraft client tick with a lazy Shift-modifier supplier evaluated
     * only when a Shift-modified debug hotkey actually fires.
     */
    default void onClientTick(Minecraft client, BooleanSupplier shiftHeldSupplier) {
        onClientTick(client, shiftHeldSupplier != null && shiftHeldSupplier.getAsBoolean());
    }

    /** Called at the start of each world render pass. */
    default void onBeginWorldRender() {}

    /**
     * Called immediately before {@code frameIntervalMs} is sampled for {@code frameIndex} (Stage 2
     * entry).
     */
    default void onBeforeFrameIntervalSample(long frameIndex) {}

    /** Called at the end of each world render pass with active Vulkan device and upload flag. */
    default void onWorldFrameCompleted(
            Minecraft client, VkDevice vkDevice, boolean sectionsUploadedThisFrame) {}

    /**
     * @return {@code true} when deterministic camera pose lock is currently engaged.
     */
    default boolean isPoseLockActive() {
        return false;
    }

    @Override
    default void close() {}
}
