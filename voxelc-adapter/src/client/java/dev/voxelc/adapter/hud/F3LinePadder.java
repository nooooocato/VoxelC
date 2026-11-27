package dev.voxelc.adapter.hud;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;

/**
 * Pads Minecraft F3 right-column lines both by character count and by proportional pixel width
 * ({@code Font.width(line)}) so VoxelC HUD blocks align cleanly without jagged edges (Spec Section 5.3).
 */
public final class F3LinePadder {

    private F3LinePadder() {
    }

    /**
     * Pads every line in {@code lines} with trailing spaces until each line reaches both the maximum
     * character length and the maximum pixel width measured by {@code fontWidth}.
     *
     * @param lines     input HUD lines
     * @param fontWidth proportional pixel width function (e.g. {@code font::width})
     * @return immutable list of uniformly padded lines
     */
    public static List<String> padLines(List<String> lines, ToIntFunction<String> fontWidth) {
        Objects.requireNonNull(lines, "lines");
        Objects.requireNonNull(fontWidth, "fontWidth");
        if (lines.isEmpty()) {
            return List.of();
        }

        int maxChars = 0;
        int maxPixels = 0;
        for (String line : lines) {
            String safe = line == null ? "" : line;
            maxChars = Math.max(maxChars, safe.length());
            maxPixels = Math.max(maxPixels, Math.max(0, fontWidth.applyAsInt(safe)));
        }

        int spaceWidth = Math.max(1, fontWidth.applyAsInt(" "));
        List<String> padded = new ArrayList<>(lines.size());
        for (String line : lines) {
            String safe = line == null ? "" : line;
            padded.add(padSingleLine(safe, maxChars, maxPixels, spaceWidth, fontWidth));
        }
        return List.copyOf(padded);
    }

    private static String padSingleLine(
            String line,
            int targetChars,
            int targetPixels,
            int spaceWidth,
            ToIntFunction<String> fontWidth
    ) {
        StringBuilder sb = new StringBuilder(Math.max(line.length(), targetChars));
        sb.append(line);
        while (sb.length() < targetChars) {
            sb.append(' ');
        }

        int currentPixels = Math.max(0, fontWidth.applyAsInt(sb.toString()));
        if (currentPixels < targetPixels) {
            int deficit = targetPixels - currentPixels;
            int spacesNeeded = (deficit + spaceWidth - 1) / spaceWidth;
            sb.repeat(' ', spacesNeeded);
            // Guard against non-linear kerning by topping up until pixel width >= targetPixels.
            while (fontWidth.applyAsInt(sb.toString()) < targetPixels) {
                sb.append(' ');
            }
        }
        return sb.toString();
    }
}
