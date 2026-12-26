package dev.voxelc.debug.core.probe;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Flat forward-compatible temporal probe specification ({@code schema: 1}). Unknown JSON keys are
 * ignored so Stage 2/3 fields remain backwards compatible.
 */
public record ProbeSpec(
        int schema,
        int frames,
        float yawDegPerFrame,
        float pitchDegPerFrame,
        float moveX,
        float moveY,
        float moveZ,
        int triggerAtFrame,
        String triggerAction,
        String triggerArg,
        String viewMode,
        String settle,
        int oracleMask,
        String label) {
    public static final int MAX_WIDTH = 1280;
    public static final int MAX_HEIGHT = 720;
    public static final int MAX_FRAMES = 64;
    public static final int ORACLE_ABA_FLICKER = 1;
    public static final int ORACLE_ROTATIONAL_HOLE = 1 << 1;
    public static final int ORACLE_FLASH = 1 << 2;
    public static final int ORACLE_STEADY_REF = 1 << 3;
    public static final int ORACLE_ALL =
            ORACLE_ABA_FLICKER | ORACLE_ROTATIONAL_HOLE | ORACLE_FLASH | ORACLE_STEADY_REF;

    public ProbeSpec {
        triggerAction = Objects.requireNonNullElse(triggerAction, "").trim();
        triggerArg = Objects.requireNonNullElse(triggerArg, "").trim();
        viewMode =
                viewMode == null || viewMode.isBlank()
                        ? "SHADED"
                        : viewMode.trim().toUpperCase(Locale.ROOT);
        settle =
                "steady".equalsIgnoreCase(Objects.requireNonNullElse(settle, "").trim())
                        ? "steady"
                        : "none";
        label = Objects.requireNonNullElse(label, "probe").trim();
    }

    /** Creates a default stationary probe specification with all temporal oracles enabled. */
    public static ProbeSpec defaults(int frames) {
        return new ProbeSpec(
                1, frames, 0f, 0f, 0f, 0f, 0f, -1, "", "", "SHADED", "none", ORACLE_ALL, "probe");
    }

    /**
     * @return {@code true} if the specified oracle bit is enabled.
     */
    public boolean hasOracle(int bit) {
        return (oracleMask & bit) != 0;
    }

    /** Enforces the {@code <= 1280x720} and {@code <= 64} frame single-slab memory bounds. */
    public void validateDimensions(int width, int height) {
        if (width <= 0 || height <= 0 || width > MAX_WIDTH || height > MAX_HEIGHT) {
            throw new IllegalArgumentException(
                    "Probe viewport "
                            + width
                            + "x"
                            + height
                            + " exceeds max "
                            + MAX_WIDTH
                            + "x"
                            + MAX_HEIGHT);
        }
        if (frames <= 0 || frames > MAX_FRAMES) {
            throw new IllegalArgumentException(
                    "Probe frames " + frames + " exceeds [1.." + MAX_FRAMES + "]");
        }
    }

    /** Parses a flat JSON object into a {@link ProbeSpec}, silently ignoring unknown keys. */
    public static ProbeSpec fromJson(String json) {
        String src = json == null ? "{}" : json;
        int schema = (int) parseNum(src, "schema", 1.0);
        int frames = (int) parseNum(src, "frames", 32.0);
        float yaw = (float) parseNum(src, "yawDegPerFrame", 0.0);
        float pitch = (float) parseNum(src, "pitchDegPerFrame", 0.0);
        float[] move = parseVec3(src, "moveVecPerFrame");
        int trigAt = (int) parseNum(src, "triggerAtFrame", -1.0);
        String trigAct = parseStr(src, "triggerAction", "");
        String trigArg = parseStr(src, "triggerArg", "");
        String view = parseStr(src, "viewMode", "SHADED");
        String settle = parseStr(src, "settle", "none");
        int mask = parseOracles(src);
        String label = parseStr(src, "label", "probe");
        return new ProbeSpec(
                schema, frames, yaw, pitch, move[0], move[1], move[2], trigAt, trigAct, trigArg,
                view, settle, mask, label);
    }

    private static double parseNum(String json, String key, double def) {
        Matcher m =
                Pattern.compile("\"" + key + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)").matcher(json);
        return m.find() ? Double.parseDouble(m.group(1)) : def;
    }

    private static String parseStr(String json, String key, String def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : def;
    }

    private static float[] parseVec3(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\\[\\s*([^\\]]+)\\]").matcher(json);
        float[] out = new float[3];
        if (!m.find()) {
            return out;
        }
        String[] parts = m.group(1).split(",");
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                out[i] = Float.parseFloat(parts[i].trim());
            } catch (NumberFormatException _) {
                out[i] = 0f;
            }
        }
        return out;
    }

    private static int parseOracles(String json) {
        Matcher m = Pattern.compile("\"oracles\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
        if (!m.find()) {
            return ORACLE_ALL;
        }
        String body = m.group(1).toLowerCase(Locale.ROOT);
        int mask = 0;
        if (body.contains("abaflicker")) {
            mask |= ORACLE_ABA_FLICKER;
        }
        if (body.contains("rotationalhole")) {
            mask |= ORACLE_ROTATIONAL_HOLE;
        }
        if (body.contains("flash")) {
            mask |= ORACLE_FLASH;
        }
        if (body.contains("steadyref")) {
            mask |= ORACLE_STEADY_REF;
        }
        return mask;
    }
}
