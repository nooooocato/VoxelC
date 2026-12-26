package dev.voxelc.debug.fabric.support;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;

/**
 * Shared leaf-package helper for dev-only {@code voxelc-debug-fabric} services: safe Minecraft
 * instance access, render-thread async submission, {@link CompletionException} unwrapping, and
 * uniform error-JSON formatting (zero package cycles).
 */
public final class DebugFabricServiceSupport {

    private DebugFabricServiceSupport() {}

    public static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }

    public static <T> CompletableFuture<T> runOnRenderThreadAsync(Supplier<T> task) {
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.isSameThread()) {
            try {
                return CompletableFuture.completedFuture(task.get());
            } catch (Throwable ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }
        return mc.submit(task);
    }

    public static String unwrapMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur != null && cur.getMessage() != null ? cur.getMessage() : String.valueOf(cur);
    }

    public static String errorJson(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", Objects.requireNonNullElse(message, ""));
        return out.toString();
    }

    /**
     * Decodes raw bottom-up GPU {@code R32_SFLOAT} depth bytes into top-left row order matching
     * PNGs.
     */
    public static float[] decodeFloatArrayTopLeft(byte[] bytes, int width, int height) {
        if (bytes == null || bytes.length < Float.BYTES || width <= 0 || height <= 0) {
            return null;
        }
        int count = Math.min(width * height, bytes.length / Float.BYTES);
        float[] out = new float[width * height];
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            int x = i % width;
            int gpuY = i / width;
            int imgY = height - 1 - gpuY;
            out[imgY * width + x] = bb.getFloat(i * Float.BYTES);
        }
        return out;
    }

    /**
     * Resolves agent-capture output root (lifting {@code voxelc-adapter/run} to repo-root {@code
     * build/reports}).
     */
    public static Path resolveCapturesRoot(Path gameDir) {
        Path normalized = gameDir.toAbsolutePath().normalize();
        if (normalized.getFileName() != null
                && "run".equalsIgnoreCase(normalized.getFileName().toString())
                && normalized.getParent() != null
                && "voxelc-adapter"
                        .equalsIgnoreCase(normalized.getParent().getFileName().toString())
                && normalized.getParent().getParent() != null) {
            return normalized
                    .getParent()
                    .getParent()
                    .resolve("build")
                    .resolve("reports")
                    .resolve("agent-captures");
        }
        return normalized.resolve("build").resolve("reports").resolve("agent-captures");
    }

    public static JsonArray toJsonArray(List<String> items) {
        JsonArray arr = new JsonArray();
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }
}
