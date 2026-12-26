package dev.voxelc.debug.core.watch;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Declarative configuration for {@link BlackBoxFlightRecorder} oscilloscope triggers and rolling
 * black-box capture windows ({@code preFrames} before trigger + {@code postFrames} after trigger).
 */
public record BlackBoxWatchSpec(
        String label,
        int ringSlots,
        int preFrames,
        int postFrames,
        int sampleStride,
        Set<String> triggers,
        double darkSpikeDelta,
        double skySpikeDelta,
        double lumaFlashDelta,
        int retireSpikeMin,
        int viewJumpChunks,
        boolean autoFreeze,
        boolean rearm,
        int maxDumps) {
    public static final String TRIGGER_WORLD_JOIN = "world_join";
    public static final String TRIGGER_DISK_FLUSH = "disk_flush";
    public static final String TRIGGER_VIEW_JUMP = "view_center_jump";
    public static final String TRIGGER_RETIRE_SPIKE = "retire_spike";
    public static final String TRIGGER_CAPACITY_ROLLBACK = "capacity_rollback";
    public static final String TRIGGER_DARK_SPIKE = "dark_spike";
    public static final String TRIGGER_SKY_SPIKE = "sky_spike";
    public static final String TRIGGER_LUMA_FLASH = "luma_flash";
    public static final String TRIGGER_MANUAL = "manual";

    public static final int DEFAULT_RING_SLOTS = 24;
    public static final int MIN_RING_SLOTS = 8;
    public static final int MAX_RING_SLOTS = 32;

    public BlackBoxWatchSpec {
        label = sanitizeLabel(label);
        ringSlots = Math.clamp(ringSlots, MIN_RING_SLOTS, MAX_RING_SLOTS);
        sampleStride = Math.clamp(sampleStride, 1, 16);
        preFrames = Math.clamp(preFrames, 0, ringSlots - 1);
        postFrames = Math.clamp(postFrames, 0, Math.max(0, ringSlots - 1 - preFrames));
        Set<String> norm = new LinkedHashSet<>();
        if (triggers != null) {
            for (String t : triggers) {
                if (t != null && !t.isBlank()) {
                    norm.add(t.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (norm.isEmpty()) {
            norm.add(TRIGGER_MANUAL);
        }
        triggers = Collections.unmodifiableSet(norm);
        darkSpikeDelta =
                Double.isFinite(darkSpikeDelta) && darkSpikeDelta > 0.0 ? darkSpikeDelta : 0.015;
        skySpikeDelta =
                Double.isFinite(skySpikeDelta) && skySpikeDelta > 0.0 ? skySpikeDelta : 0.025;
        lumaFlashDelta =
                Double.isFinite(lumaFlashDelta) && lumaFlashDelta > 0.0 ? lumaFlashDelta : 0.15;
        retireSpikeMin = Math.max(1, retireSpikeMin);
        viewJumpChunks = Math.max(1, viewJumpChunks);
        maxDumps = Math.clamp(maxDumps, 1, 16);
    }

    /**
     * Preset for capturing the first 16 sampled frames from world join (Frame 1..46 at stride 3).
     */
    public static BlackBoxWatchSpec worldJoinPreset(String label) {
        return new BlackBoxWatchSpec(
                label == null || label.isBlank() ? "world_join" : label,
                16,
                0,
                15,
                3,
                Set.of(TRIGGER_WORLD_JOIN),
                0.015,
                0.025,
                0.15,
                64,
                2,
                false,
                true,
                4);
    }

    /** Preset watching both runtime flush/retire events and visual dark/sky/flash anomalies. */
    public static BlackBoxWatchSpec anomalyPreset(String label, boolean autoFreeze) {
        return new BlackBoxWatchSpec(
                label == null || label.isBlank() ? "anomaly_watch" : label,
                24,
                8,
                7,
                1,
                Set.of(
                        TRIGGER_DISK_FLUSH,
                        TRIGGER_DARK_SPIKE,
                        TRIGGER_SKY_SPIKE,
                        TRIGGER_LUMA_FLASH,
                        TRIGGER_CAPACITY_ROLLBACK),
                0.015,
                0.025,
                0.15,
                64,
                2,
                autoFreeze,
                !autoFreeze,
                4);
    }

    /**
     * Parses a compact system-property shorthand such as {@code "world_join"}, {@code
     * "world_join,stride=2,frames=16"}, or {@code "disk_flush,dark_spike,autoFreeze"}.
     */
    public static BlackBoxWatchSpec parseShorthand(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("{")) {
            return fromJson(trimmed);
        }
        Set<String> trigs = new LinkedHashSet<>();
        int stride = -1;
        int frames = -1;
        int pre = -1;
        int post = -1;
        boolean autoFreeze = false;
        boolean rearm = true;
        String label = "";
        for (String tok : trimmed.split("[,;]+")) {
            String part = tok.trim();
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            if (eq > 0) {
                String k = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                String v = part.substring(eq + 1).trim();
                switch (k) {
                    case "stride", "samplestride" -> stride = parseIntOr(v, 1);
                    case "frames", "ringslots" -> frames = parseIntOr(v, DEFAULT_RING_SLOTS);
                    case "pre", "preframes" -> pre = parseIntOr(v, 8);
                    case "post", "postframes" -> post = parseIntOr(v, 7);
                    case "autofreeze" -> autoFreeze = Boolean.parseBoolean(v);
                    case "rearm" -> rearm = Boolean.parseBoolean(v);
                    case "label" -> label = v;
                    default -> {}
                }
            } else {
                String low = part.toLowerCase(Locale.ROOT);
                if ("autofreeze".equals(low) || "freeze".equals(low)) {
                    autoFreeze = true;
                } else if ("oneshot".equals(low)) {
                    rearm = false;
                } else if ("anomaly".equals(low) || "all".equals(low)) {
                    trigs.add(TRIGGER_DISK_FLUSH);
                    trigs.add(TRIGGER_DARK_SPIKE);
                    trigs.add(TRIGGER_SKY_SPIKE);
                    trigs.add(TRIGGER_LUMA_FLASH);
                    trigs.add(TRIGGER_CAPACITY_ROLLBACK);
                } else {
                    trigs.add(low);
                }
            }
        }
        boolean isWorldJoinOnly = trigs.size() == 1 && trigs.contains(TRIGGER_WORLD_JOIN);
        int effRing = frames > 0 ? frames : (isWorldJoinOnly ? 16 : DEFAULT_RING_SLOTS);
        int effPre = pre >= 0 ? pre : (isWorldJoinOnly ? 0 : Math.min(8, effRing / 2));
        int effPost =
                post >= 0
                        ? post
                        : (isWorldJoinOnly
                                ? Math.max(0, effRing - 1)
                                : Math.min(7, effRing - 1 - effPre));
        int effStride = stride > 0 ? stride : (isWorldJoinOnly ? 3 : 1);
        String effLabel = !label.isBlank() ? label : (isWorldJoinOnly ? "world_join" : "watch");
        return new BlackBoxWatchSpec(
                effLabel,
                effRing,
                effPre,
                effPost,
                effStride,
                trigs,
                0.015,
                0.025,
                0.15,
                64,
                2,
                autoFreeze,
                rearm && !autoFreeze,
                4);
    }

    /** Parses a flat JSON object into a {@link BlackBoxWatchSpec}. */
    public static BlackBoxWatchSpec fromJson(String json) {
        String s = Objects.requireNonNullElse(json, "{}");
        Set<String> trigs = extractTriggers(s);
        boolean isWorldJoinOnly = trigs.size() == 1 && trigs.contains(TRIGGER_WORLD_JOIN);
        int ring = intField(s, "ringSlots", isWorldJoinOnly ? 16 : DEFAULT_RING_SLOTS);
        int pre = intField(s, "preFrames", isWorldJoinOnly ? 0 : Math.min(8, ring / 2));
        int post =
                intField(
                        s,
                        "postFrames",
                        isWorldJoinOnly ? Math.max(0, ring - 1) : Math.min(7, ring - 1 - pre));
        int stride = intField(s, "sampleStride", isWorldJoinOnly ? 3 : 1);
        String label = strField(s, "label", isWorldJoinOnly ? "world_join" : "watch");
        return new BlackBoxWatchSpec(
                label,
                ring,
                pre,
                post,
                stride,
                trigs,
                dblField(s, "darkSpikeDelta", 0.015),
                dblField(s, "skySpikeDelta", 0.025),
                dblField(s, "lumaFlashDelta", 0.15),
                intField(s, "retireSpikeMin", 64),
                intField(s, "viewJumpChunks", 2),
                boolField(s, "autoFreeze", false),
                boolField(s, "rearm", true),
                intField(s, "maxDumps", 4));
    }

    public boolean hasTrigger(String trigger) {
        return triggers.contains(trigger);
    }

    public boolean hasVisualTrigger() {
        return triggers.contains(TRIGGER_DARK_SPIKE)
                || triggers.contains(TRIGGER_SKY_SPIKE)
                || triggers.contains(TRIGGER_LUMA_FLASH);
    }

    private static Set<String> extractTriggers(String json) {
        Set<String> out = new LinkedHashSet<>();
        Matcher arr = Pattern.compile("\"triggers\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
        if (arr.find()) {
            Matcher item = Pattern.compile("\"([^\"]+)\"").matcher(arr.group(1));
            while (item.find()) {
                out.add(item.group(1).trim().toLowerCase(Locale.ROOT));
            }
        }
        String single = strField(json, "trigger", "");
        if (!single.isBlank()) {
            for (String tok : single.split("[,;]+")) {
                if (!tok.isBlank()) {
                    out.add(tok.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    private static String sanitizeLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "watch";
        }
        String clean = raw.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
        return clean.isEmpty() ? "watch" : clean.substring(0, Math.min(48, clean.length()));
    }

    private static int parseIntOr(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException _) {
            return def;
        }
    }

    private static int intField(String json, String key, int def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? parseIntOr(m.group(1), def) : def;
    }

    private static double dblField(String json, String key, double def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").matcher(json);
        if (!m.find()) {
            return def;
        }
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException _) {
            return def;
        }
    }

    private static boolean boolField(String json, String key, boolean def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)").matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
    }

    private static String strField(String json, String key, String def) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : def;
    }
}
