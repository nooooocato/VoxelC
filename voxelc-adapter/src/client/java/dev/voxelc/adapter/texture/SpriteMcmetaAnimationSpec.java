package dev.voxelc.adapter.texture;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.material.DynamicAnimRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Immutable parsed Minecraft {@code .png.mcmeta} {@code "animation"} specification driving Plan-A
 * Tier A layer-mode sprite animation at exact 20 TPS game-tick timing.
 */
public final class SpriteMcmetaAnimationSpec {

    /** Minecraft authoritative animation tick rate (20 ticks/second). */
    public static final float TICKS_PER_SECOND = 20.0f;

    private final boolean animated;
    private final boolean interpolate;
    private final int frameWidthOverride;
    private final int frameHeightOverride;
    private final int[] frameIndices;
    private final int[] frameDurationsTicks;
    private final int totalDurationTicks;

    private SpriteMcmetaAnimationSpec(
            boolean animated,
            boolean interpolate,
            int frameWidthOverride,
            int frameHeightOverride,
            int[] frameIndices,
            int[] frameDurationsTicks) {
        this.animated = animated;
        this.interpolate = interpolate;
        this.frameWidthOverride = frameWidthOverride;
        this.frameHeightOverride = frameHeightOverride;
        this.frameIndices = frameIndices;
        this.frameDurationsTicks = frameDurationsTicks;
        int sum = 0;
        for (int d : frameDurationsTicks) {
            sum += d;
        }
        this.totalDurationTicks = Math.max(1, sum);
    }

    /** Creates a default sequential animation spec when no {@code .mcmeta} file is available. */
    public static SpriteMcmetaAnimationSpec defaultSequential(int frameCount) {
        int count = Math.max(1, frameCount);
        int[] indices = new int[count];
        int[] durations = new int[count];
        for (int i = 0; i < count; i++) {
            indices[i] = i;
            durations[i] = 2; // 10 Hz fallback for raw multi-frame mod sprites without .mcmeta
        }
        return new SpriteMcmetaAnimationSpec(count > 1, true, 0, 0, indices, durations);
    }

    /**
     * Parses a Minecraft {@code .png.mcmeta} JSON payload for a sprite strip of {@code
     * availableFrames} frames. Returns a non-animated spec if {@code mcmetaBytes} is null/blank or
     * lacks {@code "animation"}.
     */
    public static SpriteMcmetaAnimationSpec parse(byte[] mcmetaBytes, int availableFrames) {
        if (mcmetaBytes == null || mcmetaBytes.length == 0) {
            return new SpriteMcmetaAnimationSpec(false, false, 0, 0, new int[] {0}, new int[] {1});
        }
        try {
            JsonElement rootEl =
                    JsonParser.parseString(new String(mcmetaBytes, StandardCharsets.UTF_8));
            if (!rootEl.isJsonObject()) {
                return new SpriteMcmetaAnimationSpec(
                        false, false, 0, 0, new int[] {0}, new int[] {1});
            }
            JsonObject root = rootEl.getAsJsonObject();
            if (!root.has("animation") || !root.get("animation").isJsonObject()) {
                return new SpriteMcmetaAnimationSpec(
                        false, false, 0, 0, new int[] {0}, new int[] {1});
            }
            JsonObject anim = root.getAsJsonObject("animation");
            int defaultTime = Math.max(1, getInt(anim, "frametime", 1));
            boolean interpolate = getBool(anim, "interpolate", false);
            int wOverride = Math.max(0, getInt(anim, "width", 0));
            int hOverride = Math.max(0, getInt(anim, "height", 0));

            int maxFrames = Math.max(1, availableFrames);
            List<Integer> idxList = new ArrayList<>();
            List<Integer> durList = new ArrayList<>();
            if (anim.has("frames") && anim.get("frames").isJsonArray()) {
                JsonArray arr = anim.getAsJsonArray("frames");
                for (JsonElement el : arr) {
                    if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
                        int idx = Math.clamp(el.getAsInt(), 0, maxFrames - 1);
                        idxList.add(idx);
                        durList.add(defaultTime);
                    } else if (el.isJsonObject()) {
                        JsonObject fObj = el.getAsJsonObject();
                        int idx = Math.clamp(getInt(fObj, "index", 0), 0, maxFrames - 1);
                        int time = Math.max(1, getInt(fObj, "time", defaultTime));
                        idxList.add(idx);
                        durList.add(time);
                    }
                }
            }
            if (idxList.isEmpty()) {
                for (int i = 0; i < maxFrames; i++) {
                    idxList.add(i);
                    durList.add(defaultTime);
                }
            }
            int[] indices = new int[idxList.size()];
            int[] durations = new int[durList.size()];
            for (int i = 0; i < indices.length; i++) {
                indices[i] = idxList.get(i);
                durations[i] = durList.get(i);
            }
            return new SpriteMcmetaAnimationSpec(
                    true, interpolate, wOverride, hOverride, indices, durations);
        } catch (RuntimeException _) {
            return new SpriteMcmetaAnimationSpec(false, false, 0, 0, new int[] {0}, new int[] {1});
        }
    }

    /** Returns {@code true} if {@code .mcmeta} declared an {@code "animation"} block. */
    public boolean isAnimated() {
        return animated;
    }

    /**
     * Returns optional explicit frame width override from {@code animation.width}, or {@code 0}.
     */
    public int frameWidthOverride() {
        return frameWidthOverride;
    }

    /**
     * Returns optional explicit frame height override from {@code animation.height}, or {@code 0}.
     */
    public int frameHeightOverride() {
        return frameHeightOverride;
    }

    /** Returns whether cross-frame blending ({@code animation.interpolate}) is enabled. */
    public boolean interpolate() {
        return interpolate;
    }

    /**
     * Evaluates the current Plan-A Tier A {@link DynamicAnimFrameLayout.DynamicAnimFrame} at {@code
     * elapsedSeconds}.
     */
    public DynamicAnimFrameLayout.DynamicAnimFrame evaluateAt(float elapsedSeconds) {
        if (frameIndices.length <= 1) {
            int f = frameIndices.length == 1 ? frameIndices[0] : 0;
            return DynamicAnimFrameLayout.DynamicAnimFrame.ofLayerMode(f, f, 0.0f, false, false);
        }
        float posInCycle = (Math.max(0.0f, elapsedSeconds) * TICKS_PER_SECOND) % totalDurationTicks;
        int entryIdx = findEntryIndex(posInCycle);
        int nextEntryIdx = (entryIdx + 1) % frameIndices.length;
        return DynamicAnimFrameLayout.DynamicAnimFrame.ofLayerMode(
                frameIndices[entryIdx],
                frameIndices[nextEntryIdx],
                computeBlend(posInCycle, entryIdx),
                interpolate,
                false);
    }

    /**
     * Zero-allocation per-frame evaluation updating {@code registry} directly without allocating a
     * record.
     */
    public void updateLayerFrameAt(
            float elapsedSeconds, DynamicAnimRegistry registry, int animSlot) {
        if (frameIndices.length <= 1) {
            int f = frameIndices.length == 1 ? frameIndices[0] : 0;
            registry.updateLayerFrame(animSlot, f, f, 0.0f, false, false);
            return;
        }
        float posInCycle = (Math.max(0.0f, elapsedSeconds) * TICKS_PER_SECOND) % totalDurationTicks;
        int entryIdx = findEntryIndex(posInCycle);
        int nextEntryIdx = (entryIdx + 1) % frameIndices.length;
        registry.updateLayerFrame(
                animSlot,
                frameIndices[entryIdx],
                frameIndices[nextEntryIdx],
                computeBlend(posInCycle, entryIdx),
                interpolate,
                false);
    }

    private int findEntryIndex(float posInCycle) {
        float accum = 0.0f;
        for (int i = 0; i < frameDurationsTicks.length; i++) {
            float end = accum + frameDurationsTicks[i];
            if (posInCycle < end || i == frameDurationsTicks.length - 1) {
                return i;
            }
            accum = end;
        }
        return 0;
    }

    private float computeBlend(float posInCycle, int entryIdx) {
        if (!interpolate) {
            return 0.0f;
        }
        float accum = 0.0f;
        for (int i = 0; i < entryIdx; i++) {
            accum += frameDurationsTicks[i];
        }
        return Math.clamp(
                (posInCycle - accum) / Math.max(1.0f, frameDurationsTicks[entryIdx]), 0.0f, 1.0f);
    }

    private static int getInt(JsonObject obj, String key, int def) {
        return obj.has(key)
                        && obj.get(key).isJsonPrimitive()
                        && obj.get(key).getAsJsonPrimitive().isNumber()
                ? obj.get(key).getAsInt()
                : def;
    }

    private static boolean getBool(JsonObject obj, String key, boolean def) {
        return obj.has(key)
                        && obj.get(key).isJsonPrimitive()
                        && obj.get(key).getAsJsonPrimitive().isBoolean()
                ? obj.get(key).getAsBoolean()
                : def;
    }
}
