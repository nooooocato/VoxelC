package dev.voxelc.debug.fabric.support;

import com.google.gson.JsonObject;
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

    private DebugFabricServiceSupport() {
    }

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
}
